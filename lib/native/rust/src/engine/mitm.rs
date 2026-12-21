//! MITM module engine: local intercept proxy for Surge/Loon/Egern style
//! http-request / http-response scripts.
//!
//! Traffic path: mihomo routes MITM hostnames to this server as an HTTP
//! proxy outbound (`dreambox-mitm`, 127.0.0.1). We terminate TLS with a
//! leaf certificate signed by the app-local CA (the user installs that CA
//! into the system store themselves), run matching module scripts in boa,
//! then dial the real server back through a dedicated mihomo socks
//! listener (`dreambox-mitm-up`) whose IN-NAME rule sends it to the
//! egress group, so intercepted traffic still leaves via the node.
//!
//! Only hostnames a module declared are decrypted. Everything else that
//! somehow reaches us is tunnelled raw. Bodies are buffered only when a
//! script actually matches the URL; other requests stream through.
//!
//! Both loopback hops are authenticated with one app-generated random
//! credential pair (persisted by MitmManager, never logged): clients of
//! 18099 must present it as HTTP Basic `Proxy-Authorization` (407
//! otherwise, fail-closed), and our dial back into the 18098 socks
//! listener presents it via RFC 1929 username/password sub-negotiation.
//! Android loopback is reachable by every local app, so without this any
//! app could use the intercept proxy / egress listener for free.
//! Credentials are optional in the config only for old-Kotlin/new-engine
//! skew during development: absent means no auth (legacy behaviour);
//! the shipped app always sends them, and a half-empty pair is rejected
//! at start rather than silently running unauthenticated.

use std::collections::BTreeMap;
use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use boa_engine::{Context, JsValue};
use serde::{Deserialize, Serialize};
use serde_json::Value as JsonValue;

use crate::engine::js::{
    apply_runtime_limits, evaluate, helper_script, js_string_value, register_native_helpers,
    set_global,
};

pub const MITM_PROXY_PORT: u16 = 18099;
pub const MITM_UPSTREAM_PORT: u16 = 18098;
const MAX_HEAD: usize = 64 * 1024;
const MAX_BODY: usize = 64 * 1024 * 1024;
const IO_TIMEOUT: Duration = Duration::from_secs(30);
/// B-07: hard cap on simultaneous client connections (one thread each).
const MAX_CONCURRENT_CONNECTIONS: usize = 128;
/// B-12: leaf certificate cache cap.
const MAX_LEAF_CACHE: usize = 256;
/// B-09: remote script cache TTL; sync/restart also clears it.
const SCRIPT_CACHE_TTL: Duration = Duration::from_secs(3600);

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MitmScriptDef {
    pub module_id: String,
    pub name: String,
    /// "request" | "response"
    pub phase: String,
    pub match_regex: String,
    #[serde(default)]
    pub script: String,
    #[serde(default)]
    pub script_url: String,
    /// Optional expected SHA-256 (hex) of the fetched script text.
    /// B-09: verified when present; absent means https-only integrity.
    #[serde(default)]
    pub script_sha256: String,
    #[serde(default)]
    pub argument: String,
    #[serde(default)]
    pub binary_body: bool,
    #[serde(default)]
    pub body_required: bool,
    #[serde(default)]
    pub timeout_secs: Option<u64>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct MitmConfig {
    pub ca_cert_pem: String,
    pub ca_key_pem: String,
    #[serde(default)]
    pub hostnames_include: Vec<String>,
    #[serde(default)]
    pub hostnames_exclude: Vec<String>,
    #[serde(default)]
    pub scripts: Vec<MitmScriptDef>,
    /// modules root; per-module store lives at <store_dir>/<moduleId>/panel-store.json
    pub store_dir: String,
    /// Loopback auth pair shared by the 18099 HTTP proxy (Basic
    /// Proxy-Authorization) and the 18098 socks dial (RFC 1929).
    /// Both empty = legacy no-auth; exactly one empty = config error.
    #[serde(default)]
    pub auth_username: String,
    #[serde(default)]
    pub auth_password: String,
}

impl MitmConfig {
    /// The credential pair when auth is configured. Callers must have
    /// validated the half-empty case in mitm_start first.
    fn credentials(&self) -> Option<(&str, &str)> {
        if self.auth_username.is_empty() && self.auth_password.is_empty() {
            None
        } else {
            Some((&self.auth_username, &self.auth_password))
        }
    }
}

#[derive(Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MitmStatus {
    pub running: bool,
    pub connections: u64,
    pub intercepted: u64,
    pub script_runs: u64,
    pub script_errors: u64,
    pub last_error: String,
    /// B-06: upstream (socks) dial failures; traffic is failed closed.
    pub upstream_failures: u64,
    /// B-07: connections refused over the concurrency cap.
    pub rejected_connections: u64,
    /// Requests refused with 407 (missing/wrong Proxy-Authorization).
    /// A fast-growing value after an upgrade usually means the stored
    /// aggregate override predates auth and needs one module re-sync.
    pub auth_rejected: u64,
    /// B-11: unix seconds when the current engine instance started.
    /// Counters are process-lifetime (not reset on sync/restart), so
    /// compare against this to tell "just restarted" from "never ran".
    pub started_at_unix_secs: u64,
}

/// B-11: process-lifetime counters. mitm_start/stop (every sync toggle)
/// must not zero them, or the UI reads a misleading permanent 0.
static COUNT_CONNECTIONS: AtomicU64 = AtomicU64::new(0);
static COUNT_INTERCEPTED: AtomicU64 = AtomicU64::new(0);
static COUNT_SCRIPT_RUNS: AtomicU64 = AtomicU64::new(0);
static COUNT_SCRIPT_ERRORS: AtomicU64 = AtomicU64::new(0);
static COUNT_UPSTREAM_FAILURES: AtomicU64 = AtomicU64::new(0);
static COUNT_REJECTED: AtomicU64 = AtomicU64::new(0);
static COUNT_AUTH_REJECTED: AtomicU64 = AtomicU64::new(0);
static ACTIVE_CONNECTIONS: AtomicUsize = AtomicUsize::new(0);

struct CompiledScript {
    def: MitmScriptDef,
    regex: regex::Regex,
    /// Fetched script text with fetch time (B-09 TTL).
    text: Mutex<Option<(Instant, String)>>,
}

struct ServerState {
    config: MitmConfig,
    scripts: Vec<Arc<CompiledScript>>,
    issuer: rcgen::Issuer<'static, rcgen::KeyPair>,
    leaf_cache: Mutex<BTreeMap<String, Arc<rustls::sign::CertifiedKey>>>,
    stop: AtomicBool,
    last_error: Mutex<String>,
    store_lock: Mutex<()>,
    /// B-11: serialises log appends/rotation across connection threads.
    log_lock: Mutex<()>,
    started_at_unix_secs: u64,
}

static SERVER: OnceLock<Mutex<Option<Arc<ServerState>>>> = OnceLock::new();

fn server_slot() -> &'static Mutex<Option<Arc<ServerState>>> {
    SERVER.get_or_init(|| Mutex::new(None))
}

/// Generate a fresh app-local CA. Returns (cert_pem, key_pem).
pub fn generate_ca() -> Result<(String, String), String> {
    let key = rcgen::KeyPair::generate().map_err(|e| format!("generate CA key: {e}"))?;
    let mut params = rcgen::CertificateParams::new(Vec::<String>::new())
        .map_err(|e| format!("CA params: {e}"))?;
    // B-12: pathLen 0 — this CA may sign leaves only, never sub-CAs.
    // Only affects newly generated CAs; an already-installed CA keeps
    // its old constraints until the user regenerates/reinstalls it.
    params.is_ca = rcgen::IsCa::Ca(rcgen::BasicConstraints::Constrained(0));
    params
        .distinguished_name
        .push(rcgen::DnType::CommonName, "Dreambox Module MITM CA");
    params
        .distinguished_name
        .push(rcgen::DnType::OrganizationName, "Dreambox");
    params.key_usages = vec![
        rcgen::KeyUsagePurpose::KeyCertSign,
        rcgen::KeyUsagePurpose::CrlSign,
    ];
    let now = time_now();
    params.not_before = now - time::Duration::days(1);
    params.not_after = now + time::Duration::days(1825);
    let cert = params
        .self_signed(&key)
        .map_err(|e| format!("self-sign CA: {e}"))?;
    Ok((cert.pem(), key.serialize_pem()))
}

fn time_now() -> time::OffsetDateTime {
    time::OffsetDateTime::now_utc()
}

pub fn mitm_start(config_json: &str) -> Result<String, String> {
    let config: MitmConfig =
        serde_json::from_str(config_json).map_err(|e| format!("decode mitm config: {e}"))?;
    // Fail closed on a half-configured credential pair: starting anyway
    // would silently run the loopback proxy unauthenticated. Lengths are
    // bounded by the RFC 1929 one-byte length fields.
    match (config.auth_username.is_empty(), config.auth_password.is_empty()) {
        (true, true) | (false, false) => {}
        _ => return Err("mitm auth username/password must be set together".to_string()),
    }
    if config.auth_username.len() > 255 || config.auth_password.len() > 255 {
        return Err("mitm auth username/password too long".to_string());
    }
    mitm_stop();
    if config.scripts.is_empty() {
        return Ok(status_json());
    }
    let ca_key = rcgen::KeyPair::from_pem(&config.ca_key_pem)
        .map_err(|e| format!("parse CA key: {e}"))?;
    let issuer = rcgen::Issuer::from_ca_cert_pem(&config.ca_cert_pem, ca_key)
        .map_err(|e| format!("parse CA cert: {e}"))?;

    let mut scripts = Vec::new();
    for def in &config.scripts {
        let regex = regex::Regex::new(&def.match_regex)
            .map_err(|e| format!("script {} match regex: {e}", def.name))?;
        scripts.push(Arc::new(CompiledScript {
            def: def.clone(),
            regex,
            text: Mutex::new(None),
        }));
    }
    let state = Arc::new(ServerState {
        config,
        scripts,
        issuer,
        leaf_cache: Mutex::new(BTreeMap::new()),
        stop: AtomicBool::new(false),
        last_error: Mutex::new(String::new()),
        store_lock: Mutex::new(()),
        log_lock: Mutex::new(()),
        started_at_unix_secs: std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0),
    });
    let listener = TcpListener::bind(("127.0.0.1", MITM_PROXY_PORT))
        .map_err(|e| format!("bind mitm proxy 127.0.0.1:{MITM_PROXY_PORT}: {e}"))?;
    *server_slot().lock().unwrap_or_else(|p| p.into_inner()) = Some(state.clone());
    std::thread::Builder::new()
        .name("dreambox-mitm-accept".to_string())
        .spawn(move || accept_loop(listener, state))
        .map_err(|e| format!("spawn mitm accept thread: {e}"))?;
    Ok(status_json())
}

pub fn mitm_stop() {
    let old = server_slot()
        .lock()
        .unwrap_or_else(|p| p.into_inner())
        .take();
    if let Some(state) = old {
        state.stop.store(true, Ordering::SeqCst);
        // Wake the accept loop so it can observe the stop flag.
        let _ = TcpStream::connect(("127.0.0.1", MITM_PROXY_PORT));
    }
}

pub fn status_json() -> String {
    let slot = server_slot().lock().unwrap_or_else(|p| p.into_inner());
    let (running, last_error, started_at_unix_secs) = match slot.as_ref() {
        Some(state) => (
            true,
            state
                .last_error
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .clone(),
            state.started_at_unix_secs,
        ),
        None => (false, String::new(), 0),
    };
    let status = MitmStatus {
        running,
        connections: COUNT_CONNECTIONS.load(Ordering::Relaxed),
        intercepted: COUNT_INTERCEPTED.load(Ordering::Relaxed),
        script_runs: COUNT_SCRIPT_RUNS.load(Ordering::Relaxed),
        script_errors: COUNT_SCRIPT_ERRORS.load(Ordering::Relaxed),
        last_error,
        upstream_failures: COUNT_UPSTREAM_FAILURES.load(Ordering::Relaxed),
        rejected_connections: COUNT_REJECTED.load(Ordering::Relaxed),
        auth_rejected: COUNT_AUTH_REJECTED.load(Ordering::Relaxed),
        started_at_unix_secs,
    };
    serde_json::to_string(&status).unwrap_or_else(|_| "{}".to_string())
}

