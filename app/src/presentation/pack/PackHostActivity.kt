package com.suanran.dreambox.presentation.pack

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.suanran.dreambox.data.logging.AppLogBuffer
import com.suanran.dreambox.core.contract.BackupPasswordException
import com.suanran.dreambox.core.contract.BackupPasswordRequiredException
import com.suanran.dreambox.core.contract.BackupRestoreConfirmationRequiredException
import com.suanran.dreambox.core.contract.BackupRestoreInspection
import com.suanran.dreambox.core.pack.PackBridgeDispatcher
import com.suanran.dreambox.core.pack.PackCallback
import com.suanran.dreambox.core.pack.PackTrust
import com.suanran.dreambox.core.pack.PackTrustEntry
import com.suanran.dreambox.locale.FlyTxt
import dalvik.system.DexClassLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通用功能包宿主：本体里唯一的包容器，不含任何具体包的逻辑。
 *
 * 做四件事：
 * 1) 把包目录当作 https://pack.local/ 提供给 WebView（shouldInterceptRequest）。
 * 2) 在网页脚本之前注入 Capacitor 官方 native-bridge.js 与 PluginHeaders，
 *    使包内网页按 Capacitor 约定调原生（window.androidBridge.postMessage）。
 * 3) 用 DexClassLoader 加载包内 plugins.dex 的桥入口，把调用以 JSON 转发给它。
 * 4) 包的事件经 Capacitor.fromNative(save=true) 推回网页的 addListener 回调。
 */
class PackHostActivity : Activity() {

    private lateinit var webView: WebView
    private var dispatcher: PackBridgeDispatcher? = null
    // C-24：桥分发线程池有界，页面脚本刷调用不能无限开线程。
    private val io = Executors.newFixedThreadPool(4)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** addListener 注册表：pluginId|eventName -> callbackId 集合。 */
    private val listeners = mutableMapOf<String, MutableSet<String>>()

    private lateinit var packDir: File
    private lateinit var trust: PackTrustEntry
    private var pluginHeadersJson: String = "[]"
    private var hostBackupAllowed: Boolean = false

    /** HostBackup 一次只跑一个：包内 JS 连点/刷调用不能叠弹口令框或并发读写 host-backup.zip。 */
    private val hostBackupBusy = AtomicBoolean(false)

    /** 当前宿主备份弹窗（仅主线程读写），onDestroy 时关掉，避免窗口泄漏。 */
    private var hostBackupDialog: AlertDialog? = null
    private var hostKernelAllowed: Boolean = false
    private var hostSectAllowed: Boolean = false
    private var hostRebirthAllowed: Boolean = false

    /**
     * C-01：桥只对当前主框架页面为本包 origin 时开放。外部页被导航拦截
     * 挡在 WebView 之外（改走系统浏览器），此标志是第二道闸：任何时刻
     * 主框架不在 https://<packId>.pack.local/ 上，postMessage 一律丢弃。
     */
    @Volatile
    private var bridgePageTrusted: Boolean = false

    /** 每包独立 origin，localStorage/IndexedDB 不跨包共享（C-09）。 */
    private val packOriginHost: String get() = "${trust.id}.pack.local"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 加固：加载功能包 dex 前再验一次宿主签名（DEBUG 包不查）
        if (!com.suanran.dreambox.BuildConfig.DEBUG &&
            !com.suanran.dreambox.security.IntegrityGuard.verify(this)
        ) {
            finish(); return
        }
        // 全面屏手势：内容延伸到系统栏之下，手势返回区域不被遮挡
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        val packId = intent.getStringExtra("pack_id") ?: run { finish(); return }
        val packName = intent.getStringExtra("pack_name") ?: packId
        val dirPath = intent.getStringExtra("pack_dir") ?: run { finish(); return }
        val entryClass = intent.getStringExtra("pack_entry_class") ?: ""
        packDir = File(dirPath)
        title = packName

        // C-02/C-03：宿主白名单为准。未登记的包拒绝打开；包目录内
        // pack.json 的 id/version/entry 必须与白名单一致，pack.json
        // 自声明的 host* 特权一律不作为授权依据。
        val trustEntry = PackTrust.entryOf(packId)
        if (trustEntry == null) {
            AppLogBuffer.forceAdd(Log.ERROR, "Pack", "未登记功能包拒绝打开 id=$packId")
            Toast.makeText(this, "未知功能包，已拒绝打开", Toast.LENGTH_LONG).show()
            finish(); return
        }
        trust = trustEntry
        val markerJson = runCatching {
            JSONObject(File(packDir, "pack.json").readText())
        }.getOrNull()
        if (markerJson == null ||
            markerJson.optString("id") != trust.id ||
            markerJson.optString("version") != trust.version ||
            entryClass != trust.entryClass
        ) {
            AppLogBuffer.forceAdd(
                Log.ERROR, "Pack",
                "功能包与宿主白名单不符，拒绝打开 id=$packId " +
                    "markerId=${markerJson?.optString("id")} markerVer=${markerJson?.optString("version")} entry=$entryClass",
            )
            Toast.makeText(this, "功能包校验失败，已拒绝打开", Toast.LENGTH_LONG).show()
            finish(); return
        }

        pluginHeadersJson = buildPluginHeaders()
        hostBackupAllowed = trust.allowsHostPlugin("HostBackup")
        hostKernelAllowed = trust.allowsHostPlugin("HostKernel")
        hostSectAllowed = trust.allowsHostPlugin("HostSect")
        hostRebirthAllowed = trust.allowsHostPlugin("HostRebirth")
        requestPackPermissions()
        dispatcher = loadDispatcher(entryClass)
        // 有原生入口的包 dex 校验/加载失败即整包拒绝，不留一个只有
        // 网页+宿主桥的半成品容器（iptest 等无桥包 pluginMethods 为空，
        // 但仍有入口类，同样要求 dex 通过校验）。
        if (dispatcher == null) {
            finish(); return
        }

