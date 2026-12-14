//! Synchronous HTTP(S) client shared by JS overrides and panel scripts.
//!
//! Hand-rolled HTTP/1.1 over TcpStream, TLS via rustls (ring) with webpki
//! roots. Deliberately small: no HTTP/2 (ALPN offers only http/1.1), no
//! connection reuse. Redirects are followed (max 5), gzip is decoded,
//! response size and total time are capped so a hostile or broken server
//! cannot hang or OOM the host process (release profile is panic=abort,
//! and a hard timeout cannot kill a thread blocked in a socket read).

use std::collections::BTreeMap;
use std::io::{Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::sync::Arc;
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct FetchRequest {
    pub(crate) url: String,
    #[serde(default = "default_fetch_method")]
    pub(crate) method: String,
    #[serde(default)]
    pub(crate) headers: BTreeMap<String, String>,
    #[serde(default)]
    pub(crate) body: Option<String>,
    /// Total budget across connect/TLS/redirects/body, seconds.
    #[serde(default)]
    pub(crate) timeout_secs: Option<u64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct FetchResponsePayload {
    pub(crate) ok: bool,
    pub(crate) status: u16,
    pub(crate) status_text: String,
    pub(crate) url: String,
    pub(crate) headers: BTreeMap<String, String>,
    pub(crate) body: String,
}

fn default_fetch_method() -> String {
    "GET".to_string()
}

const MAX_REDIRECTS: usize = 5;
const MAX_RESPONSE_BYTES: usize = 12 * 1024 * 1024;
const MAX_BODY_BYTES: usize = 10 * 1024 * 1024;
const DEFAULT_TIMEOUT: Duration = Duration::from_secs(20);

pub(crate) fn execute_fetch(request: FetchRequest) -> Result<FetchResponsePayload, String> {
    if request.url.trim().is_empty() {
        return Err("fetch request url is empty".to_string());
    }
    let timeout = request
        .timeout_secs
        .map(Duration::from_secs)
        .unwrap_or(DEFAULT_TIMEOUT)
        .clamp(Duration::from_secs(1), Duration::from_secs(60));
    let deadline = Instant::now() + timeout;
    let mut method = request.method.trim().to_ascii_uppercase();
    if method.is_empty() {
        method = default_fetch_method();
    }
    let mut url = request.url.trim().to_string();
    let mut body = request.body.unwrap_or_default();
    let headers = validate_headers(request.headers)?;

    for redirect in 0..=MAX_REDIRECTS {
        let parsed = parse_fetch_url(&url)?;
        let (status, status_text, resp_headers, resp_body) =
            fetch_once(&parsed, &method, &headers, &body, deadline)
                .map_err(|err| format!("fetch {method} {url} failed: {err}"))?;

        if [301, 302, 303, 307, 308].contains(&status) {
            if let Some(location) = resp_headers.get("location") {
                if redirect == MAX_REDIRECTS {
                    return Err(format!("fetch {url}: too many redirects"));
                }
                url = resolve_location(&parsed, location)?;
                if status == 303 || ((status == 301 || status == 302) && method == "POST") {
                    if method != "HEAD" {
                        method = "GET".to_string();
                    }
                    body = String::new();
                }
                continue;
            }
        }

        let decoded = decode_body(&resp_headers, resp_body)?;
        return Ok(FetchResponsePayload {
            ok: (200..=299).contains(&status),
            status,
            status_text,
            url,
            headers: resp_headers,
            body: String::from_utf8_lossy(&decoded).into_owned(),
        });
    }
    Err("fetch: redirect loop".to_string())
}

/// Reject header injection: script-supplied names/values go onto the wire
/// verbatim, so CR/LF in a value would smuggle a second request.
fn validate_headers(
    headers: BTreeMap<String, String>,
) -> Result<BTreeMap<String, String>, String> {
    let mut out = BTreeMap::new();
    for (name, value) in headers {
        let name = name.trim().to_ascii_lowercase();
        if name.is_empty()
            || !name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || "!#$%&'*+-.^_`|~".contains(c))
        {
            return Err(format!("invalid fetch header name: {name}"));
        }
        // These are owned by the transport; a script setting them can only
        // desync framing or spoof the authority.
        if ["host", "content-length", "connection", "transfer-encoding"].contains(&name.as_str()) {
            continue;
        }
        if value.chars().any(|c| (c as u32) < 0x20 || c as u32 == 0x7f) {
            return Err(format!("invalid fetch header value for {name}"));
        }
        out.insert(name, value.trim().to_string());
    }
    Ok(out)
}

enum FetchStream {
    Plain(TcpStream),
    Tls(Box<rustls::StreamOwned<rustls::ClientConnection, TcpStream>>),
}

impl Read for FetchStream {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        match self {
            FetchStream::Plain(s) => s.read(buf),
            FetchStream::Tls(s) => s.read(buf),
        }
    }
}