fn accept_loop(listener: TcpListener, state: Arc<ServerState>) {
    for stream in listener.incoming() {
        if state.stop.load(Ordering::SeqCst) {
            break;
        }
        match stream {
            Ok(stream) => {
                COUNT_CONNECTIONS.fetch_add(1, Ordering::Relaxed);
                // B-07: refuse over-cap connections instead of spawning
                // unbounded threads (port is reachable by every local app).
                if ACTIVE_CONNECTIONS.fetch_add(1, Ordering::SeqCst)
                    >= MAX_CONCURRENT_CONNECTIONS
                {
                    ACTIVE_CONNECTIONS.fetch_sub(1, Ordering::SeqCst);
                    let rejected = COUNT_REJECTED.fetch_add(1, Ordering::Relaxed) + 1;
                    drop(stream);
                    if rejected % 100 == 1 {
                        append_log(
                            &state,
                            &format!(
                                "connection rejected: concurrency cap {MAX_CONCURRENT_CONNECTIONS} reached (total rejected {rejected})"
                            ),
                        );
                    }
                    continue;
                }
                let state = state.clone();
                std::thread::spawn(move || {
                    struct ActiveGuard;
                    impl Drop for ActiveGuard {
                        fn drop(&mut self) {
                            ACTIVE_CONNECTIONS.fetch_sub(1, Ordering::SeqCst);
                        }
                    }
                    let _guard = ActiveGuard;
                    if let Err(err) = handle_connection(stream, &state) {
                        record_error(&state, err);
                    }
                });
            }
            Err(err) => {
                record_error(&state, format!("accept: {err}"));
                std::thread::sleep(Duration::from_millis(50));
            }
        }
    }
}

fn record_error(state: &ServerState, err: String) {
    if let Ok(mut slot) = state.last_error.lock() {
        *slot = err.clone();
    }
    append_log(state, &format!("error: {err}"));
}

fn append_log(state: &ServerState, line: &str) {
    // B-11: one lock for check-rotate-append so concurrent connection
    // threads cannot interleave lines or race the rotation.
    let _guard = state.log_lock.lock().unwrap_or_else(|p| p.into_inner());
    let path = PathBuf::from(&state.config.store_dir).join("mitm.log");
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    // Rotate (keep one previous generation) instead of truncating to
    // empty, so the error that filled the log is not instantly erased.
    if std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0) > 512 * 1024 {
        let rotated = PathBuf::from(&state.config.store_dir).join("mitm.log.1");
        let _ = std::fs::rename(&path, &rotated);
    }
    if let Ok(mut file) = std::fs::OpenOptions::new().create(true).append(true).open(&path) {
        let _ = writeln!(file, "{line}");
    }
}

/// Hostname pattern match: "*.example.com" matches subdomains (and, like
/// Surge, the bare domain too in practice for module lists), plain
/// "example.com" matches exactly.
fn hostname_matches(pattern: &str, host: &str) -> bool {
    let pattern = pattern.trim().to_ascii_lowercase();
    let host = host.trim().trim_end_matches('.').to_ascii_lowercase();
    if let Some(suffix) = pattern.strip_prefix("*.") {
        host == suffix || host.ends_with(&format!(".{suffix}"))
    } else if let Some(suffix) = pattern.strip_prefix('*') {
        host.ends_with(suffix)
    } else {
        host == pattern
    }
}

fn hostname_included(state: &ServerState, host: &str) -> bool {
    state
        .config
        .hostnames_include
        .iter()
        .any(|p| hostname_matches(p, host))
}

fn hostname_excluded(state: &ServerState, host: &str) -> bool {
    state
        .config
        .hostnames_exclude
        .iter()
        .any(|p| hostname_matches(p, host))
}

fn hostname_allowed(state: &ServerState, host: &str) -> bool {
    !hostname_excluded(state, host) && hostname_included(state, host)
}

// ── HTTP plumbing ────────────────────────────────────────────────────────

#[derive(Debug, Clone)]
struct HttpHead {
    first_line: String,
    headers: Vec<(String, String)>,
}

impl HttpHead {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(k, _)| k.eq_ignore_ascii_case(name))
            .map(|(_, v)| v.as_str())
    }
    fn set_header(&mut self, name: &str, value: &str) {
        self.headers.retain(|(k, _)| !k.eq_ignore_ascii_case(name));
        self.headers.push((name.to_string(), value.to_string()));
    }
    fn remove_header(&mut self, name: &str) {
        self.headers.retain(|(k, _)| !k.eq_ignore_ascii_case(name));
    }
    fn render(&self) -> Vec<u8> {
        let mut out = format!("{}\r\n", self.first_line).into_bytes();
        for (k, v) in &self.headers {
            out.extend_from_slice(format!("{k}: {v}\r\n").as_bytes());
        }
        out.extend_from_slice(b"\r\n");
        out
    }
}

/// Buffered reader over a stream so head parsing never eats body bytes.
struct Buffered<S: Read> {
    stream: S,
    buf: Vec<u8>,
}

impl<S: Read> Buffered<S> {
    fn new(stream: S) -> Self {
        Self {
            stream,
            buf: Vec::new(),
        }
    }
    fn fill_some(&mut self) -> io::Result<usize> {
        let mut chunk = [0u8; 16384];
        let n = self.stream.read(&mut chunk)?;
        self.buf.extend_from_slice(&chunk[..n]);
        Ok(n)
    }
    fn read_head(&mut self) -> Result<Option<HttpHead>, String> {
        loop {
            if let Some(pos) = find_subslice(&self.buf, b"\r\n\r\n") {
                let head_bytes: Vec<u8> = self.buf.drain(..pos + 4).collect();
                let text = String::from_utf8_lossy(&head_bytes);
                let mut lines = text.lines();
                let first_line = lines.next().unwrap_or("").trim().to_string();
                if first_line.is_empty() {
                    return Ok(None);
                }
                let mut headers = Vec::new();
                for line in lines {
                    if let Some((k, v)) = line.split_once(':') {
                        headers.push((k.trim().to_string(), v.trim().to_string()));
                    }
                }
                return Ok(Some(HttpHead {
                    first_line,
                    headers,
                }));
            }
            if self.buf.len() > MAX_HEAD {
                return Err("http head too large".to_string());
            }
            match self.fill_some() {
                Ok(0) => return Ok(None),
                Ok(_) => {}
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(format!("read head: {e}")),
            }
        }
    }
    fn read_exact_vec(&mut self, len: usize) -> Result<Vec<u8>, String> {
        while self.buf.len() < len {
            match self.fill_some() {
                Ok(0) => return Err("unexpected eof in body".to_string()),
                Ok(_) => {}
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(format!("read body: {e}")),
            }
        }
        Ok(self.buf.drain(..len).collect())
    }
    fn read_line(&mut self) -> Result<String, String> {
        loop {
            if let Some(pos) = find_subslice(&self.buf, b"\r\n") {
                let line: Vec<u8> = self.buf.drain(..pos + 2).collect();
                return Ok(String::from_utf8_lossy(&line).trim().to_string());
            }
            if self.buf.len() > MAX_HEAD {
                return Err("line too large".to_string());
            }
            match self.fill_some() {
                Ok(0) => return Err("unexpected eof in line".to_string()),
                Ok(_) => {}
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(format!("read line: {e}")),
            }
        }
    }
    /// Read a body framed by the head. `is_response` + status decide the
    /// no-body cases (1xx/204/304, HEAD handled by caller passing len 0).
    fn read_body(&mut self, head: &HttpHead) -> Result<Vec<u8>, String> {
        if let Some(te) = head.header("transfer-encoding")
            && te.to_ascii_lowercase().contains("chunked")
        {
            let mut body = Vec::new();
            loop {
                let line = self.read_line()?;
                let size_text = line.split(';').next().unwrap_or("").trim();
                let size = usize::from_str_radix(size_text, 16)
                    .map_err(|_| format!("bad chunk size: {line}"))?;
                if size == 0 {
                    // Trailer part ends with an empty line.
                    loop {
                        let trailer = self.read_line()?;
                        if trailer.is_empty() {
                            break;
                        }
                    }
                    break;
                }
                if body.len() + size > MAX_BODY {
                    return Err("body too large".to_string());
                }
                body.extend_from_slice(&self.read_exact_vec(size)?);
                let crlf = self.read_exact_vec(2)?;
                if &crlf != b"\r\n" {
                    return Err("bad chunk terminator".to_string());
                }
            }
            return Ok(body);
        }
        if let Some(len_text) = head.header("content-length") {
            let len: usize = len_text
                .trim()
                .parse()
                .map_err(|_| format!("bad content-length: {len_text}"))?;
            if len > MAX_BODY {
                return Err("body too large".to_string());
            }
            return self.read_exact_vec(len);
        }
        Ok(Vec::new())
    }
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack
        .windows(needle.len())
        .position(|window| window == needle)
}

fn set_timeouts(stream: &TcpStream) {
    let _ = stream.set_read_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_write_timeout(Some(IO_TIMEOUT));
    let _ = stream.set_nodelay(true);
}

/// Dial host:port through the dedicated mihomo socks listener so the
/// IN-NAME rule decides egress. B-06 fail-closed: if the socks listener
/// is unreachable/refuses we error out (counted + logged) instead of
/// silently dialling direct, which would expose the real IP and mask a
/// broken return-path wiring.
fn dial_upstream(state: &ServerState, host: &str, port: u16) -> Result<TcpStream, String> {
    dial_socks(host, port, state.config.credentials()).map_err(|socks_err| {
        COUNT_UPSTREAM_FAILURES.fetch_add(1, Ordering::Relaxed);
        let message = format!(
            "upstream socks dial {host}:{port} failed ({socks_err}); refusing direct fallback"
        );
        append_log(state, &message);
        message
    })
}

