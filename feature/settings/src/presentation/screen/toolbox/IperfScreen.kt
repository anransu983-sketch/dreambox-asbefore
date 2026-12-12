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
    val cancelled = remember { AtomicBoolean(false) }
    val registry = remember { ConnRegistry() }

    fun appendLog(line: String) {
        scope.launch { logLines = logLines + line }
    }

    fun loadNodes() {
        if (nodeLoading) return
        nodeLoading = true
        nodeError = ""
        scope.launch {
            val entries = withContext(Dispatchers.IO) { fetchNodeEntries() }
            nodeLoading = false
            if (entries == null) {
                nodeError = "本地控制器（127.0.0.1:9090）不可达，拿不到节点列表——代理没开或没开控制器时选不了节点"
            } else if (entries.isEmpty()) {
                nodeError = "控制器里没有可选的节点/策略组"
            } else {
                nodeEntries = entries
            }
        }
    }

    fun runTest() {
        if (running) return
        val down = downUrl.trim()
        val up = upUrl.trim()
        val downHost = hostOf(down)
        val upHost = hostOf(up)
        if (downHost == null || upHost == null) {
            message = "上下行地址都要填完整的 https:// 地址"
            return
        }
        if (policy == SpeedPolicy.NODE && selectedNode.isBlank()) {
            message = "先在下面选一个节点"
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
                    appendLog("Test URL: $down")
                    appendLog(
                        "Concurrency: $concurrency. Maximum duration: 10s. " +
                            "Maximum data size: $capMb MB",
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
                        appendLog("Test URL: $up")
                        appendLog(
                            "Concurrency: $concurrency. Maximum duration: 10s. " +
                                "Maximum data size: $capMb MB",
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
                if (!cancelled.get() && d != null && u != null) {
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
                    text = "选策略多并发测真实吞吐，逐秒出速度。默认 Cloudflare 测速点；下行地址换成自己 VPS 上的文件，就是对自己 VPS 的吞吐。每方向最多跑 10 秒、最多用下面选的数据量，测速会真实消耗流量。",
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
                            text = "数据上限（每方向）",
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
    }
}

private fun hostOf(url: String): String? {
    val host = runCatching { URL(url).host }.getOrNull()?.trim()?.lowercase()
    return host?.takeIf { it.isNotEmpty() }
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
    val ending = AtomicBoolean(false)
    val errorCount = AtomicInteger(0)
    val firstError = ConcurrentLinkedQueue<String>()
    val start = System.currentTimeMillis()
    val deadline = start + durationMs

    fun reportError(text: String) {
        if (ending.get() || cancelled.get()) return
        firstError.offer(text)
        // 并发 worker 会把同一个错误报 N 遍（如 8 并发下行 403 出 8 行），
        // 只打印第一行，其余只计数。
        if (errorCount.incrementAndGet() == 1) appendLog("Error: $text")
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
                uploadWorker(client, index, url, deadline, capBytes, total, cancelled, ending, registry, ::reportError)
            } else {
                downloadWorker(client, index, url, deadline, capBytes, total, cancelled, ending, registry, ::reportError)
            }
        }
    }
    var peakMbps = 0.0
    var segStart = start
    var segBytes = 0L
    try {
        while (true) {
            delay(250)
            val now = System.currentTimeMillis()
            val workersDone = workers.none { it.isActive }
            if (now - segStart >= 1_000 || workersDone || cancelled.get()) {
                val segMs = now - segStart
                val delta = total.get() - segBytes
                if (segMs >= 200) {
                    val mbps = delta * 8.0 / (segMs / 1000.0) / 1_000_000.0
                    val mbs = delta / (segMs / 1000.0) / (1024.0 * 1024.0)
                    if (mbps > peakMbps) peakMbps = mbps
                    appendLog(
                        String.format(
                            Locale.US,
                            "%.2f-%.2f sec: %.2f MB/s (%.2f Mbps)",
                            (segStart - start) / 1000.0, (now - start) / 1000.0, mbs, mbps,
                        ),
                    )
                    segStart = now
                    segBytes = total.get()
                }
            }
            if (workersDone) break
            if (now >= deadline + 2_000) {
                // 到时后 worker 还没退出（disconnect 没打断成功），强制收尾
                ending.set(true)
                registry.disconnectAll()
                break
            }
        }
        workers.awaitAll()
    } finally {
        ending.set(true)
        registry.disconnectAll()
        timer.cancel()
    }
    val elapsed = (System.currentTimeMillis() - start).coerceAtLeast(1L)
    PhaseResult(
        bytes = total.get(),
        elapsedMs = elapsed,
        peakMbps = peakMbps,
        firstError = firstError.peek(),
        cancelled = cancelled.get(),
    )
}

private fun phaseActive(
    deadline: Long,
    capBytes: Long,
    total: AtomicLong,
    cancelled: AtomicBoolean,
    ending: AtomicBoolean,
): Boolean =
    !cancelled.get() && !ending.get() &&
        System.currentTimeMillis() < deadline && total.get() < capBytes

private fun downloadWorker(
    client: OkHttpClient,
    index: Int,
    url: String,
    deadline: Long,
    capBytes: Long,
    total: AtomicLong,
    cancelled: AtomicBoolean,
    ending: AtomicBoolean,
    registry: ConnRegistry,
    reportError: (String) -> Unit,
) {
    var errorAttempts = 0
    while (phaseActive(deadline, capBytes, total, cancelled, ending)) {
        val request = Request.Builder()
            .url(url)
            .tag(WorkerTag::class, WorkerTag(index))
            .header("User-Agent", "DreamBox-SpeedTest")
            .header("Accept-Encoding", "identity")
            .build()
        val call = client.newCall(request)
        registry.add(call)
        var gotBytes = 0L
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    reportError("HTTP ${response.code}")
                    return
                }
                val input = response.body?.byteStream() ?: run {
                    reportError("empty response")
                    return
                }
                val buf = ByteArray(64 * 1024)
                while (phaseActive(deadline, capBytes, total, cancelled, ending)) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    gotBytes += n
                    total.addAndGet(n.toLong())
                }
            }
            if (gotBytes == 0L && phaseActive(deadline, capBytes, total, cancelled, ending)) {
                // 200 但没数据：别空转 hammer，重试计数
                errorAttempts++
                reportError("empty response")
                if (errorAttempts >= 4) return
                Thread.sleep(300)
            }
            // 文件拉完但时长/上限没到：再拉一轮，连接走池复用不再重握手
            // （自定义小文件也测满 10 秒）
        } catch (e: Exception) {
            if (!phaseActive(deadline, capBytes, total, cancelled, ending)) return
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
    cancelled: AtomicBoolean,
    ending: AtomicBoolean,
    registry: ConnRegistry,
    reportError: (String) -> Unit,
) {
    // 上行改长 POST：每个请求 4MB body，64KB 一块写出并 flush 后计数，
    // 请求之间走连接池复用。旧法（1.256）1MB 一片、每片新建连接且
    // disconnect、等服务器回 2xx 才计数，真机 8 并发 10 秒只确认了
    // 8MB/1MB，逐秒长时间 0——每片都重走 TCP+TLS 握手（经代理节点），
    // 握手开销把有效吞吐吃光。更旧的整段流式计数虚高（1054 Mbps）
    // 是因为一次性把上百 MB 写进本地缓冲就计数；这里 64KB 写出+flush
    // 才计数，在途量被块大小和 socket 缓冲封顶，不会重蹈虚高。
    val bodyBytes = 4L * 1024 * 1024
    val block = ByteArray(64 * 1024).also { java.security.SecureRandom().nextBytes(it) }
    var errorAttempts = 0
    while (phaseActive(deadline, capBytes, total, cancelled, ending)) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()

            override fun contentLength(): Long = bodyBytes

            override fun writeTo(sink: BufferedSink) {
                var written = 0L
                while (written < bodyBytes) {
                    if (!phaseActive(deadline, capBytes, total, cancelled, ending)) {
                        throw IOException("speed test phase ended")
                    }
                    val n = minOf(block.size.toLong(), bodyBytes - written).toInt()
                    sink.write(block, 0, n)
                    sink.flush()
                    written += n
                    total.addAndGet(n.toLong())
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
                if (!response.isSuccessful) {
                    reportError("HTTP ${response.code}")
                    return
                }
                // 读完响应体连接才能回池复用
                response.body?.bytes()
            }
            errorAttempts = 0
        } catch (e: Exception) {
            if (!phaseActive(deadline, capBytes, total, cancelled, ending)) return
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
 * DIRECT/节点测速前：把测速域名临时指向目标并重载。控制器可达时轮询
 * /rules 核对规则真的编译进去了才返回成功，核不到就报错中止（不假装
 * 已直连）；控制器不可达（代理没开则本来就直连，或配置没开控制器）
 * 时等 3 秒给重载并在日志里标未核。返回 null 成功，否则错误串。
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
    val existing = TempRuleStore.load(filesDir)
    val added = mutableListOf<TempRule>()
    val preExisting = mutableListOf<String>()
    for (host in hosts) {
        val kind = if (isIpLiteral(host)) TempRuleKind.IP else TempRuleKind.DOMAIN
        if (!TempRuleStore.isValidTarget(host, kind)) {
            return "测速域名 $host 不是合法的规则目标，DIRECT/节点测速中止"
        }
        val already = existing.any {
            it.kind == kind && it.target.equals(host, ignoreCase = true) &&
                it.action == action && it.targetName.trim() == targetName.trim()
        }
        if (already) {
            preExisting.add(host)
        } else {
            added.add(
                TempRule(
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
        added.forEach { TempRuleStore.add(filesDir, it) }
        session.addedIds = added.map { it.id }
        appendLog(
            "临时规则：${hosts.joinToString("、")} → ${session.expectedProxy}，重载中…",
        )
        controller.requestRestartIfRunning()
    }
    session.setupDone = true
    session.controllerReachable = controllerGet("/version") != null
    if (!session.controllerReachable) {
        appendLog("本地控制器不可达，临时规则是否生效未核（代理没开时本来就是直连）；等 3 秒给重载")
        delay(3_000)
        return if (cancelled.get()) "已停止" else null
    }
    val deadline = System.currentTimeMillis() + 20_000
    while (System.currentTimeMillis() < deadline) {
        if (cancelled.get()) return "已停止"
        if (hosts.all { ruleCompiled(it, session.expectedProxy) }) {
            appendLog("临时规则已生效（/rules 核对通过）")
            return null
        }
        delay(500)
    }
    return "临时规则 20 秒内没在 /rules 里出现，重载可能失败，测速中止（规则会在清理时撤掉）"
}

/**
 * 测完撤临时规则并重载；控制器可达时轮询核对规则已消失。撤不掉返回
 * 错误串（界面与日志都报），规则还有 15 分钟过期兜底。
 */
private suspend fun cleanupPolicyRules(
    filesDir: File,
    controller: NetworkSettingsControllerContract,
    session: RuleSession,
    appendLog: (String) -> Unit,
): String? {
    if (session.addedIds.isEmpty()) return null
    session.addedIds.forEach { TempRuleStore.remove(filesDir, it) }
    val stillInStore = TempRuleStore.load(filesDir).any { it.id in session.addedIds }
    controller.requestRestartIfRunning()
    if (stillInStore) {
        return "临时规则从存储里没删掉，去临时规则页手动删（15 分钟后也会自动过期）"
    }
    appendLog("临时规则已撤，重载恢复原分流…")
    if (controllerGet("/version") == null) {
        appendLog("本地控制器不可达，规则是否已从运行配置消失未核（存储已删，下次重载即无）")
        return null
    }
    val deadline = System.currentTimeMillis() + 15_000
    while (System.currentTimeMillis() < deadline) {
        if (session.hosts.none { ruleCompiled(it, session.expectedProxy) }) {
            appendLog("临时规则已从运行配置消失（/rules 核对通过），无残留")
            return null
        }
        delay(500)
    }
    return "临时规则已从存储删除，但 15 秒内仍在运行配置里，去临时规则页确认（15 分钟后自动过期）"
}

private fun isIpLiteral(host: String): Boolean =
    host.contains(':') || host.all { it.isDigit() || it == '.' }

private fun controllerGet(path: String): String? = runCatching {
    val conn = URL("http://127.0.0.1:9090$path").openConnection() as HttpURLConnection
    conn.connectTimeout = 1_500
    conn.readTimeout = 2_000
    val text = conn.inputStream.bufferedReader().readText()
    conn.disconnect()
    text
}.getOrNull()

/** /rules 里是否有 payload=host 且 proxy=expected 的规则（IP 规则 payload 带 /32）。 */
private fun ruleCompiled(host: String, expectedProxy: String): Boolean {
    val text = controllerGet("/rules") ?: return false
    return runCatching {
        val rules = JSONObject(text).optJSONArray("rules") ?: return false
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
    }.getOrDefault(false)
}

/**
 * 从本地控制器读可选策略：策略组（Selector/URLTest/Fallback/LoadBalance）
 * 与真实节点都可选（规则目标写组名或节点名 mihomo 都认）；DIRECT/REJECT
 * 等内置与名字含逗号/换行（写进规则会拆坏）的排除。控制器不可达返回 null。
 */
private fun fetchNodeEntries(): List<NodeEntry>? {
    val text = controllerGet("/proxies") ?: return null
    return runCatching {
        val proxies = JSONObject(text).optJSONObject("proxies") ?: return null
        val groupTypes = setOf("Selector", "URLTest", "Fallback", "LoadBalance")
        val builtinTypes = setOf(
            "Direct", "Reject", "RejectDrop", "Compatible", "Pass", "Dns", "Rematch",
        )
        val entries = mutableListOf<NodeEntry>()
        val names = proxies.keys()
        while (names.hasNext()) {
            val name = names.next()
            if (name == "GLOBAL") continue
            if (!TempRuleStore.isValidTargetName(name)) continue
            val type = proxies.optJSONObject(name)?.optString("type", "") ?: ""
            if (type in builtinTypes) continue
            entries.add(NodeEntry(name = name, type = type, isGroup = type in groupTypes))
        }
        entries.sortedWith(
            compareByDescending<NodeEntry> { it.isGroup }.thenBy { it.name.lowercase() },
        )
    }.getOrNull()
}