impl Write for FetchStream {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        match self {
            FetchStream::Plain(s) => s.write(buf),
            FetchStream::Tls(s) => s.write(buf),
        }
    }
    fn flush(&mut self) -> std::io::Result<()> {
        match self {
            FetchStream::Plain(s) => s.flush(),
            FetchStream::Tls(s) => s.flush(),
        }
    }
}

fn remaining(deadline: Instant) -> Result<Duration, String> {
    deadline
        .checked_duration_since(Instant::now())
        .filter(|d| !d.is_zero())
        .ok_or_else(|| "fetch timed out".to_string())
}

fn connect_tcp(host: &str, port: u16, deadline: Instant) -> Result<TcpStream, String> {
    let bare_host = host.trim_start_matches('[').trim_end_matches(']');
    let addresses = (bare_host, port)
        .to_socket_addrs()
        .map_err(|err| format!("resolve fetch host {bare_host}: {err}"))?;
    let mut last_error = None;
    for address in addresses {
        match TcpStream::connect_timeout(&address, remaining(deadline)?) {
            Ok(stream) => {
                let budget = remaining(deadline)?;
                stream
                    .set_read_timeout(Some(budget))
                    .map_err(|err| format!("set fetch read timeout: {err}"))?;
                stream
                    .set_write_timeout(Some(budget))
                    .map_err(|err| format!("set fetch write timeout: {err}"))?;
                return Ok(stream);
            }
            Err(error) => last_error = Some(error),
        }
    }
    Err(last_error
        .map(|error| format!("connect fetch host {bare_host}:{port}: {error}"))
        .unwrap_or_else(|| format!("fetch host {bare_host}:{port} resolved to no addresses")))
}

#[allow(deprecated)] // ring provider: no post-quantum needed for script fetch
fn tls_config() -> Arc<rustls::ClientConfig> {
    use std::sync::OnceLock;
    static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    CONFIG
        .get_or_init(|| {
            let roots = rustls::RootCertStore {
                roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
            };
            let mut config = rustls::ClientConfig::builder_with_provider(Arc::new(
                rustls::crypto::ring::default_provider(),
            ))
            .with_safe_default_protocol_versions()
            .expect("ring provider supports default protocol versions")
            .with_root_certificates(roots)
            .with_no_client_auth();
            // Hand-rolled parser speaks HTTP/1.1 only; never let the
            // server pick h2.
            config.alpn_protocols = vec![b"http/1.1".to_vec()];
            Arc::new(config)
        })
        .clone()
}

fn fetch_once(
    parsed: &ParsedFetchUrl,
    method: &str,
    headers: &BTreeMap<String, String>,
    body: &str,
    deadline: Instant,
) -> Result<(u16, String, BTreeMap<String, String>, Vec<u8>), String> {
    let tcp = connect_tcp(&parsed.host, parsed.port, deadline)?;
    let mut stream = if parsed.scheme == "https" {
        let bare_host = parsed.host.trim_start_matches('[').trim_end_matches(']');
        let server_name = rustls::pki_types::ServerName::try_from(bare_host.to_string())
            .map_err(|_| format!("invalid TLS server name: {bare_host}"))?;
        let connection = rustls::ClientConnection::new(tls_config(), server_name)
            .map_err(|err| format!("TLS setup failed: {err}"))?;
        FetchStream::Tls(Box::new(rustls::StreamOwned::new(connection, tcp)))
    } else {
        FetchStream::Plain(tcp)
    };

    let mut request_headers = headers.clone();
    request_headers
        .entry("host".to_string())
        .or_insert_with(|| parsed.authority.clone());
    request_headers
        .entry("connection".to_string())
        .or_insert_with(|| "close".to_string());
    request_headers
        .entry("accept-encoding".to_string())
        .or_insert_with(|| "gzip".to_string());
    if !body.is_empty() {
        request_headers
            .entry("content-length".to_string())
            .or_insert_with(|| body.len().to_string());
    }

    let mut raw_request = format!("{method} {} HTTP/1.1\r\n", parsed.path_and_query);
    for (header_name, header_value) in &request_headers {
        raw_request.push_str(header_name);
        raw_request.push_str(": ");
        raw_request.push_str(header_value);
        raw_request.push_str("\r\n");
    }
    raw_request.push_str("\r\n");
    raw_request.push_str(body);

    stream
        .write_all(raw_request.as_bytes())
        .map_err(|err| format!("send fetch request failed: {err}"))?;
    let _ = stream.flush();

    let mut response_bytes = Vec::new();
    let mut chunk = [0u8; 16384];
    loop {
        if response_bytes.len() > MAX_RESPONSE_BYTES {
            return Err(format!(
                "fetch response exceeds {} bytes",
                MAX_RESPONSE_BYTES
            ));
        }
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => response_bytes.extend_from_slice(&chunk[..n]),
            Err(err) => {
                // Many servers close TLS without close_notify; rustls
                // surfaces that as UnexpectedEof after the body arrived.
                if err.kind() == std::io::ErrorKind::UnexpectedEof && !response_bytes.is_empty() {
                    break;
                }
                return Err(format!("read fetch response failed: {err}"));
            }
        }
        // A drip-feeding server must not outlive the caller's budget:
        // socket timeout was set once at connect, so re-check here.
        remaining(deadline)?;
    }
    parse_http_response(&response_bytes)
}

