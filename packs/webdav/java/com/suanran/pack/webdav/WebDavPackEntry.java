package com.suanran.pack.webdav;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.suanran.dreambox.core.pack.PackBridgeDispatcher;
import com.suanran.dreambox.core.pack.PackCallback;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import kotlin.Unit;
import kotlin.jvm.functions.Function3;

/**
 * WebDAV 云备份插件入口（2026-11-03 从本体 Meta 功能拆出）：
 * 配置在本包加密存储（AndroidKeyStore AES-256-GCM）；备份 zip 的生成/恢复走宿主
 * HostBackup 桥（pack.json 声明 hostBackup），本类只管 WebDAV 协议本身
 * （原生 MetaWebDavBackup 的裸 socket 客户端移植：HttpURLConnection 不支持 PROPFIND/MKCOL）。
 */
public class WebDavPackEntry implements PackBridgeDispatcher {

    private static final String KEY_ALIAS = "webdav.store.v1";
    private static final String HOST_BACKUP_FILE = "host-backup.zip";
    private static final String EMPTY_XML = "<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><displayname/><getlastmodified/><resourcetype/></prop></propfind>";

    private Context appContext;
    // 有界线程池（C-24）：桥调用可被页面脚本刷，cached 池会无界开线程。
    private final ExecutorService io = new ThreadPoolExecutor(
            2, 4, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "webdav-io");
                t.setDaemon(true);
                return t;
            });

    private void submit(Runnable task, PackCallback callback) {
        try {
            io.execute(task);
        } catch (RejectedExecutionException e) {
            callback.onResult(false, null, "请求太频繁，请稍后再试");
        }
    }

    @Override
    public void init(Context context, Function3<? super String, ? super String, ? super String, Unit> emit) {
        this.appContext = context.getApplicationContext();
        // 上一会话遗留的全量备份明文 zip（备份/恢复中途被杀）开包即清（C-28）；
        // 正常流程里 export→upload、restorePrepare→import 都在同一次打开内完成。
        deleteHostBackupQuietly();
    }

    private void deleteHostBackupQuietly() {
        try {
            File f = new File(packDir(), HOST_BACKUP_FILE);
            if (f.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void release() {
        io.shutdownNow();
    }

    @Override
    public boolean dispatch(String pluginId, String method, String optionsJson, PackCallback callback) {
        if (!"WebDav".equals(pluginId)) return false;
        final JSONObject opts;
        try {
            opts = new JSONObject(optionsJson == null ? "{}" : optionsJson);
        } catch (Exception e) {
            callback.onResult(false, null, "参数解析失败");
            return true;
        }
        switch (method) {
            case "getConfig":
                submit(() -> {
                    try {
                        JSONObject cfg = loadConfig();
                        JSONObject out = new JSONObject()
                                .put("url", cfg.optString("url"))
                                .put("account", cfg.optString("account"))
                                .put("directory", cfg.optString("directory"))
                                .put("hasPassword", !cfg.optString("password").isEmpty());
                        callback.onResult(true, out.toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, errText(e));
                    }
                }, callback);
                return true;
            case "saveConfig":
                submit(() -> {
                    try {
                        JSONObject old = loadConfig();
                        JSONObject cfg = new JSONObject()
                                .put("url", opts.optString("url").trim())
                                .put("account", opts.optString("account").trim())
                                .put("directory", opts.optString("directory").trim());
                        String pw = opts.optString("password");
                        // 密码留空 = 保持原密码（页面只显示是否已设置，不回显明文）。
                        cfg.put("password", pw.isEmpty() ? old.optString("password") : pw);
                        // 明文 http 直接拒存（C-04）：Basic 凭据与全量备份不能走明文。
                        validateHttpsUrl(cfg.optString("url"));
                        saveConfig(cfg);
                        callback.onResult(true, "{}", null);
                    } catch (Exception e) {
                        callback.onResult(false, null, errText(e));
                    }
                }, callback);
                return true;
            case "test":
                submit(() -> {
                    try {
                        WebDavClient client = new WebDavClient(requireConfig());
                        client.ensureRootDirectory();
                        client.listBackups();
                        callback.onResult(true, "{}", null);
                    } catch (Exception e) {
                        callback.onResult(false, null, errText(e));
                    }
                }, callback);
                return true;
            case "listBackups":
                submit(() -> {
                    try {
                        WebDavClient client = new WebDavClient(requireConfig());
                        List<BackupFile> files = client.listBackups();
                        JSONArray arr = new JSONArray();
                        for (BackupFile f : files) {
                            arr.put(new JSONObject().put("name", f.name).put("lastModified", f.lastModified));
                        }
                        callback.onResult(true, new JSONObject().put("files", arr).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, errText(e));
                    }
                }, callback);
                return true;
            case "backupUpload":
                submit(() -> {
                    try {
                        File local = new File(packDir(), HOST_BACKUP_FILE);
                        if (!local.isFile()) throw new IllegalStateException("宿主备份文件不存在（先调 HostBackup.export）");
                        WebDavClient client = new WebDavClient(requireConfig());
                        client.ensureRootDirectory();
                        String stamp = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
                        String remoteName = "FlyCat-backup-" + stamp + ".zip";
                        client.upload(remoteName, local);
                        callback.onResult(true, new JSONObject().put("name", remoteName).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, errText(e));
                    } finally {
                        // 全量备份明文 zip 用后即删：成功/失败/异常都删（C-28）。
                        deleteHostBackupQuietly();
                    }
                }, callback);
                return true;
            case "restorePrepare":
                submit(() -> {
                    try {
                        WebDavClient client = new WebDavClient(requireConfig());
                        client.ensureRootDirectory();
                        List<BackupFile> files = client.listBackups();
                        BackupFile latest = null;
                        for (BackupFile f : files) {
                            if (latest == null || f.lastModified > latest.lastModified) latest = f;
                        }
                        if (latest == null) throw new IllegalStateException("云端没有找到备份文件");
                        File target = new File(packDir(), HOST_BACKUP_FILE);
                        client.download(latest.name, target);
                        JSONObject out = new JSONObject().put("name", latest.name).put("lastModified", latest.lastModified);
                        callback.onResult(true, out.toString(), null);
                    } catch (Exception e) {
                        // 下载失败不留半截明文备份；成功时文件要留给紧接着的
                        // HostBackup.import，页面在 import 结束后调 cleanupBackup 删。
                        deleteHostBackupQuietly();
                        callback.onResult(false, null, errText(e));
                    }
                }, callback);
                return true;
            case "cleanupBackup":
                // 页面在 HostBackup.import 成功/失败后调用，删掉 restorePrepare
                // 下载的全量备份明文 zip（C-28）。注意：pack.json pluginHeaders
                // 需含此方法（宿主组维护 pack.json）。
                deleteHostBackupQuietly();
                callback.onResult(true, "{}", null);
                return true;
            default:
                return false;
        }
    }

    private String errText(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private File packDir() {
        File dir = new File(appContext.getFilesDir(), "packs/webdav");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    // ── 加密配置存储（与 sshtty 同款：AES-256-GCM + AndroidKeyStore） ──

    private File storeFile() {
        File dir = new File(appContext.getFilesDir(), "webdav-data");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, "config.json.enc");
    }

    private SecretKey storeKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        KeyStore.Entry e = ks.getEntry(KEY_ALIAS, null);
        if (e instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) e).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    /** 只允许 https 且带主机名、无 userinfo（C-04：拒明文 http，不发 Basic 凭据）。 */
    private static void validateHttpsUrl(String url) {
        URI uri;
        try {
            uri = new URI(url == null ? "" : url.trim());
        } catch (Exception e) {
            throw new IllegalArgumentException("WebDAV 地址不合法");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("WebDAV 地址必须用 https（明文 http 会泄露账号密码与备份，已拒绝）");
        }
        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            throw new IllegalArgumentException("WebDAV 地址缺少主机名");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("WebDAV 地址里不要带账号密码，请填到下面的账号/密码框");
        }
    }

    private synchronized JSONObject loadConfig() throws Exception {
        File f = storeFile();
        if (!f.exists()) return new JSONObject();
        if (f.length() > 1024 * 1024) {
            throw new IllegalStateException("WebDAV 配置文件异常过大，已拒绝读取");
        }
        byte[] all;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > 1024 * 1024) {
                    throw new IllegalStateException("WebDAV 配置文件异常过大，已拒绝读取");
                }
            }
            all = bos.toByteArray();
        }
        JSONObject env = new JSONObject(new String(all, StandardCharsets.UTF_8));
        byte[] iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP);
        byte[] ct = Base64.decode(env.getString("ct"), Base64.NO_WRAP);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, storeKey(), new GCMParameterSpec(128, iv));
        return new JSONObject(new String(c.doFinal(ct), StandardCharsets.UTF_8));
    }

    private synchronized void saveConfig(JSONObject cfg) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, storeKey());
        byte[] ct = c.doFinal(cfg.toString().getBytes(StandardCharsets.UTF_8));
        JSONObject env = new JSONObject()
                .put("iv", Base64.encodeToString(c.getIV(), Base64.NO_WRAP))
                .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP));
        // 原子写（C-28）：同目录临时文件 + fsync + rename，写一半被杀不坏档。
        File target = storeFile();
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(env.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("保存 WebDAV 配置失败（rename）");
        }
    }

    private JSONObject requireConfig() throws Exception {
        JSONObject cfg = loadConfig();
        if (cfg.optString("url").isEmpty() || cfg.optString("account").isEmpty()
                || cfg.optString("password").isEmpty()) {
            throw new IllegalStateException("请先填写并保存 WebDAV 配置");
        }
        // 旧版本存下的 http 配置同样拒用（C-04）。
        validateHttpsUrl(cfg.optString("url"));
        return cfg;
    }

    // ── WebDAV 裸 socket 客户端（移植自本体 MetaWebDavBackup） ──

    private static class BackupFile {
        final String name;
        final long lastModified;
        BackupFile(String name, long lastModified) {
            this.name = name;
            this.lastModified = lastModified;
        }
    }

    private static class WebDavClient {
        private final String rootUrl;
        private final String authHeader;
        private static final int CONNECT_TIMEOUT_MS = 15_000;
        private static final int SOCKET_TIMEOUT_MS = 120_000;
        /** PROPFIND 等小响应上限。 */
        private static final long MAX_SMALL_BODY = 4L * 1024 * 1024;
        /** 备份 zip 下载/上传上限（流式落盘，不整包进内存）。 */
        private static final long MAX_BACKUP_BYTES = 1024L * 1024 * 1024;
        private static final int MAX_LINE_BYTES = 16 * 1024;
        private static final int MAX_HEADERS = 100;

        WebDavClient(JSONObject cfg) {
            String base = cfg.optString("url").trim();
            validateHttpsUrl(base);
            if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            String dir = cfg.optString("directory").trim();
            while (dir.startsWith("/")) dir = dir.substring(1);
            while (dir.endsWith("/")) dir = dir.substring(0, dir.length() - 1);
            StringBuilder encodedDir = new StringBuilder();
            if (!dir.isEmpty()) {
                for (String seg : dir.split("/")) {
                    if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) {
                        throw new IllegalArgumentException("子目录不合法");
                    }
                    if (encodedDir.length() > 0) encodedDir.append('/');
                    encodedDir.append(encodePathSegment(seg));
                }
            }
            this.rootUrl = (encodedDir.length() == 0 ? base : base + "/" + encodedDir) + "/";
            String pair = cfg.optString("account").trim() + ":" + cfg.optString("password");
            this.authHeader = "Basic " + java.util.Base64.getEncoder()
                    .encodeToString(pair.getBytes(StandardCharsets.UTF_8));
        }

        private static String encodePathSegment(String seg) {
            try {
                return URLEncoder.encode(seg, "UTF-8")
                        .replace("+", "%20").replace("%7E", "~");
            } catch (Exception e) {
                throw new IllegalArgumentException("路径编码失败");
            }
        }

        void ensureRootDirectory() throws Exception {
            try {
                rawRequest("MKCOL", rootUrl, null, null, null, null, MAX_SMALL_BODY);
            } catch (Exception ignored) {
                // MKCOL 失败可能只是目录已存在，继续用 PROPFIND 验证。
            }
            HttpResponse resp = rawRequest("PROPFIND", rootUrl, EMPTY_XML.getBytes(StandardCharsets.UTF_8),
                    null, null, new String[][]{{"Depth", "0"}}, MAX_SMALL_BODY);
            if (resp.statusCode != 200 && resp.statusCode != 207) {
                throw new IllegalStateException("WebDAV 目录不可访问：HTTP " + resp.statusCode);
            }
        }

        List<BackupFile> listBackups() throws Exception {
            HttpResponse resp = rawRequest("PROPFIND", rootUrl, EMPTY_XML.getBytes(StandardCharsets.UTF_8),
                    null, null, new String[][]{{"Depth", "1"}}, MAX_SMALL_BODY);
            if (resp.statusCode != 200 && resp.statusCode != 207) {
                throw new IllegalStateException("PROPFIND 失败：HTTP " + resp.statusCode);
            }
            List<BackupFile> all = parseListResponse(resp.bodyText());
            List<BackupFile> zips = new ArrayList<>();
            for (BackupFile f : all) {
                if (f.name.toLowerCase(Locale.ROOT).endsWith(".zip")) zips.add(f);
            }
            return zips;
        }

        void upload(String remoteName, File local) throws Exception {
            // 流式上传（C-18）：整文件不再进内存，Content-Length 用文件大小。
            if (local.length() > MAX_BACKUP_BYTES) {
                throw new IllegalStateException("备份文件过大（超过 1GB），已拒绝上传");
            }
            HttpResponse resp = rawRequest("PUT", rootUrl + encodePathSegment(remoteName),
                    null, local, "application/zip", null, MAX_SMALL_BODY);
            if (resp.statusCode < 200 || resp.statusCode > 299) {
                throw new IllegalStateException("PUT 失败：HTTP " + resp.statusCode);
            }
        }

        void download(String remoteName, File target) throws Exception {
            File parent = target.getParentFile();
            if (parent != null) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            // 先下到同目录临时文件，状态码与大小都过关才 rename 成正式文件，
            // 失败不留半截/错误页冒充备份 zip。
            File tmp = new File(parent, target.getName() + ".part");
            try {
                HttpResponse resp;
                try (OutputStream out = new FileOutputStream(tmp)) {
                    resp = rawRequestToStream("GET", rootUrl + encodePathSegment(remoteName),
                            out, MAX_BACKUP_BYTES);
                }
                if (resp.statusCode < 200 || resp.statusCode > 299) {
                    throw new IllegalStateException("GET 失败：HTTP " + resp.statusCode);
                }
                if (!tmp.renameTo(target)) {
                    throw new IOException("下载文件落盘失败（rename）");
                }
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                throw e;
            }
        }

        private static class HttpResponse {
            final int statusCode;
            final byte[] body;
            HttpResponse(int statusCode, byte[] body) {
                this.statusCode = statusCode;
                this.body = body;
            }
            String bodyText() {
                return new String(body, StandardCharsets.UTF_8);
            }
        }

        private HttpResponse rawRequest(String method, String url, byte[] body, File bodyFile,
                                        String contentType, String[][] extraHeaders,
                                        long maxBody) throws Exception {
            ByteArrayOutputStream sink = new ByteArrayOutputStream();
            int status = execute(method, url, body, bodyFile, contentType, extraHeaders, sink, maxBody);
            return new HttpResponse(status, sink.toByteArray());
        }

        private HttpResponse rawRequestToStream(String method, String url,
                                                OutputStream sink, long maxBody) throws Exception {
            int status = execute(method, url, null, null, null, null, sink, maxBody);
            return new HttpResponse(status, new byte[0]);
        }

        private int execute(String method, String url, byte[] body, File bodyFile,
                            String contentType, String[][] extraHeaders,
                            OutputStream sink, long maxBody) throws Exception {
            URI uri = new URI(url);
            // 只走 https（C-04）：明文配置在保存/读取时已拒，这里再兜底，
            // 绝不把 Basic 凭据发到明文连接上。
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalArgumentException("WebDAV 地址必须用 https");
            }
            String host = uri.getHost();
            if (host == null) throw new IllegalArgumentException("URL 缺少主机名");
            int port = uri.getPort() > 0 ? uri.getPort() : 443;
            String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
            if (uri.getRawQuery() != null) path = path + "?" + uri.getRawQuery();
            SSLSocket socket = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
            try {
                socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
                socket.setSoTimeout(SOCKET_TIMEOUT_MS);
                // SSLSocket 默认不做主机名校验（C-04）：显式开 HTTPS endpoint
                // identification + SNI，并在写任何请求头（含 Authorization）
                // 之前先完成握手，证书域名不匹配时凭据一个字节都不发。
                SSLParameters params = socket.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                if (!host.contains(":") && !host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
                    params.setServerNames(Collections.singletonList(new SNIServerName(host)));
                }
                socket.setSSLParameters(params);
                socket.startHandshake();
                OutputStream out = socket.getOutputStream();
                out.write((method + " " + path + " HTTP/1.1\r\n").getBytes(StandardCharsets.US_ASCII));
                String hostHeader = host.contains(":") ? "[" + host + "]" : host;
                writeHeader(out, "Host", port == 443 ? hostHeader : hostHeader + ":" + port);
                writeHeader(out, "Authorization", authHeader);
                writeHeader(out, "Connection", "close");
                if (extraHeaders != null) {
                    for (String[] h : extraHeaders) writeHeader(out, h[0], h[1]);
                }
                if (body != null || bodyFile != null) {
                    long len = bodyFile != null ? bodyFile.length() : body.length;
                    writeHeader(out, "Content-Length", String.valueOf(len));
                    writeHeader(out, "Content-Type", contentType != null ? contentType : "text/xml; charset=utf-8");
                }
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                if (bodyFile != null) {
                    try (InputStream fin = new FileInputStream(bodyFile)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = fin.read(buf)) != -1) out.write(buf, 0, n);
                    }
                    out.flush();
                } else if (body != null) {
                    out.write(body);
                    out.flush();
                }
                InputStream in = socket.getInputStream();
                int statusCode = parseStatusCode(readLine(in));
                Map<String, String> headers = new HashMap<>();
                for (int i = 0; i < MAX_HEADERS; i++) {
                    String line = readLine(in);
                    if (line.isEmpty()) break;
                    int colon = line.indexOf(':');
                    if (colon > 0) {
                        headers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                                line.substring(colon + 1).trim());
                    }
                    if (i == MAX_HEADERS - 1) {
                        throw new IOException("响应头过多");
                    }
                }
                readBody(in, headers, statusCode, sink, maxBody);
                sink.flush();
                return statusCode;
            } finally {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
        }

        private void writeHeader(OutputStream out, String name, String value) throws Exception {
            out.write((name + ": " + value + "\r\n").getBytes(StandardCharsets.US_ASCII));
        }

        private String readLine(InputStream in) throws Exception {
            StringBuilder sb = new StringBuilder();
            int prev = -1;
            while (true) {
                int b = in.read();
                if (b == -1) break;
                if (b == '\n' && prev == '\r') {
                    sb.setLength(sb.length() - 1);
                    break;
                }
                if (b == '\n') break;
                sb.append((char) b);
                if (sb.length() > MAX_LINE_BYTES) {
                    throw new IOException("响应行过长");
                }
                prev = b;
            }
            return sb.toString();
        }

        private int parseStatusCode(String statusLine) {
            String[] parts = statusLine.split(" ", 3);
            if (parts.length < 2) return 0;
            try {
                return Integer.parseInt(parts[1]);
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        /** 按 chunked / Content-Length / 关连接三种定界读 body，超上限即断（C-18）。 */
        private void readBody(InputStream in, Map<String, String> headers, int statusCode,
                              OutputStream sink, long maxBody) throws Exception {
            if (statusCode == 204 || statusCode == 304 || (statusCode >= 100 && statusCode < 200)) {
                return;
            }
            String te = headers.get("transfer-encoding");
            if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
                long total = 0;
                byte[] buf = new byte[64 * 1024];
                while (true) {
                    String sizeLine = readLine(in).trim();
                    int semi = sizeLine.indexOf(';');
                    if (semi >= 0) sizeLine = sizeLine.substring(0, semi).trim();
                    long chunk;
                    try {
                        chunk = Long.parseLong(sizeLine, 16);
                    } catch (NumberFormatException e) {
                        throw new IOException("chunked 响应格式错误");
                    }
                    if (chunk < 0 || total + chunk > maxBody) {
                        throw new IOException("响应过大，已拒绝");
                    }
                    if (chunk == 0) {
                        // 读掉 trailer 头直到空行。
                        for (int i = 0; i < MAX_HEADERS; i++) {
                            if (readLine(in).isEmpty()) break;
                        }
                        return;
                    }
                    long remain = chunk;
                    while (remain > 0) {
                        int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                        if (n == -1) throw new IOException("响应中途断开");
                        sink.write(buf, 0, n);
                        remain -= n;
                        total += n;
                    }
                    // 每块后的 CRLF
                    String crlf = readLine(in);
                    if (!crlf.isEmpty()) throw new IOException("chunked 响应格式错误");
                }
            }
            String cl = headers.get("content-length");
            if (cl != null) {
                long len;
                try {
                    len = Long.parseLong(cl.trim());
                } catch (NumberFormatException e) {
                    throw new IOException("Content-Length 不合法");
                }
                if (len < 0 || len > maxBody) {
                    throw new IOException("响应过大，已拒绝");
                }
                copyExactly(in, sink, len);
                return;
            }
            // 无定界头：读到关连接为止，但仍受上限约束。
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBody) throw new IOException("响应过大，已拒绝");
                sink.write(buf, 0, n);
            }
        }

        private void copyExactly(InputStream in, OutputStream sink, long len) throws Exception {
            byte[] buf = new byte[64 * 1024];
            long remain = len;
            while (remain > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                if (n == -1) throw new IOException("响应中途断开");
                sink.write(buf, 0, n);
                remain -= n;
            }
        }

        private List<BackupFile> parseListResponse(String xml) throws Exception {
            List<BackupFile> result = new ArrayList<>();
            if (xml == null || xml.trim().isEmpty()) return result;
            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XmlPullParser parser = factory.newPullParser();
            parser.setInput(new java.io.StringReader(xml));
            String currentHref = null;
            long currentLastModified = 0L;
            boolean currentIsDir = false;
            int ev = parser.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    String name = parser.getName().toLowerCase(Locale.ROOT);
                    if ("href".equals(name)) {
                        currentHref = parser.nextText();
                    } else if ("getlastmodified".equals(name)) {
                        currentLastModified = parseHttpDate(parser.nextText());
                    } else if ("collection".equals(name)) {
                        currentIsDir = true;
                    }
                } else if (ev == XmlPullParser.END_TAG) {
                    if ("response".equals(parser.getName().toLowerCase(Locale.ROOT))) {
                        if (currentHref != null && !currentHref.isEmpty() && !currentIsDir) {
                            String name = extractFileName(currentHref);
                            if (!name.isEmpty()) result.add(new BackupFile(name, currentLastModified));
                        }
                        currentHref = null;
                        currentLastModified = 0L;
                        currentIsDir = false;
                    }
                }
                ev = parser.next();
            }
            return result;
        }

        private String extractFileName(String href) throws Exception {
            String decoded = URLDecoder.decode(href, StandardCharsets.UTF_8.name());
            while (decoded.endsWith("/")) decoded = decoded.substring(0, decoded.length() - 1);
            int idx = decoded.lastIndexOf('/');
            return idx >= 0 ? decoded.substring(idx + 1) : decoded;
        }

        private long parseHttpDate(String raw) {
            if (raw == null || raw.trim().isEmpty()) return 0L;
            try {
                return ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli();
            } catch (Exception e) {
                return 0L;
            }
        }
    }
}