fn dial_socks(
    host: &str,
    port: u16,
    credentials: Option<(&str, &str)>,
) -> Result<TcpStream, String> {
    let mut stream = TcpStream::connect(("127.0.0.1", MITM_UPSTREAM_PORT))
        .map_err(|e| format!("connect socks listener: {e}"))?;
    set_timeouts(&stream);
    match credentials {
        Some((username, password)) => {
            // Offer only username/password (0x02): if the listener in the
            // running core config has no `users` yet (pre-auth aggregate
            // override), the dial fails loudly instead of silently using
            // the unauthenticated return path.
            stream
                .write_all(&[5, 1, 2])
                .map_err(|e| format!("socks greeting: {e}"))?;
            let mut reply = [0u8; 2];
            stream
                .read_exact(&mut reply)
                .map_err(|e| format!("socks greeting reply: {e}"))?;
            if reply != [5, 2] {
                return Err(format!(
                    "socks auth method not accepted: {reply:?} \
                     (listener may predate auth; re-sync modules)"
                ));
            }
            // RFC 1929 sub-negotiation: VER=1, ULEN, UNAME, PLEN, PASSWD.
            let user = username.as_bytes();
            let pass = password.as_bytes();
            let mut auth = Vec::with_capacity(3 + user.len() + pass.len());
            auth.push(1);
            auth.push(user.len() as u8);
            auth.extend_from_slice(user);
            auth.push(pass.len() as u8);
            auth.extend_from_slice(pass);
            stream
                .write_all(&auth)
                .map_err(|e| format!("socks auth: {e}"))?;
            let mut auth_reply = [0u8; 2];
            stream
                .read_exact(&mut auth_reply)
                .map_err(|e| format!("socks auth reply: {e}"))?;
            if auth_reply != [1, 0] {
                return Err("socks auth rejected by upstream listener".to_string());
            }
        }
        None => {
            // Legacy no-auth config (see MitmConfig): greeting offers
            // only no-auth, exactly as before.
            stream
                .write_all(&[5, 1, 0])
                .map_err(|e| format!("socks greeting: {e}"))?;
            let mut reply = [0u8; 2];
            stream
                .read_exact(&mut reply)
                .map_err(|e| format!("socks greeting reply: {e}"))?;
            if reply != [5, 0] {
                return Err(format!("socks greeting rejected: {reply:?}"));
            }
        }
    }
    let host_bytes = host.as_bytes();
    if host_bytes.len() > 255 {
        return Err("hostname too long for socks".to_string());
    }
    let mut request = vec![5, 1, 0, 3, host_bytes.len() as u8];
    request.extend_from_slice(host_bytes);
    request.extend_from_slice(&port.to_be_bytes());
    stream
        .write_all(&request)
        .map_err(|e| format!("socks connect: {e}"))?;
    let mut head = [0u8; 4];
    stream
        .read_exact(&mut head)
        .map_err(|e| format!("socks connect reply: {e}"))?;
    if head[0] != 5 || head[1] != 0 {
        return Err(format!("socks connect refused, code {}", head[1]));
    }
    let addr_len = match head[3] {
        1 => 4,
        3 => {
            let mut len = [0u8; 1];
            stream
                .read_exact(&mut len)
                .map_err(|e| format!("socks bound addr: {e}"))?;
            len[0] as usize
        }
        4 => 16,
        other => return Err(format!("socks bound addr type {other}")),
    };
    let mut rest = vec![0u8; addr_len + 2];
    stream
        .read_exact(&mut rest)
        .map_err(|e| format!("socks bound addr: {e}"))?;
    Ok(stream)
}

fn relay_both(a: TcpStream, b: TcpStream) {
    let a_read = match a.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let b_write = match b.try_clone() {
        Ok(s) => s,
        Err(_) => return,
    };
    let handle = std::thread::spawn(move || {
        let mut from = a_read;
        let mut to = b_write;
        let _ = io::copy(&mut from, &mut to);
        let _ = to.shutdown(std::net::Shutdown::Write);
    });
    let mut from = b;
    let mut to = a;
    let _ = io::copy(&mut from, &mut to);
    let _ = to.shutdown(std::net::Shutdown::Write);
    let _ = handle.join();
}

// ── TLS ──────────────────────────────────────────────────────────────────

struct LeafResolver {
    state: Arc<ServerState>,
    fallback_host: String,
}

impl std::fmt::Debug for LeafResolver {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("LeafResolver")
            .field("fallback_host", &self.fallback_host)
            .finish()
    }
}

impl rustls::server::ResolvesServerCert for LeafResolver {
    fn resolve(
        &self,
        client_hello: rustls::server::ClientHello<'_>,
    ) -> Option<Arc<rustls::sign::CertifiedKey>> {
        let host = client_hello
            .server_name()
            .map(|s| s.to_string())
            .unwrap_or_else(|| self.fallback_host.clone());
        match leaf_certified_key(&self.state, &host) {
            Ok(key) => Some(key),
            Err(err) => {
                record_error(&self.state, format!("leaf cert for {host}: {err}"));
                None
            }
        }
    }
}

fn leaf_certified_key(
    state: &ServerState,
    host: &str,
) -> Result<Arc<rustls::sign::CertifiedKey>, String> {
    // B-12: DNS names are case-insensitive; normalise so "EXAMPLE.com"
    // and "example.com" share one leaf/cache entry.
    let host = &host.trim().trim_end_matches('.').to_ascii_lowercase();
    if let Ok(cache) = state.leaf_cache.lock()
        && let Some(key) = cache.get(host.as_str())
    {
        return Ok(key.clone());
    }
    let key_pair = rcgen::KeyPair::generate().map_err(|e| format!("leaf key: {e}"))?;
    let mut params = rcgen::CertificateParams::new(vec![host.to_string()])
        .map_err(|e| format!("leaf params: {e}"))?;
    params
        .distinguished_name
        .push(rcgen::DnType::CommonName, host.as_str());
    let now = time_now();
    params.not_before = now - time::Duration::days(1);
    // B-12: 397 days (CA/Browser Forum max for TLS leaves), was 825.
    params.not_after = now + time::Duration::days(397);
    params.key_usages = vec![rcgen::KeyUsagePurpose::DigitalSignature];
    params.extended_key_usages = vec![rcgen::ExtendedKeyUsagePurpose::ServerAuth];
    let cert = params
        .signed_by(&key_pair, &state.issuer)
        .map_err(|e| format!("sign leaf: {e}"))?;
    let der = rustls::pki_types::CertificateDer::from(cert.der().to_vec());
    let key_der = rustls::pki_types::PrivateKeyDer::try_from(key_pair.serialize_der())
        .map_err(|e| format!("leaf key der: {e}"))?;
    let signing_key = rustls::crypto::ring::sign::any_supported_type(&key_der)
        .map_err(|e| format!("leaf signing key: {e}"))?;
    let certified = Arc::new(rustls::sign::CertifiedKey::new(vec![der], signing_key));
    if let Ok(mut cache) = state.leaf_cache.lock() {
        // B-12: bounded cache; evict arbitrary (lexicographically first)
        // entries when full. Leaves are cheap to re-mint.
        while cache.len() >= MAX_LEAF_CACHE && !cache.contains_key(host.as_str()) {
            let Some(evict) = cache.keys().next().cloned() else {
                break;
            };
            cache.remove(&evict);
        }
        cache.insert(host.clone(), certified.clone());
    }
    Ok(certified)
}

#[allow(deprecated)] // ring provider: no post-quantum needed for MITM
fn tls_server_config(
    state: &Arc<ServerState>,
    fallback_host: &str,
) -> Result<Arc<rustls::ServerConfig>, String> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let mut config = rustls::ServerConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| format!("tls server versions: {e}"))?
        .with_no_client_auth()
        .with_cert_resolver(Arc::new(LeafResolver {
            state: state.clone(),
            fallback_host: fallback_host.to_string(),
        }));
    // HTTP/1.1 only: scripts operate on whole messages, and offering h2
    // would need a full h2 stack. Clients fall back to 1.1 via ALPN.
    config.alpn_protocols = vec![b"http/1.1".to_vec()];
    Ok(Arc::new(config))
}

#[allow(deprecated)] // ring provider: no post-quantum needed for MITM
fn tls_client_config() -> Arc<rustls::ClientConfig> {
    static CONFIG: OnceLock<Arc<rustls::ClientConfig>> = OnceLock::new();
    CONFIG
        .get_or_init(|| {
            let roots = rustls::RootCertStore {
                roots: webpki_roots::TLS_SERVER_ROOTS.to_vec(),
            };
            let provider = Arc::new(rustls::crypto::ring::default_provider());
            let mut config = rustls::ClientConfig::builder_with_provider(provider)
                .with_safe_default_protocol_versions()
                .expect("tls client versions")
                .with_root_certificates(roots)
                .with_no_client_auth();
            config.alpn_protocols = vec![b"http/1.1".to_vec()];
            Arc::new(config)
        })
        .clone()
}

fn tls_connect(
    state: &ServerState,
    host: &str,
    port: u16,
) -> Result<rustls::StreamOwned<rustls::ClientConnection, TcpStream>, String> {
    let tcp = dial_upstream(state, host, port)?;
    let server_name = rustls::pki_types::ServerName::try_from(host.to_string())
        .map_err(|e| format!("server name {host}: {e}"))?;
    let connection = rustls::ClientConnection::new(tls_client_config(), server_name)
        .map_err(|e| format!("tls client connection: {e}"))?;
    Ok(rustls::StreamOwned::new(connection, tcp))
}

// ── Connection handling ──────────────────────────────────────────────────

/// True when the request head carries our credential as HTTP Basic
/// `Proxy-Authorization`. The header value is never logged.
fn proxy_authorized(head: &HttpHead, username: &str, password: &str) -> bool {
    let Some(value) = head.header("proxy-authorization") else {
        return false;
    };
    let mut parts = value.splitn(2, char::is_whitespace);
    let scheme = parts.next().unwrap_or("");
    let token = parts.next().unwrap_or("").trim();
    if !scheme.eq_ignore_ascii_case("basic") || token.is_empty() {
        return false;
    }
    let Ok(decoded) = base64_decode(token) else {
        return false;
    };
    let expected = format!("{username}:{password}");
    // Constant-time over the expected length; length itself is not secret.
    if decoded.len() != expected.len() {
        return false;
    }
    let mut diff = 0u8;
    for (a, b) in decoded.iter().zip(expected.as_bytes()) {
        diff |= a ^ b;
    }
    diff == 0
}