fn decode_body(headers: &BTreeMap<String, String>, body: Vec<u8>) -> Result<Vec<u8>, String> {
    let encoding = headers
        .get("content-encoding")
        .map(|v| v.trim().to_ascii_lowercase())
        .unwrap_or_default();
    let decoded = match encoding.as_str() {
        "" | "identity" => body,
        "gzip" | "x-gzip" => {
            let mut decoder = flate2::read::GzDecoder::new(&body[..]);
            let mut out = Vec::new();
            decoder
                .by_ref()
                .take((MAX_BODY_BYTES + 1) as u64)
                .read_to_end(&mut out)
                .map_err(|err| format!("decode gzip fetch body failed: {err}"))?;
            out
        }
        other => return Err(format!("unsupported fetch content-encoding: {other}")),
    };
    if decoded.len() > MAX_BODY_BYTES {
        return Err(format!("fetch body exceeds {} bytes", MAX_BODY_BYTES));
    }
    Ok(decoded)
}

struct ParsedFetchUrl {
    scheme: String,
    authority: String,
    host: String,
    port: u16,
    path_and_query: String,
}

fn parse_fetch_url(raw_url: &str) -> Result<ParsedFetchUrl, String> {
    // Fragments are client-side only; never send them.
    let raw_url = raw_url.split('#').next().unwrap_or(raw_url);
    let (scheme, rest) = raw_url
        .split_once("://")
        .ok_or_else(|| format!("invalid fetch url: {raw_url}"))?;
    let scheme = scheme.to_ascii_lowercase();
    let default_port = match scheme.as_str() {
        "http" => 80,
        "https" => 443,
        _ => return Err(format!("unsupported fetch scheme: {scheme}")),
    };
    let authority_end = rest.find(['/', '?']).unwrap_or(rest.len());
    let authority = &rest[..authority_end];
    let tail = &rest[authority_end..];
    let path_and_query = if tail.is_empty() {
        "/".to_string()
    } else if let Some(query) = tail.strip_prefix('?') {
        format!("/?{query}")
    } else {
        tail.to_string()
    };
    if authority.is_empty() {
        return Err(format!("invalid fetch url authority: {raw_url}"));
    }
    if authority.contains('@') {
        return Err("fetch url userinfo is not supported".to_string());
    }
    if authority.chars().any(|c| (c as u32) <= 0x20) {
        return Err(format!("invalid fetch url authority: {authority}"));
    }

    let (host, port) = if authority.starts_with('[') {
        let end = authority
            .find(']')
            .ok_or_else(|| format!("invalid IPv6 fetch authority: {authority}"))?;
        let host = authority[..=end].to_string();
        let port = authority[end + 1..]
            .strip_prefix(':')
            .map(parse_fetch_port)
            .transpose()?
            .unwrap_or(default_port);
        (host, port)
    } else if let Some((host, port)) = authority.rsplit_once(':') {
        if host.contains(':') {
            (authority.to_string(), default_port)
        } else {
            (host.to_string(), parse_fetch_port(port)?)
        }
    } else {
        (authority.to_string(), default_port)
    };

    Ok(ParsedFetchUrl {
        scheme,
        authority: authority.to_string(),
        host,
        port,
        path_and_query,
    })
}