        webView = WebView(this)
        setContentView(webView)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = false
            // C-01：不开多窗口，window.open 不得在本 WebView 内顶层导航到
            // 外部站（桥对象跨导航不摘除）；外部链接由导航拦截改走系统浏览器。
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
        }
        webView.addJavascriptInterface(AndroidBridge(), "androidBridge")
        webView.webViewClient = PackWebViewClient()
        // 没有 WebChromeClient 时 window.confirm() 恒返回 false、alert() 无声：
        // 包内带确认弹窗的按钮会表现为「点了没反应」（sshtty v4 完整版调优实测）。
        webView.webChromeClient = object : WebChromeClient() {
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@PackHostActivity)
                    .setMessage(message ?: "")
                    .setPositiveButton("确定") { _, _ -> result?.confirm() }
                    .setNegativeButton("取消") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@PackHostActivity)
                    .setMessage(message ?: "")
                    .setPositiveButton("好") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.confirm() }
                    .show()
                return true
            }

            // C-01：拒绝新建窗口；外部报告链接由 shouldOverrideUrlLoading
            // 拦截后交系统浏览器打开，不在本容器内加载。
            override fun onCreateWindow(
                view: WebView?, isDialog: Boolean, isUserGesture: Boolean,
                resultMsg: android.os.Message?,
            ): Boolean = false
        }
        bridgePageTrusted = true
        webView.loadUrl("https://$packOriginHost/index.html")
        // 全面屏手势返回（预测性返回）走 OnBackInvoked 体系、不会调用旧 onBackPressed 覆写，
        // 必须显式注册回调走同一套逻辑，否则手势一划就直接退出功能包（真机实测）。
        if (Build.VERSION.SDK_INT >= 33) {
            val cb = OnBackInvokedCallback { handleBack() }
            backInvokedCallback = cb
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb
            )
        }
    }

    private var backInvokedCallback: OnBackInvokedCallback? = null

    private fun handleBack() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else finish()
    }

    override fun onResume() {
        super.onResume()
        if (!::webView.isInitialized) return
        // 切到别的软件再回来时，WebView 的合成面可能已丢；只靠页面 resize 不会重绘
        // （尺寸没变时 xterm 画布会停在白屏）。回前台主动恢复并通知包页面刷新。
        webView.onResume()
        webView.requestLayout()
        webView.invalidate()
        webView.post {
            if (!::webView.isInitialized) return@post
            webView.evaluateJavascript("window.__packResume && window.__packResume();", null)
            webView.invalidate()
        }
        webView.postDelayed({
            if (!::webView.isInitialized) return@postDelayed
            webView.evaluateJavascript("window.__packResume && window.__packResume();", null)
            webView.invalidate()
        }, 160)
    }

    override fun onPause() {
        if (::webView.isInitialized) webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        // 关宿主备份弹窗会走其取消路径：清零口令、删待恢复文件、回 JS 取消。
        runCatching { hostBackupDialog?.dismiss() }
        hostBackupDialog = null
        if (Build.VERSION.SDK_INT >= 33) {
            backInvokedCallback?.let { runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) } }
            backInvokedCallback = null
        }
        runCatching { dispatcher?.release() }
        io.shutdownNow()
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("androidBridge")
            webView.destroy()
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        handleBack()
    }

    // ── 包元数据 ──────────────────────────────────────────────

    /**
     * PluginHeaders 只按宿主白名单生成（C-01/C-03）：pack.json 自声明的
     * pluginHeaders 不再原样下发，包多声明的方法 JS 侧连代理都生成不了，
     * native 侧分发还会再按白名单拒一次。
     */
    private fun buildPluginHeaders(): String {
        val headers = JSONArray()
        for ((pluginId, methods) in trust.pluginMethods) {
            val methodArr = JSONArray()
            for (m in methods.sorted()) {
                methodArr.put(JSONObject().put("name", m).put("rtype", "promise"))
            }
            methodArr.put(JSONObject().put("name", "addListener").put("rtype", "callback"))
            methodArr.put(JSONObject().put("name", "removeListener").put("rtype", "callback"))
            headers.put(JSONObject().put("name", pluginId).put("methods", methodArr))
        }
        return headers.toString()
    }

    /**
     * C-15：只申请宿主白名单内的权限；pack.json 多声明的敏感权限
     * （相机/定位/全文件等）直接忽略，不弹系统授权框。
     */
    private fun requestPackPermissions() {
        val missing = trust.permissions.filter {
            checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            runCatching { requestPermissions(missing.toTypedArray(), 4210) }
        }
    }

    private fun loadDispatcher(entryClass: String): PackBridgeDispatcher? {
        if (entryClass.isBlank()) return null
        val dex = File(packDir, "plugins.dex")
        if (!dex.isFile) return null
        // C-02 fail-closed：dexSha256 由 build-pack.sh 对实算 dex 生成
        // 并写入组装后的 pack.json（禁手填）。缺失/格式不对/与实算不符
        // 一律拒绝加载；宿主白名单钉死哈希（CI 回填）存在时还必须与之
        // 一致，整包替换（连 pack.json 一起换）也过不了。
        // 注意：旧版已装包没有 dexSha256，升级后会被拒绝，需在插件页
        // 重新下载新流水线打出的包——这是预期行为，不做 fail-open 兼容。
        val declaredDexSha = runCatching {
            JSONObject(File(packDir, "pack.json").readText()).optString("dexSha256")
        }.getOrDefault("").trim().lowercase()
        val actualDexSha = runCatching { sha256Hex(dex) }.getOrNull()
        val shaOk = actualDexSha != null &&
            declaredDexSha.matches(Regex("[0-9a-f]{64}")) &&
            actualDexSha.equals(declaredDexSha, ignoreCase = true) &&
            (trust.dexSha256.isBlank() ||
                actualDexSha.equals(trust.dexSha256.trim(), ignoreCase = true))
        if (!shaOk) {
            AppLogBuffer.forceAdd(
                Log.ERROR, "Pack",
                "原生代码 SHA-256 校验失败，拒绝加载 id=${trust.id} " +
                    "declared=${declaredDexSha.take(12)} pinned=${trust.dexSha256.take(12)} actual=${actualDexSha?.take(12)}",
            )
            Toast.makeText(this, "插件原生代码校验失败，已拒绝加载，请重新下载该插件", Toast.LENGTH_LONG).show()
            return null
        }
        return runCatching {
            // Android 14+：动态加载的 dex 必须只读。
            dex.setReadOnly()
            val optDir = File(codeCacheDir, "packdex").apply { mkdirs() }
            val loader = DexClassLoader(dex.absolutePath, optDir.absolutePath, null, javaClass.classLoader)
            val clazz = loader.loadClass(entryClass)
            val instance = clazz.getDeclaredConstructor().newInstance()
            (instance as? PackBridgeDispatcher)?.also {
                it.init(applicationContext) { pluginId, eventName, dataJson -> emitEvent(pluginId, eventName, dataJson) }
                AppLogBuffer.forceAdd(Log.INFO, "Pack", "原生代码加载成功 entry=$entryClass dir=${packDir.name}")
            }
        }.getOrElse {
            AppLogBuffer.forceAdd(
                Log.ERROR, "Pack",
                "原生代码加载失败 entry=$entryClass dir=${packDir.name}\n" + Log.getStackTraceString(it),
            )
            Toast.makeText(this, "插件原生代码加载失败：${it.message}", Toast.LENGTH_LONG).show()
            null
        }
    }

    // ── Capacitor 桥 ─────────────────────────────────────────

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun postMessage(message: String) {
            // C-01：主框架不在本包 origin 时桥整体关闭（外部页即使
            // somehow 加载进来也调不到原生）。
            if (!bridgePageTrusted) return
            if (message.length > MAX_BRIDGE_MESSAGE_BYTES) return
            val data = runCatching { JSONObject(message) }.getOrNull() ?: return
            val callbackId = data.optString("callbackId")
            val pluginId = data.optString("pluginId")
            val method = data.optString("methodName")
            val options = data.optJSONObject("options") ?: JSONObject()
            if (method == "addListener" || method == "removeListener") {
                // 监听只许挂在白名单插件上；注册表有上限（C-24）。
                if (!trust.pluginMethods.containsKey(pluginId)) {
                    sendResult(callbackId, success = false, dataJson = null, error = "插件未授权 $pluginId")
                    return
                }
                if (method == "addListener") {
                    val eventName = options.optString("eventName")
                    if (eventName.isNotBlank() && callbackId.isNotBlank()) {
                        val key = "$pluginId|$eventName"
                        synchronized(listeners) {
                            val total = listeners.values.sumOf { it.size }
                            if (total < MAX_LISTENERS) {
                                listeners.getOrPut(key) { mutableSetOf() }.add(callbackId)
                            }
                        }
                    }
                    sendResult(callbackId, success = true, dataJson = "{}", save = true)
                } else {
                    val target = options.optString("callbackId")
                    synchronized(listeners) { listeners.values.forEach { it.remove(target) } }
                    sendResult(callbackId, success = true, dataJson = "{}", save = false)
                }
                return
            }
            // C-01/C-03：native 侧方法白名单，pluginHeaders 之外的方法
            // （含自声明的 Host* 宿主桥）一律拒绝，不进 dispatcher。
            if (!trust.allows(pluginId, method)) {
                AppLogBuffer.forceAdd(Log.WARN, "Pack", "桥方法未授权已拒绝 ${trust.id} $pluginId.$method")
                sendResult(callbackId, success = false, dataJson = null, error = "该插件未授权调用 $pluginId.$method")
                return
            }
            // C-16：敏感方法宿主原生确认，确认不只靠页面 JS；
            // connect 接受新 hostkey 指纹时同样确认，指纹决定不由 JS 单独做主。
            // HostBackup 例外：它有更强的自有宿主流程（导出双口令框、导入
            // inspect 后敏感清单确认），不再叠一层通用确认框。
            val needsConfirm = (pluginId != "HostBackup" &&
                "$pluginId.$method" in PackTrust.sensitiveMethods) ||
                (pluginId == "SshTerm" && method == "connect" && options.optBoolean("acceptNewHostKey", false))
            if (needsConfirm) {
                mainHandler.post {
                    if (isFinishing || isDestroyed) {
                        sendResult(callbackId, success = false, dataJson = null, error = "已取消")
                        return@post
                    }
                    AlertDialog.Builder(this@PackHostActivity)
                        .setTitle("确认操作")
                        .setMessage(sensitiveConfirmText(pluginId, method))
                        .setPositiveButton("确定") { _, _ -> dispatchBridge(callbackId, pluginId, method, options) }
                        .setNegativeButton("取消") { _, _ ->
                            sendResult(callbackId, success = false, dataJson = null, error = "已取消")
                        }
                        .setOnCancelListener {
                            sendResult(callbackId, success = false, dataJson = null, error = "已取消")
                        }
                        .show()
                }
                return
            }
            dispatchBridge(callbackId, pluginId, method, options)
        }
    }

    private fun sensitiveConfirmText(pluginId: String, method: String): String = when ("$pluginId.$method") {
        "HostBackup.export" -> "将导出包含全部配置与凭据的全量备份，继续？"
        "HostBackup.import" -> "将用备份覆盖当前全部数据，继续？"
        "SshTerm.exportBackup" -> "将导出全部服务器凭据的加密迁移包，继续？"
        "SshTerm.importBackup" -> "将导入迁移包并可能覆盖现有服务器记录，继续？"
        "SshTerm.deleteServer" -> "将删除该服务器记录，继续？"
        "SshTerm.connect" -> "服务器指纹是首次出现或已变化，确认信任并继续连接？"
        "NodeForge.deleteDeployKey" -> "将删除部署钥匙，继续？"
        "NodeForge.importDeployKey", "NodeForge.genDeployKey" -> "将生成/导入部署钥匙，继续？"
        "NodeForge.importSubscription", "SshTerm.importSubscription" -> "将把节点订阅导入梦盒配置，继续？"
        "NodeForge.importLocalConfig" -> "将把本地配置导入梦盒，继续？"
        "NodeForge.saveTextFile" -> "将把文本文件写入公共下载目录，继续？"
        "WebDav.restorePrepare" -> "将从 WebDAV 下载备份准备恢复，继续？"
        "WebDav.saveConfig" -> "将保存 WebDAV 服务器与账号配置，继续？"
        else -> "确认执行 $pluginId.$method？"
    }

    private fun dispatchBridge(callbackId: String, pluginId: String, method: String, options: JSONObject) {
        when (pluginId) {
            "HostBackup" -> { handleHostBackup(callbackId, method, options); return }
            "HostKernel" -> { handleHostKernel(callbackId, method, options); return }
            "HostSect" -> { handleHostSect(callbackId, method, options); return }
            "HostRebirth" -> { handleHostRebirth(callbackId, method, options); return }
        }
        val current = dispatcher
        if (current == null) {
            sendResult(callbackId, success = false, dataJson = null, error = "插件原生代码不可用（$pluginId 未实现）")
            return
        }
        io.execute {
            val handled = runCatching {
                current.dispatch(pluginId, method, options.toString(), PackCallback { success, dataJson, error ->
                    sendResult(callbackId, success, dataJson, error)
                })
            }.onFailure {
                AppLogBuffer.forceAdd(
                    Log.ERROR, "Pack",
                    "dispatch 异常 $pluginId.$method dir=${packDir.name}\n" + Log.getStackTraceString(it),
                )
            }.getOrDefault(false)
            if (!handled) {
                sendResult(callbackId, success = false, dataJson = null, error = "插件未实现 $pluginId.$method")
            }
        }
    }

    // ── 高武门派桥（HostSect）─────────────────────────────────

    /** 七修流派的宿主侧定版：种子色与明暗必须与插件页 SECTS 一致，改一处须同步另一处。 */
    private data class SectDef(val seedArgb: Long, val dark: Boolean)

    private val sectDefs: Map<String, SectDef> = mapOf(
        "jian" to SectDef(0xFF0284C7L, true),
        "fu" to SectDef(0xFFF59E0BL, false), // 符修默认浅色（黄纸）；1.69 起山门页可明暗翻转，白卡坏页已在 BocchiCard 中央修复
        "zhen" to SectDef(0xFF6366F1L, true),
        "ti" to SectDef(0xFFEA580CL, true),
        "kuilei" to SectDef(0xFF0F766EL, true),
        "gui" to SectDef(0xFF16A34AL, true),
        "mo" to SectDef(0xFFDC2626L, true),
    )

    private val sectRankThresholds = intArrayOf(0, 60, 180, 400, 800, 1400, 2200)

    // 宗门品级：不入流(0)→九品(1)→…→一品(9)→圣地(10)，按总修为晋升；品级定名号（插件页名字表）、
    // 山门布局与资源：俸禄 = 品级×4/日，修炼加成 = 品级（单次修炼 = 20 + 品级）。
    private val sectGradeThresholds = intArrayOf(0, 100, 250, 450, 700, 1000, 1400, 1900, 2500, 3200, 4500)
    private val sectGradeNames = listOf("不入流", "九品", "八品", "七品", "六品", "五品", "四品", "三品", "二品", "一品", "圣地")

    private fun sectGradeOf(exp: Int): Int {
        var g = 0
        for (i in sectGradeThresholds.indices) if (exp >= sectGradeThresholds[i]) g = i
        return g
    }
    private val sectRankNames = listOf("炼气", "筑基", "金丹", "元婴", "化神", "炼虚", "大乘")
    // 身份与职位是两轨（1.74 用户定版）：身份＝弟子辈辈分，随修为自动晋升；
    // 职位＝任职（执事/长老/峰主都是差事、不是身份），修为解锁后自选，可任低不任高，亦可不就任。
    // 身份六档：杂役→外门→内门→核心→亲传（《弑天刃》弟子顶档是亲传）→道子（弟子辈顶点、宗门继承人）
    private val sectIdentityThresholds = intArrayOf(0, 60, 180, 400, 800, 1400)
    private val sectIdentityNames = listOf("杂役弟子", "外门弟子", "内门弟子", "核心弟子", "亲传弟子", "道子")

    private fun sectIdentityOf(exp: Int): Int {
        var g = 0
        for (i in sectIdentityThresholds.indices) if (exp >= sectIdentityThresholds[i]) g = i
        return g
    }

    // 职位六档：执事（管外门/内门）→长老（管杂役/外门/内门）→峰主（执掌一峰）→太上长老→掌门→老祖（4500，与圣地同期）
    private val sectPostThresholds = intArrayOf(1100, 1400, 1900, 2500, 3200, 4500)
    private val sectPostNames = listOf("执事", "长老", "峰主", "太上长老", "掌门", "老祖")

    /** 已解锁的最高职位下标，未解锁任何职位为 -1。 */
    /** 前世回响推导：每一世按结局/评价/配点偏科生出一道回响，两世之后成熟，成熟后在转世结算时另给点。 */
    private fun sectEchoOf(entry: JSONObject): Pair<String, Int> {
        val alloc = entry.optJSONObject("alloc")
        val kind = when {
            entry.optString("ending") == "feisheng" -> "登仙遗泽"
            entry.optString("eval") == "S" -> "威名远播"
            (alloc?.optInt("jiashi", 0) ?: 0) >= 150 -> "后人香火"
            (alloc?.optInt("renyuan", 0) ?: 0) >= 150 -> "故人之后"
            (alloc?.optInt("gengu", 0) ?: 0) >= 200 -> "天骄余烬"
            entry.optString("ending") == "bingjie" -> "兵解残念"
            else -> "旧世余痕"
        }
        val bonus = when (entry.optString("eval")) {
            "S" -> 40; "A" -> 30; "B" -> 20; "C" -> 12; else -> 8
        }
        return kind to bonus
    }

    private data class WorldDef(val id: String, val minLife: Int, val weight: Int, val systems: List<Pair<String, Int>>)

    /** 转世抽世：按配点加权随机世界与修炼体系（偏科定倾向、世数解锁更深的世界），结果持久化到本世。 */
    private fun sectRollWorldSystem(s: com.suanran.dreambox.data.store.AppSettingsStore, alloc: JSONObject) {
        fun a(k: String) = alloc.optInt(k, 0)
        val life = s.sectPtLife.value
        val worlds = listOf(
            WorldDef("cangwu", 1, 10, listOf("ling" to a("linggen"), "jian" to a("wuxing"))),
            WorldDef("gaoling", 1, 10 + a("linggen") / 10, listOf("ling" to a("linggen"), "jian" to a("wuxing"))),
            WorldDef("huanggu", 1, 10 + a("gengu") / 10, listOf("ti" to a("gengu"), "xue" to a("xuemai"))),
            WorldDef("jianzhong", 1, 10 + a("wuxing") / 10, listOf("jian" to a("wuxing"))),
            WorldDef("dongtian", 1, 10 + a("qiyun") / 10, listOf("ling" to a("linggen"), "ming" to a("tianming") + a("qiyun"))),
            WorldDef("huangchao", 1, 10 + a("jiashi") / 10, listOf("ling" to a("linggen"), "hongchen" to a("renyuan"))),
            WorldDef("hongchen", 1, 10 + a("renyuan") / 10, listOf("hongchen" to a("renyuan"), "ming" to a("tianming") + a("qiyun"))),
            WorldDef("qianji", 1, 10 + a("wuxing") / 20, listOf("qianji" to a("wuxing"), "ti" to a("gengu"))),
            WorldDef("wanshou", 1, 10 + a("xuemai") / 8, listOf("xue" to a("xuemai"))),
            WorldDef("minghai", 1, 10 + a("tianming") / 8, listOf("ming" to a("tianming") + a("qiyun"))),
            WorldDef("guixu", 25, 10, listOf("qianji" to a("wuxing"), "xue" to a("xuemai"))),
            WorldDef("jiehai", 75, 6 + sectGazeOf(s, alloc) * 4, listOf("ling" to a("linggen"), "ti" to a("gengu")))
        ).filter { life >= it.minLife }
        val seed = life * 1000003L + alloc.toString().hashCode().toLong() + s.sectLifeLog.value.length
        val rnd = kotlin.random.Random(seed)
        val total = worlds.sumOf { it.weight.coerceAtLeast(1) }
        var roll = rnd.nextInt(total)
        var picked = worlds.last()
        for (w in worlds) { roll -= w.weight.coerceAtLeast(1); if (roll < 0) { picked = w; break } }
        val stotal = picked.systems.sumOf { 10 + it.second / 10 }
        var sroll = rnd.nextInt(stotal)
        var sys = picked.systems.last().first
        for ((id, affv) in picked.systems) { sroll -= 10 + affv / 10; if (sroll < 0) { sys = id; break } }
        s.sectWorldId.set(picked.id)
        s.sectSystemId.set(sys)
    }

    /** 已修体系集合：碑林里每一世的体系 + 本世正在修的，去重。 */
    private fun sectSystemsCultivated(s: com.suanran.dreambox.data.store.AppSettingsStore): Set<String> {
        val set = mutableSetOf<String>()
        val log = runCatching { org.json.JSONArray(s.sectLifeLog.value.ifBlank { "[]" }) }.getOrDefault(org.json.JSONArray())
        for (i in 0 until log.length()) {
            val sys = log.optJSONObject(i)?.optString("system", "") ?: ""
            if (sys.isNotBlank()) set.add(sys)
        }
        if (s.sectSystemId.value.isNotBlank()) set.add(s.sectSystemId.value)
        return set
    }

    /** 回响成熟间隔：默认隔两世；廿五世（回响成溪）起隔一世即成熟。 */
    private fun sectEchoGap(life: Int): Int = if (life >= 25) 1 else 2

    /** 天道注视：根骨绝世之世（根骨≥200）每过一世，天道多注视一分；注视满 3 分开启伐天结局。 */
    private fun sectGazeOf(s: com.suanran.dreambox.data.store.AppSettingsStore, currentAlloc: JSONObject): Int {
        var g = if (currentAlloc.optInt("gengu", 0) >= 200) 1 else 0
        val log = runCatching { org.json.JSONArray(s.sectLifeLog.value.ifBlank { "[]" }) }.getOrDefault(org.json.JSONArray())
        for (i in 0 until log.length()) {
            val a = log.optJSONObject(i)?.optJSONObject("alloc")
            if ((a?.optInt("gengu", 0) ?: 0) >= 200) g++
        }
        return g
    }

    private fun sectPostEligibleOf(exp: Int): Int {
        var g = -1
        for (i in sectPostThresholds.indices) if (exp >= sectPostThresholds[i]) g = i
        return g
    }

    private fun sectSettings() =
        org.koin.core.context.GlobalContext.get().get<com.suanran.dreambox.data.store.AppSettingsStore>()

    // ── 轮回加点制（pack v35，用户 2026-11-05 定调：不要现在这套，完全按照轮回那种）──
    // 点数只来自这一世的作为：成就（grant）、每日修炼、俸禄、互动奖励（reward）。
    // 天数/配置/插件数的被动公式就此废除。境界靠花点突破（breakthrough），身份随境界，
    // 宗门品级与职位资格看本世功绩（累计获得点数）；一世终结走 rebirth 结算 → allocate 配点定下一世开局。
    private val sectBreakCosts = intArrayOf(60, 120, 220, 400, 600, 800)
    private val sectAllocKeys = listOf("gengu", "wuxing", "qiyun", "linggen", "jiashi", "renyuan", "xuemai", "tianming")

    private fun sectAllocOf(s: com.suanran.dreambox.data.store.AppSettingsStore): JSONObject {
        val out = JSONObject()
        val saved = runCatching { JSONObject(s.sectAlloc.value.ifBlank { "{}" }) }.getOrNull()
        for (k in sectAllocKeys) out.put(k, saved?.optInt(k, 0) ?: 0)
        return out
    }

    /** 此世评价：功绩 + 境界 + 职位资格 → 档位与结算倍率。 */
    private fun sectEvalOf(earned: Int, rank: Int, postEligible: Int): Pair<String, Double> {
        val score = earned + rank * 300 + (postEligible + 1) * 200
        return when {
            score >= 6000 -> "S" to 1.5
            score >= 4000 -> "A" to 1.3
            score >= 2500 -> "B" to 1.15
            score >= 1200 -> "C" to 1.0
            else -> "D" to 0.8
        }
    }

    private fun sectBreakCost(rank: Int, gengu: Int): Int =
        if (rank >= 6) -1 else Math.round(sectBreakCosts[rank] * (1.0 - minOf(0.5, gengu * 0.003))).toInt()

    /** 旧公式最后运行一次：把存量修为换算成本世功绩与已解锁境界，之后旧公式永不启用。 */
    private fun sectMigrateIfNeeded(s: com.suanran.dreambox.data.store.AppSettingsStore) {
        if (s.sectRankIdx.value >= 0 && s.sectPtMigrated.value) return
        val joinedAt = s.sectJoinedAt.value
        val days = if (joinedAt <= 0L) 0 else
            ((System.currentTimeMillis() - joinedAt) / 86_400_000L).toInt().coerceAtLeast(0)
        val profileCount = runCatching {
            File(filesDir, "imported").listFiles()?.count { it.isDirectory } ?: 0
        }.getOrDefault(0)
        val packCount = runCatching {
            File(filesDir, "packs").listFiles()
                ?.count { it.isDirectory && File(it, "pack.json").isFile } ?: 0
        }.getOrDefault(0)
        val legacyExp = days * 10 + profileCount * 25 + packCount * 20 + s.sectExpBonus.value
        if (s.sectRankIdx.value < 0) {
            var r = 0
            for (i in sectRankThresholds.indices) if (legacyExp >= sectRankThresholds[i]) r = i
            s.sectRankIdx.set(r)
        }
        if (!s.sectPtMigrated.value) {
            if (s.sectPtEarned.value == 0 && legacyExp > 0) s.sectPtEarned.set(legacyExp)
            s.sectPtMigrated.set(true)
        }
    }

    private fun sectStateJson(): String {
        val s = sectSettings()
        sectMigrateIfNeeded(s)
        val joinedAt = s.sectJoinedAt.value
        val days = if (joinedAt <= 0L) 0 else
            ((System.currentTimeMillis() - joinedAt) / 86_400_000L).toInt().coerceAtLeast(0)
        val profileCount = runCatching {
            File(filesDir, "imported").listFiles()?.count { it.isDirectory } ?: 0
        }.getOrDefault(0)
        val packCount = runCatching {
            File(filesDir, "packs").listFiles()
                ?.count { it.isDirectory && File(it, "pack.json").isFile } ?: 0
        }.getOrDefault(0)
        val earned = s.sectPtEarned.value
        val balance = s.sectPtBalance.value
        val rank = s.sectRankIdx.value.coerceIn(0, 6)
        val alloc = sectAllocOf(s)
        // 身份随境界晋升；上一世配点里的家世给新一世一个出身下限（嫡系不至沦为杂役）
        var identity = minOf(rank, 5)
        val jiashi = alloc.optInt("jiashi", 0)
        val identityFloor = when { jiashi >= 300 -> 2; jiashi >= 150 -> 1; else -> 0 }
        if (identity < identityFloor) identity = identityFloor
        // 职位独立一轨：choice=-1 自动（取最高解锁）、-2 不就任、0..5 自选职位下标
        var choice = s.sectPostChoice.value
        if (!s.sectPostMigrated.value) {
            val mapped = when (choice) {
                5 -> 0; 6 -> 1; 7 -> 2; 8 -> -1; 9 -> 4; 10 -> 5
                else -> choice
            }
            if (mapped != choice) s.sectPostChoice.set(mapped)
            s.sectPostMigrated.set(true)
            choice = mapped
        }
        val postEligible = sectPostEligibleOf(earned)
        val post = when {
            postEligible < 0 || choice == -2 -> -1
            choice in 0..postEligible -> choice
            else -> postEligible
        }
        val grade = sectGradeOf(earned)
        val (evalGrade, evalMult) = sectEvalOf(earned, rank, postEligible)
        return JSONObject().apply {
            put("sectId", s.sectPathId.value)
            put("joinedAt", joinedAt)
            put("days", days)
            put("profileCount", profileCount)
            put("packCount", packCount)
            put("expBonus", s.sectExpBonus.value)
            put("exp", earned) // 兼容字段：现为本世功绩（累计获得轮回点）
            put("points", balance)
            put("earned", earned)
            put("life", s.sectPtLife.value)
            put("alloc", alloc)
            put("pool", s.sectPtPool.value)
            put("allocPending", s.sectAllocPending.value)
            put("openingStones", s.sectOpeningStones.value)
            put("lifeLog", runCatching { org.json.JSONArray(s.sectLifeLog.value.ifBlank { "[]" }) }.getOrDefault(org.json.JSONArray()))
            put("gaze", sectGazeOf(s, sectAllocOf(s)))
            put("world", s.sectWorldId.value)
            put("system", s.sectSystemId.value)
            put("guiyiDone", s.sectGuiyi.value)
            put("guiyiSystems", org.json.JSONArray(sectSystemsCultivated(s).sorted()))
            put("echoes", org.json.JSONArray().apply {
                val claimed = s.sectEchoClaimed.value.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
                val logArr = runCatching { org.json.JSONArray(s.sectLifeLog.value.ifBlank { "[]" }) }.getOrDefault(org.json.JSONArray())
                for (i in 0 until logArr.length()) {
                    val e = logArr.optJSONObject(i) ?: continue
                    val from = e.optInt("life", 0)
                    val (kind, bonus) = sectEchoOf(e)
                    val status = when {
                        from in claimed -> "claimed"
                        from <= s.sectPtLife.value - sectEchoGap(s.sectPtLife.value) -> "matured"
                        else -> "growing"
                    }
                    put(JSONObject().apply {
                        put("fromLife", from)
                        put("kind", kind)
                        put("bonus", bonus)
                        put("status", status)
                        put("matureLife", from + sectEchoGap(s.sectPtLife.value))
                    })
                }
            })
            put("echoPending", run {
                val claimed = s.sectEchoClaimed.value.split(",").mapNotNull { it.trim().toIntOrNull() }.toSet()
                val logArr = runCatching { org.json.JSONArray(s.sectLifeLog.value.ifBlank { "[]" }) }.getOrDefault(org.json.JSONArray())
                var sum = 0
                for (i in 0 until logArr.length()) {
                    val e = logArr.optJSONObject(i) ?: continue
                    val from = e.optInt("life", 0)
                    if (from !in claimed && from <= s.sectPtLife.value - sectEchoGap(s.sectPtLife.value)) sum += sectEchoOf(e).second
                }
                sum
            })
            put("rankIndex", rank)
            put("rankName", sectRankNames[rank])
            put("identityIndex", identity)
            put("title", sectIdentityNames[identity])
            put("postIndex", post)
            put("postEligibleIndex", postEligible)
            put("eligibleIndex", postEligible)
            put("postChoice", choice)
            put("postName", if (post >= 0) sectPostNames[post] else "")
            put("nextThreshold", if (rank + 1 < sectRankThresholds.size) sectRankThresholds[rank + 1] else -1)
            put("nextBreakCost", sectBreakCost(rank, alloc.optInt("gengu", 0)))
            put("gradeIndex", grade)
            put("gradeName", sectGradeNames[grade])
            put("nextGradeThreshold", if (grade + 1 < sectGradeThresholds.size) sectGradeThresholds[grade + 1] else -1)
            put("salary", grade * 4)
            put("cultGain", 20 + grade + s.sectSeriesBonus.value)
            put("seriesBonus", s.sectSeriesBonus.value)
            put("rewardLog", s.sectRewardLog.value)
            put("lastSalaryDay", s.sectLastSalaryDay.value)
            put("lastCultivateDay", s.sectLastCultivateDay.value)
            put("evalGrade", evalGrade)
            put("evalMult", evalMult)
            put("today", java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date()))
            put("seedArgb", s.themeAccentColorArgb.value)
            put("themeMode", s.themeMode.value.name)
        }.toString()
    }

    /** 境界到了，整个 App 的布局跟着变：不是插件页自娱自乐，本体设置同步落盘、重启生效。 */
    private fun applySectRankLayout(rank: Int) {
        val s = sectSettings()
        s.topBarBlurEnabled.set(rank >= 2)
        s.animationEnabled.set(rank >= 3)
        s.bottomBarAutoHide.set(rank < 4)
        s.pageScale.set(
            when {
                rank <= 0 -> 0.98f
                rank >= 6 -> 1.03f
                rank >= 4 -> 1.02f
                else -> 1.0f
            }
        )
    }

    /**
     * 宿主门派桥：只有 pack.json 声明 "hostSect": true 的包能调。
     * 选修 = 把该流派的种子色/明暗写进本体主题（全 App 换装）；境界由宿主按真实使用数据算，
     * 插件页只能展示与领每日修炼加成，改不了境界本身。
     */
    private fun handleHostSect(callbackId: String, method: String, options: JSONObject) {
        if (!hostSectAllowed) {
            sendResult(callbackId, success = false, dataJson = null, error = "该插件未声明 hostSect 权限")
            return
        }
        io.execute {
            val result = runCatching {
                val s = sectSettings()
                when (method) {
                    "state" -> sectStateJson()
                    "choose" -> {
                        val sectId = options.optString("sectId")
                        val def = sectDefs[sectId] ?: throw IllegalArgumentException("未知流派 $sectId")
                        if (s.sectJoinedAt.value <= 0L) s.sectJoinedAt.set(System.currentTimeMillis())
                        s.sectPathId.set(sectId)
                        s.themeAccentColorArgb.set(def.seedArgb)
                        s.themeMode.set(
                            if (def.dark) com.suanran.dreambox.core.model.ThemeMode.Dark
                            else com.suanran.dreambox.core.model.ThemeMode.Light
                        )
                        // 门派引导走完，旧的新手引导不再弹
                        s.homePreviewGuideShown.set(true)
                        val st = JSONObject(sectStateJson())
                        applySectRankLayout(st.optInt("rankIndex", 0))
                        sectStateJson()
                    }
                    "cultivate" -> {
                        if (s.sectPathId.value.isBlank()) throw IllegalStateException("先选一个流派再修炼")
                        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                            .format(java.util.Date())
                        if (s.sectLastCultivateDay.value == today) throw IllegalStateException("今日已修炼，明日再来")
                        val gain = JSONObject(sectStateJson()).optInt("cultGain", 20)
                        s.sectLastCultivateDay.set(today)
                        s.sectPtBalance.set(s.sectPtBalance.value + gain)
                        s.sectPtEarned.set(s.sectPtEarned.value + gain)
                        val st = JSONObject(sectStateJson())
                        applySectRankLayout(st.optInt("rankIndex", 0))
                        sectStateJson()
                    }
                    "setDark" -> {
                        // 明暗翻转：不改门派，只翻本体明暗（种子色不动）
                        val dark = options.optBoolean("dark", true)
                        s.themeMode.set(
                            if (dark) com.suanran.dreambox.core.model.ThemeMode.Dark
                            else com.suanran.dreambox.core.model.ThemeMode.Light
                        )
                        sectStateJson()
                    }
                    "salary" -> {
                        // 宗门俸禄：每日一次，数额由品级定（不入流没有俸禄）
                        if (s.sectPathId.value.isBlank()) throw IllegalStateException("先选一个流派再领俸禄")
                        val st0 = JSONObject(sectStateJson())
                        val grade = st0.optInt("gradeIndex", 0)
                        if (grade <= 0) throw IllegalStateException("不入流的宗门没有俸禄，先晋品再说")
                        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                            .format(java.util.Date())
                        if (s.sectLastSalaryDay.value == today) throw IllegalStateException("今日俸禄已领过")
                        s.sectLastSalaryDay.set(today)
                        val sal = st0.optInt("salary", 0)
                        s.sectPtBalance.set(s.sectPtBalance.value + sal)
                        s.sectPtEarned.set(s.sectPtEarned.value + sal)
                        val st = JSONObject(sectStateJson())
                        applySectRankLayout(st.optInt("rankIndex", 0))
                        sectStateJson()
                    }
                    "choosePost" -> {
                        // 自选职位：index=-1 自动（随修为取最高解锁）、-2 不就任、0..5 职位下标（须已解锁）
                        val idx = options.optInt("index", -1)
                        when {
                            idx == -1 -> s.sectPostChoice.set(-1)
                            idx == -2 -> s.sectPostChoice.set(-2)
                            idx in sectPostNames.indices -> {
                                val st0 = JSONObject(sectStateJson())
                                if (idx > st0.optInt("postEligibleIndex", -1)) throw IllegalStateException("修为未到，还当不了${sectPostNames[idx]}")
                                s.sectPostChoice.set(idx)
                            }
                            else -> throw IllegalArgumentException("未知职位")
                        }
                        s.sectPostMigrated.set(true)
                        sectStateJson()
                    }
                    "cheat" -> {
                        // 修改器（用户自备面板）：新制下直接设定轮回点/功绩/境界；
                        // legacy 键 expBonus/expDelta 映射为功绩（境界按旧门槛一并换算，品级/职位资格随功绩）
                        sectMigrateIfNeeded(s)
                        if (options.has("points")) {
                            s.sectPtBalance.set(options.optInt("points").coerceIn(0, 999999))
                        }
                        if (options.has("earned")) {
                            s.sectPtEarned.set(options.optInt("earned").coerceIn(0, 999999))
                        }
                        if (options.has("rank")) {
                            s.sectRankIdx.set(options.optInt("rank").coerceIn(0, 6))
                        }
                        if (options.has("expBonus")) {
                            val v = options.optInt("expBonus").coerceIn(0, 999999)
                            s.sectPtEarned.set(v)
                            var r = 0
                            for (i in sectRankThresholds.indices) if (v >= sectRankThresholds[i]) r = i
                            s.sectRankIdx.set(r)
                        }
                        if (options.has("expDelta")) {
                            val v = (s.sectPtEarned.value + options.optInt("expDelta")).coerceIn(0, 999999)
                            s.sectPtEarned.set(v)
                            var r = 0
                            for (i in sectRankThresholds.indices) if (v >= sectRankThresholds[i]) r = i
                            s.sectRankIdx.set(r)
                        }
                        val st = JSONObject(sectStateJson())
                        applySectRankLayout(st.optInt("rankIndex", 0))
                        sectStateJson()
                    }
                    "reward" -> {
                        // 互动奖励（1.77）：数额与每日上限由宿主定版，插件只报 kind/result，防刷靠宿主台账
                        if (s.sectPathId.value.isBlank()) throw IllegalStateException("先选一个流派")
                        val kind = options.optString("kind")
                        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                            .format(java.util.Date())
                        if (kind == "series") {
                            // 功法系列集齐：永久修炼加成 +2/系列，一次性领取
                            val sid = options.optString("series")
                            if (sid.isBlank()) throw IllegalArgumentException("缺 series")
                            val claimed = s.sectSeriesClaimed.value.split(",").filter { it.isNotBlank() }
                            if (sid in claimed) throw IllegalStateException("这个系列的加成已经领过")
                            s.sectSeriesClaimed.set((claimed + sid).joinToString(","))
                            s.sectSeriesBonus.set(s.sectSeriesBonus.value + 2)
                            return@runCatching sectStateJson()
                        }
                        val counts = mutableMapOf<String, Int>()
                        val saved = s.sectRewardLog.value
                        if (saved.startsWith("$today|")) {
                            saved.removePrefix("$today|").split(",").forEach { part ->
                                val kv = part.split("=")
                                if (kv.size == 2) counts[kv[0]] = kv[1].toIntOrNull() ?: 0
                            }
                        }
                        val result = options.optString("result")
                        // 静室（洞府设施，经 series 通道领过 "jingshi1"）让奇遇每日多 1 次
                        val eventLimit = 2 +
                            if (s.sectSeriesClaimed.value.split(",").contains("jingshi1")) 1 else 0
                        val (amount, limit) = when (kind) {
                            "spar" -> (if (result == "win") 20 else 6) to 3
                            "alchemy" -> (when (result) {
                                "perfect" -> 18; "fine" -> 10; else -> 3
                            }) to 3
                            "event" -> options.optInt("amount", 0).coerceIn(0, 20) to eventLimit
                            "lecture" -> 10 to 1
                            "patrol" -> 8 to 1
                            "tome_dup" -> 3 to 2
                            "garden" -> options.optInt("amount", 0).coerceIn(0, 8) to 1
                            else -> throw IllegalArgumentException("未知奖励 $kind")
                        }
                        val used = counts[kind] ?: 0
                        if (used >= limit) throw IllegalStateException("今日次数已用完")
                        counts[kind] = used + 1
                        s.sectRewardLog.set(today + "|" + counts.entries.joinToString(",") { "${it.key}=${it.value}" })
                        if (amount > 0) {
                            s.sectPtBalance.set(s.sectPtBalance.value + amount)
                            s.sectPtEarned.set(s.sectPtEarned.value + amount)
                        }
                        val st = JSONObject(sectStateJson())
                        applySectRankLayout(st.optInt("rankIndex", 0))
                        sectStateJson()
                    }
                    "grant" -> {
                        // 成就产点（轮回加点制的点数源头）：插件报成就 id 与点数，宿主持本世台账，
                        // 同一成就一世只发一次——插件重渲染/补报不会重复产点。
                        if (s.sectPathId.value.isBlank()) throw IllegalStateException("先选一个流派")
                        val gid = options.optString("id")
                        if (gid.isBlank()) throw IllegalArgumentException("缺成就 id")
                        val pts = options.optInt("points", 0).coerceIn(0, 500)
                        val granted = s.sectGranted.value.split(",").filter { it.isNotBlank() }
                        if (pts > 0 && gid !in granted) {
                            s.sectGranted.set((granted + gid).joinToString(","))
                            s.sectPtBalance.set(s.sectPtBalance.value + pts)
                            s.sectPtEarned.set(s.sectPtEarned.value + pts)
                        }
                        sectStateJson()
                    }
                    "breakthrough" -> {
                        // 境界不再随时间自动涨：花轮回点突破，根骨配点给花费折扣（每点 -3%）
                        if (s.sectPathId.value.isBlank()) throw IllegalStateException("先选一个流派再突破")
                        sectMigrateIfNeeded(s)
                        val rank = s.sectRankIdx.value.coerceIn(0, 6)
                        if (rank >= 6) throw IllegalStateException("已至大乘绝巅，再往上就是成仙路了")
                        val cost = sectBreakCost(rank, sectAllocOf(s).optInt("gengu", 0))
                        if (s.sectPtBalance.value < cost) throw IllegalStateException("轮回点不足：突破${sectRankNames[rank + 1]}需 $cost 点，你有 ${s.sectPtBalance.value} 点")
                        s.sectPtBalance.set(s.sectPtBalance.value - cost)
                        s.sectRankIdx.set(rank + 1)
                        applySectRankLayout(rank + 1)
                        sectStateJson()
                    }
                    "rebirth" -> sectDoRebirth(s, options.optString("ending"))
                    "allocate" -> sectDoAllocate(s, options.optJSONObject("alloc"))
                    "claimOpening" -> {
                        // 轮回包配点时托管的开局灵石，门派包领取后清零（一世一次）
                        s.sectOpeningStones.set(0)
                        sectStateJson()
                    }
                    "leave" -> {
                        s.sectPathId.set("")
                        s.themeAccentColorArgb.set(0xFF138A74L)
                        s.themeMode.set(com.suanran.dreambox.core.model.ThemeMode.Auto)
                        applySectRankLayout(1)
                        sectStateJson()
                    }
                    else -> throw IllegalArgumentException("未知方法 $method")
                }
            }
            result.onSuccess { data ->
                sendResult(callbackId, success = true, dataJson = data, error = null)
            }.onFailure { e ->
                AppLogBuffer.forceAdd(Log.ERROR, "Pack", "HostSect.$method 失败\n" + Log.getStackTraceString(e))
                sendResult(callbackId, success = false, dataJson = null, error = e.message ?: "门派桥失败")
            }
        }
    }

    /** 转世结算（HostSect 与 HostRebirth 共用）：评价×结局加成得点池，本世账目清零，入待配点阶段。 */
    private fun sectDoRebirth(s: com.suanran.dreambox.data.store.AppSettingsStore, ending: String): String {
        if (s.sectPathId.value.isBlank()) throw IllegalStateException("先选一个流派")
        sectMigrateIfNeeded(s)
        val rank = s.sectRankIdx.value.coerceIn(0, 6)
        val dyingAlloc = sectAllocOf(s)
        val endingBonus = when (ending) {
            "fatian" -> {
                if (rank < 6) throw IllegalStateException("伐天需大乘绝巅")
                val gz = sectGazeOf(s, dyingAlloc)
                if (gz < 3) throw IllegalStateException("天道注视未满 3 分，还不到问天的时候")
                if (s.sectPtLife.value >= 75 && gz >= 5) 600 else 300
            }
            "guiyi" -> {
                if (rank < 6) throw IllegalStateException("万法归一需大乘绝巅")
                if (s.sectPtLife.value < 100) throw IllegalStateException("百世未满，还差 ${100 - s.sectPtLife.value} 世")
                val cultivated = sectSystemsCultivated(s).size
                if (cultivated < 7) throw IllegalStateException("七大体系未修全，还差 ${7 - cultivated} 门")
                2000
            }
            "chengxian" -> {
                if (rank < 6) throw IllegalStateException("百世成仙需大乘绝巅")
                if (s.sectPtLife.value < 100) throw IllegalStateException("百世未满，还差 ${100 - s.sectPtLife.value} 世")
                1000
            }
            "feisheng" -> { if (rank < 6) throw IllegalStateException("飞升需大乘绝巅"); 150 }
            "zuohua" -> { if (rank < 5) throw IllegalStateException("坐化需炼虚以上"); 80 }
            "bingjie" -> { if (rank < 2) throw IllegalStateException("兵解需金丹以上"); 50 }
            else -> throw IllegalArgumentException("未知结局 $ending")
        }
        val earned = s.sectPtEarned.value
        val (evalGrade, mult) = sectEvalOf(earned, rank, sectPostEligibleOf(earned))
        // 遗产回响：成熟且未领取的前世回响在本次结算另给点，并记入已领取台账
        val dyingLife = s.sectPtLife.value
        val claimed = s.sectEchoClaimed.value.split(",").mapNotNull { it.trim().toIntOrNull() }.toMutableSet()
        var echoBonus = 0
        run {
            val logArr = runCatching { org.json.JSONArray(s.sectLifeLog.value.ifBlank { "[]" }) }.getOrDefault(org.json.JSONArray())
            for (i in 0 until logArr.length()) {
                val e = logArr.optJSONObject(i) ?: continue
                val from = e.optInt("life", 0)
                if (from !in claimed && from <= dyingLife - sectEchoGap(dyingLife)) {
                    echoBonus += sectEchoOf(e).second
                    claimed.add(from)
                }
            }
        }
        // 血脉（里程碑维度）：每 10 点结算倍率 +2%，上限 +40%；天命：每 10 点多留 1% 功绩化点，上限 30%
        val bloodMult = 1.0 + minOf(0.40, dyingAlloc.optInt("xuemai", 0) * 0.002)
        val fateKeep = earned * minOf(0.30, dyingAlloc.optInt("tianming", 0) * 0.01)
        val pool = (Math.round((s.sectPtBalance.value + earned * 0.1 + fateKeep) * mult * bloodMult * (if (s.sectGuiyi.value) 1.1 else 1.0)) + endingBonus + echoBonus).toInt()
        if (ending == "guiyi") s.sectGuiyi.set(true)
        // 碑林台账：先把这一世记进前世录，再清账
        val log = runCatching { org.json.JSONArray(s.sectLifeLog.value.ifBlank { "[]" }) }.getOrDefault(org.json.JSONArray())
        log.put(JSONObject().apply {
            put("life", s.sectPtLife.value)
            put("ending", ending)
            put("eval", evalGrade)
            put("earned", earned)
            put("pool", pool)
            put("alloc", dyingAlloc)
            put("world", s.sectWorldId.value)
            put("system", s.sectSystemId.value)
        })
        s.sectEchoClaimed.set(claimed.joinToString(","))
        s.sectLifeLog.set(log.toString())
        s.sectPtLife.set(s.sectPtLife.value + 1)
        s.sectPtPool.set(pool)
        s.sectAllocPending.set(true)
        s.sectPtBalance.set(0)
        s.sectPtEarned.set(0)
        s.sectGranted.set("")
        s.sectRankIdx.set(0)
        s.sectPostChoice.set(-1)
        s.sectLastCultivateDay.set("")
        s.sectLastSalaryDay.set("")
        s.sectRewardLog.set("")
        s.sectSeriesClaimed.set("")
        s.sectSeriesBonus.set(0)
        applySectRankLayout(0)
        return sectStateJson()
    }

    /** 转世配点（自由数值制）：六维直接填点数、总和不超点池；剩下的转入新一世余额，家世折开局灵石托管。 */
    private fun sectDoAllocate(s: com.suanran.dreambox.data.store.AppSettingsStore, a: JSONObject?): String {
        if (!s.sectAllocPending.value) throw IllegalStateException("当前不在转世配点阶段")
        if (a == null) throw IllegalArgumentException("缺 alloc")
        val clean = JSONObject()
        var sum = 0
        for (k in sectAllocKeys) {
            val v = a.optInt(k, 0).coerceIn(0, 999999)
            clean.put(k, v)
            sum += v
        }
        if (sum > s.sectPtPool.value) throw IllegalStateException("点数不够：点池 ${s.sectPtPool.value}，这套配点要 $sum")
        s.sectAlloc.set(clean.toString())
        s.sectPtBalance.set(s.sectPtPool.value - sum)
        s.sectPtPool.set(0)
        s.sectAllocPending.set(false)
        s.sectOpeningStones.set(clean.optInt("jiashi", 0) * 50)
        sectRollWorldSystem(s, clean)
        return sectStateJson()
    }

    /**
     * 轮回桥（轮回独立包专用）：只有 pack.json 声明 "hostRebirth": true 的包能调。
     * 账本与门派桥共用同一套存储：门派包负责产点与现世突破，轮回包负责转世、配点与前世碑林。
     */
    private fun handleHostRebirth(callbackId: String, method: String, options: JSONObject) {
        if (!hostRebirthAllowed) {
            sendResult(callbackId, success = false, dataJson = null, error = "该插件未声明 hostRebirth 权限")
            return
        }
        io.execute {
            val result = runCatching {
                val s = sectSettings()
                when (method) {
                    "state" -> sectStateJson()
                    "rebirth" -> sectDoRebirth(s, options.optString("ending"))
                    "allocate" -> sectDoAllocate(s, options.optJSONObject("alloc"))
                    else -> throw IllegalArgumentException("未知方法 $method")
                }
            }
            result.onSuccess { data ->
                sendResult(callbackId, success = true, dataJson = data, error = null)
            }.onFailure { e ->
                AppLogBuffer.forceAdd(Log.ERROR, "Pack", "HostRebirth.$method 失败\n" + Log.getStackTraceString(e))
                sendResult(callbackId, success = false, dataJson = null, error = e.message ?: "轮回桥失败")
            }
        }
    }

    /**
     * 宿主备份桥（插件化 WebDAV 等包用）：只有宿主白名单允许 HostBackup 的包能调。
     *
     * 协议与旧包兼容：方法名仍是 export/import，文件仍是包目录固定名
     * host-backup.zip，成功结果仍含 file（export 另含 size），包侧无需改。
     * 变化只在宿主侧流程，口令永远不经包内 JS：
     * - export：宿主原生口令框（双输入、至少 8 位）→ exportEncryptedBackup
     *   加密写包目录。不再明文导出，也不接受 JS 在 options 里传口令。
     * - import：先 inspectBackup → 宿主原生敏感清单/明文警告确认 → 带
     *   confirmSensitiveItems/acknowledgePlaintextBackup 标志恢复。加密包先弹
     *   宿主口令框，错口令留在流程内报错可重试；旧明文包走清单确认后恢复。
     * - 取消/失败/成功都清零口令；import 的 host-backup.zip 终局即删
     *   （错口令重试期间保留），export 取消/失败删残留与半成品。
     * 口令不进日志、不回传 JS（结果与错误文案都不含口令）。
     */
    private fun handleHostBackup(callbackId: String, method: String, options: JSONObject) {
        // options 不读：文件名固定，口令只许宿主框输入，JS 传什么都不采信。
        if (!hostBackupAllowed) {
            sendResult(callbackId, success = false, dataJson = null, error = "该插件未声明 hostBackup 权限")
            return
        }
        if (method != "export" && method != "import") {
            sendResult(callbackId, success = false, dataJson = null, error = "未知方法 $method")
            return
        }
        if (!hostBackupBusy.compareAndSet(false, true)) {
            sendResult(
                callbackId, success = false, dataJson = null,
                error = FlyTxt.MetaFeature.Backup.PackBackupBusy,
            )
            return
        }
        if (method == "export") {
            mainHandler.post { showHostBackupExportDialog(callbackId) }
        } else {
            inspectHostBackup(callbackId, password = null)
        }
    }

    private fun hostBackupFile(): File = File(packDir, "host-backup.zip")

    private fun hostBackupRepo() =
        org.koin.core.context.GlobalContext.get()
            .get<com.suanran.dreambox.core.contract.BackupDataSource>()

    /** 终局：释放 busy 并回 JS。调用前须已清零口令、处理好文件。 */
    private fun finishHostBackup(callbackId: String, success: Boolean, dataJson: String?, error: String?) {
        hostBackupBusy.set(false)
        sendResult(callbackId, success, dataJson, error)
    }

    private fun cancelHostBackup(callbackId: String, deleteFile: Boolean) {
        if (deleteFile) runCatching { hostBackupFile().delete() }
        finishHostBackup(
            callbackId, success = false, dataJson = null,
            error = FlyTxt.MetaFeature.Backup.PackBackupCancelled,
        )
    }

    private fun failHostBackup(callbackId: String, method: String, e: Throwable, deleteFile: Boolean) {
        // 只记方法与堆栈，绝不记 options/口令；错误回 JS 的文案同样不含口令。
        AppLogBuffer.forceAdd(Log.ERROR, "Pack", "HostBackup.$method 失败\n" + Log.getStackTraceString(e))
        if (deleteFile) runCatching { hostBackupFile().delete() }
        finishHostBackup(callbackId, success = false, dataJson = null, error = e.message ?: "备份桥失败")
    }

    /** io 池已关停（Activity 销毁竞态）时走取消终局，不让 busy/口令悬空。 */
    private fun executeHostBackupIo(onRejected: () -> Unit, block: () -> Unit) {
        try {
            io.execute { block() }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            onRejected()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun hostBackupPasswordField(hint: String): EditText = EditText(this).apply {
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        isSingleLine = true
        // 口令框不参与自动填充/学习，避免口令被输入法或填充服务留存。
        if (Build.VERSION.SDK_INT >= 26) {
            importantForAutofill = android.view.View.IMPORTANT_FOR_AUTOFILL_NO
        }
    }

    /** 取出口令并立即清空输入框；不经 String 中转。 */
    private fun takePassword(field: EditText): CharArray {
        val chars = CharArray(field.length())
        if (chars.isNotEmpty()) field.text.getChars(0, chars.size, chars, 0)
        field.text.clear()
        return chars
    }

    /**
     * 宿主备份弹窗骨架（主线程调用）：确定按钮校验不过不关框（[onPositive]
     * 返回 false）；取消/返回键/点外/onDestroy 关闭统一走 [onCancel] 一次。
     */
    private fun showHostBackupDialog(
        title: String,
        confirmText: String,
        content: android.view.View,
        onPositive: () -> Boolean,
        onCancel: () -> Unit,
    ) {
        if (isFinishing || isDestroyed) {
            onCancel()
            return
        }
        val settled = AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(content)
            .setPositiveButton(confirmText, null)
            .setNegativeButton(FlyTxt.Component.Button.Cancel, null)
            .setOnDismissListener {
                if (hostBackupDialog === it) hostBackupDialog = null
                if (!settled.get()) onCancel()
            }
            .create()
        hostBackupDialog = dialog
        runCatching { dialog.show() }.onFailure {
            hostBackupDialog = null
            if (settled.compareAndSet(false, true)) onCancel()
            return
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (onPositive()) {
                settled.set(true)
                dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setOnClickListener { dialog.dismiss() }
    }

    private fun hostBackupDialogColumn(vararg views: android.view.View): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
            views.forEach { addView(it) }
        }

    // ── export：宿主口令框 → 加密导出 ──────────────────────────

    private fun showHostBackupExportDialog(callbackId: String) {
        val summary = TextView(this).apply {
            text = FlyTxt.MetaFeature.Backup.ExportPasswordSummary + "\n" +
                FlyTxt.MetaFeature.Backup.PackBackupPasswordHostOnly
        }
        val passwordField = hostBackupPasswordField(FlyTxt.MetaFeature.Backup.PasswordLabel)
        val confirmField = hostBackupPasswordField(FlyTxt.MetaFeature.Backup.PasswordConfirmLabel)
        val errorView = TextView(this).apply { visibility = android.view.View.GONE }
        showHostBackupDialog(
            title = FlyTxt.MetaFeature.Backup.ExportPasswordTitle,
            confirmText = FlyTxt.MetaFeature.Backup.BackupTitle,
            content = hostBackupDialogColumn(summary, passwordField, confirmField, errorView),
            onPositive = {
                val password = takePassword(passwordField)
                val confirm = takePassword(confirmField)
                val error = when {
                    password.size < 8 -> FlyTxt.MetaFeature.Backup.PasswordTooShort
                    !password.contentEquals(confirm) -> FlyTxt.MetaFeature.Backup.PasswordMismatch
                    else -> null
                }
                confirm.fill('\u0000')
                if (error != null) {
                    password.fill('\u0000')
                    errorView.text = error
                    errorView.visibility = android.view.View.VISIBLE
                    false
                } else {
                    // 口令所有权转交导出任务，用后清零。
                    runHostBackupExport(callbackId, password)
                    true
                }
            },
            onCancel = {
                passwordField.text.clear()
                confirmField.text.clear()
                // 取消也清掉可能残留的旧备份文件，不留明文在包目录。
                cancelHostBackup(callbackId, deleteFile = true)
            },
        )
    }

    private fun runHostBackupExport(callbackId: String, password: CharArray) {
        executeHostBackupIo(onRejected = {
            password.fill('\u0000')
            cancelHostBackup(callbackId, deleteFile = true)
        }) {
            val out = hostBackupFile()
            val result = runCatching {
                // 覆盖前先清掉可能残留的旧明文全量备份（C-28）。
                runCatching { out.delete() }
                kotlinx.coroutines.runBlocking {
                    java.io.FileOutputStream(out).use { hostBackupRepo().exportEncryptedBackup(it, password) }
                }
                JSONObject().put("file", out.name).put("size", out.length())
                    .put("encrypted", true).toString()
            }
            password.fill('\u0000')
            result.onSuccess { data -> finishHostBackup(callbackId, success = true, dataJson = data, error = null) }
                .onFailure { e -> failHostBackup(callbackId, "export", e, deleteFile = true) }
        }
    }

    // ── import：inspect →（口令）→ 清单确认 → 带标志恢复 ────────

    /**
     * 检查待恢复包。[password] 所有权转入本函数：错口令/失败清零；
     * 检查通过则留给清单确认后的恢复，恢复/取消时清零。
     */
    private fun inspectHostBackup(callbackId: String, password: CharArray?) {
        executeHostBackupIo(onRejected = {
            password?.fill('\u0000')
            cancelHostBackup(callbackId, deleteFile = true)
        }) {
            val input = hostBackupFile()
            if (!input.isFile) {
                password?.fill('\u0000')
                finishHostBackup(
                    callbackId, success = false, dataJson = null,
                    error = FlyTxt.MetaFeature.Backup.PackBackupMissingFile,
                )
                return@executeHostBackupIo
            }
            val result = runCatching {
                kotlinx.coroutines.runBlocking {
                    java.io.FileInputStream(input).use { hostBackupRepo().inspectBackup(it, password) }
                }
            }
            result.onSuccess { inspection ->
                mainHandler.post { showHostBackupInspectionDialog(callbackId, inspection, password) }
            }.onFailure { e ->
                when (e) {
                    is BackupPasswordRequiredException -> {
                        password?.fill('\u0000')
                        mainHandler.post { showHostBackupPasswordDialog(callbackId, error = null) }
                    }
                    is BackupPasswordException -> {
                        // 错口令可重试：文件保留，口令清零，框内报错。
                        password?.fill('\u0000')
                        mainHandler.post {
                            showHostBackupPasswordDialog(
                                callbackId,
                                error = FlyTxt.MetaFeature.Backup.RestorePasswordWrong,
                            )
                        }
                    }
                    else -> {
                        password?.fill('\u0000')
                        failHostBackup(callbackId, "import", e, deleteFile = true)
                    }
                }
            }
        }
    }

    private fun showHostBackupPasswordDialog(callbackId: String, error: String?) {
        val summary = TextView(this).apply {
            text = FlyTxt.MetaFeature.Backup.RestorePasswordSummary + "\n" +
                FlyTxt.MetaFeature.Backup.PackBackupPasswordHostOnly
        }
        val passwordField = hostBackupPasswordField(FlyTxt.MetaFeature.Backup.PasswordLabel)
        val errorView = TextView(this).apply {
            text = error.orEmpty()
            visibility = if (error == null) android.view.View.GONE else android.view.View.VISIBLE
        }
        showHostBackupDialog(
            title = FlyTxt.MetaFeature.Backup.RestorePasswordTitle,
            confirmText = FlyTxt.Component.Button.Confirm,
            content = hostBackupDialogColumn(summary, passwordField, errorView),
            onPositive = {
                val password = takePassword(passwordField)
                if (password.isEmpty()) {
                    errorView.text = FlyTxt.MetaFeature.Backup.RestorePasswordWrong
                    errorView.visibility = android.view.View.VISIBLE
                    false
                } else {
                    inspectHostBackup(callbackId, password)
                    true
                }
            },
            onCancel = {
                passwordField.text.clear()
                cancelHostBackup(callbackId, deleteFile = true)
            },
        )
    }

    private fun showHostBackupInspectionDialog(
        callbackId: String,
        inspection: BackupRestoreInspection,
        password: CharArray?,
    ) {
        val createdAtText = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(inspection.createdAt))
        val message = buildString {
            append(FlyTxt.MetaFeature.Backup.RestoreConfirmMessage)
            append("\n\n")
            append(
                if (inspection.encrypted) {
                    FlyTxt.MetaFeature.Backup.RestoreInspectionEncrypted
                        .format(inspection.appVersion, createdAtText)
                } else {
                    FlyTxt.MetaFeature.Backup.RestoreInspectionPlaintext
                        .format(inspection.appVersion, createdAtText)
                }
            )
            append("\n\n")
            append(FlyTxt.MetaFeature.Backup.RestoreSensitiveItemsTitle)
            if (inspection.sensitiveItems.isEmpty()) {
                append("\n").append(FlyTxt.MetaFeature.Backup.RestoreNoSensitiveItems)
            } else {
                // 清单文案由数据层生成（不含密钥原文），原样逐项展示。
                inspection.sensitiveItems.forEach { append("\n• ").append(it) }
            }
            if (inspection.warnings.isNotEmpty()) {
                append("\n\n").append(FlyTxt.MetaFeature.Backup.RestoreWarningsTitle)
                inspection.warnings.forEach { append("\n• ").append(it) }
            }
        }
        val textView = TextView(this).apply { text = message }
        val scroll = ScrollView(this).apply {
            setPadding(dp(24), dp(8), dp(24), dp(4))
            addView(textView)
        }
        showHostBackupDialog(
            title = FlyTxt.MetaFeature.Backup.RestoreConfirmTitle,
            confirmText = FlyTxt.MetaFeature.Backup.RestoreTitle,
            content = scroll,
            onPositive = {
                runHostBackupImport(callbackId, inspection, password)
                true
            },
            onCancel = {
                password?.fill('\u0000')
                cancelHostBackup(callbackId, deleteFile = true)
            },
        )
    }

    /** 清单确认后真正恢复；[password] 所有权转入，用后清零（重试路径除外，见下）。 */
    private fun runHostBackupImport(
        callbackId: String,
        inspection: BackupRestoreInspection,
        password: CharArray?,
    ) {
        executeHostBackupIo(onRejected = {
            password?.fill('\u0000')
            cancelHostBackup(callbackId, deleteFile = true)
        }) {
            val input = hostBackupFile()
            val result = runCatching {
                kotlinx.coroutines.runBlocking {
                    java.io.FileInputStream(input).use {
                        hostBackupRepo().restoreBackup(
                            input = it,
                            password = password,
                            confirmSensitiveItems = true,
                            acknowledgePlaintextBackup = !inspection.encrypted,
                        )
                    }
                }
                JSONObject().put("file", input.name)
                    .put("encrypted", inspection.encrypted).toString()
            }
            result.onSuccess { data ->
                password?.fill('\u0000')
                // 恢复后立即删除包目录里的全量备份，成败都删（C-28）。
                runCatching { input.delete() }
                finishHostBackup(callbackId, success = true, dataJson = data, error = null)
            }.onFailure { e ->
                when (e) {
                    // inspect 与 restore 之间文件被换成加密包/口令不对：回口令框重试，文件保留。
                    is BackupPasswordRequiredException, is BackupPasswordException -> {
                        password?.fill('\u0000')
                        mainHandler.post {
                            showHostBackupPasswordDialog(
                                callbackId,
                                error = if (e is BackupPasswordException) {
                                    FlyTxt.MetaFeature.Backup.RestorePasswordWrong
                                } else {
                                    null
                                },
                            )
                        }
                    }
                    // 文件被换导致清单变化：展示新清单重新确认，口令保留待恢复。
                    is BackupRestoreConfirmationRequiredException -> {
                        mainHandler.post {
                            showHostBackupInspectionDialog(callbackId, e.inspection, password)
                        }
                    }
                    else -> {
                        password?.fill('\u0000')
                        failHostBackup(callbackId, "import", e, deleteFile = true)
                    }
                }
            }
        }
    }

    /**
     * 宿主内核桥（内核管家包用）：只有 pack.json 声明 "hostKernel": true 的包能调。
     * 插件只画界面，列表/下载/切换/装自定义内核全部委托本体 KernelManager 在宿主进程执行，
     * 与原网络设置「内核管理」同一套逻辑与数据。
     */
    private fun handleHostKernel(callbackId: String, method: String, options: JSONObject) {
        if (!hostKernelAllowed) {
            sendResult(callbackId, success = false, dataJson = null, error = "该插件未声明 hostKernel 权限")
            return
        }
        io.execute {
            val result = runCatching {
                val km = com.suanran.dreambox.core.kernel.KernelManager
                when (method) {
                    "state" -> kernelStateJson(forceNetwork = false)
                    "refresh" -> kernelStateJson(forceNetwork = true)
                    "install" -> {
                        val id = options.optString("id")
                        require(id.isNotBlank()) { "缺少内核 id" }
                        val index = kotlinx.coroutines.runBlocking { km.fetchIndex(this@PackHostActivity) }
                        val kernel = index.kernels.firstOrNull { it.id == id }
                            ?: throw IllegalArgumentException("索引里没有内核 $id，先点检查更新")
                        kotlinx.coroutines.runBlocking { km.install(this@PackHostActivity, kernel) }
                        kernelStateJson(forceNetwork = false)
                    }
                    "activate" -> {
                        val id = options.optString("id")
                        require(id.isNotBlank()) { "缺少内核 id" }
                        km.activate(this@PackHostActivity, id)
                        kernelStateJson(forceNetwork = false)
                    }
                    "installCustom" -> {
                        val url = options.optString("url").trim()
                        require(url.startsWith("https://")) { "自定义内核链接必须以 https:// 开头" }
                        val kernel = kotlinx.coroutines.runBlocking {
                            km.installPluginUrl(this@PackHostActivity, url)
                        }
                        km.activate(this@PackHostActivity, kernel.id)
                        kernelStateJson(forceNetwork = false)
                    }
                    else -> throw IllegalArgumentException("未知方法 $method")
                }
            }
            result.onSuccess { data ->
                sendResult(callbackId, success = true, dataJson = data, error = null)
            }.onFailure { e ->
                AppLogBuffer.forceAdd(Log.ERROR, "Pack", "HostKernel.$method 失败\n" + Log.getStackTraceString(e))
                sendResult(callbackId, success = false, dataJson = null, error = e.message ?: "内核桥失败")
            }
        }
    }

    private fun kernelStateJson(forceNetwork: Boolean): String {
        val km = com.suanran.dreambox.core.kernel.KernelManager
        val ctx = this@PackHostActivity
        val activeId = km.activeKernelId(ctx)
        val index = runCatching {
            kotlinx.coroutines.runBlocking { km.fetchIndex(ctx, forceNetwork = forceNetwork) }
        }.getOrNull()
        val rows = org.json.JSONArray()
        val seen = mutableSetOf<String>()
        fun putRow(id: String, name: String, version: String, commit: String) {
            if (!seen.add(id)) return
            rows.put(JSONObject().apply {
                put("id", id)
                put("name", name)
                put("version", version)
                put("commit", commit)
                put("builtin", id == km.BUNDLED_ALPHA_ID)
                put("installed", id == km.BUNDLED_ALPHA_ID || km.isInstalled(ctx, id))
                put("active", id == activeId)
            })
        }
        // 内置内核永远在第一位（与原内核管理列表一致）
        putRow(
            km.BUNDLED_ALPHA_ID,
            "内置 Alpha",
            "内置",
            km.installedCommit(ctx, km.BUNDLED_ALPHA_ID) ?: "",
        )
        index?.kernels?.forEach { k -> putRow(k.id, k.name, k.version, k.commit) }
        // 已装但不在索引里的（自定义内核）也要能切回去
        km.installedKernelIds(ctx).forEach { id ->
            putRow(id, km.installedName(ctx, id), "已安装", km.installedCommit(ctx, id) ?: "")
        }
        val activeName = rows.let {
            var n = activeId
            for (i in 0 until it.length()) {
                val o = it.optJSONObject(i) ?: continue
                if (o.optString("id") == activeId) { n = o.optString("name"); break }
            }
            n
        }
        return JSONObject().apply {
            put("activeId", activeId)
            put("activeName", activeName)
            put("kernels", rows)
        }.toString()
    }

    private fun sendResult(callbackId: String, success: Boolean, dataJson: String?, error: String? = null, save: Boolean = false) {
        if (callbackId.isBlank()) return
        val payload = JSONObject().apply {
            put("callbackId", callbackId)
            put("success", success)
            put("save", save)
            if (dataJson != null) {
                // C-24：标量结果（数字/布尔/字符串）不再静默丢弃。
                val parsed = runCatching { JSONObject(dataJson) }.getOrNull()
                    ?: runCatching { JSONArray(dataJson) }.getOrNull()
                    ?: dataJson.toLongOrNull() ?: dataJson.toDoubleOrNull()
                    ?: dataJson.toBooleanStrictOrNull() ?: dataJson
                put("data", parsed)
            }
            if (error != null) put("error", JSONObject().put("message", error))
        }
        mainHandler.post {
            if (::webView.isInitialized && !isDestroyed) {
                webView.evaluateJavascript("window.Capacitor && window.Capacitor.fromNative($payload)", null)
            }
        }
    }

    private fun emitEvent(pluginId: String, eventName: String, dataJson: String) {
        val key = "$pluginId|$eventName"
        val ids = synchronized(listeners) { listeners[key]?.toList() }.orEmpty()
        ids.forEach { sendResult(it, success = true, dataJson = dataJson, save = true) }
    }

    // ── 本地资源服务 ─────────────────────────────────────────

    inner class PackWebViewClient : WebViewClient() {
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            // 渲染进程被系统回收后旧 WebView 不能再用；重建宿主页面，避免停在白屏。
            if (view == webView) {
                bridgePageTrusted = false
                runCatching {
                    webView.removeJavascriptInterface("androidBridge")
                    webView.destroy()
                }
                recreate()
            }
            return true
        }

        private fun isPackUrl(url: String?): Boolean {
            val uri = url?.let { Uri.parse(it) } ?: return false
            return uri.scheme == "https" && uri.host == packOriginHost
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            // C-01 第二道闸：主框架离开本包 origin 即关桥。
            bridgePageTrusted = isPackUrl(url)
            super.onPageStarted(view, url, favicon)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            bridgePageTrusted = isPackUrl(url)
            super.onPageFinished(view, url)
        }

        /**
         * C-01 导航拦截：WebView 内只许本包 origin。外部 http/https
         * （iptest 检测站、sshtty 报告链接）改交系统浏览器打开，桥对象
         * 永不暴露给外部页；其它 scheme（intent/file/javascript 等）直接吞掉。
         * 子框架同样不许加载外部内容。
         */
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return true
            if (uri.scheme == "https" && uri.host == packOriginHost) return false
            if ((uri.scheme == "https" || uri.scheme == "http") && request.isForMainFrame) {
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }.onFailure {
                    Toast.makeText(this@PackHostActivity, "无法打开外部链接", Toast.LENGTH_SHORT).show()
                }
            }
            return true
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val uri = request.url
            if (uri.scheme != "https" || uri.host != packOriginHost) {
                // 非本包 origin 的子资源一律空响应，不让包页把请求打到
                // 外部站再把结果喂回桥（外部打开走系统浏览器）。
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            val path = uri.path ?: "/"
            val rel = if (path == "/" || path == "/index.html") "index.html" else path.trimStart('/')
            // C-09：只供 web 资产白名单扩展名。pack.json、plugins.dex、
            // *-state.json、host-backup.zip 等包目录内文件永不经
            // pack.local 供出，页面 JS/XSS 也 fetch 不到明文凭据与备份。
            val ext = rel.substringAfterLast('.', "").lowercase()
            if (ext !in WEB_ASSET_EXTENSIONS) {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            val file = File(packDir, rel)
            val rootCanonical = packDir.canonicalPath
            val fileCanonical = file.canonicalPath
            if ((fileCanonical != rootCanonical &&
                    !fileCanonical.startsWith(rootCanonical + File.separator)) || !file.isFile
            ) {
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
            if (rel == "index.html") {
                val html = injectBridge(file.readText())
                return WebResourceResponse("text/html", "utf-8", ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)))
            }
            return WebResourceResponse(mimeOf(rel), "utf-8", file.inputStream())
        }
    }

    /** 在 <head> 最前面塞入 PluginHeaders 与官方 native-bridge.js，保证早于包内脚本执行。 */
    private fun injectBridge(html: String): String {
        val bridgeFile = File(packDir, "native-bridge.js")
        val bridgeJs = if (bridgeFile.isFile) bridgeFile.readText() else ""
        val inject = StringBuilder()
            .append("<script>window.WEBVIEW_SERVER_URL='https://")
            .append(packOriginHost)
            .append("';window.Capacitor={PluginHeaders:")
            .append(pluginHeadersJson)
            .append("};</script>")
            .append("<script>")
            .append(bridgeJs)
            .append("</script>")
            .toString()
        val headEnd = html.indexOf("<head>")
        return if (headEnd >= 0) {
            val insertAt = headEnd + "<head>".length
            html.substring(0, insertAt) + inject + html.substring(insertAt)
        } else {
            inject + html
        }
    }

    private fun mimeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html"
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "json" -> "application/json"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "woff" -> "font/woff"
        "woff2" -> "font/woff2"
        "ttf" -> "font/ttf"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a" -> "audio/mp4"
        else -> "application/octet-stream"
    }

    companion object {
        /** C-24：桥消息大小上限，超限丢弃。 */
        private const val MAX_BRIDGE_MESSAGE_BYTES = 2 * 1024 * 1024
        /** C-24：addListener 注册表上限。 */
        private const val MAX_LISTENERS = 64
        /** C-09：pack.local 只供这些 web 资产扩展名。 */
        private val WEB_ASSET_EXTENSIONS = setOf(
            "html", "js", "mjs", "css", "png", "jpg", "jpeg", "webp", "svg",
            "woff", "woff2", "ttf", "mp3", "flac", "m4a", "yaml", "yml", "txt",
        )
    }
}