fn handle_connection(stream: TcpStream, state: &Arc<ServerState>) -> Result<(), String> {
    set_timeouts(&stream);
    let mut buffered = Buffered::new(stream);
    let mut head = match buffered.read_head()? {
        Some(head) => head,
        None => return Ok(()),
    };
    // Loopback auth gate, before any routing/decryption: without the
    // credential this is not a free proxy for other local apps.
    // Fail-closed 407; whether mihomo's http outbound sends
    // Proxy-Authorization preemptively or only after this challenge
    // (CONNECT and plain HTTP alike) is a device-verification item —
    // the header is stripped below either way so it can never leak to
    // origin servers or module scripts.
    if let Some((username, password)) = state.config.credentials()
        && !proxy_authorized(&head, username, password)
    {
        let rejected = COUNT_AUTH_REJECTED.fetch_add(1, Ordering::Relaxed) + 1;
        let mut client = buffered.stream;
        let _ = client.write_all(
            b"HTTP/1.1 407 Proxy Authentication Required\r\n\
              proxy-authenticate: Basic realm=\"dreambox-mitm\"\r\n\
              connection: close\r\ncontent-length: 0\r\n\r\n",
        );
        if rejected % 100 == 1 {
            append_log(
                state,
                &format!(
                    "proxy auth rejected (total {rejected}); \
                     stale pre-auth override needs one module re-sync"
                ),
            );
        }
        return Ok(());
    }
    head.remove_header("proxy-authorization");
    let mut parts = head.first_line.splitn(3, ' ');
    let method = parts.next().unwrap_or("").to_string();
    let target = parts.next().unwrap_or("").to_string();

    if method.eq_ignore_ascii_case("CONNECT") {
        let (host, port) = split_host_port(&target, 443);
        if !hostname_allowed(state, &host) {
            if !(hostname_included(state, &host) && hostname_excluded(state, &host)) {
                // B-07: not a configured MITM hostname at all. Refuse
                // instead of acting as a free proxy for any local app.
                // (Included-but-excluded hosts were routed here by the
                // aggregate override, so those still tunnel raw below.)
                let mut client = buffered.stream;
                let _ = client.write_all(
                    b"HTTP/1.1 403 Forbidden\r\nconnection: close\r\ncontent-length: 0\r\n\r\n",
                );
                append_log(state, &format!("CONNECT {host}:{port} refused: not a MITM hostname"));
                return Ok(());
            }
            // Declared but excluded: tunnel raw, never decrypt.
            let upstream = dial_upstream(state, &host, port)?;
            let mut client = buffered.stream;
            client
                .write_all(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                .map_err(|e| format!("connect reply: {e}"))?;
            if !buffered.buf.is_empty() {
                let mut upstream = upstream;
                upstream
                    .write_all(&buffered.buf)
                    .map_err(|e| format!("tunnel prefix: {e}"))?;
                relay_both(client, upstream);
            } else {
                relay_both(client, upstream);
            }
            return Ok(());
        }
        COUNT_INTERCEPTED.fetch_add(1, Ordering::Relaxed);
        let mut client = buffered.stream;
        client
            .write_all(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            .map_err(|e| format!("connect reply: {e}"))?;
        let server_config = tls_server_config(state, &host)?;
        let connection = rustls::ServerConnection::new(server_config)
            .map_err(|e| format!("tls server connection: {e}"))?;
        let tls = rustls::StreamOwned::new(connection, client);
        return serve_http(state, tls, &host, port, true);
    }

    // Plain HTTP proxy form: absolute URI in the request line.
    if let Some(rest) = target.strip_prefix("http://") {
        let (authority, path) = match rest.find('/') {
            Some(idx) => (&rest[..idx], &rest[idx..]),
            None => (rest, "/"),
        };
        let (host, port) = split_host_port(authority, 80);
        if hostname_allowed(state, &host) {
            COUNT_INTERCEPTED.fetch_add(1, Ordering::Relaxed);
            // Re-inject the already-read head by serving with a first head.
            return serve_http_first(state, buffered.stream, &host, port, false, Some((head, path.to_string())));
        }
        if !(hostname_included(state, &host) && hostname_excluded(state, &host)) {
            // B-07: see CONNECT branch — no free plain-HTTP proxy either.
            let mut client = buffered.stream;
            let _ = client.write_all(
                b"HTTP/1.1 403 Forbidden\r\nconnection: close\r\ncontent-length: 0\r\n\r\n",
            );
            append_log(state, &format!("proxy {host}:{port} refused: not a MITM hostname"));
            return Ok(());
        }
        let mut upstream = dial_upstream(state, &host, port)?;
        upstream
            .write_all(&head.render())
            .map_err(|e| format!("forward head: {e}"))?;
        if !buffered.buf.is_empty() {
            upstream
                .write_all(&buffered.buf)
                .map_err(|e| format!("forward prefix: {e}"))?;
        }
        relay_both(buffered.stream, upstream);
        return Ok(());
    }
    Err(format!("unsupported proxy request: {}", head.first_line))
}

fn split_host_port(target: &str, default_port: u16) -> (String, u16) {
    let target = target.trim();
    if let Some(rest) = target.strip_prefix('[')
        && let Some(end) = rest.find(']')
    {
        let host = &rest[..end];
        let port = rest[end + 1..]
            .strip_prefix(':')
            .and_then(|p| p.parse().ok())
            .unwrap_or(default_port);
        return (host.to_string(), port);
    }
    match target.rsplit_once(':') {
        Some((host, port_text)) => match port_text.parse::<u16>() {
            Ok(port) => (host.to_string(), port),
            Err(_) => (target.to_string(), default_port),
        },
        None => (target.to_string(), default_port),
    }
}

fn serve_http<S: Read + Write>(
    state: &Arc<ServerState>,
    stream: S,
    host: &str,
    port: u16,
    tls: bool,
) -> Result<(), String> {
    serve_http_first(state, stream, host, port, tls, None)
}

/// Serve keep-alive HTTP/1.1 requests on an already-established
/// (possibly TLS-terminated) client stream.
fn serve_http_first<S: Read + Write>(
    state: &Arc<ServerState>,
    stream: S,
    host: &str,
    port: u16,
    tls: bool,
    first: Option<(HttpHead, String)>,
) -> Result<(), String> {
    let mut client = Buffered::new(stream);
    let mut pending_first = first;
    loop {
        let (mut req_head, path_override) = match pending_first.take() {
            Some((head, path)) => (head, Some(path)),
            None => match client.read_head()? {
                Some(head) => (head, None),
                None => return Ok(()),
            },
        };
        let mut parts = req_head.first_line.splitn(3, ' ');
        let method = parts.next().unwrap_or("GET").to_string();
        let raw_target = parts.next().unwrap_or("/").to_string();
        let path = path_override.unwrap_or_else(|| origin_form(&raw_target));
        let scheme = if tls { "https" } else { "http" };
        let authority = if (tls && port == 443) || (!tls && port == 80) {
            host.to_string()
        } else {
            format!("{host}:{port}")
        };
        let url = format!("{scheme}://{authority}{path}");

        let req_scripts: Vec<Arc<CompiledScript>> = state
            .scripts
            .iter()
            .filter(|s| s.def.phase == "request" && s.regex.is_match(&url))
            .cloned()
            .collect();
        let resp_scripts: Vec<Arc<CompiledScript>> = state
            .scripts
            .iter()
            .filter(|s| s.def.phase == "response" && s.regex.is_match(&url))
            .cloned()
            .collect();
        let intercept = !req_scripts.is_empty() || !resp_scripts.is_empty();

        if !intercept {
            // No script cares about this URL: stream it through untouched.
            // This is the googlevideo segment path — buffering would hurt.
            let close = wants_close(&req_head);
            stream_through(state, &mut client, &req_head, host, port, tls)?;
            if close {
                return Ok(());
            }
            continue;
        }

        // Buffered path: read the whole request body, run scripts, forward.
        let mut req_body = client.read_body(&req_head)?;
        req_head.first_line = format!("{method} {path} HTTP/1.1");
        let mut short_circuit: Option<ShortCircuit> = None;
        for script in &req_scripts {
            match run_script(
                state,
                script,
                &url,
                &method,
                &req_head.headers,
                Some(&req_body),
                None,
            ) {
                Ok(outcome) => {
                    if let Some(body) = outcome.body {
                        req_body = body;
                    }
                    if let Some(headers) = outcome.headers {
                        req_head.headers = headers;
                    }
                    if let Some((status, headers, body)) = outcome.response {
                        short_circuit = Some((status, headers, body));
                        break;
                    }
                }
                Err(err) => {
                    COUNT_SCRIPT_ERRORS.fetch_add(1, Ordering::Relaxed);
                    record_error(state, format!("script {}: {err}", script.def.name));
                }
            }
        }

        let (mut status_line, mut resp_head, mut resp_body) = if let Some((status, headers, body)) =
            short_circuit
        {
            (
                format!("HTTP/1.1 {status} {}", reason_phrase(status)),
                HttpHead {
                    first_line: String::new(),
                    headers,
                },
                body,
            )
        } else {
            forward_buffered(state, &req_head, &req_body, host, port, tls, &method)?
        };

        for script in &resp_scripts {
            let status = parse_status(&status_line);
            match run_script(
                state,
                script,
                &url,
                &method,
                &req_head.headers,
                Some(&req_body),
                Some((status, &resp_head.headers, &resp_body)),
            ) {
                Ok(outcome) => {
                    // B-05: response-phase status / whole-response
                    // rewrites take effect, not just body/headers.
                    if let Some((status, headers, body)) = outcome.response {
                        status_line =
                            format!("HTTP/1.1 {status} {}", reason_phrase(status));
                        resp_head.headers = headers;
                        resp_body = body;
                    } else {
                        if let Some(status) = outcome.status {
                            status_line =
                                format!("HTTP/1.1 {status} {}", reason_phrase(status));
                        }
                        if let Some(body) = outcome.body {
                            resp_body = body;
                        }
                        if let Some(headers) = outcome.headers {
                            resp_head.headers = headers;
                        }
                    }
                }
                Err(err) => {
                    COUNT_SCRIPT_ERRORS.fetch_add(1, Ordering::Relaxed);
                    record_error(state, format!("script {}: {err}", script.def.name));
                }
            }
        }

        let close = wants_close(&req_head);
        resp_head.first_line = status_line;
        strip_hop_headers(&mut resp_head);
        resp_head.remove_header("content-encoding");
        resp_head.set_header("content-length", &resp_body.len().to_string());
        if close {
            resp_head.set_header("connection", "close");
        }
        client
            .stream
            .write_all(&resp_head.render())
            .map_err(|e| format!("write response head: {e}"))?;
        if method != "HEAD" && !resp_body.is_empty() {
            client
                .stream
                .write_all(&resp_body)
                .map_err(|e| format!("write response body: {e}"))?;
        }
        client
            .stream
            .flush()
            .map_err(|e| format!("flush response: {e}"))?;
        if close {
            return Ok(());
        }
    }
}

fn origin_form(target: &str) -> String {
    for scheme in ["http://", "https://"] {
        if let Some(rest) = target.strip_prefix(scheme) {
            return match rest.find('/') {
                Some(idx) => rest[idx..].to_string(),
                None => "/".to_string(),
            };
        }
    }
    if target.is_empty() {
        "/".to_string()
    } else {
        target.to_string()
    }
}

fn wants_close(head: &HttpHead) -> bool {
    head.header("connection")
        .map(|v| v.to_ascii_lowercase().contains("close"))
        .unwrap_or(false)
}

fn parse_status(status_line: &str) -> u16 {
    status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .unwrap_or(200)
}

fn reason_phrase(status: u16) -> &'static str {
    match status {
        200 => "OK",
        201 => "Created",
        204 => "No Content",
        301 => "Moved Permanently",
        302 => "Found",
        304 => "Not Modified",
        400 => "Bad Request",
        403 => "Forbidden",
        404 => "Not Found",
        500 => "Internal Server Error",
        502 => "Bad Gateway",
        _ => "Status",
    }
}

fn strip_hop_headers(head: &mut HttpHead) {
    for name in [
        "connection",
        "keep-alive",
        "proxy-connection",
        "transfer-encoding",
        "te",
        "trailer",
        "upgrade",
    ] {
        head.remove_header(name);
    }
}

/// Forward one buffered request upstream and read the whole response,
/// decoding content-encoding so scripts see plain bytes.
fn forward_buffered(
    state: &Arc<ServerState>,
    req_head: &HttpHead,
    req_body: &[u8],
    host: &str,
    port: u16,
    tls: bool,
    method: &str,
) -> Result<(String, HttpHead, Vec<u8>), String> {
    let mut out_head = req_head.clone();
    strip_hop_headers(&mut out_head);
    out_head.remove_header("proxy-authorization");
    out_head.set_header("content-length", &req_body.len().to_string());
    out_head.set_header("connection", "close");
    // Ask for encodings we can decode for scripts.
    out_head.set_header("accept-encoding", "gzip, deflate, br");

    if tls {
        let upstream = tls_connect(state, host, port)?;
        forward_on(upstream, &out_head, req_body, method)
    } else {
        let upstream = dial_upstream(state, host, port)?;
        forward_on(upstream, &out_head, req_body, method)
    }
}

fn forward_on<S: Read + Write>(
    upstream: S,
    out_head: &HttpHead,
    req_body: &[u8],
    method: &str,
) -> Result<(String, HttpHead, Vec<u8>), String> {
    let mut upstream = Buffered::new(upstream);
    upstream
        .stream
        .write_all(&out_head.render())
        .map_err(|e| format!("write upstream head: {e}"))?;
    if !req_body.is_empty() {
        upstream
            .stream
            .write_all(req_body)
            .map_err(|e| format!("write upstream body: {e}"))?;
    }
    upstream
        .stream
        .flush()
        .map_err(|e| format!("flush upstream: {e}"))?;

    // Skip informational responses.
    let resp_head = loop {
        let head = upstream
            .read_head()?
            .ok_or_else(|| "upstream closed without response".to_string())?;
        let status = parse_status(&head.first_line);
        if (100..200).contains(&status) && status != 101 {
            continue;
        }
        break head;
    };
    let status = parse_status(&resp_head.first_line);
    let no_body = method == "HEAD" || status == 204 || status == 304 || (100..200).contains(&status);
    let raw_body = if no_body {
        Vec::new()
    } else if resp_head.header("content-length").is_none()
        && !resp_head
            .header("transfer-encoding")
            .map(|v| v.to_ascii_lowercase().contains("chunked"))
            .unwrap_or(false)
    {
        // Close-delimited body.
        let mut body = std::mem::take(&mut upstream.buf);
        let mut chunk = [0u8; 16384];
        loop {
            match upstream.stream.read(&mut chunk) {
                Ok(0) => break,
                Ok(n) => {
                    body.extend_from_slice(&chunk[..n]);
                    if body.len() > MAX_BODY {
                        return Err("body too large".to_string());
                    }
                }
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(_) => break,
            }
        }
        body
    } else {
        upstream.read_body(&resp_head)?
    };
    let body = decode_content_encoding(&resp_head, raw_body)?;
    Ok((resp_head.first_line.clone(), resp_head, body))
}

fn decode_content_encoding(head: &HttpHead, body: Vec<u8>) -> Result<Vec<u8>, String> {
    let Some(encoding) = head.header("content-encoding") else {
        return Ok(body);
    };
    let mut current = body;
    // Encodings apply in listed order; decode in reverse.
    for token in encoding.split(',').rev() {
        current = match token.trim().to_ascii_lowercase().as_str() {
            "gzip" | "x-gzip" => {
                use flate2::read::GzDecoder;
                let mut out = Vec::new();
                // B-07: cap *during* decompression (take), so a gzip
                // bomb cannot allocate past MAX_BODY before the check.
                GzDecoder::new(&current[..])
                    .take((MAX_BODY + 1) as u64)
                    .read_to_end(&mut out)
                    .map_err(|e| format!("gzip decode: {e}"))?;
                out
            }
            "deflate" => {
                use flate2::read::ZlibDecoder;
                let mut out = Vec::new();
                match ZlibDecoder::new(&current[..])
                    .take((MAX_BODY + 1) as u64)
                    .read_to_end(&mut out)
                {
                    Ok(_) => out,
                    Err(_) => {
                        use flate2::read::DeflateDecoder;
                        let mut raw = Vec::new();
                        DeflateDecoder::new(&current[..])
                            .take((MAX_BODY + 1) as u64)
                            .read_to_end(&mut raw)
                            .map_err(|e| format!("deflate decode: {e}"))?;
                        raw
                    }
                }
            }
            "br" => {
                let mut out = Vec::new();
                brotli::Decompressor::new(&current[..], 8192)
                    .take((MAX_BODY + 1) as u64)
                    .read_to_end(&mut out)
                    .map_err(|e| format!("brotli decode: {e}"))?;
                out
            }
            "identity" | "" => current,
            other => return Err(format!("unsupported content-encoding: {other}")),
        };
        if current.len() > MAX_BODY {
            return Err("decoded body too large".to_string());
        }
    }
    Ok(current)
}

/// No script matches: forward head + body framing untouched, streaming.
fn stream_through<S: Read + Write>(
    state: &Arc<ServerState>,
    client: &mut Buffered<S>,
    req_head: &HttpHead,
    host: &str,
    port: u16,
    tls: bool,
) -> Result<(), String> {
    let mut out_head = req_head.clone();
    // Origin-form target.
    let mut parts = out_head.first_line.splitn(3, ' ');
    let method = parts.next().unwrap_or("GET").to_string();
    let target = parts.next().unwrap_or("/").to_string();
    out_head.first_line = format!("{method} {} HTTP/1.1", origin_form(&target));
    strip_hop_headers(&mut out_head);
    out_head.remove_header("proxy-authorization");
    out_head.set_header("connection", "close");

    if tls {
        let upstream = tls_connect(state, host, port)?;
        stream_on(client, upstream, &out_head, req_head, &method)
    } else {
        let upstream = dial_upstream(state, host, port)?;
        stream_on(client, upstream, &out_head, req_head, &method)
    }
}

fn stream_on<C: Read + Write, U: Read + Write>(
    client: &mut Buffered<C>,
    upstream: U,
    out_head: &HttpHead,
    req_head: &HttpHead,
    method: &str,
) -> Result<(), String> {
    // Request body is buffered and re-sent with content-length, so the
    // outgoing head must not keep the client's chunked framing.
    let req_body = client.read_body(req_head)?;
    let mut out_head = out_head.clone();
    out_head.remove_header("transfer-encoding");
    out_head.set_header("content-length", &req_body.len().to_string());
    let mut upstream = Buffered::new(upstream);
    upstream
        .stream
        .write_all(&out_head.render())
        .map_err(|e| format!("stream write head: {e}"))?;
    if !req_body.is_empty() {
        upstream
            .stream
            .write_all(&req_body)
            .map_err(|e| format!("stream write body: {e}"))?;
    }
    upstream
        .stream
        .flush()
        .map_err(|e| format!("stream flush: {e}"))?;

    let resp_head = loop {
        let head = upstream
            .read_head()?
            .ok_or_else(|| "upstream closed without response".to_string())?;
        let status = parse_status(&head.first_line);
        if (100..200).contains(&status) && status != 101 {
            continue;
        }
        break head;
    };
    let status = parse_status(&resp_head.first_line);
    let mut client_head = resp_head.clone();
    strip_hop_headers(&mut client_head);
    let chunked = resp_head
        .header("transfer-encoding")
        .map(|v| v.to_ascii_lowercase().contains("chunked"))
        .unwrap_or(false);
    let content_length = resp_head
        .header("content-length")
        .and_then(|v| v.trim().parse::<usize>().ok());
    let no_body = method == "HEAD" || status == 204 || status == 304;
    if chunked {
        client_head.set_header("transfer-encoding", "chunked");
    }
    client
        .stream
        .write_all(&client_head.render())
        .map_err(|e| format!("stream write response head: {e}"))?;
    if no_body {
        return Ok(());
    }
    if chunked {
        // Re-chunk from the buffered reader.
        loop {
            let line = upstream.read_line()?;
            let size = usize::from_str_radix(line.split(';').next().unwrap_or("").trim(), 16)
                .map_err(|_| "bad chunk size".to_string())?;
            client
                .stream
                .write_all(format!("{size:x}\r\n").as_bytes())
                .map_err(|e| format!("stream chunk head: {e}"))?;
            if size == 0 {
                loop {
                    let trailer = upstream.read_line()?;
                    if trailer.is_empty() {
                        break;
                    }
                }
                client
                    .stream
                    .write_all(b"\r\n")
                    .map_err(|e| format!("stream chunk end: {e}"))?;
                break;
            }
            let mut remaining = size;
            while remaining > 0 {
                if upstream.buf.is_empty() {
                    upstream
                        .fill_some()
                        .map_err(|e| format!("stream read: {e}"))?;
                    if upstream.buf.is_empty() {
                        return Err("upstream eof mid-chunk".to_string());
                    }
                }
                let take = remaining.min(upstream.buf.len());
                let piece: Vec<u8> = upstream.buf.drain(..take).collect();
                client
                    .stream
                    .write_all(&piece)
                    .map_err(|e| format!("stream chunk body: {e}"))?;
                remaining -= take;
            }
            let crlf = upstream.read_exact_vec(2)?;
            client
                .stream
                .write_all(&crlf)
                .map_err(|e| format!("stream chunk crlf: {e}"))?;
        }
    } else if let Some(mut remaining) = content_length {
        while remaining > 0 {
            if upstream.buf.is_empty() {
                match upstream.fill_some() {
                    Ok(0) => break,
                    Ok(_) => {}
                    Err(e) => return Err(format!("stream read: {e}")),
                }
            }
            let take = remaining.min(upstream.buf.len());
            let piece: Vec<u8> = upstream.buf.drain(..take).collect();
            client
                .stream
                .write_all(&piece)
                .map_err(|e| format!("stream body: {e}"))?;
            remaining -= take;
        }
    } else {
        // Close-delimited: stream chunk-by-chunk until EOF (B-07: never
        // accumulate an unbounded body in memory), then force the
        // client connection closed since framing has no length.
        if !upstream.buf.is_empty() {
            let prefix = std::mem::take(&mut upstream.buf);
            client
                .stream
                .write_all(&prefix)
                .map_err(|e| format!("stream close body: {e}"))?;
        }
        let mut chunk = [0u8; 16384];
        loop {
            match upstream.stream.read(&mut chunk) {
                Ok(0) => break,
                Ok(n) => client
                    .stream
                    .write_all(&chunk[..n])
                    .map_err(|e| format!("stream close body: {e}"))?,
                Err(_) => break,
            }
        }
        let _ = client.stream.flush();
        return Err("close-delimited response; closing client connection".to_string());
    }
    client
        .stream
        .flush()
        .map_err(|e| format!("stream flush response: {e}"))?;
    Ok(())
}

// ── Script execution ─────────────────────────────────────────────────────

type HeaderPair = (String, String);
type HeaderList = Vec<HeaderPair>;
type ShortCircuit = (u16, HeaderList, Vec<u8>);

struct ScriptOutcome {
    body: Option<Vec<u8>>,
    headers: Option<Vec<(String, String)>>,
    /// B-05: status rewrite ($done({status}) / response.status), applied
    /// in the response phase as well as request short-circuit.
    status: Option<u16>,
    /// Request-phase short circuit: respond without going upstream.
    response: Option<ShortCircuit>,
}

fn script_text(state: &ServerState, script: &CompiledScript) -> Result<String, String> {
    if !script.def.script.is_empty() {
        return Ok(script.def.script.clone());
    }
    if script.def.script_url.is_empty() {
        return Err(format!("script {} has no script or scriptUrl", script.def.name));
    }
    // B-09: plaintext http script URLs are refused — this code runs
    // against decrypted traffic, so a same-network MITM must not be
    // able to substitute it.
    if !script
        .def
        .script_url
        .trim()
        .to_ascii_lowercase()
        .starts_with("https://")
    {
        return Err(format!(
            "script {} scriptUrl must be https (plaintext http refused): {}",
            script.def.name, script.def.script_url
        ));
    }
    let stale = {
        let cache = script.text.lock().unwrap_or_else(|p| p.into_inner());
        match cache.as_ref() {
            Some((fetched_at, text)) if fetched_at.elapsed() < SCRIPT_CACHE_TTL => {
                return Ok(text.clone());
            }
            Some((_, text)) => Some(text.clone()),
            None => None,
        }
    };
    let fetched = (|| -> Result<String, String> {
        let payload = crate::engine::fetch::execute_fetch(crate::engine::fetch::FetchRequest {
            url: script.def.script_url.clone(),
            method: "GET".to_string(),
            headers: BTreeMap::new(),
            body: None,
            timeout_secs: Some(20),
        })?;
        if payload.status != 200 {
            return Err(format!(
                "fetch script {}: HTTP {}",
                script.def.name, payload.status
            ));
        }
        // Redirects must not downgrade the script fetch to plaintext.
        if !payload.url.to_ascii_lowercase().starts_with("https://") {
            return Err(format!(
                "script {} fetch redirected to non-https URL: {}",
                script.def.name, payload.url
            ));
        }
        if payload.body.len() > 4 * 1024 * 1024 {
            return Err(format!("script {} too large", script.def.name));
        }
        // B-09 integrity: verify SHA-256 when the module definition
        // carries one. Without it, https (webpki roots) is the only
        // integrity anchor — residual risk noted in the report.
        let expected = script.def.script_sha256.trim().to_ascii_lowercase();
        if !expected.is_empty() {
            use sha2::{Digest, Sha256};
            let digest = Sha256::digest(payload.body.as_bytes());
            let actual: String = digest.iter().map(|b| format!("{b:02x}")).collect();
            if actual != expected {
                return Err(format!(
                    "script {} SHA-256 mismatch (expected {expected}, got {actual})",
                    script.def.name
                ));
            }
        }
        Ok(payload.body)
    })();
    match fetched {
        Ok(body) => {
            append_log(
                state,
                &format!("fetched script {} ({} bytes)", script.def.name, body.len()),
            );
            if let Ok(mut cache) = script.text.lock() {
                *cache = Some((Instant::now(), body.clone()));
            }
            Ok(body)
        }
        Err(err) => match stale {
            // Expired cache + transient fetch failure: keep serving the
            // last good copy rather than silently un-intercepting.
            // (Integrity/https failures above also land here only when a
            // previously verified copy exists.)
            Some(text) => {
                append_log(
                    state,
                    &format!("script {} refetch failed ({err}); using cached copy", script.def.name),
                );
                Ok(text)
            }
            None => Err(err),
        },
    }
}

/// B-08: module_id comes from module JSON (market / URL installs do not
/// pass through slugify), so it must never be able to escape store_dir.
/// Only a single safe path component is allowed.
fn valid_module_id(module_id: &str) -> bool {
    !module_id.is_empty()
        && module_id.len() <= 128
        && module_id != "."
        && module_id != ".."
        && !module_id.contains("..")
        && !module_id.starts_with('.')
        && module_id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
}

fn store_path(state: &ServerState, module_id: &str) -> Option<PathBuf> {
    if !valid_module_id(module_id) {
        append_log(
            state,
            &format!("refusing store access for unsafe module_id: {module_id:?}"),
        );
        return None;
    }
    Some(
        PathBuf::from(&state.config.store_dir)
            .join(module_id)
            .join("panel-store.json"),
    )
}

fn load_store(state: &ServerState, module_id: &str) -> BTreeMap<String, String> {
    let Some(path) = store_path(state, module_id) else {
        return BTreeMap::new();
    };
    std::fs::read_to_string(path)
        .ok()
        .and_then(|text| serde_json::from_str(&text).ok())
        .unwrap_or_default()
}

fn apply_store_writes(
    state: &ServerState,
    module_id: &str,
    writes: &BTreeMap<String, Option<String>>,
) {
    if writes.is_empty() {
        return;
    }
    let _guard = state.store_lock.lock().unwrap_or_else(|p| p.into_inner());
    let mut store = load_store(state, module_id);
    for (key, value) in writes {
        match value {
            Some(value) => {
                store.insert(key.clone(), value.clone());
            }
            None => {
                store.remove(key);
            }
        }
    }
    let Some(path) = store_path(state, module_id) else {
        return;
    };
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    if let Ok(text) = serde_json::to_string(&store) {
        let _ = std::fs::write(&path, text);
    }
}

#[allow(clippy::too_many_arguments)]
fn run_script(
    state: &Arc<ServerState>,
    script: &Arc<CompiledScript>,
    url: &str,
    method: &str,
    req_headers: &[(String, String)],
    req_body: Option<&[u8]>,
    response: Option<(u16, &[HeaderPair], &[u8])>,
) -> Result<ScriptOutcome, String> {
    COUNT_SCRIPT_RUNS.fetch_add(1, Ordering::Relaxed);
    let text = script_text(state, script)?;
    let timeout = script
        .def
        .timeout_secs
        .map(Duration::from_secs)
        .unwrap_or(Duration::from_secs(20))
        .clamp(Duration::from_secs(1), Duration::from_secs(60));
    let deadline = Instant::now() + timeout;

    let mut context = Context::default();
    apply_runtime_limits(&mut context);
    register_native_helpers(&mut context)?;
    set_global(&mut context, "__encrypted", js_string_value("false"))?;
    let console_logs = JsValue::from_json(&JsonValue::Array(Vec::new()), &mut context)
        .map_err(|err| format!("init console logs: {err}"))?;
    set_global(&mut context, "__consoleLogs", console_logs)?;

    let store = load_store(state, &script.def.module_id);
    let input = serde_json::json!({
        "phase": script.def.phase,
        "url": url,
        "method": method,
        "argument": script.def.argument,
        "binaryBody": script.def.binary_body,
        "bodyRequired": script.def.body_required,
        "requestHeaders": headers_to_json(req_headers),
        "requestBodyB64": req_body.map(base64_encode),
        "responseStatus": response.map(|(status, _, _)| status),
        "responseHeaders": response.map(|(_, headers, _)| headers_to_json(headers)),
        "responseBodyB64": response.map(|(_, _, body)| base64_encode(body)),
        "store": store,
    });
    set_global(
        &mut context,
        "__mitmInputJson",
        js_string_value(&input.to_string()),
    )?;
    evaluate(&mut context, helper_script(), "mitm helper")?;
    evaluate(&mut context, mitm_bridge_script(), "mitm bridge")?;

    // Egern scripts are ES modules with a default-exported async
    // function(ctx). Rewrite that one form into a global assignment;
    // Surge/Loon scripts run top-level and finish with $done().
    let transformed = transform_script(&text);
    let wrapped = format!(
        "(async () => {{\n{transformed}\n; if (typeof globalThis.__mitmMain === 'function') {{ const __r = await globalThis.__mitmMain(globalThis.__mitmCtx); __mitmFinish(__r); }}\n}})().catch((e) => {{ __mitmState.error = String(e && e.stack || e); __mitmState.done = true; }});"
    );
    if let Err(err) = evaluate(&mut context, &wrapped, &script.def.name) {
        return Err(format!("evaluate: {err}"));
    }
    loop {
        context
            .run_jobs()
            .map_err(|err| format!("run JS jobs: {err}"))?;
        if eval_bool(&mut context, "__mitmState.done") {
            break;
        }
        let next_delay = eval_number(&mut context, "__mitmNextTimerDelay()");
        if next_delay < 0.0 {
            return Err("script ended without $done / return value".to_string());
        }
        let now = Instant::now();
        if now >= deadline {
            return Err(format!("script timed out after {}s", timeout.as_secs()));
        }
        let wait = Duration::from_millis(next_delay.max(0.0) as u64)
            .min(deadline.duration_since(now));
        if !wait.is_zero() {
            std::thread::sleep(wait);
        }
        evaluate(&mut context, "__mitmFireTimers()", "mitm timers")?;
    }

    let logs = eval_json(&mut context, "JSON.stringify(__consoleLogs)")
        .and_then(|v| serde_json::from_value::<Vec<String>>(v).ok())
        .unwrap_or_default();
    for line in logs.iter().take(20) {
        append_log(state, &format!("[{}] {line}", script.def.name));
    }
    if let Some(error) = eval_json(&mut context, "JSON.stringify(__mitmState.error)")
        .and_then(|v| v.as_str().map(|s| s.to_string()))
        .filter(|s| !s.is_empty() && s != "null")
    {
        return Err(error);
    }
    let writes = eval_json(&mut context, "JSON.stringify(__mitmState.storeWrites)")
        .and_then(|v| serde_json::from_value::<BTreeMap<String, Option<String>>>(v).ok())
        .unwrap_or_default();
    apply_store_writes(state, &script.def.module_id, &writes);
    let notifications = eval_json(&mut context, "JSON.stringify(__mitmState.notifications)")
        .and_then(|v| v.as_array().cloned())
        .unwrap_or_default();
    for note in notifications.iter().take(20) {
        append_log(state, &format!("[{}] notify: {note}", script.def.name));
    }

    let result = eval_json(&mut context, "__mitmState.resultJson").unwrap_or(JsonValue::Null);
    Ok(parse_script_result(&result))
}

fn headers_to_json(headers: &[(String, String)]) -> JsonValue {
    let mut map = serde_json::Map::new();
    for (key, value) in headers {
        // Scripts overwhelmingly read lower-case names (Egern) or
        // canonical case (Surge). Provide both spellings.
        map.insert(key.to_ascii_lowercase(), JsonValue::String(value.clone()));
        map.entry(key.clone())
            .or_insert_with(|| JsonValue::String(value.clone()));
    }
    JsonValue::Object(map)
}

fn parse_script_result(result: &JsonValue) -> ScriptOutcome {
    let mut outcome = ScriptOutcome {
        body: None,
        headers: None,
        status: None,
        response: None,
    };
    let Some(obj) = result.as_object() else {
        return outcome;
    };
    if let Some(body_b64) = obj.get("bodyB64").and_then(|v| v.as_str()) {
        outcome.body = base64_decode(body_b64).ok();
    }
    if let Some(headers) = obj.get("headers").and_then(|v| v.as_object()) {
        outcome.headers = Some(json_to_headers(headers));
    }
    // B-05: top-level status/statusCode rewrite.
    outcome.status = obj
        .get("status")
        .or_else(|| obj.get("statusCode"))
        .and_then(|v| v.as_u64())
        .filter(|status| (100..=599).contains(status))
        .map(|status| status as u16);
    if let Some(resp) = obj.get("response").and_then(|v| v.as_object()) {
        let status = resp
            .get("status")
            .and_then(|v| v.as_u64())
            .unwrap_or(200) as u16;
        let headers = resp
            .get("headers")
            .and_then(|v| v.as_object())
            .map(json_to_headers)
            .unwrap_or_default();
        let body = resp
            .get("bodyB64")
            .and_then(|v| v.as_str())
            .and_then(|s| base64_decode(s).ok())
            .unwrap_or_default();
        if (100..=599).contains(&status) {
            outcome.status = Some(status);
        }
        outcome.response = Some((status, headers, body));
    }
    outcome
}

fn json_to_headers(map: &serde_json::Map<String, JsonValue>) -> Vec<(String, String)> {
    // The bridge emits lower-case keys only, so no duplicate spellings.
    map.iter()
        .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
        .collect()
}

fn transform_script(text: &str) -> String {
    let mut out = text.to_string();
    for (needle, replacement) in [
        (
            "export default async function",
            "globalThis.__mitmMain = async function",
        ),
        ("export default function", "globalThis.__mitmMain = function"),
        ("export default", "globalThis.__mitmMain ="),
    ] {
        if out.contains(needle) {
            out = out.replacen(needle, replacement, 1);
            break;
        }
    }
    out
}

fn eval_bool(context: &mut Context, source: &str) -> bool {
    evaluate(context, source, "mitm state")
        .map(|v| v.as_boolean().unwrap_or(false))
        .unwrap_or(false)
}

fn eval_number(context: &mut Context, source: &str) -> f64 {
    evaluate(context, source, "mitm state")
        .ok()
        .and_then(|v| v.as_number())
        .unwrap_or(-1.0)
}

fn eval_json(context: &mut Context, source: &str) -> Option<JsonValue> {
    let value = evaluate(context, source, "mitm state").ok()?;
    let text = value.to_string(context).ok()?.to_std_string_escaped();
    if text == "null" || text == "undefined" {
        return Some(JsonValue::Null);
    }
    serde_json::from_str(&text).ok()
}

const B64_ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn base64_encode(data: &[u8]) -> String {
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for chunk in data.chunks(3) {
        let b = [
            chunk[0] as u32,
            *chunk.get(1).unwrap_or(&0) as u32,
            *chunk.get(2).unwrap_or(&0) as u32,
        ];
        let n = (b[0] << 16) | (b[1] << 8) | b[2];
        out.push(B64_ALPHABET[(n >> 18) as usize & 63] as char);
        out.push(B64_ALPHABET[(n >> 12) as usize & 63] as char);
        out.push(if chunk.len() > 1 {
            B64_ALPHABET[(n >> 6) as usize & 63] as char
        } else {
            '='
        });
        out.push(if chunk.len() > 2 {
            B64_ALPHABET[n as usize & 63] as char
        } else {
            '='
        });
    }
    out
}

fn base64_decode(text: &str) -> Result<Vec<u8>, String> {
    let mut table = [255u8; 256];
    for (i, c) in B64_ALPHABET.iter().enumerate() {
        table[*c as usize] = i as u8;
    }
    let clean: Vec<u8> = text.bytes().filter(|b| !b.is_ascii_whitespace()).collect();
    let mut out = Vec::with_capacity(clean.len() / 4 * 3);
    for chunk in clean.chunks(4) {
        if chunk.len() < 2 {
            return Err("bad base64 length".to_string());
        }
        let mut vals = [0u32; 4];
        let mut pad = 0;
        for (i, c) in chunk.iter().enumerate() {
            if *c == b'=' {
                pad += 1;
                vals[i] = 0;
            } else {
                let v = table[*c as usize];
                if v == 255 {
                    return Err("bad base64 character".to_string());
                }
                vals[i] = v as u32;
            }
        }
        let n = (vals[0] << 18) | (vals[1] << 12) | (vals[2] << 6) | vals[3];
        out.push((n >> 16) as u8);
        if pad < 2 && chunk.len() > 2 {
            out.push((n >> 8) as u8);
        }
        if pad < 1 && chunk.len() > 3 {
            out.push(n as u8);
        }
    }
    Ok(out)
}

fn mitm_bridge_script() -> &'static str {
    r#"
if (typeof globalThis.TextEncoder === "undefined") {
  globalThis.TextEncoder = class {
    encode(text) {
      const str = String(text ?? "");
      const bytes = [];
      for (let i = 0; i < str.length; i++) {
        let code = str.charCodeAt(i);
        if (code >= 0xd800 && code <= 0xdbff && i + 1 < str.length) {
          const next = str.charCodeAt(i + 1);
          if (next >= 0xdc00 && next <= 0xdfff) {
            code = 0x10000 + ((code - 0xd800) << 10) + (next - 0xdc00);
            i++;
          }
        }
        if (code < 0x80) bytes.push(code);
        else if (code < 0x800) bytes.push(0xc0 | (code >> 6), 0x80 | (code & 63));
        else if (code < 0x10000) bytes.push(0xe0 | (code >> 12), 0x80 | ((code >> 6) & 63), 0x80 | (code & 63));
        else bytes.push(0xf0 | (code >> 18), 0x80 | ((code >> 12) & 63), 0x80 | ((code >> 6) & 63), 0x80 | (code & 63));
      }
      return new Uint8Array(bytes);
    }
  };
}
if (typeof globalThis.TextDecoder === "undefined") {
  globalThis.TextDecoder = class {
    decode(bytes) {
      if (!bytes) return "";
      const view = ArrayBuffer.isView(bytes)
        ? new Uint8Array(bytes.buffer, bytes.byteOffset, bytes.byteLength)
        : new Uint8Array(bytes);
      let out = "";
      let i = 0;
      while (i < view.length) {
        const first = view[i];
        let code;
        let extra;
        if (first < 0x80) { code = first; extra = 0; }
        else if ((first & 0xe0) === 0xc0) { code = first & 0x1f; extra = 1; }
        else if ((first & 0xf0) === 0xe0) { code = first & 0x0f; extra = 2; }
        else if ((first & 0xf8) === 0xf0) { code = first & 0x07; extra = 3; }
        else { out += "\ufffd"; i++; continue; }
        if (i + extra >= view.length) { out += "\ufffd"; break; }
        let valid = true;
        for (let j = 1; j <= extra; j++) {
          const cont = view[i + j];
          if ((cont & 0xc0) !== 0x80) { valid = false; break; }
          code = (code << 6) | (cont & 63);
        }
        if (!valid) { out += "\ufffd"; i++; continue; }
        i += extra + 1;
        if (code > 0xffff) {
          code -= 0x10000;
          out += String.fromCharCode(0xd800 + (code >> 10), 0xdc00 + (code & 1023));
        } else {
          out += String.fromCharCode(code);
        }
      }
      return out;
    }
  };
}
const __mitmInput = JSON.parse(__mitmInputJson);
const __mitmState = {
  done: false,
  error: "",
  resultJson: "null",
  notifications: [],
  storeWrites: {},
  store: __mitmInput.store || {},
  timers: [],
  nextTimerId: 1,
};
globalThis.__mitmState = __mitmState;

const __b64chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
function __bytesToB64(bytes) {
  let out = "";
  for (let i = 0; i < bytes.length; i += 3) {
    const a = bytes[i];
    const b = i + 1 < bytes.length ? bytes[i + 1] : 0;
    const c = i + 2 < bytes.length ? bytes[i + 2] : 0;
    const n = (a << 16) | (b << 8) | c;
    out += __b64chars[(n >> 18) & 63] + __b64chars[(n >> 12) & 63];
    out += i + 1 < bytes.length ? __b64chars[(n >> 6) & 63] : "=";
    out += i + 2 < bytes.length ? __b64chars[n & 63] : "=";
  }
  return out;
}
function __b64ToBytes(text) {
  if (text === null || text === undefined) return null;
  const clean = String(text).replace(/\s/g, "");
  const out = [];
  for (let i = 0; i < clean.length; i += 4) {
    const vals = [];
    let pad = 0;
    for (let j = 0; j < 4; j++) {
      const ch = clean[i + j];
      if (ch === "=" || ch === undefined) { vals.push(0); pad++; }
      else vals.push(__b64chars.indexOf(ch));
    }
    const n = (vals[0] << 18) | (vals[1] << 12) | (vals[2] << 6) | vals[3];
    out.push((n >> 16) & 255);
    if (pad < 2) out.push((n >> 8) & 255);
    if (pad < 1) out.push(n & 255);
  }
  return new Uint8Array(out);
}
function __bodyToBytes(body) {
  if (body === null || body === undefined) return null;
  if (typeof body === "string") return new TextEncoder().encode(body);
  if (body instanceof ArrayBuffer) return new Uint8Array(body);
  if (ArrayBuffer.isView(body)) return new Uint8Array(body.buffer, body.byteOffset, body.byteLength);
  if (Array.isArray(body)) return new Uint8Array(body);
  return new TextEncoder().encode(String(body));
}
function __lowerHeaders(headers) {
  if (!headers || typeof headers !== "object") return null;
  const out = {};
  for (const key of Object.keys(headers)) {
    const value = headers[key];
    if (value === null || value === undefined) continue;
    out[String(key).toLowerCase()] = Array.isArray(value) ? value.join(", ") : String(value);
  }
  return out;
}

const __reqBytes = __b64ToBytes(__mitmInput.requestBodyB64);
const __respBytes = __b64ToBytes(__mitmInput.responseBodyB64);
const __decodeText = (bytes) => bytes === null ? "" : new TextDecoder("utf-8").decode(bytes);

function __makeBody(bytes) {
  if (bytes === null) return null;
  return {
    arrayBuffer: async () => bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength),
    text: async () => __decodeText(bytes),
    json: async () => JSON.parse(__decodeText(bytes)),
  };
}