fn parse_fetch_port(raw_port: &str) -> Result<u16, String> {
    raw_port
        .parse::<u16>()
        .map_err(|err| format!("invalid fetch port {raw_port}: {err}"))
}

fn resolve_location(base: &ParsedFetchUrl, location: &str) -> Result<String, String> {
    let location = location.trim();
    if location.starts_with("http://") || location.starts_with("https://") {
        return Ok(location.to_string());
    }
    if let Some(rest) = location.strip_prefix("//") {
        return Ok(format!("{}://{}", base.scheme, rest));
    }
    if location.starts_with('/') {
        return Ok(format!("{}://{}{}", base.scheme, base.authority, location));
    }
    // Relative to the current directory.
    let path = base.path_and_query.split('?').next().unwrap_or("/");
    let dir = path.rsplit_once('/').map(|(d, _)| d).unwrap_or("");
    Ok(format!(
        "{}://{}{}/{}",
        base.scheme, base.authority, dir, location
    ))
}

#[allow(clippy::type_complexity)]
fn parse_http_response(
    response_bytes: &[u8],
) -> Result<(u16, String, BTreeMap<String, String>, Vec<u8>), String> {
    let header_end = response_bytes
        .windows(4)
        .position(|window| window == b"\r\n\r\n")
        .ok_or_else(|| "invalid HTTP response: missing header terminator".to_string())?;
    let header_bytes = &response_bytes[..header_end];
    let body_bytes = &response_bytes[header_end + 4..];
    let header_text = String::from_utf8_lossy(header_bytes);
    let mut lines = header_text.lines();
    let status_line = lines
        .next()
        .ok_or_else(|| "invalid HTTP response: missing status line".to_string())?;
    let mut status_parts = status_line.splitn(3, ' ');
    let _ = status_parts.next();
    let status = status_parts
        .next()
        .ok_or_else(|| "invalid HTTP response: missing status code".to_string())?
        .parse::<u16>()
        .map_err(|err| format!("invalid HTTP status code: {err}"))?;
    let status_text = status_parts.next().unwrap_or_default().trim().to_string();
    let mut headers: BTreeMap<String, String> = BTreeMap::new();
    for line in lines {
        if let Some((name, value)) = line.split_once(':') {
            let name = name.trim().to_ascii_lowercase();
            let value = value.trim().to_string();
            match headers.get_mut(&name) {
                // Duplicate headers (Set-Cookie above all) must not be
                // silently dropped. Cookies join with newline, the rest
                // with the RFC list separator.
                Some(existing) => {
                    let sep = if name == "set-cookie" { "\n" } else { ", " };
                    existing.push_str(sep);
                    existing.push_str(&value);
                }
                None => {
                    headers.insert(name, value);
                }
            }
        }
    }

    let body = if headers
        .get("transfer-encoding")
        .map(|value| value.eq_ignore_ascii_case("chunked"))
        .unwrap_or(false)
    {
        decode_chunked_body(body_bytes)?
    } else {
        body_bytes.to_vec()
    };

    Ok((status, status_text, headers, body))
}

