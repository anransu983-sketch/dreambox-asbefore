package com.suanran.pack.sshtty;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import com.jcraft.jsch.ChannelShell;
import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.HostKeyRepository;
import com.jcraft.jsch.JSchException;
import com.jcraft.jsch.UserInfo;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.KeyPair;
import com.jcraft.jsch.Session;
import com.suanran.dreambox.core.pack.PackBridgeDispatcher;
import com.suanran.dreambox.core.pack.PackCallback;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

import kotlin.Unit;
import kotlin.jvm.functions.Function3;

/**
 * VPS 终端功能包入口：JuiceSSH 式 SSH 终端。
 * - 服务器列表落盘加密保存（AES-256-GCM，密钥在 AndroidKeyStore），
 *   存 filesDir/sshtty-data/（功能包卸载不误删），密码永不回传网页、列表只给安全视图。
 * - 迁移备份（v11）：AndroidKeyStore 主密钥不进任何文件备份、卸载重装/换机即失，
 *   故另给一条可迁移路：用户口令经 PBKDF2 派生密钥、AES-GCM 加密导出全部条目
 *   （含密码/私钥/主机指纹）为一段文本，新机粘贴+口令导入即恢复（合并去重）。
 * - 本机存档自愈（v12）：旧存档解不开时隔离改名保留并从空存档起步（loadStore），
 *   避免一处坏档把列表/保存/导入全堵死；恢复走迁移包导入或重新添加。
 * - 连接走 JSch shell 通道 + PTY（xterm-256color），输出经宿主 emit 实时推给网页的
 *   xterm.js；输入/改尺寸走桥方法。主机指纹 TOFU：首次记录、之后比对、不一致断开报错。
 * - 迁移包导出改文件（v22）：导出同时把同一份加密 JSON 写成文件存进系统
 *   Download 目录（MediaStore，免权限；低版本退回应用外部目录），换机/跨 App
 *   导入直接选文件，不再靠整段复制粘贴（长文本易截断导致解密失败）。文本
 *   仍随结果返回作兜底；写文件失败不吞导出，结果里带 fileError 明示。
 * - 低危收尾（v18）：迁移包导出 PBKDF2 迭代升到 60 万；导入覆盖本机已有条目/
 *   指纹时计数并在结果里明示，不再静默回滚；构建脚本给两个依赖 jar 钉了 sha256。
 * - 指纹前置校验＋存档原子写（v17）：TOFU 比对改走 JSch HostKeyRepository，在密钥
 *   交换阶段、认证之前完成（此前是认证后才比对，冒充服务器能先收走密码）；一键
 *   测速/调优的 exec 通道同样受检。saveStore 改临时文件＋rename 原子写，避免写一半
 *   坏档；readLoop 只收拾自己那条会话，旧读线程不再误杀重连后的新会话。
 * - 同时只保留一个会话（v1）；release()/disconnect 即断开。
 */
public class SshTermPackEntry implements PackBridgeDispatcher {

    private static final String PLUGIN = "SshTerm";
    private static final String KEY_ALIAS = "sshtty.store.v1";
    private static final String PORTABLE_MAGIC = "SSHTTY-BACKUP";
    private static final int PORTABLE_ITER = 600000; // v18：导出迭代 12 万→60 万（现行口径）；旧包 12 万仍可导入（见导入下限）
    /** 本机存档解不开被隔离时，被改名的文件名（进程内提示用，保存成功后清）。 */
    private static volatile String storeIsolatedName;

    private static Context appContext;
    private Function3<? super String, ? super String, ? super String, Unit> emitFn;

