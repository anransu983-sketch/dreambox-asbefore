package com.suanran.pack.nodeforge;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.KeyPair;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.UserInfo;
import com.suanran.dreambox.core.pack.PackBridgeDispatcher;
import com.suanran.dreambox.core.pack.PackCallback;

import org.json.JSONObject;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import kotlin.Unit;
import kotlin.jvm.functions.Function3;

/**
 * 一键节点功能包入口（v5）：实现宿主 PackBridgeDispatcher。
 *
 * 部署模型（v2 定案）：服务端脱离运行——deploy 把 deploy.sh/params.env/run.sh
 * 投递到服务器 /tmp/nodeforge/<runId>/ 后 setsid+nohup 脱离启动，全程写
 * run.log、退出码写 done；deployState 每次开短连接取快照。断网不影响部署本身。
 *
 * v5 按外部评审（2026-11-02）重构状态与 SSH 细节，修 v4 的「页面冻结」：
 * 1) 宿主每次打开页面都新建 DexClassLoader，静态字段并不跨页面存活——
 *    v5 起 state.json 是唯一状态源：每次桥调用都从落盘读、变更即落盘，
 *    deploy 在投递开始前就把表单与阶段行落盘，投递每完成一步追加落盘，
 *    页面/进程重建后按落盘状态无缝续上（launching 阶段不抢跑 SSH）。
 * 2) 每轮部署分配 runId、远端独立子目录，旧日志不会污染新一轮；
 *    存活探测用 pgrep '[n]odeforge/<runId>/run.sh' 防匹配到自己。
 * 3) JSch 通道改「先 setOutputStream/setErrStream 再 connect」的标准姿势
 *    （v4 在 connect 后才取流，开头输出与 stderr 会丢）；disconnect 改
 *    异步执行（它内部可能无界阻塞）。
 * 4) 主机密钥 TOFU：首次连接记录指纹进 state.json，之后每次比对，
 *    不一致直接报错停手；部署终结后抹掉落盘的 root 密码。
 * 5) 新增 importSubscription：把订阅链接以 ?format=clash 经宿主现成的
 *    clash://install-config 深链导入梦盒（一键建订阅配置）。
 * 6) v20 新增 importLocalConfig：sing-box 模式没有订阅网址，走不了 5) 的
 *    url 深链；改为把 saveTextFile 存进 Download 的模板 YAML 以
 *    dreambox://import-file 深链交给宿主，配置页直接建成本地（文件型）
 *    配置， sing-box 建的节点也能一键导入梦盒。
 * 7) v20 表单按引擎分开保存（formsJson：sui / sing-box 各一份，部署时
 *    只更新所属引擎那份），切引擎不再把另一边填的备注名/端口带过来。
 * 8) v22 新增部署钥匙：插件自带一把 SSH 钥匙（AndroidKeyStore AES-GCM
 *    加密落盘，可生成、也可导入现成私钥），连接与轮询快照都优先用钥、
 *    密码兜底，密码已关的机器也能部署；表单 SSH 公钥改为多行全装。
 */
public class NodeForgePackEntry implements PackBridgeDispatcher {

    private static final String BASE_DIR = "/tmp/nodeforge";
    private static final String STATE_FILE = "nodeforge-state.json";
    /** launching 阶段超过此时长视为投递线程已随进程消亡，转远端核查。 */
    private static final long LAUNCH_STALE_MS = 240_000;

    private static Context appContext;