globalThis.__mitmFinish = (result) => {
  if (__mitmState.done) return;
  __mitmState.done = true;
  const out = {};
  if (result && typeof result === "object") {
    if (result.response && typeof result.response === "object") {
      const r = result.response;
      out.response = {
        status: Number(r.status ?? r.statusCode ?? 200) || 200,
        headers: __lowerHeaders(r.headers) || {},
      };
      const bytes = __bodyToBytes(r.body);
      if (bytes !== null) out.response.bodyB64 = __bytesToB64(bytes);
    }
    if (result.body !== undefined) {
      const bytes = __bodyToBytes(result.body);
      if (bytes !== null) out.bodyB64 = __bytesToB64(bytes);
    }
    if (result.headers !== undefined) {
      out.headers = __lowerHeaders(result.headers);
    }
    // B-05: status rewrite in either phase ($done({status: 404, body})).
    const __status = Number(result.status ?? result.statusCode);
    if (Number.isFinite(__status) && __status >= 100 && __status <= 599) {
      out.status = __status;
    }
  }
  __mitmState.resultJson = JSON.stringify(out);
};
globalThis.$done = (result) => __mitmFinish(result === undefined ? {} : result);

globalThis.$argument = __mitmInput.argument || "";
globalThis.$script = Object.freeze({ name: __mitmInput.url, startTime: Date.now() });
globalThis.$environment = Object.freeze({ "dreambox-mitm": true });

