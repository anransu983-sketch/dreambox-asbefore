package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.contract.NetworkSettingsControllerContract
import com.suanran.dreambox.core.util.TempRule
import com.suanran.dreambox.core.util.TempRuleAction
import com.suanran.dreambox.core.util.TempRuleKind
import com.suanran.dreambox.core.util.TempRuleStore
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.presentation.component.dialog.AppDialog
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import com.tencent.mmkv.MMKV
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 吞吐量测速（工具箱第 8 项，1.255 按 Surge 网络诊断的吞吐量测试重做）。
 *
 * 仿 Surge：选策略（当前出口 / DIRECT 直连 / 指定节点）、多并发、时长封顶
 * 10 秒、数据上限封顶（默认 200MB，流量卡+代理流量，绝不默认 1GB），
 * 逐秒打印区间速度，错误行如实写（含 HTTP 状态码），结尾给平均/峰值/总量。
 *
 * DIRECT 与指定节点靠临时规则实现：测速域名临时指向 DIRECT 或该节点，
 * 重载后经本地控制器 /rules 核对规则真的编译进去了才开测；测完（成功/
 * 失败/手动停止/离开页面）一律在 finally 里撤规则再重载，撤不掉明确报错，
 * 规则本身还有 15 分钟过期兜底。当前出口不加任何规则，测的就是现行分流。
 *
 * 这是 HTTP 吞吐实测，不是真 iperf3 协议；下行地址换成自己 VPS 上的文件
 * 就是对自己 VPS 的吞吐。结果写 SpeedTestStore，网络诊断页带宽两行读它。
 */
private enum class SpeedPolicy { CURRENT, DIRECT, NODE }

private data class NodeEntry(val name: String, val type: String, val isGroup: Boolean)

private data class PhaseResult(
    val bytes: Long,
    val elapsedMs: Long,
    val peakMbps: Double,
    val firstError: String?,
    val cancelled: Boolean,
) {
    val avgMbps: Double
        get() = if (elapsedMs > 0) bytes * 8.0 / (elapsedMs / 1000.0) / 1_000_000.0 else 0.0
    val avgMBs: Double
        get() = if (elapsedMs > 0) bytes / (elapsedMs / 1000.0) / (1024.0 * 1024.0) else 0.0

    /** 给网络诊断页/事件用的短串。 */
    fun shortText(): String = when {
        cancelled -> "已停止"
        bytes <= 0L -> "失败" + (firstError?.let { "（$it）" } ?: "")
        else -> String.format(Locale.US, "%.1f Mbps（%.2f MB/s）", avgMbps, avgMBs)
    }
}

/** 测速 Call 登记表：停止/到时时统一 cancel，打断阻塞中的读写。 */
private class ConnRegistry {
    private val calls: MutableSet<Call> =
        Collections.synchronizedSet(mutableSetOf())

    fun add(call: Call) {
        calls.add(call)
    }

    fun remove(call: Call) {
        calls.remove(call)
    }

    fun disconnectAll() {
        val snapshot = synchronized(calls) { calls.toList() }
        snapshot.forEach { runCatching { it.cancel() } }
    }
}

/** OkHttp tag 载体：worker 序号（不能直接用 Int，见 runPhase 注释）。 */
private class WorkerTag(val index: Int)

/**
 * 每个 worker 首个请求的建连打点：把 TCP+TLS 握手耗时单独打进日志，
 * 下次再出现「上行卡 0」能直接看是握手慢还是传输慢，不用猜。
 * 连接复用命中的请求不会触发 connectStart，日志里没这行即复用。
 */
private class SpeedEventListener(
    private val worker: Int,
    private val phase: String,
    private val appendLog: (String) -> Unit,
) : EventListener() {
    private var connectStartMs = 0L
    private var tlsStartMs = 0L
    private var tlsMs = -1L
    private var logged = false

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        connectStartMs = System.currentTimeMillis()
    }

    override fun secureConnectStart(call: Call) {
        tlsStartMs = System.currentTimeMillis()
    }

    override fun secureConnectEnd(call: Call, handshake: Handshake?) {
        if (tlsStartMs > 0) tlsMs = System.currentTimeMillis() - tlsStartMs
    }

    override fun connectEnd(
        call: Call,
        inetSocketAddress: InetSocketAddress,
        proxy: Proxy,
        protocol: Protocol?,
    ) {
        if (logged || connectStartMs == 0L) return
        logged = true
        val totalMs = System.currentTimeMillis() - connectStartMs
        val tlsText = if (tlsMs >= 0) ", TLS ${tlsMs}ms" else ""
        appendLog("$phase worker $worker connect: ${totalMs}ms$tlsText")
    }
}

/** 一次 DIRECT/节点测速的临时规则会话状态，setup 填、cleanup 按它撤。 */
private class RuleSession {
    var hosts: List<String> = emptyList()
    var expectedProxy: String = ""
    var addedIds: List<String> = emptyList()
    var addedHosts: List<String> = emptyList()
    var preExistingHosts: List<String> = emptyList()
    var controllerReachable: Boolean = false
    var setupDone: Boolean = false
}