    // 有界线程池（C-24）：桥调用可被页面脚本刷，cached 池会无界开线程。
    private final ExecutorService io = new ThreadPoolExecutor(
            2, 6, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "sshtty-io");
                t.setDaemon(true);
                return t;
            });

    /** 指纹不一致待确认：host:port -> "SHA256指纹|时间戳"（两步确认）。 */
    private static final Map<String, String> PENDING_HOSTKEY = new ConcurrentHashMap<>();

    private void submitIo(Runnable task, PackCallback callback) {
        try {
            io.execute(task);
        } catch (RejectedExecutionException e) {
            callback.onResult(false, null, "请求太频繁，请稍后再试");
        }
    }

    // ── 会话状态 ─────────────────────────────────────────────
    private volatile Session session;
    private volatile ChannelShell channel;
    private volatile OutputStream chanOut;
    private volatile boolean alive = false;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
    private Thread flusher;

    @Override
    public void init(Context context, Function3<? super String, ? super String, ? super String, Unit> emit) {
        appContext = context.getApplicationContext();
        emitFn = emit;
    }

    @Override
    public void release() {
        disconnectInternal();
    }

    @Override
    public boolean dispatch(String pluginId, String method, String optionsJson, PackCallback callback) {
        if (!PLUGIN.equals(pluginId)) {
            return false;
        }
        final JSONObject opts;
        try {
            opts = new JSONObject(optionsJson == null ? "{}" : optionsJson);
        } catch (Exception e) {
            callback.onResult(false, null, "参数解析失败");
            return true;
        }
        switch (method == null ? "" : method) {
            case "listServers":
                submitIo(() -> {
                    try {
                        callback.onResult(true, resultWithServers(loadStore()).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "读取保存的服务器失败：" + msg(e));
                    }
                }, callback);
                return true;
            case "saveServer":
                submitIo(() -> {
                    try {
                        JSONObject store = loadStore();
                        upsertServer(store, opts);
                        saveStore(store);
                        callback.onResult(true, resultWithServers(store).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "保存失败：" + msg(e));
                    }
                }, callback);
                return true;
            case "genKeyPair":
                submitIo(() -> {
                    try {
                        callback.onResult(true, doGenKeyPair().toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "生成密钥失败：" + msg(e));
                    }
                }, callback);
                return true;
            case "getPublicKey":
                submitIo(() -> {
                    try {
                        callback.onResult(true, doGetPublicKey(opts).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "读取公钥失败：" + msg(e));
                    }
                }, callback);
                return true;
            case "deleteServer":
                submitIo(() -> {
                    try {
                        JSONObject store = loadStore();
                        removeServer(store, opts.optString("id", ""));
                        saveStore(store);
                        callback.onResult(true, resultWithServers(store).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "删除失败：" + msg(e));
                    }
                }, callback);
                return true;
            case "exportBackup":
                submitIo(() -> {
                    try {
                        callback.onResult(true, doExportBackup(opts).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "导出迁移包失败：" + msg(e));
                    }
                }, callback);
                return true;
            case "importBackup":
                submitIo(() -> {
                    try {
                        callback.onResult(true, doImportBackup(opts).toString(), null);
                    } catch (Exception e) {
                        callback.onResult(false, null, "导入迁移包失败：" + msg(e));
                    }
                }, callback);
                return true;
            case "connect":
                submitIo(() -> doConnect(opts, callback), callback);
                return true;
            case "termInput":
                writeInput(opts.optString("d", ""));
                callback.onResult(true, "{}", null);
                return true;
            case "termResize":
                resize(opts.optInt("cols", 80), opts.optInt("rows", 24));
                callback.onResult(true, "{}", null);
                return true;
            case "disconnect":
                disconnectInternal();
                callback.onResult(true, "{}", null);
                return true;
            case "tqStart":
                submitIo(() -> doTqStart(opts, callback), callback);
                return true;
            case "tqState":
                submitIo(() -> doTqState(opts, callback), callback);
                return true;
            case "ecsStart":
                submitIo(() -> doEcsStart(opts, callback), callback);
                return true;
            case "ecsState":
                submitIo(() -> doEcsState(opts, callback), callback);
                return true;
            case "ipqStart":
                submitIo(() -> doIpqStart(opts, callback), callback);
                return true;
            case "ipqState":
                submitIo(() -> doIpqState(opts, callback), callback);
                return true;
            case "nqStart":
                submitIo(() -> doNqStart(opts, callback), callback);
                return true;
            case "nqState":
                submitIo(() -> doNqState(opts, callback), callback);
                return true;
            case "cfStart":
                submitIo(() -> doCfStart(opts, callback), callback);
                return true;
            case "cfState":
                submitIo(() -> doCfState(opts, callback), callback);
                return true;
            case "importSubscription":
                submitIo(() -> importSubscription(opts, callback), callback);
                return true;
            case "tuneStart":
                submitIo(() -> doTuneStart(opts, callback), callback);
                return true;
            case "tuneState":
                submitIo(() -> doTuneState(opts, callback), callback);
                return true;
            case "tuneRollback":
                submitIo(() -> doTuneRollback(opts, callback), callback);
                return true;
            default:
                return false;
        }
    }

    // ── 加密存储 ─────────────────────────────────────────────

    private File storeFile() {
        File dir = new File(appContext.getFilesDir(), "sshtty-data");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return new File(dir, "store.json.enc");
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

    private static JSONObject emptyStore() throws Exception {
        return new JSONObject().put("servers", new JSONArray()).put("hostKeys", new JSONObject());
    }

    private synchronized JSONObject loadStore() throws Exception {
        File f = storeFile();
        if (!f.exists()) {
            return emptyStore();
        }
        if (f.length() > 8L * 1024 * 1024) {
            throw new Exception("存档文件异常过大，已拒绝读取");
        }
        byte[] all;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > 8 * 1024 * 1024) {
                    throw new Exception("存档文件异常过大，已拒绝读取");
                }
            }
            all = bos.toByteArray();
        }
        // 读文件本身失败（IO）直接抛给上层报错：好档不能因一次读抖动
        // 就被当成坏档隔离清空。
        try {
            JSONObject env = new JSONObject(new String(all, StandardCharsets.UTF_8));
            byte[] iv = Base64.decode(env.getString("iv"), Base64.NO_WRAP);
            byte[] ct = Base64.decode(env.getString("ct"), Base64.NO_WRAP);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, storeKey(), new GCMParameterSpec(128, iv));
            String plain = new String(c.doFinal(ct), StandardCharsets.UTF_8);
            JSONObject store = new JSONObject(plain);
            if (!store.has("servers")) store.put("servers", new JSONArray());
            if (!store.has("hostKeys")) store.put("hostKeys", new JSONObject());
            return store;
        } catch (Exception e) {
            // v12 自愈：系统密钥已换/丢失时旧存档永远解不开（AEADBadTag），此前会把
            // 列表、保存、迁移导入全部堵死。改为隔离旧档（改名保留、不删）并从空
            // 存档起步，让导入迁移包/重新添加成为可行的恢复路。
            File q = new File(f.getParentFile(),
                    "store.json.enc.undecryptable-" + System.currentTimeMillis());
            boolean moved = f.renameTo(q);
            if (!moved) {
                try (InputStream in = new FileInputStream(f);
                     FileOutputStream out = new FileOutputStream(q)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                    out.flush();
                    out.getFD().sync();
                    // 拷贝须逐字节完整才算隔离成功，之后才删原件
                    moved = q.length() == f.length();
                    if (moved) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                } catch (Exception ignored) {
                }
            }
            if (!moved) {
                // 隔离失败绝不返回空存档：一旦后续保存，原档会被新空档原子
                // 覆盖、唯一密文永久丢失。宁可整条链报错停住，也不碰原文件。
                throw new Exception("存档损坏且隔离失败，已停止加载以保护原数据");
            }
            storeIsolatedName = q.getName();
            return emptyStore();
        }
    }

    private synchronized void saveStore(JSONObject store) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, storeKey());
        byte[] ct = c.doFinal(store.toString().getBytes(StandardCharsets.UTF_8));
        JSONObject env = new JSONObject()
                .put("iv", Base64.encodeToString(c.getIV(), Base64.NO_WRAP))
                .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP));
        File f = storeFile();
        // 原子写：先写同目录临时文件、fsync，再 rename 覆盖。原地截断写一旦
        // 进程被杀/磁盘满就是半截坏档（自愈只能隔离、数据靠迁移包往回捞）。
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(env.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) {
            try (InputStream in = new FileInputStream(tmp);
                 OutputStream out = new FileOutputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
        storeIsolatedName = null;
    }

    // ── 迁移备份（口令加密，不依赖 AndroidKeyStore，换机/卸载重装可恢复） ──

    private SecretKey derivePortableKey(String pw, byte[] salt, int iter) throws Exception {
        SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
        PBEKeySpec spec = new PBEKeySpec(pw.toCharArray(), salt, iter, 256);
        return new SecretKeySpec(f.generateSecret(spec).getEncoded(), "AES");
    }

    private JSONObject doExportBackup(JSONObject opts) throws Exception {
        String pw = opts.optString("password", "");
        // 导出 blob 可离线爆破，口令下限提到 12 位（C-16 包侧加固）。
        if (pw.length() < 12) throw new Exception("备份口令至少 12 位");
        JSONObject store = loadStore();
        JSONArray arr = store.optJSONArray("servers");
        if (arr == null || arr.length() == 0) throw new Exception("还没有保存的服务器，先添加再导出");
        SecureRandom rnd = new SecureRandom();
        byte[] salt = new byte[16];
        rnd.nextBytes(salt);
        byte[] iv = new byte[12];
        rnd.nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, derivePortableKey(pw, salt, PORTABLE_ITER), new GCMParameterSpec(128, iv));
        byte[] ct = c.doFinal(store.toString().getBytes(StandardCharsets.UTF_8));
        JSONObject blob = new JSONObject()
                .put("magic", PORTABLE_MAGIC)
                .put("v", 1)
                .put("kdf", "PBKDF2WithHmacSHA256")
                .put("iter", PORTABLE_ITER)
                .put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
                .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
                .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP));
        String blobText = blob.toString();
        JSONObject result = new JSONObject().put("blob", blobText).put("count", arr.length());
        // v22：同一份加密 JSON 落成文件存 Download，导入侧选文件即可，
        // 不再靠整段复制粘贴（长文本截断/漏字符会直接解密失败）。
        // 文件名由原生按时间生成、不接受页面传入，无路径穿越面。
        // 写失败不让整次导出作废：文本兜底仍在，fileError 明示原因。
        String fileName = "dreambox-sshtty-backup-"
                + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date())
                + ".json";
        try {
            result.put("path", saveBackupFile(fileName, blobText.getBytes(StandardCharsets.UTF_8)));
            result.put("fileName", fileName);
        } catch (Exception e) {
            result.put("fileError", msg(e));
        }
        return result;
    }

    /** 把迁移包文件写进系统 Download（API 29+ MediaStore 免权限，低版本退回应用外部目录）。 */
    private String saveBackupFile(String name, byte[] bytes) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = appContext.getContentResolver();
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, "application/json");
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new IllegalStateException("系统拒绝创建下载文件");
            try (OutputStream out = cr.openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("无法打开下载文件");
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
            return "Download/" + name;
        }
        File dir = new File(appContext.getExternalFilesDir(null), "Download");
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("无法创建保存目录");
        File f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(bytes);
        }
        return f.getAbsolutePath();
    }

    private JSONObject doImportBackup(JSONObject opts) throws Exception {
        String pw = opts.optString("password", "");
        if (pw.length() == 0) throw new Exception("请输入备份口令");
        String text = opts.optString("blob", "").trim();
        if (text.length() == 0) throw new Exception("请先粘贴迁移包");
        if (text.length() > 4 * 1024 * 1024) throw new Exception("迁移包过大，已拒绝导入");
        JSONObject blob;
        try {
            blob = new JSONObject(text);
        } catch (Exception e) {
            throw new Exception("迁移包格式不对：请粘贴完整的导出内容");
        }
        if (!PORTABLE_MAGIC.equals(blob.optString("magic", "")) || blob.optInt("v", 0) != 1) {
            throw new Exception("这不是 sshtty 的迁移包");
        }
        int iter = blob.optInt("iter", PORTABLE_ITER);
        if (iter < 100000 || iter > 1000000) throw new Exception("迁移包参数异常");
        // salt/iv/密文大小上限（C-31）：构造包不能靠超大字段耗内存/CPU。
        if (blob.optString("salt", "").length() > 128
                || blob.optString("iv", "").length() > 128
                || blob.optString("ct", "").length() > 4 * 1024 * 1024) {
            throw new Exception("迁移包参数异常");
        }
        byte[] salt = Base64.decode(blob.optString("salt", ""), Base64.DEFAULT);
        byte[] iv = Base64.decode(blob.optString("iv", ""), Base64.DEFAULT);
        byte[] ct = Base64.decode(blob.optString("ct", ""), Base64.DEFAULT);
        if (salt.length < 16 || salt.length > 64
                || iv.length < 12 || iv.length > 32
                || ct.length == 0 || ct.length > 3 * 1024 * 1024) {
            throw new Exception("迁移包参数异常");
        }
        byte[] plain;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, derivePortableKey(pw, salt, iter), new GCMParameterSpec(128, iv));
            plain = c.doFinal(ct);
        } catch (Exception e) {
            throw new Exception("备份口令错误，或迁移包已损坏");
        }
        JSONObject imported;
        try {
            imported = new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new Exception("迁移包内容损坏");
        }
        JSONArray impArr = imported.optJSONArray("servers");
        if (impArr == null) throw new Exception("迁移包里没有服务器数据");
        if (impArr.length() > 500) throw new Exception("迁移包服务器条数过多，已拒绝导入");
        JSONObject impKeysCheck = imported.optJSONObject("hostKeys");
        if (impKeysCheck != null && impKeysCheck.length() > 1000) {
            throw new Exception("迁移包主机指纹条数过多，已拒绝导入");
        }
        for (int i = 0; i < impArr.length(); i++) {
            JSONObject s = impArr.optJSONObject(i);
            if (s == null) continue;
            if (s.optString("host", "").length() > 255
                    || s.optString("name", "").length() > 256
                    || s.optString("user", "").length() > 128
                    || s.optString("password", "").length() > 1024
                    || s.optString("privateKey", "").length() > 64 * 1024
                    || s.optString("keyPassphrase", "").length() > 1024) {
                throw new Exception("迁移包条目字段过长，已拒绝导入");
            }
        }

        JSONObject cur = loadStore();
        JSONArray curArr = cur.optJSONArray("servers");
        if (curArr == null) {
            curArr = new JSONArray();
            cur.put("servers", curArr);
        }
        Map<String, Integer> byId = new HashMap<>();
        Map<String, Integer> byEndpoint = new HashMap<>();
        for (int i = 0; i < curArr.length(); i++) {
            JSONObject s = curArr.optJSONObject(i);
            if (s == null) continue;
            if (s.optString("id", "").length() > 0) byId.put(s.optString("id"), i);
            byEndpoint.put(endpointKey(s), i);
        }
        int importedCount = 0;
        int replacedCount = 0;
        final int sizeBefore = curArr.length();
        for (int i = 0; i < impArr.length(); i++) {
            JSONObject s = impArr.optJSONObject(i);
            if (s == null || s.optString("host", "").trim().length() == 0) continue;
            if (s.optString("id", "").length() == 0) s.put("id", UUID.randomUUID().toString());
            Integer idx = byId.get(s.optString("id"));
            if (idx == null) idx = byEndpoint.get(endpointKey(s));
            if (idx != null) {
                // 覆盖本机已有条目要计数并在结果里提示，不再静默回滚新凭据
                if (idx < sizeBefore) replacedCount++;
                curArr.put(idx, s);
            } else {
                idx = curArr.length();
                curArr.put(s);
            }
            byId.put(s.optString("id"), idx);
            byEndpoint.put(endpointKey(s), idx);
            importedCount++;
        }
        JSONObject impKeys = imported.optJSONObject("hostKeys");
        if (impKeys != null) {
            JSONObject curKeys = cur.optJSONObject("hostKeys");
            if (curKeys == null) {
                curKeys = new JSONObject();
                cur.put("hostKeys", curKeys);
            }
            JSONArray names = impKeys.names();
            int keysReplaced = 0;
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String k = names.optString(i);
                    Object oldV = curKeys.opt(k);
                    Object newV = impKeys.opt(k);
                    if (oldV != null && newV != null && !String.valueOf(oldV).equals(String.valueOf(newV))) {
                        keysReplaced++;
                    }
                    curKeys.put(k, newV);
                }
            }
            cur.put("__keysReplaced", keysReplaced);
        }
        int keysReplaced = cur.optInt("__keysReplaced", 0);
        cur.remove("__keysReplaced");
        saveStore(cur);
        JSONObject out = resultWithServers(cur);
        out.put("imported", importedCount);
        out.put("replaced", replacedCount);
        out.put("keysReplaced", keysReplaced);
        out.put("total", curArr.length());
        return out;
    }

    private static String endpointKey(JSONObject s) {
        return s.optString("host", "") + "|" + s.optInt("port", 22) + "|" + s.optString("user", "");
    }

    private JSONObject resultWithServers(JSONObject store) throws Exception {
        JSONArray arr = store.optJSONArray("servers");
        JSONArray safe = new JSONArray();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                safe.put(new JSONObject()
                        .put("id", s.optString("id"))
                        .put("name", s.optString("name"))
                        .put("host", s.optString("host"))
                        .put("port", s.optInt("port", 22))
                        .put("user", s.optString("user"))
                        .put("bw", s.optInt("bw", 1000))
                        .put("hasPassword", s.optString("password").length() > 0)
                        .put("hasKey", s.optString("privateKey").length() > 0)
                        .put("authMode", s.optString("authMode", "password")));
            }
        }
        JSONObject out = new JSONObject().put("servers", safe);
        if (storeIsolatedName != null) {
            out.put("storeNotice", "本机旧存档因系统密钥变更已无法解密，已隔离保留（" + storeIsolatedName
                    + "）。服务器和私钥请用迁移包导入恢复，或重新添加。");
        }
        return out;
    }

    private void upsertServer(JSONObject store, JSONObject o) throws Exception {
        JSONArray arr = store.optJSONArray("servers");
        if (arr == null) {
            arr = new JSONArray();
            store.put("servers", arr);
        }
        String id = o.optString("id", "");
        JSONObject target = null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s != null && id.length() > 0 && id.equals(s.optString("id"))) {
                target = s;
                break;
            }
        }
        if (target == null) {
            target = new JSONObject().put("id", UUID.randomUUID().toString());
            arr.put(target);
        }
        String host = o.optString("host", "").trim();
        if (host.length() == 0) throw new Exception("IP/域名不能为空");
        target.put("host", host);
        target.put("name", o.optString("name", "").trim());
        target.put("port", o.optInt("port", 22));
        target.put("user", o.optString("user", "root").trim());
        int bw = o.optInt("bw", 0);
        if (bw > 0) target.put("bw", bw);
        else if (!target.has("bw")) target.put("bw", 1000);
        String pw = o.optString("password", "");
        if (pw.length() > 0) {
            target.put("password", pw);
        } else if (!target.has("password")) {
            target.put("password", "");
        }
        String mode = o.optString("authMode", "");
        if (mode.length() > 0) {
            target.put("authMode", mode);
        } else if (!target.has("authMode")) {
            target.put("authMode", "password");
        }
        if (o.optBoolean("clearKey", false)) {
            target.put("privateKey", "");
            target.put("keyPassphrase", "");
        }
        String newKey = o.optString("privateKey", "");
        if (newKey.length() > 64 * 1024) throw new Exception("私钥文本过长");
        // 生成钥匙挂载：私钥从未离开 native，凭 generatedKeyId 从加密暂存取。
        String genId = o.optString("generatedKeyId", "");
        if (newKey.length() == 0 && genId.length() > 0) {
            JSONObject pending = store.optJSONObject("pendingKeys");
            JSONObject entry = pending == null ? null : pending.optJSONObject(genId);
            if (entry == null) {
                throw new Exception("生成的密钥已过期，请重新生成");
            }
            newKey = entry.optString("privateKey", "");
            pending.remove(genId);
            if (newKey.length() == 0) throw new Exception("生成的密钥已过期，请重新生成");
        }
        if (newKey.length() > 0) {
            // 换钥：口令按本次表单为准（无口令即空），先校验可解析/口令对再落盘
            String pass = o.optString("keyPassphrase", "");
            validateKey(newKey, pass);
            target.put("privateKey", newKey);
            target.put("keyPassphrase", pass);
        } else if (!target.has("privateKey")) {
            target.put("privateKey", "");
            target.put("keyPassphrase", "");
        } else if (o.optString("keyPassphrase", "").length() > 0) {
            // 只改口令：拿已存私钥校验一遍再存
            validateKey(target.optString("privateKey"), o.optString("keyPassphrase", ""));
            target.put("keyPassphrase", o.optString("keyPassphrase", ""));
        }
    }

    private void removeServer(JSONObject store, String id) throws Exception {
        JSONArray arr = store.optJSONArray("servers");
        if (arr == null || id.length() == 0) return;
        JSONArray kept = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s != null && !id.equals(s.optString("id"))) kept.put(s);
        }
        store.put("servers", kept);
    }

    private JSONObject findServer(JSONObject store, String id) {
        JSONArray arr = store.optJSONArray("servers");
        if (arr == null) return null;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject s = arr.optJSONObject(i);
            if (s != null && id.equals(s.optString("id"))) return s;
        }
        return null;
    }

    // ── SSH 会话 ─────────────────────────────────────────────

    // ── 私钥认证 ─────────────────────────────────────────

    private void validateKey(String pem, String passphrase) throws Exception {
        JSch j = new JSch();
        KeyPair kp = null;
        try {
            kp = KeyPair.load(j, pem.getBytes(StandardCharsets.UTF_8), null);
            if (kp == null) throw new Exception("私钥无法解析，请确认粘贴的是完整的私钥文本");
            if (kp.isEncrypted()) {
                if (passphrase == null || passphrase.length() == 0) {
                    throw new Exception("这把私钥有口令，请填写私钥口令");
                }
                if (!kp.decrypt(passphrase.getBytes(StandardCharsets.UTF_8))) {
                    throw new Exception("私钥口令不正确");
                }
            }
        } catch (com.jcraft.jsch.JSchException e) {
            throw new Exception("私钥无法解析：" + msg(e));
        } finally {
            if (kp != null) kp.dispose();
        }
    }

    private String publicKeyLine(KeyPair kp) {
        byte[] blob = kp.getPublicKeyBlob();
        int n = ((blob[0] & 0xff) << 24) | ((blob[1] & 0xff) << 16)
                | ((blob[2] & 0xff) << 8) | (blob[3] & 0xff);
        String type = new String(blob, 4, n, StandardCharsets.UTF_8);
        return type + " " + Base64.encodeToString(blob, Base64.NO_WRAP) + " sshtty";
    }

    private JSONObject doGenKeyPair() throws Exception {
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
            String pub = publicKeyLine(kp);
            // 私钥不回传 JS（C-16）：暂存进加密存档的 pendingKeys，页面保存
            // 服务器时带 generatedKeyId，native 直接挂上并删暂存。只回公钥。
            String genId = UUID.randomUUID().toString();
            JSONObject store = loadStore();
            JSONObject pending = store.optJSONObject("pendingKeys");
            if (pending == null) {
                pending = new JSONObject();
                store.put("pendingKeys", pending);
            }
            // 清理过期暂存（24 小时）并限量，防刷 genKeyPair 撑爆存档。
            long now = System.currentTimeMillis();
            java.util.List<String> drop = new java.util.ArrayList<>();
            java.util.Iterator<String> keys = pending.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                JSONObject v = pending.optJSONObject(k);
                if (v == null || now - v.optLong("createdAt", 0) > 24L * 3600 * 1000) {
                    drop.add(k);
                }
            }
            for (String k : drop) pending.remove(k);
            while (pending.length() >= 5) {
                java.util.Iterator<String> it = pending.keys();
                if (!it.hasNext()) break;
                pending.remove(it.next());
            }
            pending.put(genId, new JSONObject()
                    .put("privateKey", baos.toString("UTF-8"))
                    .put("createdAt", now));
            saveStore(store);
            return new JSONObject()
                    .put("publicKey", pub)
                    .put("generatedKeyId", genId);
        } finally {
            if (kp != null) kp.dispose();
        }
    }

    private JSONObject doGetPublicKey(JSONObject opts) throws Exception {
        String pem = opts.optString("privateKey", "");
        String pass = opts.optString("keyPassphrase", "");
        if (pem.length() == 0) {
            JSONObject s = findServer(loadStore(), opts.optString("id", ""));
            if (s == null) throw new Exception("保存的服务器不存在");
            pem = s.optString("privateKey", "");
            if (pass.length() == 0) pass = s.optString("keyPassphrase", "");
            if (pem.length() == 0) throw new Exception("这台服务器还没有保存私钥");
        }
        JSch j = new JSch();
        KeyPair kp = null;
        try {
            kp = KeyPair.load(j, pem.getBytes(StandardCharsets.UTF_8), null);
            if (kp == null) throw new Exception("私钥无法解析");
            if (kp.isEncrypted()) {
                if (pass.length() == 0
                        || !kp.decrypt(pass.getBytes(StandardCharsets.UTF_8))) {
                    throw new Exception("私钥口令不正确或未填写");
                }
            }
            return new JSONObject().put("publicKey", publicKeyLine(kp));
        } finally {
            if (kp != null) kp.dispose();
        }
    }

    /** 有私钥时先挂 identity（JSch 默认先试 publickey 后 password），密码兜底。 */
    private void applyAuth(JSch jsch, Session ss, String keyPem, String keyPass, String pw)
            throws Exception {
        if (keyPem != null && keyPem.trim().length() > 0) {
            byte[] pass = (keyPass != null && keyPass.length() > 0)
                    ? keyPass.getBytes(StandardCharsets.UTF_8) : null;
            jsch.addIdentity("sshtty-" + UUID.randomUUID().toString(),
                    keyPem.getBytes(StandardCharsets.UTF_8), null, pass);
        }
        if (pw != null && pw.length() > 0) ss.setPassword(pw);
    }

    // ── TOFU 指纹校验（认证前） ─────────────────────────────
    // JSch 在密钥交换后、发认证包之前调 check()：有存档记录时必须一致，
    // 否则返回 CHANGED、JSch 立即抛错断开，密码/私钥根本不会发出去。
    // 存档格式（C-27）：完整公钥 blob（base64），比对本体而非 MD5 指纹；
    // 显示用 SHA256 指纹。旧版 MD5 指纹记录首次校验通过后自动升级为全公钥。
    // 读档/落盘失败一律 fail-closed 报错，绝不静默按首次连接放行。
    private static String sha256Fp(byte[] keyBlob) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(keyBlob);
        return "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP).replace("=", "");
    }

    private final class TofuHostKeys implements HostKeyRepository {
        private final JSch jsch;
        private final String hkKey; // host:port，存档 hostKeys 的键
        private final boolean acceptNew; // 页面已确认信任新指纹（两步确认）
        private final String acceptFp; // 页面带回的待确认 SHA256 指纹
        volatile String mismatchKnown;
        volatile String mismatchActual;
        volatile String storeError;

        TofuHostKeys(JSch jsch, String host, int port, boolean acceptNew) {
            this(jsch, host, port, acceptNew, "");
        }

        TofuHostKeys(JSch jsch, String host, int port, boolean acceptNew, String acceptFp) {
            this.jsch = jsch;
            this.hkKey = host + ":" + port;
            this.acceptNew = acceptNew;
            this.acceptFp = acceptFp == null ? "" : acceptFp;
        }

        /** 读存档记录；失败抛异常（调用方 fail-closed），不返回空冒充首次。 */
        private String knownRecord() throws Exception {
            JSONObject keys = loadStore().optJSONObject("hostKeys");
            return keys == null ? "" : keys.optString(hkKey, "");
        }

        /** 落盘并回读确认；失败抛异常。 */
        private void persistRecord(String record) throws Exception {
            JSONObject store = loadStore();
            JSONObject keys = store.optJSONObject("hostKeys");
            if (keys == null) {
                keys = new JSONObject();
                store.put("hostKeys", keys);
            }
            keys.put(hkKey, record);
            saveStore(store);
            if (!record.equals(knownRecord())) {
                throw new Exception("主机指纹记录落盘失败");
            }
        }

        private boolean acceptConfirmed(String actualFp) {
            if (!acceptNew || acceptFp.isEmpty() || !acceptFp.equals(actualFp)) {
                return false;
            }
            String pending = PENDING_HOSTKEY.get(hkKey);
            if (pending == null) return false;
            String[] parts = pending.split("\\|", 2);
            long ts = 0;
            try {
                ts = Long.parseLong(parts[1]);
            } catch (Exception ignored) {
            }
            boolean ok = parts[0].equals(actualFp)
                    && System.currentTimeMillis() - ts < 600_000;
            if (ok) PENDING_HOSTKEY.remove(hkKey);
            return ok;
        }

        @Override
        public int check(String host, byte[] key) {
            try {
                String actualKey = Base64.encodeToString(key, Base64.NO_WRAP);
                String actualFp = sha256Fp(key);
                String known = knownRecord();
                if (known.length() == 0) {
                    // 首次：记录完整公钥并确认落盘后才放行。
                    persistRecord(actualKey);
                    return OK;
                }
                if (known.equals(actualKey)) return OK;
                // 旧版 MD5 指纹记录：校验一致则升级为完整公钥。
                boolean legacyMd5 = known.matches("([0-9a-fA-F]{2}:){15}[0-9a-fA-F]{2}");
                if (legacyMd5) {
                    String md5 = new HostKey(host, key).getFingerPrint(jsch);
                    if (known.equalsIgnoreCase(md5)) {
                        persistRecord(actualKey);
                        return OK;
                    }
                }
                if (acceptConfirmed(actualFp)) {
                    persistRecord(actualKey);
                    return OK;
                }
                mismatchKnown = legacyMd5 ? known : "(已记录的公钥)";
                mismatchActual = actualFp;
                PENDING_HOSTKEY.put(hkKey, actualFp + "|" + System.currentTimeMillis());
                return CHANGED;
            } catch (Exception e) {
                storeError = "主机指纹校验/存档失败，已在认证前断开：" + msg(e);
                return CHANGED;
            }
        }

        @Override
        public void add(HostKey hostkey, UserInfo ui) {
            // check() 里已记录并确认落盘，这里不再重复。
        }

        @Override
        public void remove(String host, String type) {
        }

        @Override
        public void remove(String host, String type, byte[] key) {
        }

        @Override
        public String getKnownHostsRepositoryID() {
            return "sshtty-tofu";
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

    private void doConnect(JSONObject opts, PackCallback callback) {
        try {
            String host, user, pw, keyPem, keyPass, authMode;
            int port;
            String label;
            String id = opts.optString("id", "");
            if (id.length() > 0) {
                JSONObject s = findServer(loadStore(), id);
                if (s == null) {
                    callback.onResult(false, null, "保存的服务器不存在（可能已删除）");
                    return;
                }
                host = s.optString("host");
                port = s.optInt("port", 22);
                user = s.optString("user", "root");
                pw = s.optString("password", "");
                keyPem = s.optString("privateKey", "");
                keyPass = s.optString("keyPassphrase", "");
                authMode = s.optString("authMode", "password");
                label = s.optString("name", "");
                if (label.length() == 0) label = host;
            } else {
                host = opts.optString("host", "").trim();
                port = opts.optInt("port", 22);
                user = opts.optString("user", "root");
                pw = opts.optString("password", "");
                keyPem = opts.optString("privateKey", "");
                keyPass = opts.optString("keyPassphrase", "");
                authMode = opts.optString("authMode", "password");
                label = host;
            }
            if (host.length() == 0) {
                callback.onResult(false, null, "IP/域名不能为空");
                return;
            }
            disconnectInternal();

            if ("key".equals(authMode) && keyPem.trim().length() == 0) {
                callback.onResult(false, null, "已选私钥登录，但这台服务器还没有私钥（先在编辑页生成或粘贴一把）");
                return;
            }
            JSch jsch = new JSch();
            Session ss = jsch.getSession(user, host, port);
            applyAuth(jsch, ss, "password".equals(authMode) ? "" : keyPem, keyPass, pw);
            java.util.Properties cfg = new java.util.Properties();
            cfg.put("StrictHostKeyChecking", "no");
            ss.setConfig(cfg);
            // 指纹校验前置到密钥交换阶段（认证之前）：不一致 JSch 直接抛错，
            // 密码/私钥不会发给冒充的服务器（旧实现是认证后才比对、且异常静默放行）。
            // acceptNewHostKey 单独不生效：必须带回上次不一致时 native 记录的
            // 待确认指纹（两步确认，C-16 包侧加固；宿主确认弹窗需宿主组做）。
            TofuHostKeys tofu = new TofuHostKeys(jsch, host, port,
                    opts.optBoolean("acceptNewHostKey", false),
                    opts.optString("acceptHostKeyFp", ""));
            ss.setHostKeyRepository(tofu);
            try {
                ss.connect(20000);
            } catch (JSchException e) {
                if (tofu.mismatchActual != null || tofu.storeError != null) {
                    try {
                        ss.disconnect();
                    } catch (Exception ignore) {
                    }
                    callback.onResult(false, null, tofu.storeError != null
                            ? tofu.storeError
                            : "主机指纹与上次记录不一致，已在认证前断开防冒充。\n记录："
                                    + tofu.mismatchKnown + "\n现在：" + tofu.mismatchActual);
                    return;
                }
                throw e;
            }

            ChannelShell ch = (ChannelShell) ss.openChannel("shell");
            ch.setPtyType("xterm-256color");
            int cols = opts.optInt("cols", 80);
            int rows = opts.optInt("rows", 24);
            ch.setPtySize(cols, rows, cols * 9, rows * 17);
            InputStream in = ch.getInputStream();
            chanOut = ch.getOutputStream();
            ch.connect(15000);
            session = ss;
            channel = ch;
            alive = true;
            startFlusher();
            Thread reader = new Thread(() -> readLoop(in, ss, ch), "sshtty-reader");
            reader.setDaemon(true);
            reader.start();
            callback.onResult(true, new JSONObject().put("connected", true).put("name", label).toString(), null);
        } catch (Exception e) {
            disconnectInternal();
            callback.onResult(false, null, "连接失败：" + msg(e));
        }
    }

    private void readLoop(InputStream in, Session mySs, ChannelShell myCh) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) {
                    // pending 上限 1MB（C-24）：先冲刷，仍超限则丢弃旧输出
                    // 并标记，远端高速输出不把内存撑爆。
                    synchronized (pending) {
                        if (pending.size() + n > 1024 * 1024) {
                            pending.reset();
                            byte[] mark = "\r\n[输出过多，已丢弃一部分]\r\n"
                                    .getBytes(StandardCharsets.UTF_8);
                            pending.write(mark, 0, mark.length);
                        }
                        pending.write(buf, 0, n);
                    }
                    if (pending.size() > 256 * 1024) {
                        flushPending();
                    }
                }
            }
        } catch (Exception ignore) {
        } finally {
            // 只收拾自己这条会话：断线后快速重连时，旧读线程退出不能再碰
            // 实例字段去误杀新会话、也不能给网页误报 termClosed。
            boolean mine = (session == mySs);
            if (mine) {
                boolean was = alive;
                alive = false;
                flushPending();
                if (was) emit("termClosed", new JSONObject().toString());
                if (channel == myCh) channel = null;
                if (session == mySs) session = null;
                chanOut = null;
            }
            try {
                myCh.disconnect();
            } catch (Exception ignore) {
            }
            try {
                mySs.disconnect();
            } catch (Exception ignore) {
            }
        }
    }

    private void startFlusher() {
        if (flusher != null && flusher.isAlive()) return;
        flusher = new Thread(() -> {
            while (alive) {
                try {
                    Thread.sleep(30);
                } catch (InterruptedException e) {
                    return;
                }
                flushPending();
            }
        }, "sshtty-flush");
        flusher.setDaemon(true);
        flusher.start();
    }

    private void flushPending() {
        byte[] data;
        synchronized (pending) {
            if (pending.size() == 0) return;
            data = pending.toByteArray();
            pending.reset();
        }
        try {
            JSONObject payload = new JSONObject()
                    .put("d", Base64.encodeToString(data, Base64.NO_WRAP));
            emit("termData", payload.toString());
        } catch (Exception ignore) {
        }
    }

    private void emit(String event, String dataJson) {
        Function3<? super String, ? super String, ? super String, Unit> f = emitFn;
        if (f != null) {
            try {
                f.invoke(PLUGIN, event, dataJson);
            } catch (Exception ignore) {
            }
        }
    }

    private void writeInput(String b64) {
        OutputStream out = chanOut;
        if (out == null || !alive || b64 == null || b64.length() == 0) return;
        try {
            byte[] data = Base64.decode(b64, Base64.NO_WRAP);
            synchronized (this) {
                out.write(data);
                out.flush();
            }
        } catch (Exception ignore) {
        }
    }

    private void resize(int cols, int rows) {
        ChannelShell ch = channel;
        if (ch != null && alive && cols > 0 && rows > 0) {
            try {
                ch.setPtySize(cols, rows, cols * 9, rows * 17);
            } catch (Exception ignore) {
            }
        }
    }

    private synchronized void disconnectInternal() {
        alive = false;
        try {
            if (channel != null) channel.disconnect();
        } catch (Exception ignore) {
        }
        try {
            if (session != null) session.disconnect();
        } catch (Exception ignore) {
        }
        channel = null;
        session = null;
        chanOut = null;
        synchronized (pending) {
            pending.reset();
        }
    }

    // ── 一键 TQ（TcpQuality，ibsgss）──────────────────────────
    // 完整脚本口径（用户 2026-11-02 21:32 拍板）：--all 全套
    // （IPv4/IPv6＋教育网 CERNET＋国际互联＋单线程测速）。脱离会话跑（nohup 写日志），
    // 状态/报告链接从日志里取——报告 ID 有 0/O 形近坑，必须机器原文提取、原样可复制。

    private JSONObject credsFor(JSONObject opts) throws Exception {
        String id = opts.optString("id", "");
        JSONObject s = id.length() > 0 ? findServer(loadStore(), id) : null;
        if (s == null) throw new Exception("保存的服务器不存在（可能已删除）");
        return s;
    }

    /** 输出上限流（C-24）：超限丢弃，不整包进内存。 */
    private static ByteArrayOutputStream cappedStream(final int cap) {
        return new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                int room = cap - size();
                if (room > 0) super.write(b, off, Math.min(len, room));
            }

            @Override
            public synchronized void write(int b) {
                if (size() < cap) super.write(b);
            }
        };
    }

    // 一键功能远端目录（C-14）：每轮 mktemp -d 随机目录（700），pidfile/log/
    // 脚本都在随机目录里；指针文件放 $HOME/.cache/sshtty/<tool>.dir（700 目录，
    // 拒符号链接），状态读取按指针找目录并校验形态与非链接。
    private static String oneClickStartCmd(String tool, String pidName, String launchBody) {
        return "BASE=\"$HOME/.cache/sshtty\"; "
                + "[ ! -L \"$BASE\" ] && mkdir -p \"$BASE\" && [ ! -L \"$BASE\" ] && chmod 700 \"$BASE\" "
                + "|| { echo BASEFAIL; exit 0; }; "
                + "PTR=\"$BASE/" + tool + ".dir\"; "
                + "if [ -f \"$PTR\" ] && [ ! -L \"$PTR\" ]; then D=\"$(cat \"$PTR\" 2>/dev/null)\"; "
                + "case \"$D\" in /tmp/tmp.*) "
                + "if [ -d \"$D\" ] && [ ! -L \"$D\" ] && [ -f \"$D/" + pidName + "\" ] "
                + "&& kill -0 \"$(cat \"$D/" + pidName + "\" 2>/dev/null)\" 2>/dev/null; "
                + "then echo ALREADY; exit 0; fi;; esac; fi; "
                + "D=\"$(mktemp -d)\" || { echo MKFAIL; exit 0; }; chmod 700 \"$D\"; "
                + "printf '%s' \"$D\" > \"$PTR.tmp.$$\" && mv -f \"$PTR.tmp.$$\" \"$PTR\"; "
                + "cd \"$D\" || { echo CDFAIL; exit 0; }; "
                + launchBody;
    }

    private static String oneClickStateCmd(String tool, String pidName, String logName,
                                           String middle, int tailBytes) {
        return "BASE=\"$HOME/.cache/sshtty\"; "
                + "D=\"$(cat \"$BASE/" + tool + ".dir\" 2>/dev/null)\"; "
                + "case \"$D\" in /tmp/tmp.*) ;; *) echo IDLE; echo __TAIL__; exit 0;; esac; "
                + "if [ ! -d \"$D\" ] || [ -L \"$D\" ]; then echo IDLE; echo __TAIL__; exit 0; fi; "
                + "if [ -f \"$D/" + pidName + "\" ] "
                + "&& kill -0 \"$(cat \"$D/" + pidName + "\" 2>/dev/null)\" 2>/dev/null; "
                + "then echo RUNNING; else echo IDLE; fi; "
                + middle
                + "echo __TAIL__; tail -c " + tailBytes + " \"$D/" + logName + "\" 2>/dev/null";
    }

    /**
     * 远端脚本下载（C-12）：只走 HTTPS、限时限大小、验 shebang，失败明确
     * DOWNLOADFAIL 不回退其它来源。注：TQ/融合怪/IP 体检/NQ 上游无可离线
     * 核实的固定 tag/sha256（见报告），URL 仍为上游主分支，这是残留风险。
     */
    private static String downloadScript(String file, String url) {
        return "curl --proto '=https' --tlsv1.2 -fsSL --max-time 120 "
                + "--max-filesize 10485760 -o " + file + " " + url
                + " && [ -s " + file + " ] && [ \"$(head -c 2 " + file + ")\" = '#!' ]";
    }

    private String runExec(JSONObject srv, String command, int timeoutSec) throws Exception {
        JSch jsch = new JSch();
        Session ss = jsch.getSession(srv.optString("user", "root"),
                srv.optString("host"), srv.optInt("port", 22));
        String kPem = "password".equals(srv.optString("authMode", "password"))
                ? "" : srv.optString("privateKey", "");
        applyAuth(jsch, ss, kPem, srv.optString("keyPassphrase", ""),
                srv.optString("password", ""));
        java.util.Properties cfg = new java.util.Properties();
        cfg.put("StrictHostKeyChecking", "no");
        ss.setConfig(cfg);
        // 一键测速/调优走同一套认证前指纹校验：不一致直接抛错拒绝执行
        // （此前这条通道完全不验指纹，冒充服务器能伪造全部回显与报告）。
        ss.setHostKeyRepository(new TofuHostKeys(jsch,
                srv.optString("host"), srv.optInt("port", 22), false));
        ss.connect(20000);
        try {
            com.jcraft.jsch.ChannelExec ch =
                    (com.jcraft.jsch.ChannelExec) ss.openChannel("exec");
            ch.setCommand(command);
            ByteArrayOutputStream out = cappedStream(1024 * 1024);
            ByteArrayOutputStream err = cappedStream(256 * 1024);
            ch.setOutputStream(out);
            ch.setErrStream(err);
            ch.connect(15000);
            long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
            while (!ch.isClosed()) {
                if (System.currentTimeMillis() > deadline) {
                    throw new Exception("远端命令超时");
                }
                try {
                    Thread.sleep(120);
                } catch (InterruptedException ie) {
                    throw new Exception("被中断");
                }
            }
            // 关流前等泵线程把尾巴写完
            try {
                Thread.sleep(150);
            } catch (InterruptedException ignore) {
            }
            ch.disconnect();
            String s = out.toString("UTF-8");
            String e = err.toString("UTF-8").trim();
            if (s.trim().length() == 0 && e.length() > 0) s = e;
            return s;
        } finally {
            ss.disconnect();
        }
    }

    private void doTqStart(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            // 存活判定用 pidfile（v1 踩坑：pgrep -f 模式会匹配到 exec 自身的命令行
            // ——命令文本里就含 runTcpQuality.sh 字样，误报 ALREADY 永不启动）。
            String cmd = oneClickStartCmd("tq", "tq.pid",
                    "if " + downloadScript("runTcpQuality.sh",
                            "https://raw.githubusercontent.com/ibsgss/TcpQuality/main/runTcpQuality.sh")
                            + "; then nohup env TERM=xterm-256color bash runTcpQuality.sh --all "
                            + "> tq.log 2>&1 < /dev/null & echo $! > tq.pid; echo STARTED; "
                            + "else echo DOWNLOADFAIL; fi");
            String r = runExec(srv, cmd, 90).trim();
            callback.onResult(true, new JSONObject()
                    .put("started", r.contains("STARTED"))
                    .put("alreadyRunning", r.contains("ALREADY"))
                    .put("echo", r)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "启动 TQ 失败：" + msg(e));
        }
    }

    // 脚本日志带 ANSI 颜色码（融合怪/IP 体检尤其多），回给 WebView 前洗掉，
    // 否则日志里满屏 [0;36m 之类的转义残片。顺带去掉回车。
    private static String stripAnsi(String s) {
        if (s == null) return "";
        return s.replaceAll("\u001B\\[[0-9;?]*[ -/]*[@-~]", "")
                .replaceAll("\u001B\\][^\u0007\u001B]*(?:\u0007|\u001B\\\\)", "")
                .replaceAll("\u001B[@-Z\\\\-_]", "")
                .replace("\r", "");
    }

    private void doTqState(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStateCmd("tq", "tq.pid", "tq.log",
                    "grep -aoE 'https://tcpquality[.]ibsgss[.]uk/r/[A-Za-z0-9_-]+' "
                            + "\"$D/tq.log\" 2>/dev/null | tail -1; ", 1500);
            String r = runExec(srv, cmd, 30);
            boolean running = r.startsWith("RUNNING");
            String url = "";
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("https://tcpquality\\.ibsgss\\.uk/r/[A-Za-z0-9_\\-]+")
                    .matcher(r);
            while (m.find()) url = m.group();
            String tail = "";
            int idx = r.indexOf("__TAIL__");
            if (idx >= 0) tail = stripAnsi(r.substring(idx + "__TAIL__".length()).trim());
            callback.onResult(true, new JSONObject()
                    .put("running", running)
                    .put("url", url)
                    .put("tail", tail)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "读取 TQ 状态失败：" + msg(e));
        }
    }

    // ── 一键融合怪（ecs.sh，spiritysdx）────────────────────────
    // 参数模式 -m 1 = 主菜单 1「顺序测试完全体」（全项目），参数模式下镜像询问
    // 自动通过，全程无交互。与 TQ 同款：脱离会话跑（nohup 写日志）、pidfile 判
    // 存活（不用 pgrep -f，防匹配到 exec 自身命令行）、状态从日志尾取。

    private void doEcsStart(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStartCmd("ecs", "ecs.pid",
                    "if " + downloadScript("ecs.sh",
                            "https://gitlab.com/spiritysdx/za/-/raw/main/ecs.sh")
                            + "; then nohup env TERM=xterm-256color bash ecs.sh -m 1 "
                            + "> ecs.log 2>&1 < /dev/null & echo $! > ecs.pid; echo STARTED; "
                            + "else echo DOWNLOADFAIL; fi");
            String r = runExec(srv, cmd, 90).trim();
            callback.onResult(true, new JSONObject()
                    .put("started", r.contains("STARTED"))
                    .put("alreadyRunning", r.contains("ALREADY"))
                    .put("echo", r)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "启动融合怪失败：" + msg(e));
        }
    }

    private void doEcsState(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStateCmd("ecs", "ecs.pid", "ecs.log",
                    "grep -aoE '(h)?paste[.]spiritlhl[.]net/#/show/[A-Za-z0-9]+' "
                            + "\"$D/ecs.log\" 2>/dev/null | tail -1; ", 1500);
            String r = runExec(srv, cmd, 30);
            boolean running = r.startsWith("RUNNING");
            // 融合怪跑完默认生成分享短链（paste.spiritlhl.net/#/show/<id>，http/https
            // 同 id）；从日志里提 id，统一拼 https 版回给页面做链接卡。
            String url = "";
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(?:h)?paste\\.spiritlhl\\.net/#/show/([A-Za-z0-9]+)")
                    .matcher(r);
            while (m.find()) url = "https://paste.spiritlhl.net/#/show/" + m.group(1);
            String tail = "";
            int idx = r.indexOf("__TAIL__");
            if (idx >= 0) tail = stripAnsi(r.substring(idx + "__TAIL__".length()).trim());
            callback.onResult(true, new JSONObject()
                    .put("running", running)
                    .put("url", url)
                    .put("tail", tail)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "读取融合怪状态失败：" + msg(e));
        }
    }

    // ── 一键 IP 体检（IPQuality，xykt）─────────────────────────
    // 不带 -f：脚本默认在报告里给 IP 打码（-f 恰恰是「报告展示完整 IP」，发帖分享会露 IP）；-y 自动同意安装缺失依赖（脚本唯一的交互点）。IP.Check.Place
    // 本身 302 跳到 xykt/IPQuality 的 ip.sh，这里直下 GitHub 原文件、短链兜底。
    // 脱离会话与状态读取与 TQ 同款。

    private void doIpqStart(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStartCmd("ipq", "ipq.pid",
                    "if " + downloadScript("ipq.sh",
                            "https://raw.githubusercontent.com/xykt/IPQuality/main/ip.sh")
                            + "; then nohup env TERM=xterm-256color bash ipq.sh -y "
                            + "> ipq.log 2>&1 < /dev/null & echo $! > ipq.pid; echo STARTED; "
                            + "else echo DOWNLOADFAIL; fi");
            String r = runExec(srv, cmd, 90).trim();
            callback.onResult(true, new JSONObject()
                    .put("started", r.contains("STARTED"))
                    .put("alreadyRunning", r.contains("ALREADY"))
                    .put("echo", r)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "启动 IP 体检失败：" + msg(e));
        }
    }

    private void doIpqState(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStateCmd("ipq", "ipq.pid", "ipq.log",
                    "grep -aoE 'Report[.]Check[.]Place/ip/[A-Za-z0-9]+[.]svg' "
                            + "\"$D/ipq.log\" 2>/dev/null | tail -1; ", 1500);
            String r = runExec(srv, cmd, 30);
            boolean running = r.startsWith("RUNNING");
            // 体检跑完在日志尾打印报告链接（Report.Check.Place/ip/<id>.svg），
            // 提出来回给页面做链接卡（复制/打开），与 TQ 同款。
            String url = "";
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("Report\\.Check\\.Place/ip/[A-Za-z0-9]+\\.svg")
                    .matcher(r);
            while (m.find()) url = "https://" + m.group();
            String tail = "";
            int idx = r.indexOf("__TAIL__");
            if (idx >= 0) tail = stripAnsi(r.substring(idx + "__TAIL__".length()).trim());
            callback.onResult(true, new JSONObject()
                    .put("running", running)
                    .put("url", url)
                    .put("tail", tail)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "读取 IP 体检状态失败：" + msg(e));
        }
    }

    // ── 一键 NodeQuality（LloydAsp/NodeQuality）──────────────────
    // 全家桶：硬件＋IP 质量＋网络质量＋回程路由，在 BenchOS 沙箱里跑、测完自清理。
    // 脚本开头有四道跑哪几项的选择题，stdin 接 /dev/null 时 read 读到空、
    // 每项都取默认 y，所以脱离会话跑即是无人值守全套；报告由服务端生成，
    // 链接打印在日志里，状态读取时提出来做链接卡（与 TQ/IP 体检同款）。

    private void doNqStart(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStartCmd("nq", "nq.pid",
                    "if " + downloadScript("nq.sh", "https://run.nodequality.com")
                            + "; then nohup env TERM=xterm-256color bash nq.sh "
                            + "> nq.log 2>&1 < /dev/null & echo $! > nq.pid; echo STARTED; "
                            + "else echo DOWNLOADFAIL; fi");
            String r = runExec(srv, cmd, 90).trim();
            callback.onResult(true, new JSONObject()
                    .put("started", r.contains("STARTED"))
                    .put("alreadyRunning", r.contains("ALREADY"))
                    .put("echo", r)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "启动 NodeQuality 失败：" + msg(e));
        }
    }

    private void doNqState(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStateCmd("nq", "nq.pid", "nq.log",
                    "grep -aoE 'nodequality[.]com/r/[A-Za-z0-9]+' "
                            + "\"$D/nq.log\" 2>/dev/null | tail -1; ", 1500);
            String r = runExec(srv, cmd, 30);
            boolean running = r.startsWith("RUNNING");
            String url = "";
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("nodequality\\.com/r/[A-Za-z0-9]+")
                    .matcher(r);
            while (m.find()) url = "https://" + m.group();
            String tail = "";
            int idx = r.indexOf("__TAIL__");
            if (idx >= 0) tail = stripAnsi(r.substring(idx + "__TAIL__".length()).trim());
            callback.onResult(true, new JSONObject()
                    .put("running", running)
                    .put("url", url)
                    .put("tail", tail)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "读取 NodeQuality 状态失败：" + msg(e));
        }
    }

    // ── 一键 CF（纯节点版，不做反代）──
    // 点一下跑 cf-node-oneclick.sh：CF 橙云 DNS（只 node-hk）+ SSL 严格
    // + Let's Encrypt 证书（只 node-hk），再装 Xray：VLESS+WS 监听本机
    // 127.0.0.1:10086、路径 /vless，nginx 上 node-hk.suanran9527.com 的
    // /vless 去 Xray、/sub/ 出 Clash 订阅 YAML，全自动。UUID 与订阅令牌
    // 首次生成后落盘，重跑不换。跑完日志里打印「节点订阅」与「节点链接」。
    // 不做 emby-hk 反代、不碰墨云阁源站、不设缓存规则，token 只要
    // Zone:DNS Edit + Zone:Zone Settings Edit。
    // 前提是机上已有 /root/.cf.ini（Cloudflare API token，600 权限）；
    // 没有就直接报 NEEDTOKEN，不瞎跑。旧的只有 DNS 权限的 token 也能跑
    // DNS/证书，SSL 那步会 403 跳过、脚本最后列手动项。脚本从仓库
    // raw 拉取，与 pack 同批推送才生效。脱离会话跑（nohup 写日志）、
    // pidfile 判存活，与 TQ/NQ 同款。

    private static final String CF_SCRIPT_URL =
            "https://raw.githubusercontent.com/anransu983-sketch/dreambox-asbefore/main/packs/sshtty/scripts/cf-node-oneclick.sh";

    private void doCfStart(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            // CF 脚本仍从本仓 main 拉取（C-12 残留）：正解是把脚本打进功能包
            // 经 SSH 投递，但 build-pack.sh/pack.json 属宿主组，见报告。
            String cmd = oneClickStartCmd("cf", "cf.pid",
                    "if [ ! -f /root/.cf.ini ]; then echo NEEDTOKEN; "
                            + "elif " + downloadScript("cf-node-oneclick.sh", CF_SCRIPT_URL) + "; then "
                            + "nohup env TERM=xterm-256color bash cf-node-oneclick.sh "
                            + "> cf.log 2>&1 < /dev/null & echo $! > cf.pid; echo STARTED; "
                            + "else echo DOWNLOADFAIL; fi");
            String r = runExec(srv, cmd, 90).trim();
            callback.onResult(true, new JSONObject()
                    .put("started", r.contains("STARTED"))
                    .put("alreadyRunning", r.contains("ALREADY"))
                    .put("needsToken", r.contains("NEEDTOKEN"))
                    .put("echo", r)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "启动一键 CF 失败：" + msg(e));
        }
    }

    private void doCfState(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStateCmd("cf", "cf.pid", "cf.log",
                    "grep -aoE 'https://node-hk[.]suanran9527[.]com/sub/[A-Za-z0-9._-]+' "
                            + "\"$D/cf.log\" 2>/dev/null | tail -1; "
                            + "grep -aoE 'vless://[^ ]+' \"$D/cf.log\" 2>/dev/null | tail -1; "
                            + "grep -q '找不到 /root/.cf.ini' \"$D/cf.log\" 2>/dev/null && echo NEEDTOKEN; ",
                    1500);
            String r = runExec(srv, cmd, 30);
            boolean running = r.startsWith("RUNNING");
            boolean needsToken = r.contains("NEEDTOKEN");
            String url = "";
            String subUrl = "";
            java.util.regex.Matcher m2 = java.util.regex.Pattern
                    .compile("https://node-hk\\.suanran9527\\.com/sub/[A-Za-z0-9._-]+")
                    .matcher(r);
            if (m2.find()) subUrl = m2.group();
            String vless = "";
            java.util.regex.Matcher m3 = java.util.regex.Pattern
                    .compile("vless://[^ \\n]+")
                    .matcher(r);
            if (m3.find()) vless = m3.group();
            String tail = "";
            int idx = r.indexOf("__TAIL__");
            if (idx >= 0) tail = stripAnsi(r.substring(idx + "__TAIL__".length()).trim());
            callback.onResult(true, new JSONObject()
                    .put("running", running)
                    .put("needsToken", needsToken)
                    .put("url", url)
                    .put("subUrl", subUrl)
                    .put("vless", vless)
                    .put("tail", tail)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "读取 CF 状态失败：" + msg(e));
        }
    }

    // ── importSubscription：经 clash:// 深链把订阅导入梦盒 ──────
    // 与 nodeforge 同款：订阅链接加 ?format=clash，深链由宿主 MainActivity
    // 的 install-config 处理接住。不用 location.href 跳（WebView 未处理
    // shouldOverrideUrlLoading 会报未知协议），包内直接发 Intent 并
    // setPackage 锁定本应用。

    private void importSubscription(JSONObject opts, PackCallback callback) {
        try {
            String url = opts.getString("url").trim();
            if (url.isEmpty() || url.length() > 2048
                    || url.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
                throw new IllegalArgumentException("订阅链接不合法");
            }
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

    // ── 一键调优（Tcpfit，Kylin010/tcpfit）─────────────────────
    // 按 2026-10-23 源码审计定版口径（报告 ~/workspace/tcpfit-audit/AUDIT.md）：
    // 固定 tag v0.5.9、下载后先验 sha256（与仓库 SHA256SUMS 一致的那枚）不过不跑；
    // 关遥测（no-telemetry 文件＋环境变量）；只跑基础调优 CLI
    // tune --role proxy --bw <套餐带宽>（不跑 iperf3、不做整形），约 1 分钟；
    // 调前留底（qdisc/路由/关键 sysctl）写进日志头；回滚走 tcpfit rollback。

    private static final String TCPFIT_SHA256 =
            "8331cc40950229a3280ce32406330a85b1a3d21ba398a4db3dc7e25c39783741";
    private static final String TCPFIT_URL =
            "https://raw.githubusercontent.com/Kylin010/tcpfit/v0.5.9/tcpfit.sh";

    private void doTuneStart(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            int bw = srv.optInt("bw", 1000);
            if (bw < 10) bw = 1000;
            boolean full = "full".equals(opts.optString("mode", ""));
            String launch;
            if (full) {
                // Full pipeline in one detached bash -c (pidfile watches it):
                // ensure iperf3 -> basic tune -> pick first usable US-West Leaseweb peer ->
                // sweep --yes (knee hunt) -> shape at RECOMMEND rate if a knee was found.
                String inner = "command -v iperf3 >/dev/null 2>&1 || { apt-get update -qq; DEBIAN_FRONTEND=noninteractive apt-get install -y -qq iperf3; }; "
                        + "bash tcpfit.sh tune --role proxy --bw " + bw + "; "
                        + "peer=; for p in speedtest.lax12.us.leaseweb.net speedtest.sfo12.us.leaseweb.net speedtest.sea11.us.leaseweb.net speedtest.dal13.us.leaseweb.net; do "
                        + "if timeout 25 iperf3 -c $p -t 2 >/dev/null 2>&1; then peer=$p; break; fi; done; "
                        + "if [ -z \"$peer\" ]; then echo NOPEER-all-public-peers-unavailable; else echo sweep-peer=$peer; "
                        + "bash tcpfit.sh sweep --peer $peer --nominal " + bw + " --yes; "
                        + "rate=$(grep ^RECOMMEND= /var/lib/tcpfit/sweep.result 2>/dev/null | cut -d= -f2); "
                        + "if [ -n \"$rate\" ]; then echo apply-shape=${rate}Mbit; bash tcpfit.sh shape --rate $rate; "
                        + "else echo no-knee-found-skip-shape; fi; fi; echo FULLDONE";
                launch = "nohup env TCPFIT_NO_TELEMETRY=1 TERM=xterm-256color bash -c '" + inner + "' "
                        + ">> tune.log 2>&1 < /dev/null & "
                        + "echo $! > tune.pid; echo STARTED; ";
            } else {
                launch = "nohup env TCPFIT_NO_TELEMETRY=1 TERM=xterm-256color bash tcpfit.sh "
                        + "tune --role proxy --bw " + bw + " >> tune.log 2>&1 < /dev/null & "
                        + "echo $! > tune.pid; echo STARTED; ";
            }
            String cmd = oneClickStartCmd("tcpfit", "tune.pid",
                    "mkdir -p /var/lib/tcpfit && touch /var/lib/tcpfit/no-telemetry; "
                            + "if " + downloadScript("tcpfit.sh", TCPFIT_URL) + "; then "
                            + "if echo \"" + TCPFIT_SHA256 + "  tcpfit.sh\" | sha256sum -c - 2>/dev/null | grep -q OK; then "
                            + "{ echo '== 调前留底 =='; tc qdisc show 2>/dev/null; ip route show 2>/dev/null | head -5; "
                            + "sysctl net.ipv4.tcp_congestion_control net.core.rmem_max net.core.wmem_max 2>/dev/null; "
                            + "echo '== 开始调优 =='; } > tune.log; "
                            + launch
                            + "else echo BADSHA; fi; else echo DOWNLOADFAIL; fi");
            String r = runExec(srv, cmd, 90).trim();
            callback.onResult(true, new JSONObject()
                    .put("started", r.contains("STARTED"))
                    .put("alreadyRunning", r.contains("ALREADY"))
                    .put("badSha", r.contains("BADSHA"))
                    .put("bw", bw)
                    .put("mode", full ? "full" : "basic")
                    .put("echo", r)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "启动调优失败：" + msg(e));
        }
    }

    private void doTuneState(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = oneClickStateCmd("tcpfit", "tune.pid", "tune.log",
                    "echo __SYSCTL__; sysctl net.ipv4.tcp_congestion_control net.core.rmem_max net.core.wmem_max 2>/dev/null; "
                            + "tc qdisc show 2>/dev/null | head -4; grep ^RECOMMEND= /var/lib/tcpfit/sweep.result 2>/dev/null; ",
                    1800);
            String r = runExec(srv, cmd, 30);
            boolean running = r.startsWith("RUNNING");
            String sysctl = "";
            String tail = "";
            int i1 = r.indexOf("__SYSCTL__");
            int i2 = r.indexOf("__TAIL__");
            if (i1 >= 0 && i2 > i1) sysctl = r.substring(i1 + "__SYSCTL__".length(), i2).trim();
            if (i2 >= 0) tail = stripAnsi(r.substring(i2 + "__TAIL__".length()).trim());
            callback.onResult(true, new JSONObject()
                    .put("running", running)
                    .put("sysctl", sysctl)
                    .put("tail", tail)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "读取调优状态失败：" + msg(e));
        }
    }

    private void doTuneRollback(JSONObject opts, PackCallback callback) {
        try {
            JSONObject srv = credsFor(opts);
            String cmd = "D=\"$(cat \"$HOME/.cache/sshtty/tcpfit.dir\" 2>/dev/null)\"; "
                    + "case \"$D\" in /tmp/tmp.*) ;; *) echo NOSCRIPT; exit 0;; esac; "
                    + "if [ ! -d \"$D\" ] || [ -L \"$D\" ]; then echo NOSCRIPT; exit 0; fi; "
                    + "cd \"$D\" || { echo NOSCRIPT; exit 0; }; "
                    + "if [ -f tune.pid ] && kill -0 \"$(cat tune.pid 2>/dev/null)\" 2>/dev/null; then echo BUSY; "
                    + "elif [ ! -f tcpfit.sh ] || [ -L tcpfit.sh ]; then echo NOSCRIPT; "
                    + "elif echo \"" + TCPFIT_SHA256 + "  tcpfit.sh\" | sha256sum -c - 2>/dev/null | grep -q OK; then "
                    + "{ echo '== 回滚调优 =='; } >> tune.log; "
                    + "nohup env TCPFIT_NO_TELEMETRY=1 TERM=xterm-256color bash tcpfit.sh rollback "
                    + ">> tune.log 2>&1 < /dev/null & echo $! > tune.pid; echo STARTED; "
                    + "else echo BADSHA; fi";
            String r = runExec(srv, cmd, 60).trim();
            callback.onResult(true, new JSONObject()
                    .put("started", r.contains("STARTED"))
                    .put("busy", r.contains("BUSY"))
                    .put("badSha", r.contains("BADSHA"))
                    .put("noScript", r.contains("NOSCRIPT"))
                    .put("echo", r)
                    .toString(), null);
        } catch (Exception e) {
            callback.onResult(false, null, "启动回滚失败：" + msg(e));
        }
    }

    private String msg(Exception e) {
        String m = e.getMessage();
        return m == null || m.length() == 0 ? e.getClass().getSimpleName() : m;
    }
}