globalThis.$persistentStore = Object.freeze({
  read(key) {
    const k = String(key);
    if (Object.prototype.hasOwnProperty.call(__mitmState.storeWrites, k)) {
      return __mitmState.storeWrites[k];
    }
    return Object.prototype.hasOwnProperty.call(__mitmState.store, k)
      ? __mitmState.store[k]
      : null;
  },
  write(value, key) {
    __mitmState.storeWrites[String(key)] =
      value === null || value === undefined ? null : String(value);
    return true;
  },
});
globalThis.$prefs = Object.freeze({
  valueForKey(key) { return $persistentStore.read(key); },
  setValueForKey(value, key) { return $persistentStore.write(value, key); },
  removeValueForKey(key) { return $persistentStore.write(null, key); },
});
globalThis.$notification = Object.freeze({
  post(title, subtitle, body) {
    if (__mitmState.notifications.length < 20) {
      __mitmState.notifications.push({
        title: String(title ?? ""),
        subtitle: String(subtitle ?? ""),
        body: String(body ?? ""),
      });
    }
  },
});

// Surge/Loon spellings.
globalThis.$request = {
  url: __mitmInput.url,
  method: __mitmInput.method,
  headers: __mitmInput.requestHeaders || {},
  body: __mitmInput.binaryBody ? undefined : __decodeText(__reqBytes),
  bodyBytes: __mitmInput.binaryBody ? __reqBytes : undefined,
};
if (__mitmInput.phase === "response") {
  globalThis.$response = {
    status: __mitmInput.responseStatus ?? 200,
    statusCode: __mitmInput.responseStatus ?? 200,
    headers: __mitmInput.responseHeaders || {},
    body: __mitmInput.binaryBody ? undefined : __decodeText(__respBytes),
    bodyBytes: __mitmInput.binaryBody ? __respBytes : undefined,
  };
}