@Composable
fun IperfScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val controller: NetworkSettingsControllerContract = koinInject()

    var downUrl by remember { mutableStateOf("https://speed.cloudflare.com/__down?bytes=10000000") }
    var upUrl by remember { mutableStateOf("https://speed.cloudflare.com/__up") }
    var policy by remember { mutableStateOf(SpeedPolicy.CURRENT) }
    var concurrency by remember { mutableStateOf(4) }
    var capMb by remember { mutableStateOf(200) }
    var nodeEntries by remember { mutableStateOf<List<NodeEntry>>(emptyList()) }
    var nodeLoading by remember { mutableStateOf(false) }
    var nodeError by remember { mutableStateOf("") }
    var selectedNode by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var logLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var showRestartConfirm by remember { mutableStateOf(false) }
    val logLock = remember { Any() }
    val cancelled = remember { AtomicBoolean(false) }
    val registry = remember { ConnRegistry() }

    // TB-S3：多 worker 并发 appendLog，原先每行 scope.launch 读-改-写会乱序/丢行；
    // 改为加锁同步追加（快照状态可跨线程写），并封顶 300 行防日志无限增长整表重组。
    fun appendLog(line: String) {
        synchronized(logLock) {
            val next = logLines + line
            logLines = if (next.size <= 300) {
                next
            } else {
                listOf("…（日志过长，仅保留最近 300 行）") + next.takeLast(299)
            }
        }
    }

    fun loadNodes() {
        if (nodeLoading) return
        nodeLoading = true
        nodeError = ""
        scope.launch {
            val fetched = withContext(Dispatchers.IO) { fetchNodeEntries() }
            nodeLoading = false
            val entries = fetched.entries
            if (entries == null) {
                nodeError = fetched.error ?: "本地控制器（127.0.0.1:9090）不可达，拿不到节点列表"
            } else if (entries.isEmpty()) {
                nodeError = "控制器里没有可选的节点/策略组"
            } else {
                nodeEntries = entries
            }
        }
    }

    fun runTest(confirmedRestart: Boolean = false) {
        if (running) return
        val down = downUrl.trim()
        val up = upUrl.trim()
        // TB-F4：只允许 https（http 明文测速且归因不可靠），带 userinfo 的地址
        // 含凭据也拒绝，避免进日志/剪贴板。
        val downHost = httpsHostOf(down)
        val upHost = httpsHostOf(up)
        if (downHost == null || upHost == null) {
            message = "上下行地址都要填完整的 https:// 地址（不支持 http，也不要带账号密码）"
            return
        }
        if (policy == SpeedPolicy.NODE && selectedNode.isBlank()) {
            message = "先在下面选一个节点"
            return
        }
        // TB-B2：DIRECT/节点测速 setup 与 cleanup 各重载一次代理，会断现有连接，
        // 开始前必须明示并确认。
        if (policy != SpeedPolicy.CURRENT && !confirmedRestart) {
            showRestartConfirm = true
            return
        }
        val policyLabel = when (policy) {
            SpeedPolicy.CURRENT -> "当前出口"
            SpeedPolicy.DIRECT -> "DIRECT"
            SpeedPolicy.NODE -> selectedNode
        }
        val capBytes = capMb * 1024L * 1024L
        val durationMs = 10_000L
        cancelled.set(false)
        running = true
        message = ""
        logLines = emptyList()
        val session = RuleSession()
        testJob = scope.launch {
            var downRes: PhaseResult? = null
            var upRes: PhaseResult? = null
            var setupError: String? = null
            try {
                if (policy != SpeedPolicy.CURRENT) {
                    setupError = withContext(Dispatchers.IO) {
                        setupPolicyRules(
                            filesDir = context.filesDir,
                            controller = controller,
                            hosts = listOf(downHost, upHost).distinct(),
                            action = if (policy == SpeedPolicy.DIRECT) {
                                TempRuleAction.DIRECT
                            } else {
                                TempRuleAction.NODE
                            },
                            targetName = if (policy == SpeedPolicy.NODE) selectedNode else "",
                            session = session,
                            cancelled = cancelled,
                            appendLog = ::appendLog,
                        )
                    }
                }
                if (setupError != null) {
                    appendLog("Error: $setupError")
                    message = setupError ?: ""
                } else if (!cancelled.get()) {
                    appendLog("Start download speed test for: $policyLabel")
                    appendLog("Test URL: ${redactedUrl(down)}")
                    appendLog(
                        "Concurrency: $concurrency. Maximum duration: 10s. " +
                            "Maximum data size: ~$capMb MB (incl. response headers, excl. TLS/TCP overhead)",
                    )
                    downRes = runPhase(
                        upload = false, url = down, concurrency = concurrency,
                        capBytes = capBytes, durationMs = durationMs,
                        cancelled = cancelled, registry = registry, appendLog = ::appendLog,
                    )
                    appendLog(summaryLine("Download", downRes))
                    if (!cancelled.get()) {
                        appendLog("")
                        appendLog("Start upload speed test for: $policyLabel")
                        appendLog("Test URL: ${redactedUrl(up)}")
                        appendLog(
                            "Concurrency: $concurrency. Maximum duration: 10s. " +
                                "Maximum data size: ~$capMb MB (incl. response headers, excl. TLS/TCP overhead)",
                        )
                        upRes = runPhase(
                            upload = true, url = up, concurrency = concurrency,
                            capBytes = capBytes, durationMs = durationMs,
                            cancelled = cancelled, registry = registry, appendLog = ::appendLog,
                        )
                        appendLog(summaryLine("Upload", upRes))
                    }
                }
                val d = downRes
                val u = upRes
                if (!cancelled.get() && d != null && u != null &&
                    (d.bytes > 0L || u.bytes > 0L)
                ) {
                    withContext(Dispatchers.IO) {
                        SpeedTestStore.save(
                            context.filesDir,
                            SpeedTestLast(
                                downText = d.shortText(),
                                upText = u.shortText(),
                                policyLabel = policyLabel,
                                timeMillis = System.currentTimeMillis(),
                            ),
                        )
                    }
                }
                if (!cancelled.get() && d != null && u != null &&
                    d.bytes <= 0L && u.bytes <= 0L
                ) {
                    appendLog("上下行均失败，保留上次测速结果不覆盖")
                }
                withContext(Dispatchers.IO) {
                    ToolboxEvents.record(
                        context, "diagnostics", "吞吐测速",
                        "策略 $policyLabel；下行 ${d?.shortText() ?: "未测"}；" +
                            "上行 ${u?.shortText() ?: "未测"}" +
                            if (cancelled.get()) "（手动停止）" else "",
                    )
                }
            } catch (e: CancellationException) {
                appendLog("已停止（离开页面或取消）")
                throw e
            } finally {
                if (session.setupDone || session.addedIds.isNotEmpty()) {
                    val cleanupError = withContext(NonCancellable + Dispatchers.IO) {
                        cleanupPolicyRules(
                            filesDir = context.filesDir,
                            controller = controller,
                            session = session,
                            appendLog = ::appendLog,
                        )
                    }
                    if (cleanupError != null) {
                        appendLog("Error: $cleanupError")
                        message = cleanupError
                    }
                }
                running = false
                testJob = null
            }
        }
    }

    fun stopTest() {
        if (!running) return
        cancelled.set(true)
        registry.disconnectAll()
        appendLog("Stopping...")
        message = "正在停止，临时规则撤掉后结束"
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "吞吐量测速",
                scrollBehavior = scrollBehavior,
                navigationIcon = { NavigationBackIcon(navigator = navigator) },
            )
        },
    ) { innerPadding ->
        val mainLikePadding = rememberStandalonePageMainPadding()
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(innerPadding, mainLikePadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "选策略多并发测真实吞吐，逐秒出速度。默认 Cloudflare 测速点；下行地址换成自己 VPS 上的文件，就是对自己 VPS 的吞吐。每方向最多跑 10 秒；数据上限按正文加响应头估算封顶（上行按已写出计数，含失败重试），TLS/TCP 开销不计，实际流量会略高于上限。测速会真实消耗流量。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = spacing.space16, vertical = spacing.space14),
                    ) {
                        Text(
                            text = "测速策略",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ToolboxChip(
                                label = "当前出口",
                                selected = policy == SpeedPolicy.CURRENT,
                                onClick = { if (!running) policy = SpeedPolicy.CURRENT },
                            )
                            ToolboxChip(
                                label = "DIRECT 直连",
                                selected = policy == SpeedPolicy.DIRECT,
                                onClick = { if (!running) policy = SpeedPolicy.DIRECT },
                            )
                            ToolboxChip(
                                label = "指定节点",
                                selected = policy == SpeedPolicy.NODE,
                                onClick = {
                                    if (!running) {
                                        policy = SpeedPolicy.NODE
                                        if (nodeEntries.isEmpty()) loadNodes()
                                    }
                                },
                            )
                        }
                        if (policy == SpeedPolicy.NODE) {
                            Spacer(modifier = Modifier.height(8.dp))
                            when {
                                nodeLoading -> Text(text = "正在从本地控制器读节点列表…")
                                nodeError.isNotBlank() -> Text(
                                    text = nodeError,
                                    color = Color(0xFFE5484D),
                                )
                                else -> Column(
                                    modifier = Modifier.fillMaxWidth()
                                        .heightIn(max = 240.dp)
                                        .verticalScroll(rememberScrollState()),
                                ) {
                                    nodeEntries.forEach { entry ->
                                        val selected = selectedNode == entry.name
                                        Row(
                                            modifier = Modifier.fillMaxWidth()
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(
                                                    if (selected) {
                                                        MiuixTheme.colorScheme.primary.copy(alpha = 0.14f)
                                                    } else {
                                                        Color.Transparent
                                                    },
                                                )
                                                .clickable { if (!running) selectedNode = entry.name }
                                                .padding(horizontal = 10.dp, vertical = 8.dp),
                                        ) {
                                            Text(
                                                text = (if (selected) "● " else "○ ") + entry.name,
                                                modifier = Modifier.weight(1f),
                                                color = MiuixTheme.colorScheme.onSurface,
                                            )
                                            Text(
                                                text = if (entry.isGroup) "策略组" else entry.type,
                                                style = MiuixTheme.textStyles.footnote1,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (policy != SpeedPolicy.CURRENT) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "注意：DIRECT/指定节点测速会临时加规则并在开始与结束各重载一次代理，现有连接会被断开两次；测完自动撤规则恢复原分流。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = Color(0xFFE5484D),
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "并发连接",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(1, 2, 4, 8).forEach { n ->
                                ToolboxChip(
                                    label = "$n",
                                    selected = concurrency == n,
                                    onClick = { if (!running) concurrency = n },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "数据上限（每方向，约）",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(50, 100, 200, 500).forEach { mb ->
                                ToolboxChip(
                                    label = "$mb MB",
                                    selected = capMb == mb,
                                    onClick = { if (!running) capMb = mb },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        TextField(
                            value = downUrl,
                            onValueChange = { downUrl = it },
                            label = "下行地址（默认 Cloudflare）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        TextField(
                            value = upUrl,
                            onValueChange = { upUrl = it },
                            label = "上行地址（默认 Cloudflare）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (running) {
                                Button(
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    onClick = { stopTest() },
                                ) {
                                    Text(text = "停止测速", color = MiuixTheme.colorScheme.onPrimary)
                                }
                            } else {
                                Button(
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    onClick = { runTest() },
                                ) {
                                    Text(text = "开始测速", color = MiuixTheme.colorScheme.onPrimary)
                                }
                            }
                            Button(
                                onClick = {
                                    if (logLines.isNotEmpty()) {
                                        clipboard.setText(
                                            AnnotatedString(logLines.joinToString("\n")),
                                        )
                                        message = "已复制日志"
                                    }
                                },
                            ) {
                                Text(text = "复制日志", color = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                        if (message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(text = message)
                        }
                    }
                }
            }
            if (logLines.isNotEmpty()) {
                item {
                    BocchiCard {
                        Text(
                            text = logLines.joinToString("\n"),
                            style = MiuixTheme.textStyles.body2.copy(
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                            ),
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth()
                                .padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
        }
        AppDialog(
            show = showRestartConfirm,
            title = "会断开现有连接",
            onDismissRequest = { showRestartConfirm = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "DIRECT/指定节点测速需要临时加规则：开始时重载一次代理、测完撤规则再重载一次，现有连接会被断开两次。确认继续？",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        colors = ButtonDefaults.buttonColorsPrimary(),
                        onClick = {
                            showRestartConfirm = false
                            runTest(confirmedRestart = true)
                        },
                    ) {
                        Text(text = "继续测速", color = MiuixTheme.colorScheme.onPrimary)
                    }
                    Button(onClick = { showRestartConfirm = false }) {
                        Text(text = "取消", color = MiuixTheme.colorScheme.onSurface)
                    }
                }
            }
        }
    }
}

/** 只接受 https 且不带 userinfo 的地址，返回小写 host（TB-F4）。 */
private fun httpsHostOf(url: String): String? {
    val parsed = runCatching { URL(url) }.getOrNull() ?: return null
    if (!parsed.protocol.equals("https", ignoreCase = true)) return null
    if (!parsed.userInfo.isNullOrEmpty()) return null
    return parsed.host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
}

/**
 * 日志/复制用脱敏 URL（TB-C7）：只留 scheme+host+path，query/fragment/userinfo
 * 一律去掉，自定义地址里的签名参数不随日志外泄。
 */
private fun redactedUrl(url: String): String {
    val parsed = runCatching { URL(url) }.getOrNull() ?: return "(invalid url)"
    val host = parsed.host.orEmpty()
    val hostText = if (host.contains(':')) "[$host]" else host
    val portText = if (parsed.port > 0) ":${parsed.port}" else ""
    val path = parsed.path?.takeIf { it.isNotEmpty() } ?: "/"
    return "${parsed.protocol}://$hostText$portText$path"
}

private fun summaryLine(direction: String, res: PhaseResult): String {
    if (res.cancelled) {
        return "$direction stopped: total ${formatMb(res.bytes)} in " +
            String.format(Locale.US, "%.1fs", res.elapsedMs / 1000.0)
    }
    if (res.bytes <= 0L) {
        return "$direction failed" + (res.firstError?.let { ": $it" } ?: "")
    }
    return String.format(
        Locale.US,
        "%s result: average %.2f Mbps (%.2f MB/s), peak %.2f Mbps, total %s in %.1fs",
        direction, res.avgMbps, res.avgMBs, res.peakMbps,
        formatMb(res.bytes), res.elapsedMs / 1000.0,
    )
}

private fun formatMb(bytes: Long): String =
    String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))

/**
 * 跑一个方向：concurrency 个 worker 同时拉/发，采样器逐秒打印区间速度。
 * 到时长（timer disconnect 打断读写）或到数据上限或手动停止即收尾，
 * 汇总按实际字节与实际用时算。错误行经 appendLog 如实打印，HTTP 非 2xx
 * 不重试（403 重试只会再烧请求），连接类错误最多重试 3 次。
 *
 * 数据上限口径（TB-A10）：capReserved 是封顶计数，与算速度的 total 分开。
 * worker 发请求/读数据前先按块预留（并发在途不超上限），下行计入响应头
 * 估算、上行失败已写出的也保留计数；TLS/TCP 开销不计，实际流量略高。
 */
private suspend fun runPhase(
    upload: Boolean,
    url: String,
    concurrency: Int,
    capBytes: Long,
    durationMs: Long,
    cancelled: AtomicBoolean,
    registry: ConnRegistry,
    appendLog: (String) -> Unit,
): PhaseResult = coroutineScope {
    val total = AtomicLong(0)
    val capReserved = AtomicLong(0)
    val ending = AtomicBoolean(false)
    val errorCount = AtomicInteger(0)
    val firstError = ConcurrentLinkedQueue<String>()
    val warnedLargeBody = AtomicBoolean(false)
    val start = System.currentTimeMillis()
    val deadline = start + durationMs

    fun reportError(text: String) {
        if (ending.get() || cancelled.get()) return
        // 异常消息可能带完整 URL（含 query 凭据），进日志前脱敏（TB-C7）。
        val safe = text.replace(url, redactedUrl(url))
        firstError.offer(safe)
        // 并发 worker 会把同一个错误报 N 遍（如 8 并发下行 403 出 8 行），
        // 只打印第一行，其余只计数。
        if (errorCount.incrementAndGet() == 1) appendLog("Error: $safe")
    }

    val timer = launch {
        delay(durationMs)
        ending.set(true)
        registry.disconnectAll()
    }
    // 全 phase 共用一个 OkHttpClient：连接池大小与 Dispatcher 上限都按并发数
    // 放开（OkHttp 默认 maxRequestsPerHost=5，8 并发同 host 会有 3 个排队；
    // 默认空闲池也只有 5）。强制 HTTP/1.1 保证每个 worker 一条独立连接，
    // 不让 h2 把 8 路复用到同一条连接上改变并发语义。
    // TB-E3：callTimeout 兜底慢滴请求；TB-F4：关自动重定向，跨域重定向
    // 不补临时规则会走现行分流造成假归因，下行只手动跟同 host https 跳转。
    val client = OkHttpClient.Builder()
        .dispatcher(
            Dispatcher().apply {
                maxRequests = concurrency
                maxRequestsPerHost = concurrency
            },
        )
        .connectionPool(ConnectionPool(concurrency, 5, TimeUnit.MINUTES))
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(durationMs + 5_000, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        // tag 不能用 Int：Int::class.java 是原始类型 int.class，OkHttp
        // tag() 内部 Class.cast 装箱 Integer 会抛 ClassCastException
        // （1.258 闪退），故用 WorkerTag 包装类。
        .eventListenerFactory { call ->
            SpeedEventListener(
                worker = call.request().tag(WorkerTag::class)?.index ?: -1,
                phase = if (upload) "Upload" else "Download",
                appendLog = appendLog,
            )
        }
        .build()
    val workers = List(concurrency) { index ->
        async(Dispatchers.IO) {
            if (upload) {
                uploadWorker(client, index, url, deadline, capBytes, total, capReserved, cancelled, ending, registry, warnedLargeBody, ::reportError, appendLog)
            } else {
                downloadWorker(client, index, url, deadline, capBytes, total, capReserved, cancelled, ending, registry, ::reportError)
            }
        }
    }
    // TB-A9：峰值按 >=500ms 的实际采样窗算（窗长用真实时间差，不按名义
    // 250ms 外推）；短测（跑满上限提前结束）没有完整窗时峰值取全程平均，
    // 不再恒 0。逐秒日志段同样按实际段时长算，段字节只读一次 total。
    var peakMbps = 0.0
    var peakWindowStart = start
    var peakWindowBytes = 0L
    var segStart = start
    var segBytes = 0L
    var finishedAt = 0L
    try {
        while (true) {
            delay(100)
            val now = System.currentTimeMillis()
            val cur = total.get()
            val workersDone = workers.none { it.isActive }
            if (now - peakWindowStart >= 500) {
                val windowMs = now - peakWindowStart
                val mbps = (cur - peakWindowBytes) * 8.0 / (windowMs / 1000.0) / 1_000_000.0
                if (mbps > peakMbps) peakMbps = mbps
                peakWindowStart = now
                peakWindowBytes = cur
            }
            if (now - segStart >= 1_000 || workersDone || cancelled.get()) {
                val segMs = now - segStart
                val delta = cur - segBytes
                if (segMs > 0 && (delta > 0 || segMs >= 1_000)) {
                    val mbps = delta * 8.0 / (segMs / 1000.0) / 1_000_000.0
                    val mbs = delta / (segMs / 1000.0) / (1024.0 * 1024.0)
                    appendLog(
                        String.format(
                            Locale.US,
                            "%.2f-%.2f sec: %.2f MB/s (%.2f Mbps)",
                            (segStart - start) / 1000.0, (now - start) / 1000.0, mbs, mbps,
                        ),
                    )
                    segStart = now
                    segBytes = cur
                }
            }
            if (workersDone) {
                finishedAt = now
                break
            }
            if (now >= deadline + 2_000) {
                // 到时后 worker 还没退出（disconnect 没打断成功），强制收尾
                ending.set(true)
                registry.disconnectAll()
                finishedAt = now
                break
            }
        }
        // TB-E3：awaitAll 限时，慢滴/卡死的 worker 不能无限拖住收尾。
        val joined = withTimeoutOrNull(3_000) { workers.awaitAll() }
        if (joined == null) {
            appendLog("worker 未在 3 秒内退出，已强制收尾（在途字节可能少计）")
            workers.forEach { it.cancel() }
        }
    } finally {
        ending.set(true)
        registry.disconnectAll()
        timer.cancel()
    }
    val elapsed = ((if (finishedAt > 0) finishedAt else System.currentTimeMillis()) - start)
        .coerceAtLeast(1L)
    val bytes = total.get()
    if (peakMbps <= 0.0 && bytes > 0) {
        // 短测无完整采样窗：峰值取全程平均，不报假 0。
        peakMbps = bytes * 8.0 / (elapsed / 1000.0) / 1_000_000.0
    }
    PhaseResult(
        bytes = bytes,
        elapsedMs = elapsed,
        peakMbps = peakMbps,
        firstError = firstError.peek(),
        cancelled = cancelled.get(),
    )
}

private fun phaseAlive(
    deadline: Long,
    cancelled: AtomicBoolean,
    ending: AtomicBoolean,
): Boolean =
    !cancelled.get() && !ending.get() && System.currentTimeMillis() < deadline

private fun phaseActive(
    deadline: Long,
    capBytes: Long,
    capReserved: AtomicLong,
    cancelled: AtomicBoolean,
    ending: AtomicBoolean,
): Boolean =
    phaseAlive(deadline, cancelled, ending) && capReserved.get() < capBytes

/**
 * 数据上限预留（TB-A10）：并发 worker 先原子预留再发/读，在途总量不超
 * 上限；返回实际预留到的字节数（0 表示上限已满）。未用完的预留由调用方
 * 退还（下行短读/EOF），已写出/已收到的保留计数（含失败的上行）。
 */
private fun claimCap(capReserved: AtomicLong, capBytes: Long, want: Long): Long {
    while (true) {
        val cur = capReserved.get()
        if (cur >= capBytes) return 0L
        val grant = minOf(want, capBytes - cur)
        if (capReserved.compareAndSet(cur, cur + grant)) return grant
    }
}

/** 响应头字节估算（状态行 + 每头 name: value\r\n），计入数据上限。 */
private fun headerBytesEstimate(headers: okhttp3.Headers): Long {
    var bytes = 16L
    for (i in 0 until headers.size) {
        bytes += headers.name(i).length + headers.value(i).length + 4L
    }
    return bytes
}

private fun downloadWorker(
    client: OkHttpClient,
    index: Int,
    url: String,
    deadline: Long,
    capBytes: Long,
    total: AtomicLong,
    capReserved: AtomicLong,
    cancelled: AtomicBoolean,
    ending: AtomicBoolean,
    registry: ConnRegistry,
    reportError: (String) -> Unit,
) {
    var errorAttempts = 0
    var currentUrl = url
    var redirects = 0
    val originHost = httpsHostOf(url)
    while (phaseActive(deadline, capBytes, capReserved, cancelled, ending)) {
        val request = Request.Builder()
            .url(currentUrl)
            .tag(WorkerTag::class, WorkerTag(index))
            .header("User-Agent", "DreamBox-SpeedTest")
            .header("Accept-Encoding", "identity")
            .build()
        val call = client.newCall(request)
        registry.add(call)
        var gotBytes = 0L
        var redirected = false
        try {
            call.execute().use { response ->
                capReserved.addAndGet(headerBytesEstimate(response.headers))
                if (response.code in 300..399) {
                    // TB-F4：只手动跟同 host 的 https 跳转（临时规则仍覆盖）；
                    // 跨域跳转没补规则会走现行分流，报错中止该 worker 防假归因。
                    val location = response.header("Location")
                    val target = location?.let {
                        runCatching { URL(URL(currentUrl), it).toString() }.getOrNull()
                    }
                    if (target != null && redirects < 3 &&
                        httpsHostOf(target) != null && httpsHostOf(target) == originHost
                    ) {
                        currentUrl = target
                        redirects++
                        redirected = true
                    } else {
                        reportError(
                            "HTTP ${response.code} 重定向到 ${target?.let { redactedUrl(it) } ?: "未知地址"}" +
                                "，跨域/非 https 跳转未跟随（临时规则不覆盖，防假归因），该 worker 退出",
                        )
                        return
                    }
                } else if (!response.isSuccessful) {
                    // TB-F5：非 2xx 不重试且日志说明该 worker 退出。
                    reportError("HTTP ${response.code}（下行请求被拒，不重试，该 worker 退出）")
                    return
                } else {
                    val input = response.body?.byteStream() ?: run {
                        reportError("empty response（该 worker 退出）")
                        return
                    }
                    val buf = ByteArray(64 * 1024)
                    while (phaseAlive(deadline, cancelled, ending)) {
                        val grant = claimCap(capReserved, capBytes, buf.size.toLong())
                        if (grant <= 0L) break
                        val n = try {
                            input.read(buf, 0, grant.toInt())
                        } catch (e: Exception) {
                            capReserved.addAndGet(-grant)
                            throw e
                        }
                        if (n <= 0) {
                            capReserved.addAndGet(-grant)
                            break
                        }
                        if (n < grant) capReserved.addAndGet(n - grant)
                        gotBytes += n
                        total.addAndGet(n.toLong())
                    }
                }
            }
            if (redirected) continue
            if (gotBytes > 0L) {
                // TB-F5：成功一轮重置错误计数，偶发断连不累计退出。
                errorAttempts = 0
            } else if (phaseActive(deadline, capBytes, capReserved, cancelled, ending)) {
                // 200 但没数据：别空转 hammer，重试计数
                errorAttempts++
                reportError("empty response")
                if (errorAttempts >= 4) return
                Thread.sleep(300)
            }
            // 文件拉完但时长/上限没到：再拉一轮，连接走池复用不再重握手
            // （自定义小文件也测满 10 秒）
        } catch (e: Exception) {
            if (!phaseActive(deadline, capBytes, capReserved, cancelled, ending)) return
            errorAttempts++
            reportError("${e.javaClass.simpleName}: ${e.message}")
            if (errorAttempts >= 4) return
            runCatching { Thread.sleep(300) }
        } finally {
            registry.remove(call)
        }
    }
}

private fun uploadWorker(
    client: OkHttpClient,
    index: Int,
    url: String,
    deadline: Long,
    capBytes: Long,
    total: AtomicLong,
    capReserved: AtomicLong,
    cancelled: AtomicBoolean,
    ending: AtomicBoolean,
    registry: ConnRegistry,
    warnedLargeBody: AtomicBoolean,
    reportError: (String) -> Unit,
    appendLog: (String) -> Unit,
) {
    // 上行 256KB 一请求、等服务器回 2xx 才计数，请求之间走连接池复用
    // （只首个请求付握手）。两版教训：1.256 是 1MB 一片但每片新建连接
    // 且 disconnect，握手反复付；1.259 改 4MB 长 POST 写出即计数，真机
    // 8 并发第 1 秒就「写出」32MB（峰值 267 Mbps）随后 9 秒全 0——
    // socket/TUN 缓冲把 32MB 全吞下，写出不等于送达，数字虚高且逐秒
    // 失真。确认计数 + 复用连接 + 小分片，逐秒才是服务器真收到的量。
    val block = ByteArray(64 * 1024).also { java.security.SecureRandom().nextBytes(it) }
    var errorAttempts = 0
    while (phaseActive(deadline, capBytes, capReserved, cancelled, ending)) {
        // TB-A10：先预留再发（尾块按剩余额度缩小），并发在途不超上限；
        // 失败已写出的预留不退还，失败重试也计入上限。
        val bodyBytes = claimCap(capReserved, capBytes, 256L * 1024)
        if (bodyBytes <= 0L) break
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()

            override fun contentLength(): Long = bodyBytes

            override fun writeTo(sink: BufferedSink) {
                var written = 0L
                while (written < bodyBytes) {
                    // 已预留额度，只查停止/到时，不查上限（预留后额度即满）。
                    if (!phaseAlive(deadline, cancelled, ending)) {
                        throw IOException("speed test phase ended")
                    }
                    val n = minOf(block.size.toLong(), bodyBytes - written).toInt()
                    sink.write(block, 0, n)
                    written += n
                }
            }
        }
        val request = Request.Builder()
            .url(url)
            .tag(WorkerTag::class, WorkerTag(index))
            .header("User-Agent", "DreamBox-SpeedTest")
            .post(body)
            .build()
        val call = client.newCall(request)
        registry.add(call)
        try {
            call.execute().use { response ->
                capReserved.addAndGet(headerBytesEstimate(response.headers))
                if (response.code in 300..399) {
                    reportError(
                        "HTTP ${response.code} 重定向未跟随（上行跨域跳转临时规则不覆盖，防假归因），该 worker 退出",
                    )
                    return
                }
                if (!response.isSuccessful) {
                    reportError("HTTP ${response.code}（上行请求被拒，不重试，该 worker 退出）")
                    return
                }
                // TB-E3：响应体限长读（64KB），超大响应不全量入内存；
                // 读完小响应体连接才能回池复用，超限则关连接放弃复用。
                val input = response.body?.byteStream()
                if (input != null) {
                    val buf = ByteArray(16 * 1024)
                    var readTotal = 0L
                    while (readTotal <= 64L * 1024) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        readTotal += n
                        capReserved.addAndGet(n.toLong())
                    }
                    if (readTotal > 64L * 1024 &&
                        warnedLargeBody.compareAndSet(false, true)
                    ) {
                        appendLog("上行响应体超过 64KB，已截断读取（不影响上行计数）")
                    }
                }
            }
            // 服务器确认收到才计数（速度口径）；上限口径已在预留时计数。
            total.addAndGet(bodyBytes)
            errorAttempts = 0
        } catch (e: Exception) {
            if (!phaseActive(deadline, capBytes, capReserved, cancelled, ending)) return
            errorAttempts++
            reportError("${e.javaClass.simpleName}: ${e.message}")
            if (errorAttempts >= 4) return
            runCatching { Thread.sleep(300) }
        } finally {
            registry.remove(call)
        }
    }
}

/**
 * DIRECT/节点测速前：把测速域名临时指向目标并重载，经本地控制器 /rules
 * 核对临时规则是第一条匹配规则才返回成功。
 *
 * TB-A1：控制器不可达或 401（secret 不对）时直接中止并明确报错，绝不
 * 照常测速再把现行分流/直连结果标成 DIRECT/指定节点落盘。预检在加规则
 * 与重载之前做，不可达时不产生断连副作用。
 * 返回 null 成功，否则错误串。
 */
private suspend fun setupPolicyRules(
    filesDir: File,
    controller: NetworkSettingsControllerContract,
    hosts: List<String>,
    action: TempRuleAction,
    targetName: String,
    session: RuleSession,
    cancelled: AtomicBoolean,
    appendLog: (String) -> Unit,
): String? {
    session.hosts = hosts
    session.expectedProxy = if (action == TempRuleAction.DIRECT) "DIRECT" else targetName
    // 预检控制器（等最多 5 秒，容忍上一次 cleanup 重载未完成）。
    val preDeadline = System.currentTimeMillis() + 5_000
    while (true) {
        if (cancelled.get()) return "已停止"
        val version = controllerGet("/version")
        when {
            version.status == 401 || version.status == 403 -> return controllerAuthError()
            version.text != null -> break
            System.currentTimeMillis() >= preDeadline -> return "本地控制器（127.0.0.1:9090）不可达，无法核对临时规则是否生效，DIRECT/节点测速中止——不会把现行分流的结果标成 ${session.expectedProxy}。请确认代理已开启后重试"
            else -> delay(500)
        }
    }
    session.controllerReachable = true
    val existing = TempRuleStore.load(filesDir)
    val added = mutableListOf<Pair<String, TempRule>>()
    val preExisting = mutableListOf<String>()
    for (host in hosts) {
        val kind = if (isIpLiteral(host)) TempRuleKind.IP else TempRuleKind.DOMAIN
        if (!TempRuleStore.isValidTarget(host, kind)) {
            return "测速域名 $host 不是合法的规则目标，DIRECT/节点测速中止"
        }
        // TB-F3：已过期规则不算已存在（否则误判已有、核对等到超时）。
        val already = existing.any {
            !it.isExpired() &&
                it.kind == kind && it.target.equals(host, ignoreCase = true) &&
                it.action == action && it.targetName.trim() == targetName.trim()
        }
        if (already) {
            preExisting.add(host)
        } else {
            added.add(
                host to TempRule(
                    target = host,
                    kind = kind,
                    action = action,
                    expiresAtMillis = System.currentTimeMillis() + 15 * 60_000L,
                    targetName = targetName,
                ),
            )
        }
    }
    session.preExistingHosts = preExisting
    if (preExisting.isNotEmpty()) {
        appendLog("已有相同临时规则（${preExisting.joinToString("、")}），测完保留不撤")
    }
    if (added.isNotEmpty()) {
        try {
            // TB-F3：逐条登记 addedIds/addedHosts，中途写盘抛错时 finally
            // 的 cleanup 能撤掉已加的部分，不残留到 15 分钟过期。
            for ((host, rule) in added) {
                TempRuleStore.add(filesDir, rule)
                session.addedIds = session.addedIds + rule.id
                session.addedHosts = session.addedHosts + host
            }
        } catch (e: Exception) {
            return "临时规则写入失败（${e.javaClass.simpleName}），测速中止，已加规则会在清理时撤掉"
        }
        appendLog(
            "临时规则：${hosts.joinToString("、")} → ${session.expectedProxy}，重载中…",
        )
        controller.requestRestartIfRunning()
    }
    session.setupDone = true
    val deadline = System.currentTimeMillis() + 20_000
    while (System.currentTimeMillis() < deadline) {
        if (cancelled.get()) return "已停止"
        val checks = hosts.map { ruleCheck(it, session.expectedProxy) }
        val shadowed = checks.firstOrNull { it is RuleCheck.Shadowed } as? RuleCheck.Shadowed
        if (shadowed != null) {
            return "临时规则被更靠前的规则遮蔽（${shadowed.detail}），流量不会走 ${session.expectedProxy}，测速中止（规则会在清理时撤掉）"
        }
        if (checks.all { it == RuleCheck.Pass }) {
            appendLog("临时规则已生效（/rules 核对：第一条匹配规则即临时规则）")
            return null
        }
        delay(500)
    }
    return "临时规则 20 秒内没在 /rules 里核对通过，重载可能失败，测速中止（规则会在清理时撤掉）"
}

/**
 * 测完撤临时规则并重载；控制器可达时轮询核对本次新增的规则已消失。
 * 撤不掉返回错误串（界面与日志都报），规则还有 15 分钟过期兜底。
 */
private suspend fun cleanupPolicyRules(
    filesDir: File,
    controller: NetworkSettingsControllerContract,
    session: RuleSession,
    appendLog: (String) -> Unit,
): String? {
    if (session.addedIds.isEmpty()) return null
    session.addedIds.forEach { runCatching { TempRuleStore.remove(filesDir, it) } }
    val stillInStore = TempRuleStore.load(filesDir).any { it.id in session.addedIds }
    controller.requestRestartIfRunning()
    if (stillInStore) {
        return "临时规则从存储里没删掉，去临时规则页手动删（15 分钟后也会自动过期）"
    }
    appendLog("临时规则已撤，重载恢复原分流…")
    // 重载期间控制器会短暂不可达，轮询等它回来再核对消失；15 秒内始终
    // 不可达/401 则明确标未核（存储已删，下次重载即无），不假装核过。
    val deadline = System.currentTimeMillis() + 15_000
    var sawController = false
    while (System.currentTimeMillis() < deadline) {
        val version = controllerGet("/version")
        if (version.status == 401 || version.status == 403) {
            appendLog("本地控制器返回 ${version.status}（secret 不匹配），规则是否已从运行配置消失未核（存储已删，下次重载即无）")
            return null
        }
        if (version.text != null) {
            sawController = true
            // 只核本次新增的 host；预先存在的相同规则保留不撤，不算残留。
            if (session.addedHosts.none { tempRulePresent(it, session.expectedProxy) }) {
                appendLog("临时规则已从运行配置消失（/rules 核对通过），无残留")
                return null
            }
        }
        delay(500)
    }
    return if (sawController) {
        "临时规则已从存储删除，但 15 秒内仍在运行配置里，去临时规则页确认（15 分钟后自动过期）"
    } else {
        appendLog("本地控制器不可达，规则是否已从运行配置消失未核（存储已删，下次重载即无）")
        null
    }
}

private fun isIpLiteral(host: String): Boolean =
    host.contains(':') || host.all { it.isDigit() || it == '.' }

private fun controllerAuthError(): String =
    "本地控制器返回 401/403（secret 不匹配），无法核对临时规则，DIRECT/节点测速中止——不会把现行分流的结果冒充指定策略。请重启代理后重试"

/** 控制器响应：text 非 null 表示 2xx 且读到正文；status=0 表示不可达。 */
private class ControllerResponse(val text: String?, val status: Int)

/**
 * 读本地控制器（TB-E6）：带 secret（只读 MMKV 约定键，不在本页生成/写入；
 * feature/settings 不依赖 runtime:service，不能 import
 * ExternalControllerOverride，故按约定位置读 id="settings" 多进程 MMKV 的
 * localControllerSecret 键）、响应限长读、disconnect 在 finally。
 * secret 非空才带 Authorization，绝不进日志。
 */
private fun controllerGet(path: String): ControllerResponse {
    var conn: HttpURLConnection? = null
    return try {
        conn = URL("http://127.0.0.1:9090$path").openConnection() as HttpURLConnection
        conn.connectTimeout = 1_500
        conn.readTimeout = 2_000
        val secret = runCatching {
            MMKV.mmkvWithID("settings", MMKV.MULTI_PROCESS_MODE)
                .decodeString("localControllerSecret", "")
        }.getOrNull()?.trim().orEmpty()
        if (secret.isNotEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer $secret")
        }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.use { readLimited(it, 16 * 1024 * 1024) }
        if (status in 200..299 && text != null) {
            ControllerResponse(text, status)
        } else {
            ControllerResponse(null, status)
        }
    } catch (e: Exception) {
        ControllerResponse(null, 0)
    } finally {
        runCatching { conn?.disconnect() }
    }
}

/** 限长读：超过上限返回 null（不把截断内容当完整 JSON 解析）。 */
private fun readLimited(input: java.io.InputStream, maxBytes: Int): String? {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        if (out.size() + n > maxBytes) return null
        out.write(buf, 0, n)
    }
    return out.toString(Charsets.UTF_8.name())
}

/** 临时规则核对结果（TB-B5）。 */
private sealed interface RuleCheck {
    data object Pass : RuleCheck
    data object NotYet : RuleCheck
    class Shadowed(val detail: String) : RuleCheck
}

/**
 * 核对 host 的第一条匹配规则就是临时规则（TB-B5）：按 /rules 顺序逐条
 * 判定 DOMAIN/DOMAIN-SUFFIX/DOMAIN-KEYWORD/DOMAIN-REGEX/IP-CIDR(6)/
 * DST-PORT/NETWORK/MATCH 是否匹配测速流量；第一条匹配规则的 proxy 不是
 * 期望值、或排在临时规则前有无法判定的规则类型（GEOSITE/RULE-SET 等，
 * 可能遮蔽）都判 Shadowed。第一条匹配即期望 proxy（临时规则本身，或
 * 更宽但同出口的规则）判 Pass——归因到该出口成立。应用隔离块的
 * PROCESS-NAME/__appbind 与未知进程/IPv6 REJECT 是设计内前置，不算遮蔽。
 */
private fun ruleCheck(host: String, expectedProxy: String): RuleCheck {
    val text = controllerGet("/rules").text ?: return RuleCheck.NotYet
    return runCatching {
        val rules = JSONObject(text).optJSONArray("rules") ?: return RuleCheck.NotYet
        // 先扫一遍确认临时规则已编译进来，再判遮蔽：重载未完成时旧规则
        // 先匹配只是 NotYet，临时规则出现后仍被压在后面才是 Shadowed。
        var exactPresent = false
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            val payload = rule.optString("payload", "")
            if (rule.optString("proxy", "") == expectedProxy &&
                (payload.equals(host, ignoreCase = true) ||
                    payload.startsWith("$host/", ignoreCase = true))
            ) {
                exactPresent = true
                break
            }
        }
        var unknownBefore: String? = null
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            val type = rule.optString("type", "").uppercase()
            val payload = rule.optString("payload", "")
            val proxy = rule.optString("proxy", "")
            when (matchVerdict(type, payload, proxy, host)) {
                MatchVerdict.MATCH -> {
                    if (proxy != expectedProxy) {
                        // 临时规则还没编译进来时旧规则先匹配是重载未完成，
                        // 不是遮蔽；等临时规则出现后仍被压在后面才算。
                        return if (exactPresent) {
                            RuleCheck.Shadowed("第一条匹配规则是 $type,$payload → $proxy")
                        } else {
                            RuleCheck.NotYet
                        }
                    }
                    return if (unknownBefore != null && exactPresent) {
                        RuleCheck.Shadowed("临时规则前有无法判定的规则 $unknownBefore，可能遮蔽")
                    } else if (exactPresent) {
                        RuleCheck.Pass
                    } else {
                        // 同出口的宽规则先匹配但临时规则未出现：等重载完成
                        // 再确认，避免把旧配置状态当核对通过。
                        RuleCheck.NotYet
                    }
                }
                MatchVerdict.UNKNOWN -> {
                    if (unknownBefore == null) unknownBefore = "$type,$payload → $proxy"
                }
                MatchVerdict.NO_MATCH -> Unit
            }
        }
        if (exactPresent && unknownBefore != null) {
            RuleCheck.Shadowed("临时规则前有无法判定的规则 $unknownBefore，可能遮蔽")
        } else {
            RuleCheck.NotYet
        }
    }.getOrDefault(RuleCheck.NotYet)
}

private enum class MatchVerdict { MATCH, NO_MATCH, UNKNOWN }

/** 单条规则对测速流量（https 到 host）是否匹配；判定不了返回 UNKNOWN。 */
private fun matchVerdict(type: String, payload: String, proxy: String, host: String): MatchVerdict {
    val p = payload.trim()
    return when (type) {
        "DOMAIN" -> verdict(p.equals(host, ignoreCase = true))
        "DOMAIN-SUFFIX" -> verdict(
            host.equals(p, ignoreCase = true) ||
                host.endsWith(".$p", ignoreCase = true),
        )
        "DOMAIN-KEYWORD" -> verdict(p.isNotEmpty() && host.contains(p, ignoreCase = true))
        "DOMAIN-REGEX" -> runCatching {
            verdict(Regex(p, RegexOption.IGNORE_CASE).containsMatchIn(host))
        }.getOrDefault(MatchVerdict.UNKNOWN)
        "IP-CIDR", "IP-CIDR6" -> when {
            // 应用隔离块的 IPv6 REJECT（no-resolve，域名流量不命中）。
            p == "::/0" && proxy == "REJECT" -> MatchVerdict.NO_MATCH
            // IPv6 宽段包含判定不了（只认精确 /128），按可能遮蔽处理。
            host.contains(':') && p.contains(':') &&
                !p.equals("$host/128", ignoreCase = true) -> MatchVerdict.UNKNOWN
            isIpLiteral(host) -> verdict(ipInCidr(host, p))
            // 域名流量可能解析后命中 IP 规则，判定不了。
            else -> MatchVerdict.UNKNOWN
        }
        "DST-PORT" -> verdict(portMatches(p, 443))
        "NETWORK" -> verdict(p.equals("tcp", ignoreCase = true))
        "MATCH" -> MatchVerdict.MATCH
        // 应用隔离/进程类规则按进程判定，域名核对不算遮蔽（设计内前置）。
        "PROCESS-NAME", "PROCESS-NAME-REGEX", "PROCESS-PATH", "PROCESS-PATH-REGEX",
        "UID", "IN-TYPE", "IN-NAME", "IN-USER", "SRC-IP-CIDR", "SRC-PORT",
        -> MatchVerdict.NO_MATCH
        // GEOSITE/GEOIP/RULE-SET/AND/OR/NOT/SUB-RULE 等可能遮蔽，判定不了。
        else -> MatchVerdict.UNKNOWN
    }
}

private fun verdict(matches: Boolean): MatchVerdict =
    if (matches) MatchVerdict.MATCH else MatchVerdict.NO_MATCH

/** DST-PORT payload 形如 443 或 80/443 或 1000-2000。 */
private fun portMatches(payload: String, port: Int): Boolean =
    payload.split('/').any { part ->
        val range = part.trim().split('-')
        when (range.size) {
            1 -> range[0].toIntOrNull() == port
            2 -> {
                val lo = range[0].toIntOrNull()
                val hi = range[1].toIntOrNull()
                lo != null && hi != null && port in lo..hi
            }
            else -> false
        }
    }

/** IPv4 CIDR 包含判定；IPv6 只认精确 /128（其余判定不了按不匹配处理由上层 UNKNOWN 兜底不适用时返回 false）。 */
private fun ipInCidr(ip: String, cidr: String): Boolean {
    val parts = cidr.split('/')
    if (parts.size != 2) return ip.equals(cidr, ignoreCase = true)
    val prefix = parts[1].toIntOrNull() ?: return false
    if (ip.contains(':') || parts[0].contains(':')) {
        return prefix >= 128 && ip.equals(parts[0], ignoreCase = true)
    }
    fun toLong(v: String): Long? {
        val octets = v.split('.')
        if (octets.size != 4) return null
        var result = 0L
        for (octet in octets) {
            val n = octet.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            result = (result shl 8) or n.toLong()
        }
        return result
    }
    val ipValue = toLong(ip) ?: return false
    val netValue = toLong(parts[0]) ?: return false
    if (prefix !in 0..32) return false
    val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
    return (ipValue and mask) == (netValue and mask)
}

/** /rules 里是否还有 payload=host 且 proxy=expected 的临时规则（cleanup 用）。 */
private fun tempRulePresent(host: String, expectedProxy: String): Boolean {
    val text = controllerGet("/rules").text ?: return true
    return runCatching {
        val rules = JSONObject(text).optJSONArray("rules") ?: return true
        for (i in 0 until rules.length()) {
            val rule = rules.getJSONObject(i)
            val payload = rule.optString("payload", "")
            val proxy = rule.optString("proxy", "")
            if (proxy == expectedProxy &&
                (payload.equals(host, ignoreCase = true) ||
                    payload.startsWith("$host/", ignoreCase = true))
            ) {
                return true
            }
        }
        false
    }.getOrDefault(true)
}

private class NodeFetch(val entries: List<NodeEntry>?, val error: String?)

/**
 * 从本地控制器读可选策略：策略组（Selector/URLTest/Fallback/LoadBalance）
 * 与真实节点都可选（规则目标写组名或节点名 mihomo 都认）；DIRECT/REJECT
 * 等内置与名字含逗号/换行（写进规则会拆坏）的排除。不可达/401 返回
 * entries=null 并带明确错误文案（TB-A1/E6）。
 */
private fun fetchNodeEntries(): NodeFetch {
    val response = controllerGet("/proxies")
    if (response.status == 401 || response.status == 403) {
        return NodeFetch(null, "本地控制器返回 ${response.status}（secret 不匹配），拿不到节点列表——请重启代理后重试")
    }
    val text = response.text
        ?: return NodeFetch(null, "本地控制器（127.0.0.1:9090）不可达，拿不到节点列表——代理没开或没开控制器时选不了节点")
    val entries = runCatching {
        val proxies = JSONObject(text).optJSONObject("proxies") ?: return@runCatching null
        // 组类型走 canonicalGroupType 归一（select/url-test 等拼写也认）；
        // 本文件已 import java.net.Proxy，core Proxy 用全限定名。
        val groupTypes = setOf(
            com.suanran.dreambox.core.model.proxy.Proxy.Type.Selector,
            com.suanran.dreambox.core.model.proxy.Proxy.Type.URLTest,
            com.suanran.dreambox.core.model.proxy.Proxy.Type.Fallback,
            com.suanran.dreambox.core.model.proxy.Proxy.Type.LoadBalance,
        )
        val builtinTypes = setOf(
            "Direct", "Reject", "RejectDrop", "Compatible", "Pass", "Dns", "Rematch",
        )
        val list = mutableListOf<NodeEntry>()
        val names = proxies.keys()
        while (names.hasNext()) {
            val name = names.next()
            if (name == "GLOBAL") continue
            if (!TempRuleStore.isValidTargetName(name)) continue
            val type = proxies.optJSONObject(name)?.optString("type", "") ?: ""
            if (type in builtinTypes) continue
            list.add(
                NodeEntry(
                    name = name,
                    type = type,
                    isGroup = com.suanran.dreambox.core.model.proxy.Proxy.Type
                        .canonicalGroupType(type) in groupTypes,
                ),
            )
        }
        list.sortedWith(
            compareByDescending<NodeEntry> { it.isGroup }.thenBy { it.name.lowercase() },
        )
    }.getOrNull()
    return if (entries == null) {
        NodeFetch(null, "本地控制器返回的节点列表无法解析，选不了节点")
    } else {
        NodeFetch(entries, null)
    }
}