    // 有界单线程执行器（C-24）：部署投递串行，队列有上限，刷桥不会堆积无界任务。
    private final ExecutorService executor = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16),
            r -> {
                Thread t = new Thread(r, "nodeforge-io");
                t.setDaemon(true);
                return t;
            });

    /** state.json 读写统一锁（C-11）：投递线程与轮询线程共用同一把。 */
    private static final Object STATE_LOCK = new Object();

    /** 指纹不一致的待确认记录：host:port -> "SHA256指纹|时间戳"，两步确认用。 */
    private static final Map<String, String> PENDING_HOSTKEY = new ConcurrentHashMap<>();

    private void submitIo(Runnable task, PackCallback callback, String errPrefix) {
        try {
            executor.execute(task);
        } catch (RejectedExecutionException e) {
            callback.onResult(false, null, errPrefix + "请求太频繁，请稍后再试");
        }
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    /** s-ui 订阅 ID 即订阅凭据：默认生成 128 位随机令牌，绝不用 node1（C-08）。 */
    private static String generateSubId() {
        return "nf" + randomHex(16);
    }

    private static boolean isStrongSubId(String s) {
        return s != null && s.matches("[A-Za-z0-9_-]{12,64}") && !"node1".equals(s);
    }

    // ── 落盘状态：唯一状态源 ───────────────────────────────────

    private static final class St {
        String phase = "idle"; // idle | launching | running | done | failed
        String runId = "";
        String host = "";
        int sshPort = 22;
        String sshUser = "root";
        String sshPassword = "";
        String sshPubKey = "";
        boolean closeSshPassword = true;
        String nodeName = "";
        int nodePort = 443;
        String subId = "";
        String adminUser = "sui";
        String adminPass = "";
        String quotaGb = "";
        String expireDate = "";
        String protocols = "reality";
        String engine = "sui";
        /** 双引擎各自保存的表单（JSON 对象：engine -> form），切引擎不串值。 */
        String formsJson = "";
        String banner = "";
        String lastLog = "";
        String error = "";
        String resultJson = "";
        String hostKey = "";
        String hostKeyFp = "";
        long launchedAt = 0;

        String dir() {
            return BASE_DIR + "/" + runId;
        }
    }

    // 密码落盘加密（C-11）：state.json 里的 sshPassword/adminPass 用与部署
    // 钥匙同一把 AndroidKeyStore AES-256-GCM 加密，格式 enc:v1:<iv b64>:<ct b64>；
    // 旧版明文读到后立即迁移重写。formsJson 里不再存任何密码。
    private String encryptSecret(String plain) throws Exception {
        if (plain == null || plain.isEmpty()) return "";
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, nfStoreKey());
        byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return "enc:v1:" + Base64.encodeToString(c.getIV(), Base64.NO_WRAP)
                + ":" + Base64.encodeToString(ct, Base64.NO_WRAP);
    }

    private String decryptSecret(String stored) {
        if (stored == null || stored.isEmpty()) return "";
        if (!stored.startsWith("enc:v1:")) return stored; // 旧版明文，读后迁移
        try {
            String[] parts = stored.split(":", 4);
            byte[] iv = Base64.decode(parts[2], Base64.NO_WRAP);
            byte[] ct = Base64.decode(parts[3], Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, nfStoreKey(), new GCMParameterSpec(128, iv));
            return new String(c.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** formsJson 落盘/回传前抹掉密码字段（旧版 forms 里存了 adminPass）。 */
    private static String scrubFormsJson(String formsJson) {
        if (formsJson == null || formsJson.isEmpty()) return "";
        try {
            JSONObject forms = new JSONObject(formsJson);
            java.util.Iterator<String> keys = forms.keys();
            while (keys.hasNext()) {
                JSONObject f = forms.optJSONObject(keys.next());
                if (f != null) {
                    f.remove("adminPass");
                    f.remove("sshPassword");
                }
            }
            return forms.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private St loadState() {
        synchronized (STATE_LOCK) {
            St st = new St();
            try {
                File f = stateFile();
                if (f == null || !f.isFile()) {
                    return st;
                }
                if (f.length() > 2L * 1024 * 1024) {
                    return st;
                }
                JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
                st.phase = o.optString("phase", "idle");
                st.runId = o.optString("runId", "");
                st.host = o.optString("host", "");
                st.sshPort = o.optInt("sshPort", 22);
                st.sshUser = o.optString("sshUser", "root");
                String rawSshPw = o.optString("sshPassword", "");
                st.sshPassword = decryptSecret(rawSshPw);
                st.sshPubKey = o.optString("sshPubKey", "");
                st.closeSshPassword = o.optBoolean("closeSshPassword", true);
                st.nodeName = o.optString("nodeName", "");
                st.nodePort = o.optInt("nodePort", 443);
                st.subId = o.optString("subId", "");
                st.adminUser = o.optString("adminUser", "sui");
                String rawAdminPw = o.optString("adminPass", "");
                st.adminPass = decryptSecret(rawAdminPw);
                st.quotaGb = o.optString("quotaGb", "");
                st.expireDate = o.optString("expireDate", "");
                st.protocols = o.optString("protocols", "reality");
                st.engine = o.optString("engine", "sui");
                st.formsJson = scrubFormsJson(o.optString("formsJson", ""));
                st.banner = o.optString("banner", "");
                st.lastLog = o.optString("lastLog", "");
                st.error = o.optString("error", "");
                st.resultJson = o.optString("resultJson", "");
                st.hostKey = o.optString("hostKey", "");
                st.hostKeyFp = o.optString("hostKeyFp", "");
                st.launchedAt = o.optLong("launchedAt", 0);
                boolean legacyPlain = (!rawSshPw.isEmpty() && !rawSshPw.startsWith("enc:v1:"))
                        || (!rawAdminPw.isEmpty() && !rawAdminPw.startsWith("enc:v1:"))
                        || o.optString("formsJson", "").contains("adminPass");
                if (legacyPlain) {
                    // 旧版明文密码立即加密迁移，不等下一次部署。
                    saveStateLocked(st);
                }
            } catch (Exception ignored) {
            }
            return st;
        }
    }

    private void saveState(St st) {
        synchronized (STATE_LOCK) {
            saveStateLocked(st);
        }
    }

    /** 调用方须已持 STATE_LOCK。原子写：临时文件 + fsync + rename（C-11）。 */
    private void saveStateLocked(St st) {
        try {
            File f = stateFile();
            if (f == null) {
                return;
            }
            File parent = f.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            if (st.banner.length() > 64 * 1024) {
                st.banner = st.banner.substring(st.banner.length() - 64 * 1024);
            }
            if (st.lastLog.length() > 256 * 1024) {
                st.lastLog = st.lastLog.substring(st.lastLog.length() - 256 * 1024);
            }
            JSONObject o = new JSONObject();
            o.put("phase", st.phase);
            o.put("runId", st.runId);
            o.put("host", st.host);
            o.put("sshPort", st.sshPort);
            o.put("sshUser", st.sshUser);
            o.put("sshPassword", encryptSecret(st.sshPassword));
            o.put("sshPubKey", st.sshPubKey);
            o.put("closeSshPassword", st.closeSshPassword);
            o.put("nodeName", st.nodeName);
            o.put("nodePort", st.nodePort);
            o.put("subId", st.subId);
            o.put("adminUser", st.adminUser);
            o.put("adminPass", encryptSecret(st.adminPass));
            o.put("quotaGb", st.quotaGb);
            o.put("expireDate", st.expireDate);
            o.put("protocols", st.protocols);
            o.put("engine", st.engine);
            o.put("formsJson", scrubFormsJson(st.formsJson));
            o.put("banner", st.banner);
            o.put("lastLog", st.lastLog);
            o.put("error", st.error);
            o.put("resultJson", st.resultJson);
            o.put("hostKey", st.hostKey);
            o.put("hostKeyFp", st.hostKeyFp);
            o.put("launchedAt", st.launchedAt);
            File tmp = new File(parent, f.getName() + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
                out.flush();
                out.getFD().sync();
            }
            if (!tmp.renameTo(f)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private File stateFile() {
        if (appContext == null) {
            return null;
        }
        return new File(appContext.getFilesDir(), "packs/nodeforge/" + STATE_FILE);
    }

    private static String stamp() {
        return new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
    }

    private void stage(St st, String text) {
        st.banner += "== [" + stamp() + "] " + text + "\n";
        saveState(st);
    }

    // ── 桥入口 ─────────────────────────────────────────────────

    @Override
    public void init(Context context, Function3<? super String, ? super String, ? super String, Unit> emit) {
        appContext = context.getApplicationContext();
    }

    @Override
    public boolean dispatch(String pluginId, String method, String optionsJson, PackCallback callback) {
        if (!"NodeForge".equals(pluginId)) {
            return false;
        }
        try {
            switch (method == null ? "" : method) {
                case "deploy":
                    startDeploy(new JSONObject(optionsJson == null ? "{}" : optionsJson), callback);
                    return true;
                case "deployState":
                    callback.onResult(true, pollState().toString(), null);
                    return true;
                case "saveTextFile":
                    saveTextFile(new JSONObject(optionsJson == null ? "{}" : optionsJson), callback);
                    return true;
                case "importSubscription":
                    importSubscription(new JSONObject(optionsJson == null ? "{}" : optionsJson), callback);
                    return true;
                case "importLocalConfig":
                    importLocalConfig(new JSONObject(optionsJson == null ? "{}" : optionsJson), callback);
                    return true;
                case "keyState":
                    try {
                        callback.onResult(true, keyStateJson().toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "读取部署钥匙失败：" + e.getMessage());
                    }
                    return true;
                case "genDeployKey":
                    submitIo(() -> {
                        try {
                            callback.onResult(true, doGenDeployKey().toString(), null);
                        } catch (Exception e) {
                            callback.onResult(false, null, "生成部署钥匙失败：" + e.getMessage());
                        }
                    }, callback, "生成部署钥匙失败：");
                    return true;
                case "importDeployKey":
                    submitIo(() -> {
                        try {
                            callback.onResult(true, doImportDeployKey(
                                    new JSONObject(optionsJson == null ? "{}" : optionsJson)).toString(), null);
                        } catch (Exception e) {
                            callback.onResult(false, null, "导入私钥失败：" + e.getMessage());
                        }
                    }, callback, "导入私钥失败：");
                    return true;
                case "deleteDeployKey":
                    submitIo(() -> {
                        try {
                            callback.onResult(true, doDeleteDeployKey().toString(), null);
                        } catch (Exception e) {
                            callback.onResult(false, null, "删除部署钥匙失败：" + e.getMessage());
                        }
                    }, callback, "删除部署钥匙失败：");
                    return true;
                default:
                    return false;
            }
        } catch (Exception e) {
            callback.onResult(false, null, e.getMessage());
            return true;
        }
    }

    // ── importSubscription：经 clash:// 深链把订阅导入梦盒 ──────
    // s-ui 订阅加 ?format=clash 返回 Clash YAML（按查询参数切换、不看 UA）；
    // 深链由宿主 MainActivity 的 install-config 处理接住。不用 location.href
    // 跳（WebView 未处理 shouldOverrideUrlLoading 会报未知协议），包内直接发
    // Intent 并 setPackage 锁定本应用。


    // IPv6 地址拼进链接没包方括号时补上（http://::1:2096/... 会被解析成坏端口）
    private static String bracketIpv6Host(String url) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^([a-zA-Z][a-zA-Z0-9+.-]*://)([^/?#]+)(.*)$", java.util.regex.Pattern.DOTALL)
                .matcher(url);
        if (!m.matches()) return url;
        String authority = m.group(2);
        int at = authority.lastIndexOf('@');
        String userinfo = at >= 0 ? authority.substring(0, at + 1) : "";
        String hostPort = at >= 0 ? authority.substring(at + 1) : authority;
        if (hostPort.startsWith("[")) return url;
        int colons = hostPort.length() - hostPort.replace(":", "").length();
        if (colons < 2) return url;
        int lastColon = hostPort.lastIndexOf(':');
        String tail = hostPort.substring(lastColon + 1);
        String host = tail.matches("\\d+") ? hostPort.substring(0, lastColon) : hostPort;
        String port = tail.matches("\\d+") ? ":" + tail : "";
        return m.group(1) + userinfo + "[" + host + "]" + port + m.group(3);
    }

    private void importSubscription(JSONObject opts, PackCallback callback) {
        try {
            String url = bracketIpv6Host(opts.getString("url").trim());
            if (url.isEmpty() || url.length() > 2048
                    || url.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
                throw new IllegalArgumentException("订阅链接不合法");
            }
            // 只允许 http/https 订阅（s-ui/sub-service 明文 HTTP 是既有设计，
            // 靠随机令牌路径保密，残留风险见报告）；其它 scheme 一律拒。
            java.net.URI parsed = new java.net.URI(url);
            if (!"http".equalsIgnoreCase(parsed.getScheme())
                    && !"https".equalsIgnoreCase(parsed.getScheme())
                    || parsed.getHost() == null) {
                throw new IllegalArgumentException("订阅链接只支持 http/https");
            }
            String clashUrl = url + (url.contains("?") ? "&" : "?") + "format=clash";
            String deep = "clash://install-config?url="
                    + URLEncoder.encode(clashUrl, "UTF-8");
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(deep));
            intent.setPackage(appContext.getPackageName());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(intent);
            JSONObject r = new JSONObject();
            r.put("ok", true);
            callback.onResult(true, r.toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "打开导入失败：" + e.getMessage());
        }
    }

    // ── importLocalConfig：经 dreambox://import-file 深链把本地 YAML 导入梦盒 ──
    // sing-box 模式没有订阅网址：uri 指向 saveTextFile 写进 Download 的模板
    // YAML（包代码就跑在宿主进程里、MediaStore 条目同应用可读）；宿主
    // MainActivity 接住后存进 PendingImportFileHolder，配置页观测到即以
    // 文件型配置建档，不用用户再去配置页手动选文件。

    private void importLocalConfig(JSONObject opts, PackCallback callback) {
        try {
            String uri = opts.getString("uri").trim();
            // 只接受 saveTextFile 返回的 content:// / file://，不让页面拿它
            // 当任意深链跳板（C-16 包侧加固；用户确认弹窗需宿主组做）。
            if (uri.isEmpty() || uri.length() > 2048
                    || !(uri.startsWith("content://") || uri.startsWith("file://"))
                    || uri.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
                throw new IllegalArgumentException("本地配置文件不合法");
            }
            String name = opts.optString("name", "node").trim();
            if (name.isEmpty()) {
                name = "node";
            }
            if (name.length() > 128 || name.chars().anyMatch(c -> c < 0x20 || c == 0x7f)) {
                throw new IllegalArgumentException("配置名不合法");
            }
            String deep = "dreambox://import-file?uri="
                    + URLEncoder.encode(uri, "UTF-8")
                    + "&name=" + URLEncoder.encode(name, "UTF-8");
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(deep));
            intent.setPackage(appContext.getPackageName());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appContext.startActivity(intent);
            JSONObject r = new JSONObject();
            r.put("ok", true);
            callback.onResult(true, r.toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "打开导入失败：" + e.getMessage());
        }
    }

    // ── saveTextFile：把文本存进系统 Download 目录 ──────────────
    // WebView 里的 Blob+a[download] 没有宿主 DownloadListener 接管、点了没反应，
    // 故走原生：API 29+ 用 MediaStore 写公共 Download（免权限），低版本退回应用外部目录。

    private void saveTextFile(JSONObject opts, PackCallback callback) {
        try {
            String name = opts.optString("name", "nodeforge.yaml").trim();
            // 扩展名白名单 + 文件名白名单（C-16/C-31）：只许写配置类文本，
            // 不许往 Download 塞 .apk/.sh 等可执行/诱导安装文件。
            if (!name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,79}\\.(yaml|yml|txt|json)")
                    || name.contains("..")) {
                throw new IllegalArgumentException("文件名不合法（只支持 .yaml/.yml/.txt/.json）");
            }
            byte[] bytes = opts.optString("text", "").getBytes(StandardCharsets.UTF_8);
            if (bytes.length > 1024 * 1024) {
                throw new IllegalArgumentException("文件内容过大（上限 1MB）");
            }
            String where;
            String fileUri = "";
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver cr = appContext.getContentResolver();
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "text/yaml");
                cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) {
                    throw new IllegalStateException("系统拒绝创建下载文件");
                }
                try (OutputStream out = cr.openOutputStream(uri)) {
                    if (out == null) {
                        throw new IllegalStateException("无法打开下载文件");
                    }
                    out.write(bytes);
                } catch (Exception e) {
                    try {
                        cr.delete(uri, null, null);
                    } catch (Exception ignored) {
                    }
                    throw e;
                }
                cv.clear();
                cv.put(MediaStore.Downloads.IS_PENDING, 0);
                cr.update(uri, cv, null, null);
                where = "Download/" + name;
                fileUri = uri.toString();
            } else {
                File dir = new File(appContext.getExternalFilesDir(null), "Download");
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    throw new IllegalStateException("无法创建保存目录");
                }
                File f = new File(dir, name);
                try (FileOutputStream out = new FileOutputStream(f)) {
                    out.write(bytes);
                }
                where = f.getAbsolutePath();
                fileUri = Uri.fromFile(f).toString();
            }
            JSONObject r = new JSONObject();
            r.put("ok", true);
            r.put("path", where);
            r.put("uri", fileUri);
            callback.onResult(true, r.toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "保存失败：" + e.getMessage());
        }
    }

    // ── deploy：先落盘，再后台投递 ─────────────────────────────

    private void startDeploy(JSONObject opts, PackCallback callback) {
        try {
            St cur = loadState();
            if ("launching".equals(cur.phase)
                    && System.currentTimeMillis() - cur.launchedAt < LAUNCH_STALE_MS) {
                callback.onResult(false, null, "正在投递上一个部署，请稍等");
                return;
            }
            if ("running".equals(cur.phase)) {
                callback.onResult(false, null, "已有一轮部署在服务器上运行中，先等它跑完");
                return;
            }
            final St st = new St();
            st.phase = "launching";
            // runId 带随机段：远端 /tmp 目录不可预测（C-14）。
            st.runId = Long.toString(System.currentTimeMillis(), 36) + "-" + randomHex(8);
            st.host = opts.getString("host").trim();
            st.sshPort = opts.optInt("sshPort", 22);
            st.sshUser = opts.optString("sshUser", "root").trim();
            st.sshPassword = opts.optString("sshPassword", "");
            if (st.host.isEmpty() || st.host.length() > 255
                    || st.host.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)
                    || st.sshPort < 1 || st.sshPort > 65535
                    || !st.sshUser.matches("[A-Za-z0-9._-]{1,64}")
                    || st.sshPassword.length() > 512) {
                callback.onResult(false, null, "服务器地址/SSH 端口/用户不合法");
                return;
            }
            String pkRaw = opts.optString("sshPubKey", "").replace("\r", "");
            StringBuilder pkb = new StringBuilder();
            for (String line : pkRaw.split("\n")) {
                String t = line.trim();
                if (!t.isEmpty()) {
                    if (pkb.length() > 0) {
                        pkb.append('\n');
                    }
                    pkb.append(t);
                }
            }
            st.sshPubKey = pkb.toString();
            st.closeSshPassword = opts.optBoolean("closeSshPw", true);
            st.nodeName = opts.optString("nodeName", "").trim();
            st.nodePort = opts.optInt("nodePort", 443);
            st.subId = opts.optString("subId", "").trim();
            // 订阅 ID 是订阅凭据（C-08）：空/默认 node1/太短一律换随机令牌，
            // 生成值随 deployState.form.subId 回填页面。
            if (!isStrongSubId(st.subId)) {
                st.subId = generateSubId();
            }
            st.adminUser = opts.optString("adminUser", "sui").trim();
            st.adminPass = opts.optString("adminPass", "");
            // 面板密码留空且同机已有加密保存的旧密码时沿用（formJson 不回传
            // 密码，页面留空即沿用）；没有旧密码则下面报错。
            if (st.adminPass.isEmpty() && cur.host.equals(st.host)
                    && !cur.adminPass.isEmpty()) {
                st.adminPass = cur.adminPass;
            }
            st.quotaGb = opts.optString("quotaGb", "").trim();
            st.expireDate = opts.optString("expireDate", "").trim();
            st.protocols = opts.optString("protocols", "reality").trim();
            st.engine = opts.optString("engine", "sui").trim();
            if (st.nodePort < 1 || st.nodePort + 4 > 65535
                    || st.nodeName.length() > 128
                    || st.nodeName.chars().anyMatch(c -> c < 0x20 || c == 0x7f)
                    || !st.adminUser.matches("[A-Za-z0-9._@-]{1,64}")
                    || st.adminPass.length() > 256
                    || st.adminPass.chars().anyMatch(c -> c == '\n' || c == '\r')
                    || (!st.quotaGb.isEmpty() && !st.quotaGb.matches("\\d{1,9}"))
                    || (!st.expireDate.isEmpty() && !st.expireDate.matches("\\d{4}-\\d{2}-\\d{2}"))
                    || !("sui".equals(st.engine) || "singbox".equals(st.engine))) {
                callback.onResult(false, null, "部署参数不合法（端口/节点名/管理员/流量/到期/引擎）");
                return;
            }
            for (String p : st.protocols.split(",")) {
                if (!p.equals("reality") && !p.equals("hy2")
                        && !p.equals("tuic") && !p.equals("ss")
                        && !p.equals("tsubasa")) {
                    callback.onResult(false, null, "协议参数不合法");
                    return;
                }
            }
            if ("sui".equals(st.engine) && st.adminPass.isEmpty()) {
                callback.onResult(false, null, "面板管理员密码不能为空（留空沿用需同机部署过）");
                return;
            }
            if (st.sshPubKey.length() > 64 * 1024) {
                callback.onResult(false, null, "SSH 公钥过长");
                return;
            }
            if (st.sshPassword.isEmpty()
                    && loadKeyJson().optString("privateKey", "").trim().isEmpty()) {
                callback.onResult(false, null,
                        "root 密码没填、本插件也没有部署钥匙：填密码，或先在「部署钥匙」里生成/导入一把再部署");
                return;
            }
            st.launchedAt = System.currentTimeMillis();
            // 同一台机器沿用已记录的指纹做 TOFU 比对；换机器则重新记录。
            // 指纹已变时只有两步确认才清记录：先失败一次（native 记下待确认
            // 指纹），页面把该指纹原样带回且在 10 分钟内，才接受新指纹；
            // 单独一个 acceptNewHostKey=true 不生效（C-16 包侧加固，宿主确认
            // 弹窗仍需宿主组做）。
            boolean acceptNew = false;
            if (opts.optBoolean("acceptNewHostKey", false)) {
                String pending = PENDING_HOSTKEY.get(st.host + ":" + st.sshPort);
                String wantFp = opts.optString("acceptHostKeyFp", "");
                if (pending != null && !wantFp.isEmpty()) {
                    String[] parts = pending.split("\\|", 2);
                    long ts = 0;
                    try {
                        ts = Long.parseLong(parts[1]);
                    } catch (Exception ignored) {
                    }
                    acceptNew = parts[0].equals(wantFp)
                            && System.currentTimeMillis() - ts < 600_000;
                }
                if (acceptNew) {
                    PENDING_HOSTKEY.remove(st.host + ":" + st.sshPort);
                }
            }
            if (!acceptNew && cur.host.equals(st.host) && cur.sshPort == st.sshPort) {
                st.hostKey = cur.hostKey;
                st.hostKeyFp = cur.hostKeyFp;
            }
            // 双引擎表单分开保存：沿用已存的双份表单，并把本次提交存进所属引擎那份
            // （不存 SSH 密码，口径与终结时抹密码一致）。
            st.formsJson = cur.formsJson;
            try {
                JSONObject forms = st.formsJson.isEmpty()
                        ? new JSONObject() : new JSONObject(st.formsJson);
                JSONObject f = new JSONObject();
                f.put("host", st.host);
                f.put("sshPort", st.sshPort);
                f.put("sshUser", st.sshUser);
                f.put("nodeName", st.nodeName);
                f.put("nodePort", st.nodePort);
                f.put("subId", st.subId);
                f.put("adminUser", st.adminUser);
                // forms 里不存任何密码（C-11）。
                f.put("sshPubKey", st.sshPubKey);
                f.put("closeSshPw", st.closeSshPassword);
                f.put("quotaGb", st.quotaGb);
                f.put("expireDate", st.expireDate);
                f.put("protocols", st.protocols);
                f.put("engine", st.engine);
                forms.put(st.engine, f);
                st.formsJson = forms.toString();
            } catch (Exception ignored) {
            }
            st.banner = "== [" + stamp() + "] 准备投递到 "
                    + st.sshUser + "@" + maskHost(st.host) + ":" + st.sshPort + " …\n";
            saveState(st);
            callback.onResult(true, "{\"started\":true}", null);

            try {
                executor.execute(() -> deliver(st));
            } catch (RejectedExecutionException e) {
                st.phase = "failed";
                st.error = "投递队列已满，请稍后再试";
                scrubPassword(st);
                saveState(st);
            }
        } catch (Exception e) {
            callback.onResult(false, null,
                    e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private void deliver(St st) {
        Session session = null;
        try {
            boolean sbEngine = "singbox".equals(st.engine);
            File script = new File(appContext.getFilesDir(),
                    "packs/nodeforge/" + (sbEngine ? "deploy-singbox.sh" : "deploy.sh"));
            if (!script.isFile()) {
                throw new IllegalStateException("功能包内缺少部署脚本，包可能损坏，请删包重装");
            }
            byte[] scriptBytes = Files.readAllBytes(script.toPath());
            String dir = st.dir();

            stage(st, "连接服务器 …");
            session = openSessionChecked(st);
            if (!st.hostKeyFp.isEmpty()) {
                stage(st, "服务器指纹 " + st.hostKeyFp);
            }
            stage(st, "创建远端目录 " + dir);
            // 拒符号链接（C-14）：/tmp/nodeforge 或本轮目录被预置为链接时停手，
            // 不跟随链接写文件；本轮目录用 mkdir（非 -p）新建，runId 带随机段。
            execOrThrow(session,
                    "umask 077; [ ! -L " + BASE_DIR + " ] && mkdir -p " + BASE_DIR
                            + " && [ ! -L " + BASE_DIR + " ] && chmod 700 " + BASE_DIR
                            + " && [ \"$(stat -c %u " + BASE_DIR + " 2>/dev/null)\" = \"$(id -u)\" ]"
                            + " && [ ! -e " + dir + " ] && [ ! -L " + dir + " ]"
                            + " && mkdir " + dir + " && chmod 700 " + dir,
                    null, 15_000);

            String params = "NF_ADMIN_USER=" + shq(st.adminUser) + "\n"
                    + "NF_ADMIN_PASS=" + shq(st.adminPass) + "\n"
                    + "NF_SUB_ID=" + shq(st.subId) + "\n"
                    + "NF_NODE_PORT=" + st.nodePort + "\n"
                    + "NF_SSH_PORT=" + st.sshPort + "\n"
                    + "NF_PUBLIC_HOST=" + shq(st.host) + "\n"
                    + "NF_NODE_NAME=" + shq(st.nodeName) + "\n"
                    + "NF_QUOTA_GB=" + shq(st.quotaGb) + "\n"
                    + "NF_EXPIRE_DATE=" + shq(st.expireDate) + "\n"
                    + "NF_PROTOCOLS=" + shq(st.protocols) + "\n"
                    + "NF_SSH_PUBKEY=" + shq(st.sshPubKey) + "\n"
                    + "NF_CLOSE_SSH_PASSWORD=" + (st.closeSshPassword ? "1" : "0") + "\n";
            String wrapper = "#!/bin/bash\n"
                    + "set -a\n"
                    + ". " + dir + "/params.env\n"
                    + "set +a\n"
                    + "rm -f " + dir + "/params.env\n"
                    + "bash " + dir + "/deploy.sh\n"
                    + "echo $? > " + dir + "/done.tmp\n"
                    + "mv " + dir + "/done.tmp " + dir + "/done\n";
            stage(st, "投递部署脚本 …");
            execOrThrow(session, "cat > " + dir + "/deploy.sh && chmod 700 " + dir + "/deploy.sh",
                    scriptBytes, 25_000);
            File extFile = new File(appContext.getFilesDir(), "packs/nodeforge/sub-ext.yaml");
            if (extFile.isFile()) {
                execOrThrow(session, "cat > " + dir + "/sub-ext.yaml && chmod 600 " + dir + "/sub-ext.yaml",
                        Files.readAllBytes(extFile.toPath()), 15_000);
            }
            // 订阅小服务脚本与模板（双引擎共用）：脚本在服务器上渲染 YAML 并起
            // 令牌订阅服务；缺了只丢远程订阅、节点部署本身不受影响。
            File subSvcFile = new File(appContext.getFilesDir(), "packs/nodeforge/sub-service.sh");
            if (subSvcFile.isFile()) {
                execOrThrow(session, "cat > " + dir + "/sub-service.sh && chmod 700 " + dir + "/sub-service.sh",
                        Files.readAllBytes(subSvcFile.toPath()), 15_000);
            }
            File tplFile = new File(appContext.getFilesDir(), "packs/nodeforge/template.yaml");
            if (tplFile.isFile()) {
                execOrThrow(session, "cat > " + dir + "/template.yaml && chmod 600 " + dir + "/template.yaml",
                        Files.readAllBytes(tplFile.toPath()), 15_000);
            }
            stage(st, "投递部署参数 …");
            execOrThrow(session, "cat > " + dir + "/params.env && chmod 600 " + dir + "/params.env",
                    params.getBytes(StandardCharsets.UTF_8), 15_000);
            execOrThrow(session, "cat > " + dir + "/run.sh && chmod 700 " + dir + "/run.sh",
                    wrapper.getBytes(StandardCharsets.UTF_8), 15_000);
            stage(st, "脱离启动（断网/切后台都不会中断）…");
            execOrThrow(session,
                    "rm -f " + dir + "/done " + dir + "/run.log; "
                            + "setsid nohup bash " + dir + "/run.sh > " + dir + "/run.log 2>&1 < /dev/null & "
                            + "sleep 1; pgrep -f '[n]odeforge/" + st.runId + "/run.sh' > /dev/null",
                    null, 15_000);
            st.phase = "running";
            stage(st, "部署已在服务器后台运行");
        } catch (Exception e) {
            st.phase = "failed";
            st.error = "投递失败：" + (e.getMessage() != null ? e.getMessage() : e.toString());
            scrubPassword(st);
            saveState(st);
        } finally {
            if (session != null) {
                disconnectQuietly(session);
            }
        }
    }

    // ── deployState：按落盘阶段取状态 ──────────────────────────

    private JSONObject pollState() throws Exception {
        St st = loadState();
        JSONObject o = new JSONObject();
        o.put("form", formJson(st));
        switch (st.phase) {
            case "launching": {
                long age = System.currentTimeMillis() - st.launchedAt;
                if (age < LAUNCH_STALE_MS) {
                    // 投递线程还活着（或刚随页面重建）：只报进度，不抢跑 SSH。
                    o.put("running", true);
                    o.put("launching", true);
                    o.put("done", false);
                    o.put("ok", false);
                    o.put("log", st.banner);
                    return o;
                }
                // 投递线程多半已随进程消亡：核查远端是否其实已启动。
                if (!snapshotFromRemote(st)) {
                    st.phase = "failed";
                    st.error = "投递中断（页面或进程被关闭），服务器上没有这一轮部署，请重新部署";
                    scrubPassword(st);
                    saveState(st);
                    return terminalJson(o, st);
                }
                return runningJson(o, st);
            }
            case "running": {
                boolean linkDown = false;
                try {
                    if (!snapshotFromRemote(st)) {
                        linkDown = true;
                    }
                } catch (Exception e) {
                    linkDown = true;
                }
                if (linkDown) {
                    o.put("linkDown", true);
                    return runningJson(o, st);
                }
                if ("done".equals(st.phase) || "failed".equals(st.phase)) {
                    return terminalJson(o, st);
                }
                return runningJson(o, st);
            }
            case "done":
            case "failed":
                return terminalJson(o, st);
            default: // idle
                o.put("running", false);
                o.put("done", false);
                o.put("ok", false);
                o.put("log", "");
                return o;
        }
    }

    private JSONObject runningJson(JSONObject o, St st) throws Exception {
        o.put("running", true);
        o.put("done", false);
        o.put("ok", false);
        o.put("log", st.banner + st.lastLog);
        return o;
    }

    private JSONObject terminalJson(JSONObject o, St st) throws Exception {
        o.put("running", false);
        o.put("done", true);
        o.put("ok", "done".equals(st.phase));
        o.put("log", st.banner + st.lastLog);
        if (!st.error.isEmpty()) {
            o.put("error", st.error);
        }
        if (!st.resultJson.isEmpty()) {
            o.put("result", new JSONObject(st.resultJson));
        }
        return o;
    }

    private JSONObject formJson(St st) throws Exception {
        JSONObject f = new JSONObject();
        f.put("host", st.host);
        f.put("sshPort", st.sshPort);
        f.put("sshUser", st.sshUser);
        // 密码不回传 JS（C-11）：只告诉页面是否已保存，留空沿用/重填。
        f.put("hasSshPassword", !st.sshPassword.isEmpty());
        f.put("sshPubKey", st.sshPubKey);
        f.put("closeSshPw", st.closeSshPassword);
        f.put("nodeName", st.nodeName);
        f.put("nodePort", st.nodePort);
        // 旧状态里的默认/弱 subId 不回填给页面继续用，换随机令牌（C-08）；
        // 部署进行中则保持原值，避免与服务器上已建客户端不一致。
        String subId = st.subId;
        if (!isStrongSubId(subId)
                && !"launching".equals(st.phase) && !"running".equals(st.phase)) {
            subId = generateSubId();
        }
        f.put("subId", subId);
        f.put("adminUser", st.adminUser);
        f.put("hasAdminPass", !st.adminPass.isEmpty());
        f.put("quotaGb", st.quotaGb);
        f.put("expireDate", st.expireDate);
        f.put("protocols", st.protocols);
        f.put("engine", st.engine);
        String forms = scrubFormsJson(st.formsJson);
        if (!forms.isEmpty()) {
            try {
                JSONObject formsObj = new JSONObject(forms);
                // forms 里的弱 subId 同样换随机，避免切引擎带回 node1。
                java.util.Iterator<String> keys = formsObj.keys();
                while (keys.hasNext()) {
                    JSONObject one = formsObj.optJSONObject(keys.next());
                    if (one != null && !isStrongSubId(one.optString("subId", ""))) {
                        one.put("subId", generateSubId());
                    }
                }
                f.put("forms", formsObj);
            } catch (Exception ignored) {
            }
        }
        return f;
    }

    /** 开短连接取一轮快照并解析；成功取到（哪怕部署未完）返回 true，网络失败返回 false。 */
    private boolean snapshotFromRemote(St st) {
        Session session = null;
        try {
            session = openSessionChecked(st);
            String dir = st.dir();
            // 日志限读尾部 256KB（C-24）：NF_RESULT 在末尾，tail 不丢结果行。
            String snap = execOrThrow(session,
                    "echo ---LOG---; tail -c 262144 " + dir + "/run.log 2>/dev/null; "
                            + "echo ---DONE---; cat " + dir + "/done 2>/dev/null; "
                            + "echo ---RUN---; pgrep -f '[n]odeforge/" + st.runId + "/run.sh' > /dev/null && echo yes || echo no",
                    null, 15_000);
            parseSnapshot(st, snap);
            saveState(st);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (session != null) {
                disconnectQuietly(session);
            }
        }
    }

    private void parseSnapshot(St st, String snap) {
        String log = section(snap, "---LOG---", "---DONE---");
        String doneText = section(snap, "---DONE---", "---RUN---").trim();
        String runText = section(snap, "---RUN---", null).trim();
        if (log != null) {
            st.lastLog = log;
        }
        String resultJson = null;
        String errorLine = null;
        for (String line : st.lastLog.split("\n")) {
            if (line.startsWith("NF_RESULT ")) {
                resultJson = line.substring("NF_RESULT ".length()).trim();
            } else if (line.startsWith("NF_ERROR:")) {
                errorLine = line.substring("NF_ERROR:".length()).trim();
            }
        }
        boolean alive = "yes".equals(runText);
        if (!doneText.isEmpty()) {
            int exit = -1;
            try {
                exit = Integer.parseInt(doneText.split("\\s+")[0]);
            } catch (Exception ignored) {
            }
            if (exit == 0 && resultJson != null) {
                st.phase = "done";
                st.error = "";
                st.resultJson = resultJson;
                // 表单端口自校正：服务端沿用已有入站端口时，把结果端口回填表单，
                // 免得历史误填的端口（如 8451）被存下来反复带进下次部署。
                try {
                    int np = new JSONObject(resultJson).optInt("nodePort", 0);
                    if (np > 0) {
                        st.nodePort = np;
                    }
                } catch (Exception ignored) {
                }
            } else {
                st.phase = "failed";
                st.error = errorLine != null ? errorLine
                        : "远端脚本异常退出（exit=" + exit + "），细节看日志末尾";
            }
            scrubPassword(st);
        } else if (!alive && "running".equals(st.phase)) {
            st.phase = "failed";
            st.error = errorLine != null ? errorLine
                    : "部署进程意外结束（未生成结果），细节看日志末尾";
            scrubPassword(st);
        } else if (alive && "launching".equals(st.phase)) {
            st.phase = "running";
        }
    }

    private void scrubPassword(St st) {
        st.sshPassword = "";
    }

    private static String section(String text, String startMark, String endMark) {
        int s = text.indexOf(startMark);
        if (s < 0) return "";
        s += startMark.length();
        if (s < text.length() && text.charAt(s) == '\n') s++;
        int e = endMark == null ? text.length() : text.indexOf(endMark, s);
        if (e < 0) e = text.length();
        return text.substring(s, e);
    }

    // ── SSH 基础 ───────────────────────────────────────────────

    // ── 部署钥匙：插件自带 SSH 钥匙，连接优先用钥、密码兜底 ──────
    // 钥匙只存本插件的加密存储（AndroidKeyStore AES-256-GCM，与 sshtty 同款）；
    // 生成的钥无口令，导入的钥可带口令（口令同存加密区）；state.json 不落钥。

    private static final String KEY_ALIAS = "nodeforge.store.v1";

    private File keyStoreFile() {
        File dir = new File(appContext.getFilesDir(), "nodeforge-data");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, "key.json.enc");
    }

    private SecretKey nfStoreKey() throws Exception {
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

    private synchronized JSONObject loadKeyJson() {
        try {
            File f = keyStoreFile();
            if (!f.isFile() || f.length() > 256 * 1024) {
                return new JSONObject();
            }
            byte[] all;
            try (InputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 256 * 1024) return new JSONObject();
                }
                all = bos.toByteArray();
            }
            JSONObject env = new JSONObject(new String(all, StandardCharsets.UTF_8));
            byte[] iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP);
            byte[] ct = Base64.decode(env.getString("ct"), Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, nfStoreKey(), new GCMParameterSpec(128, iv));
            return new JSONObject(new String(c.doFinal(ct), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private synchronized void saveKeyJson(JSONObject k) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, nfStoreKey());
        byte[] ct = c.doFinal(k.toString().getBytes(StandardCharsets.UTF_8));
        JSONObject env = new JSONObject()
                .put("iv", Base64.encodeToString(c.getIV(), Base64.NO_WRAP))
                .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP));
        File target = keyStoreFile();
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(env.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new Exception("保存部署钥匙失败（rename）");
        }
    }

    private static String publicKeyLine(KeyPair kp) {
        byte[] blob = kp.getPublicKeyBlob();
        int n = ((blob[0] & 0xff) << 24) | ((blob[1] & 0xff) << 16)
                | ((blob[2] & 0xff) << 8) | (blob[3] & 0xff);
        String type = new String(blob, 4, n, StandardCharsets.UTF_8);
        return type + " " + Base64.encodeToString(blob, Base64.NO_WRAP) + " nodeforge";
    }

    private String publicKeyOf(String pem, String pass) throws Exception {
        JSch j = new JSch();
        KeyPair kp = null;
        try {
            kp = KeyPair.load(j, pem.getBytes(StandardCharsets.UTF_8), null);
            if (kp == null) throw new Exception("私钥无法解析");
            if (kp.isEncrypted()) {
                if (pass == null || pass.isEmpty()
                        || !kp.decrypt(pass.getBytes(StandardCharsets.UTF_8))) {
                    throw new Exception("私钥口令不正确或未填写");
                }
            }
            return publicKeyLine(kp);
        } finally {
            if (kp != null) kp.dispose();
        }
    }

    private JSONObject keyStateJson() throws Exception {
        JSONObject k = loadKeyJson();
        String pem = k.optString("privateKey", "");
        JSONObject r = new JSONObject().put("hasKey", !pem.trim().isEmpty());
        if (!pem.trim().isEmpty()) {
            r.put("publicKey", publicKeyOf(pem, k.optString("keyPassphrase", "")));
        }
        return r;
    }

    private JSONObject doGenDeployKey() throws Exception {
        JSch j = new JSch();
        KeyPair kp = null;
        try {
            try {
                kp = KeyPair.genKeyPair(j, KeyPair.ED25519);
            } catch (Exception e) {
                kp = KeyPair.genKeyPair(j, KeyPair.RSA, 2048);
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            kp.writePrivateKey(baos);
            saveKeyJson(new JSONObject()
                    .put("privateKey", baos.toString("UTF-8"))
                    .put("keyPassphrase", ""));
            return keyStateJson();
        } finally {
            if (kp != null) kp.dispose();
        }
    }

    private JSONObject doImportDeployKey(JSONObject opts) throws Exception {
        String pem = opts.optString("privateKey", "").trim();
        String pass = opts.optString("keyPassphrase", "");
        if (pem.isEmpty()) {
            throw new Exception("先粘贴私钥文本");
        }
        if (pem.length() > 64 * 1024 || pass.length() > 512) {
            throw new Exception("私钥文本过长");
        }
        // 先验证能解析（口令不对当场报），再落盘。
        publicKeyOf(pem, pass);
        saveKeyJson(new JSONObject().put("privateKey", pem).put("keyPassphrase", pass));
        return keyStateJson();
    }

    private JSONObject doDeleteDeployKey() throws Exception {
        saveKeyJson(new JSONObject());
        return keyStateJson();
    }

    /** 有部署钥匙先挂 identity（JSch 先试 publickey 后 password），密码兜底。 */
    private void applyAuth(JSch jsch, Session session, St st) throws Exception {
        JSONObject k = loadKeyJson();
        String pem = k.optString("privateKey", "");
        if (!pem.trim().isEmpty()) {
            String pass = k.optString("keyPassphrase", "");
            byte[] passBytes = pass.isEmpty() ? null : pass.getBytes(StandardCharsets.UTF_8);
            jsch.addIdentity("nodeforge-" + UUID.randomUUID().toString(),
                    pem.getBytes(StandardCharsets.UTF_8), null, passBytes);
        }
        if (st.sshPassword != null && !st.sshPassword.isEmpty()) {
            session.setPassword(st.sshPassword);
        }
    }

    private static String sha256Fp(byte[] keyBlob) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(keyBlob);
        return "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP).replace("=", "");
    }

    /**
     * TOFU 主机密钥校验（C-05，学 sshtty）：JSch 在密钥交换后、发认证包之前
     * 调 check()。有记录时比对完整公钥 blob，不一致返回 CHANGED，JSch 立即
     * 断开，root 密码/部署钥匙根本不会发给冒充服务器。首次连接记录完整公钥
     * + SHA256 指纹并落盘，落盘失败同样 fail-closed。
     */
    private final class NfTofu implements HostKeyRepository {
        private final St st;
        volatile String mismatchKnown;
        volatile String mismatchActual;
        volatile String storeError;

        NfTofu(St st) {
            this.st = st;
        }

        @Override
        public int check(String host, byte[] key) {
            try {
                String actualKey = Base64.encodeToString(key, Base64.NO_WRAP);
                String actualFp = sha256Fp(key);
                if (st.hostKey == null || st.hostKey.isEmpty()) {
                    st.hostKey = actualKey;
                    st.hostKeyFp = actualFp;
                    saveState(st);
                    // 回读确认真的落盘了，否则下次又是「首次」静默放行。
                    St back = loadState();
                    if (!actualKey.equals(back.hostKey)) {
                        storeError = "主机指纹记录落盘失败，已停手";
                        return CHANGED;
                    }
                    return OK;
                }
                if (st.hostKey.equals(actualKey)) {
                    st.hostKeyFp = actualFp;
                    return OK;
                }
                mismatchKnown = st.hostKeyFp;
                mismatchActual = actualFp;
                PENDING_HOSTKEY.put(st.host + ":" + st.sshPort,
                        actualFp + "|" + System.currentTimeMillis());
                return CHANGED;
            } catch (Exception e) {
                storeError = "主机指纹校验失败：" + e.getMessage();
                return CHANGED;
            }
        }

        @Override
        public void add(HostKey hostkey, UserInfo ui) {
            // check() 里已记录并落盘，这里不再重复。
        }

        @Override
        public void remove(String host, String type) {
        }

        @Override
        public void remove(String host, String type, byte[] key) {
        }

        @Override
        public String getKnownHostsRepositoryID() {
            return "nodeforge-tofu";
        }

        @Override
        public HostKey[] getHostKey() {
            return new HostKey[0];
        }

        @Override
        public HostKey[] getHostKey(String host, String type) {
            return new HostKey[0];
        }
    }

    /** 连接并在认证前做 TOFU 指纹比对（C-05）。 */
    private Session openSessionChecked(St st) throws Exception {
        JSch jsch = new JSch();
        Session session = jsch.getSession(st.sshUser, st.host, st.sshPort);
        applyAuth(jsch, session, st);
        session.setConfig("StrictHostKeyChecking", "no");
        NfTofu tofu = new NfTofu(st);
        session.setHostKeyRepository(tofu);
        session.setTimeout(20_000);
        session.setServerAliveInterval(10_000);
        session.setServerAliveCountMax(3);
        try {
            session.connect(15_000);
        } catch (Exception e) {
            disconnectQuietly(session);
            if (tofu.mismatchActual != null) {
                throw new IllegalStateException(
                        "服务器主机指纹与首次记录不一致，已在认证前断开（密码未发送）。记录 "
                                + tofu.mismatchKnown + "，当前 " + tofu.mismatchActual
                                + "。确认服务器确实重装/换过密钥后，在页面确认信任新指纹再部署");
            }
            if (tofu.storeError != null) {
                throw new IllegalStateException(tofu.storeError);
            }
            throw e;
        }
        return session;
    }

    /** JSch 的 disconnect 内部可能无界阻塞，丢到守护线程里不等它。 */
    private static void disconnectQuietly(Session session) {
        Thread t = new Thread(session::disconnect, "nodeforge-disconnect");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 执行一条命令，可选 stdin 载荷（写完即 EOF），返回 stdout+stderr 合文，带硬超时。
     * 流必须在 connect 之前设置（JSch 标准姿势）：connect 后再取流会丢开头输出，
     * stderr 尤其容易整段丢失。
     */
    private String execOrThrow(Session session, String command, byte[] stdinBytes, int timeoutMs)
            throws Exception {
        ChannelExec channel = (ChannelExec) session.openChannel("exec");
        channel.setCommand(command);
        channel.setInputStream(new ByteArrayInputStream(
                stdinBytes == null ? new byte[0] : stdinBytes));
        // 输出上限 1MB（C-24）：远端高速输出不把内存撑爆，超限部分丢弃。
        ByteArrayOutputStream out = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                int room = 1024 * 1024 - size();
                if (room > 0) {
                    super.write(b, off, Math.min(len, room));
                }
            }

            @Override
            public synchronized void write(int b) {
                if (size() < 1024 * 1024) {
                    super.write(b);
                }
            }
        };
        channel.setOutputStream(out);
        channel.setErrStream(out);
        channel.connect(10_000);
        try {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!channel.isClosed()) {
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException("远端命令超时：" + command);
                }
                Thread.sleep(100);
            }
            // 关闭后再等一拍，确保泵线程把尾部输出刷完。
            Thread.sleep(60);
            int exit = channel.getExitStatus();
            String text = out.toString("UTF-8");
            if (exit != 0) {
                throw new IllegalStateException(
                        "远端命令失败（exit=" + exit + "）：" + command + " → " + text.trim());
            }
            return text;
        } finally {
            channel.disconnect();
        }
    }

    /** 展示打码：IPv4 只留首尾段（216.*.*.4），域名留首尾标签。 */
    private static String maskHost(String h) {
        if (h == null || h.isEmpty()) return "***";
        String[] p = h.split("\\.");
        if (p.length == 4) {
            boolean num = true;
            for (String s : p) {
                if (!s.matches("\\d+")) { num = false; break; }
            }
            if (num) return p[0] + ".*.*." + p[3];
        }
        if (p.length >= 2) return p[0] + ".***." + p[p.length - 1];
        return "***";
    }

    /** shell 单引号安全引用（密码可含任意字符）。 */
    private static String shq(String v) {
        return "'" + v.replace("'", "'\\''") + "'";
    }

    @Override
    public void release() {
        // 状态全在落盘 state.json，页面销毁不清；执行器为守护线程，随类加载器回收。
    }
}