// Egern ctx spelling.
globalThis.__mitmCtx = {
  env: { argument: __mitmInput.argument || "" },
  request: {
    url: __mitmInput.url,
    method: __mitmInput.method,
    headers: __mitmInput.requestHeaders || {},
    body: __makeBody(__reqBytes),
  },
  response: __mitmInput.phase === "response" ? {
    status: __mitmInput.responseStatus ?? 200,
    headers: __mitmInput.responseHeaders || {},
    body: __makeBody(__respBytes),
  } : undefined,
  storage: {
    get(key) { return $persistentStore.read(key); },
    set(key, value) { return $persistentStore.write(value, key); },
    remove(key) { return $persistentStore.write(null, key); },
  },
  notify(options) {
    const o = options || {};
    $notification.post(o.title ?? "", o.subtitle ?? "", o.body ?? "");
  },
};

// B-05: $httpClient (Surge/Loon callback style) + $task (Quantumult X),
// same implementation as the panel bridge over the shared native fetch
// (which now carries the SSRF guard and redirect header stripping).
const __mitmHttp = (method) => (options, callback) => {
  const opts = typeof options === "string" ? { url: options } : (options || {});
  const request = {
    url: String(opts.url || ""),
    method,
    headers: opts.headers || {},
  };
  if (opts.body !== undefined) {
    request.body = typeof opts.body === "string" ? opts.body : JSON.stringify(opts.body);
  }
  if (opts.timeout !== undefined) {
    request.timeoutSecs = Math.max(1, Math.ceil(Number(opts.timeout) || 0));
  }
  let payload;
  try {
    payload = JSON.parse(__fetchNative(JSON.stringify(request)));
  } catch (error) {
    if (typeof callback === "function") callback(String(error), null, null);
    return;
  }
  const response = {
    status: payload.status,
    statusCode: payload.status,
    headers: payload.headers || {},
  };
  if (typeof callback === "function") callback(null, response, payload.body);
};
globalThis.$httpClient = Object.freeze({
  get: __mitmHttp("GET"),
  post: __mitmHttp("POST"),
  put: __mitmHttp("PUT"),
  delete: __mitmHttp("DELETE"),
  head: __mitmHttp("HEAD"),
  patch: __mitmHttp("PATCH"),
});
globalThis.$task = Object.freeze({
  fetch: async (options) => {
    const opts = typeof options === "string" ? { url: options } : (options || {});
    const response = await fetch(opts.url, {
      method: opts.method || "GET",
      headers: opts.headers || {},
      body: opts.body,
    });
    const headers = {};
    for (const [k, v] of Object.entries(response.headers)) headers[k] = v;
    return {
      statusCode: response.status,
      headers,
      body: await response.text(),
    };
  },
});