fn decode_chunked_body(body_bytes: &[u8]) -> Result<Vec<u8>, String> {
    let mut decoded = Vec::new();
    let mut cursor = 0usize;
    while cursor < body_bytes.len() {
        let size_end = body_bytes[cursor..]
            .windows(2)
            .position(|window| window == b"\r\n")
            .map(|index| cursor + index)
            .ok_or_else(|| "invalid chunked response: missing chunk size terminator".to_string())?;
        let size_text = String::from_utf8_lossy(&body_bytes[cursor..size_end]);
        // Chunk extensions ("1a;foo=bar") are legal and common.
        let size_token = size_text.split(';').next().unwrap_or("").trim();
        let chunk_size = usize::from_str_radix(size_token, 16)
            .map_err(|err| format!("invalid chunk size: {err}"))?;
        cursor = size_end + 2;
        if chunk_size == 0 {
            break;
        }
        let chunk_end = cursor
            .checked_add(chunk_size)
            .filter(|end| *end <= body_bytes.len())
            .ok_or_else(|| "invalid chunked response: chunk exceeds body length".to_string())?;
        decoded.extend_from_slice(&body_bytes[cursor..chunk_end]);
        if decoded.len() > MAX_BODY_BYTES {
            return Err(format!("fetch body exceeds {} bytes", MAX_BODY_BYTES));
        }
        cursor = chunk_end + 2;
    }
    Ok(decoded)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;

    fn serve_once(response: Vec<u8>) -> (String, thread::JoinHandle<String>) {
        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let addr = listener.local_addr().expect("addr");
        let handle = thread::spawn(move || {
            let (mut stream, _) = listener.accept().expect("accept");
            let mut buf = [0u8; 8192];
            let n = stream.read(&mut buf).expect("read request");
            let request = String::from_utf8_lossy(&buf[..n]).into_owned();
            stream.write_all(&response).expect("write response");
            request
        });
        (format!("http://{addr}/path?q=1"), handle)
    }

    #[test]
    fn fetch_http_roundtrip_and_duplicate_cookies() {
        let (url, handle) = serve_once(
            b"HTTP/1.1 200 OK\r\ncontent-type: application/json\r\nset-cookie: a=1\r\nset-cookie: b=2\r\nconnection: close\r\n\r\n{\"ok\":true}"
                .to_vec(),
        );
        let payload = execute_fetch(FetchRequest {
            url,
            method: "GET".to_string(),
            headers: BTreeMap::new(),
            body: None,
            timeout_secs: Some(5),
        })
        .expect("fetch");
        assert_eq!(payload.status, 200);
        assert_eq!(payload.body, "{\"ok\":true}");
        assert_eq!(
            payload.headers.get("set-cookie").map(String::as_str),
            Some("a=1\nb=2")
        );
        let request = handle.join().expect("server thread");
        assert!(request.starts_with("GET /path?q=1 HTTP/1.1"));
    }

    /// Real-network HTTPS check; run manually:
    /// cargo test --lib fetch_https_real -- --ignored
    #[test]
    #[ignore]
    fn fetch_https_real_network() {
        let payload = execute_fetch(FetchRequest {
            url: std::env::var("FETCH_TEST_HTTPS_URL").unwrap_or_else(|_| "https://example.com/".to_string()),
            method: "GET".to_string(),
            headers: BTreeMap::new(),
            body: None,
            timeout_secs: Some(15),
        })
        .expect("https fetch");
        assert_eq!(payload.status, 200);
        assert!(payload.body.contains("Example Domain"), "{}", &payload.body[..200.min(payload.body.len())]);
    }

    #[test]
    fn fetch_rejects_header_injection() {
        let err = execute_fetch(FetchRequest {
            url: "http://127.0.0.1:9/".to_string(),
            method: "GET".to_string(),
            headers: BTreeMap::from([("x-test".to_string(), "a\r\ninjected: 1".to_string())]),
            body: None,
            timeout_secs: Some(5),
        })
        .expect_err("must reject CRLF header value");
        assert!(err.contains("invalid fetch header value"), "{err}");
    }

    #[test]
    fn fetch_follows_redirect_and_decodes_gzip() {
        use flate2::write::GzEncoder;
        use flate2::Compression;
        let mut encoder = GzEncoder::new(Vec::new(), Compression::default());
        encoder.write_all(b"hello gzip").expect("gzip write");
        let gz = encoder.finish().expect("gzip finish");

        let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
        let addr = listener.local_addr().expect("addr");
        let handle = thread::spawn(move || {
            for i in 0..2 {
                let (mut stream, _) = listener.accept().expect("accept");
                let mut buf = [0u8; 8192];
                let _ = stream.read(&mut buf);
                if i == 0 {
                    stream
                        .write_all(
                            b"HTTP/1.1 302 Found\r\nlocation: /final\r\nconnection: close\r\n\r\n",
                        )
                        .expect("redirect");
                } else {
                    let mut resp = format!(
                        "HTTP/1.1 200 OK\r\ncontent-encoding: gzip\r\ncontent-length: {}\r\nconnection: close\r\n\r\n",
                        gz.len()
                    )
                    .into_bytes();
                    resp.extend_from_slice(&gz);
                    stream.write_all(&resp).expect("gzip response");
                }
            }
        });
        let payload = execute_fetch(FetchRequest {
            url: format!("http://{addr}/start"),
            method: "GET".to_string(),
            headers: BTreeMap::new(),
            body: None,
            timeout_secs: Some(5),
        })
        .expect("fetch redirect+gzip");
        assert_eq!(payload.body, "hello gzip");
        assert!(payload.url.ends_with("/final"));
        handle.join().expect("server thread");
    }
}