// Timers, same queue discipline as the panel bridge.
const __mitmSetTimer = (callback, delay, interval) => {
  const id = __mitmState.nextTimerId++;
  const ms = Math.max(0, Number(delay) || 0);
  __mitmState.timers.push({
    id,
    due: Date.now() + ms,
    interval: interval ? Math.max(10, ms) : 0,
    callback,
  });
  return id;
};
globalThis.setTimeout = (callback, delay, ...args) =>
  __mitmSetTimer(() => callback(...args), delay, false);
globalThis.setInterval = (callback, delay, ...args) =>
  __mitmSetTimer(() => callback(...args), delay, true);
const __mitmClearTimer = (id) => {
  __mitmState.timers = __mitmState.timers.filter((t) => t.id !== id);
};
globalThis.clearTimeout = __mitmClearTimer;
globalThis.clearInterval = __mitmClearTimer;
globalThis.__mitmNextTimerDelay = () => {
  if (__mitmState.timers.length === 0) return -1;
  const next = Math.min(...__mitmState.timers.map((t) => t.due));
  return Math.max(0, next - Date.now());
};
globalThis.__mitmFireTimers = () => {
  const now = Date.now();
  const due = __mitmState.timers.filter((t) => t.due <= now);
  __mitmState.timers = __mitmState.timers.filter((t) => t.due > now);
  for (const timer of due) {
    if (timer.interval > 0) {
      timer.due = now + timer.interval;
      __mitmState.timers.push(timer);
    }
    timer.callback();
  }
};
"#
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hostname_patterns() {
        assert!(hostname_matches("*.googlevideo.com", "rr1.googlevideo.com"));
        assert!(hostname_matches("*.googlevideo.com", "googlevideo.com"));
        assert!(!hostname_matches("*.googlevideo.com", "evilgooglevideo.com"));
        assert!(hostname_matches("youtubei.googleapis.com", "youtubei.googleapis.com"));
        assert!(!hostname_matches("youtubei.googleapis.com", "x.youtubei.googleapis.com"));
    }

    #[test]
    fn base64_roundtrip() {
        for data in [&b""[..], b"a", b"ab", b"abc", b"\x00\xff\xfe\x01\x02"] {
            assert_eq!(base64_decode(&base64_encode(data)).unwrap(), data);
        }
    }

    #[test]
    fn proxy_auth_basic_check() {
        let head_with = |value: Option<&str>| HttpHead {
            first_line: "CONNECT example.com:443 HTTP/1.1".to_string(),
            headers: value
                .map(|v| vec![("Proxy-Authorization".to_string(), v.to_string())])
                .unwrap_or_default(),
        };
        let good = format!("Basic {}", base64_encode(b"mitmuser:secretpass"));
        assert!(proxy_authorized(&head_with(Some(&good)), "mitmuser", "secretpass"));
        let lower = format!("basic {}", base64_encode(b"mitmuser:secretpass"));
        assert!(proxy_authorized(&head_with(Some(&lower)), "mitmuser", "secretpass"));
        let wrong = format!("Basic {}", base64_encode(b"mitmuser:wrongpass!"));
        assert!(!proxy_authorized(&head_with(Some(&wrong)), "mitmuser", "secretpass"));
        assert!(!proxy_authorized(&head_with(None), "mitmuser", "secretpass"));
        assert!(!proxy_authorized(
            &head_with(Some("Bearer abc")),
            "mitmuser",
            "secretpass"
        ));
        assert!(!proxy_authorized(
            &head_with(Some("Basic !!!")),
            "mitmuser",
            "secretpass"
        ));
    }

    #[test]
    fn generate_ca_and_leaf() {
        let (cert_pem, key_pem) = generate_ca().unwrap();
        assert!(cert_pem.contains("BEGIN CERTIFICATE"));
        assert!(key_pem.contains("PRIVATE KEY"));
        let config = MitmConfig {
            ca_cert_pem: cert_pem,
            ca_key_pem: key_pem,
            hostnames_include: vec!["*.googlevideo.com".to_string()],
            hostnames_exclude: vec![],
            scripts: vec![],
            store_dir: "/tmp".to_string(),
            auth_username: String::new(),
            auth_password: String::new(),
        };
        let ca_key = rcgen::KeyPair::from_pem(&config.ca_key_pem).unwrap();
        let issuer = rcgen::Issuer::from_ca_cert_pem(&config.ca_cert_pem, ca_key).unwrap();
        let state = ServerState {
            config,
            scripts: vec![],
            issuer,
            leaf_cache: Mutex::new(BTreeMap::new()),
            stop: AtomicBool::new(false),
            last_error: Mutex::new(String::new()),
            store_lock: Mutex::new(()),
            log_lock: Mutex::new(()),
            started_at_unix_secs: 0,
        };
        let leaf = leaf_certified_key(&state, "youtubei.googleapis.com").unwrap();
        assert_eq!(leaf.cert.len(), 1);
    }

    #[test]
    fn module_id_path_traversal_rejected() {
        // B-08
        assert!(valid_module_id("youtube-ads_1.2"));
        for bad in ["../x", "..", ".", "a/b", "a\\b", "", ".hidden", "a..b", "/etc"] {
            assert!(!valid_module_id(bad), "{bad:?} must be rejected");
        }
    }

    #[test]
    fn transform_export_default() {
        let out = transform_script("export default async function(ctx) { return {}; }");
        assert!(out.starts_with("globalThis.__mitmMain = async function"));
    }

    #[test]
    fn end_to_end_http_script_rewrites_response() {
        // Upstream plain HTTP server.
        let upstream = TcpListener::bind("127.0.0.1:0").unwrap();
        let upstream_port = upstream.local_addr().unwrap().port();
        std::thread::spawn(move || {
            for stream in upstream.incoming() {
                let Ok(mut stream) = stream else { break };
                std::thread::spawn(move || {
                    let mut buf = [0u8; 4096];
                    let _ = stream.read(&mut buf);
                    let body = b"hello ads world";
                    let head = format!(
                        "HTTP/1.1 200 OK\r\ncontent-length: {}\r\ncontent-type: text/plain\r\n\r\n",
                        body.len()
                    );
                    let _ = stream.write_all(head.as_bytes());
                    let _ = stream.write_all(body);
                });
            }
        });

        // B-06: upstream dial is fail-closed via the socks listener, so
        // the test provides a minimal fake socks5 server on 18098 that
        // connects to the requested target. It also enforces the RFC 1929
        // credential the engine must present on the return hop.
        let socks = TcpListener::bind(("127.0.0.1", MITM_UPSTREAM_PORT)).unwrap();
        std::thread::spawn(move || {
            for stream in socks.incoming() {
                let Ok(mut stream) = stream else { break };
                std::thread::spawn(move || {
                    let mut greeting = [0u8; 3];
                    if stream.read_exact(&mut greeting).is_err() {
                        return;
                    }
                    if greeting != [5, 1, 2] {
                        let _ = stream.write_all(&[5, 0xFF]);
                        return;
                    }
                    let _ = stream.write_all(&[5, 2]);
                    // RFC 1929: VER, ULEN, UNAME, PLEN, PASSWD.
                    let mut ver_ulen = [0u8; 2];
                    if stream.read_exact(&mut ver_ulen).is_err() || ver_ulen[0] != 1 {
                        return;
                    }
                    let mut user = vec![0u8; ver_ulen[1] as usize];
                    if stream.read_exact(&mut user).is_err() {
                        return;
                    }
                    let mut plen = [0u8; 1];
                    if stream.read_exact(&mut plen).is_err() {
                        return;
                    }
                    let mut pass = vec![0u8; plen[0] as usize];
                    if stream.read_exact(&mut pass).is_err() {
                        return;
                    }
                    if user != b"mitmtest" || pass != b"testpass" {
                        let _ = stream.write_all(&[1, 1]);
                        return;
                    }
                    let _ = stream.write_all(&[1, 0]);
                    let mut head = [0u8; 5];
                    if stream.read_exact(&mut head).is_err() {
                        return;
                    }
                    let host_len = head[4] as usize;
                    let mut host = vec![0u8; host_len + 2];
                    if stream.read_exact(&mut host).is_err() {
                        return;
                    }
                    let port = u16::from_be_bytes([host[host_len], host[host_len + 1]]);
                    let host = String::from_utf8_lossy(&host[..host_len]).into_owned();
                    let Ok(upstream) = TcpStream::connect((host.as_str(), port)) else {
                        let _ = stream.write_all(&[5, 5, 0, 1, 0, 0, 0, 0, 0, 0]);
                        return;
                    };
                    let _ = stream.write_all(&[5, 0, 0, 1, 127, 0, 0, 1, 0, 0]);
                    relay_both(stream, upstream);
                });
            }
        });

        let (ca_cert_pem, ca_key_pem) = generate_ca().unwrap();
        let store_dir = std::env::temp_dir().join("dreambox-mitm-test");
        let config = serde_json::json!({
            "caCertPem": ca_cert_pem,
            "caKeyPem": ca_key_pem,
            "hostnamesInclude": ["127.0.0.1"],
            "hostnamesExclude": [],
            "storeDir": store_dir.to_string_lossy(),
            "authUsername": "mitmtest",
            "authPassword": "testpass",
            "scripts": [{
                "moduleId": "testmod",
                "name": "strip-ads",
                "phase": "response",
                "matchRegex": "127\\.0\\.0\\.1",
                "script": "export default async function(ctx) { const text = await ctx.response.body.text(); ctx.storage.set('seen', text); return { body: text.replace('ads ', '') }; }",
                "scriptUrl": "",
                "argument": "",
                "binaryBody": false,
                "bodyRequired": true,
                "timeoutSecs": 10
            }]
        });
        let status = mitm_start(&config.to_string()).unwrap();
        assert!(status.contains("\"running\":true"), "{status}");

        // Unauthenticated request is refused with 407 before any routing.
        let mut anon = TcpStream::connect(("127.0.0.1", MITM_PROXY_PORT)).unwrap();
        set_timeouts(&anon);
        let anon_request = format!(
            "GET http://127.0.0.1:{upstream_port}/path HTTP/1.1\r\nhost: 127.0.0.1:{upstream_port}\r\nconnection: close\r\n\r\n"
        );
        anon.write_all(anon_request.as_bytes()).unwrap();
        let mut anon_response = String::new();
        anon.read_to_string(&mut anon_response).unwrap();
        assert!(anon_response.contains("407"), "anon response: {anon_response}");
        assert!(
            anon_response
                .to_ascii_lowercase()
                .contains("proxy-authenticate: basic"),
            "anon response: {anon_response}"
        );

        let mut client = TcpStream::connect(("127.0.0.1", MITM_PROXY_PORT)).unwrap();
        set_timeouts(&client);
        let request = format!(
            "GET http://127.0.0.1:{upstream_port}/path HTTP/1.1\r\nhost: 127.0.0.1:{upstream_port}\r\nproxy-authorization: Basic {}\r\nconnection: close\r\n\r\n",
            base64_encode(b"mitmtest:testpass")
        );
        client.write_all(request.as_bytes()).unwrap();
        let mut response = String::new();
        client.read_to_string(&mut response).unwrap();
        mitm_stop();
        assert!(response.contains("hello world"), "response: {response}");
        assert!(!response.contains("ads"), "response: {response}");
        let store = std::fs::read_to_string(store_dir.join("testmod/panel-store.json")).unwrap();
        assert!(store.contains("hello ads world"), "store: {store}");
    }
}
