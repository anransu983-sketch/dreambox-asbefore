package com.suanran.dreambox.feature.dashboard.presentation.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suanran.dreambox.presentation.component.card.Card
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.invokeOnCancellation
import kotlinx.coroutines.launch
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import com.suanran.dreambox.presentation.component.navigation.TopBar
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import java.net.HttpURLConnection
import java.net.URL

/**
 * 客户端测速：经当前实际路径（代理开着且本应用未被分流排除时 = 经当前节点）
 * 向 Cloudflare 测速端点测延迟/下载/上传。和服务器侧 TQ 互补：这个测的是节点到手机的真实路径。
 */
private data class SpeedUiState(
    val running: Boolean = false,
    val phase: String = "点开始测速",
    val liveMbps: Double = 0.0,
    // HOME-27: 上传实时值只是写入 socket 缓冲的速度，未经服务端确认，必须与下载的已接收速度区分标注。
    val liveNote: String? = null,
    val pingMs: Long? = null,
    val downloadMbps: Double? = null,
    val uploadMbps: Double? = null,
    val error: String? = null,
)

@Composable
fun SpeedTestScreen(navigator: Navigator) {
    val spacing = AppTheme.spacing
    val scrollBehavior = MiuixScrollBehavior()
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf(SpeedUiState()) }
    var job by remember { mutableStateOf<Job?>(null) }
    // HOME-28: 代次守卫 + 当前连接引用。停止时真正 disconnect 打断阻塞 IO，
    // 旧任务的迟到回调凭代次被丢弃，不会覆盖新一轮/已停止状态。
    val generation = remember { AtomicInteger(0) }
    val activeConnection = remember { AtomicReference<HttpURLConnection?>(null) }

    Scaffold(
        topBar = {
            TopBar(
                title = "客户端测速",
                scrollBehavior = scrollBehavior,
                navigationIcon = { NavigationBackIcon(navigator = navigator) },
            )
        },
    ) { innerPadding ->
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = innerPadding,
        ) {
            item {
                Card(modifier = Modifier.padding(vertical = spacing.space4)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space12),
                    ) {
                        Text(
                            text = "经 App 当前网络路径测速：代理运行中测节点速度，未运行测直连速度。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Text(
                            text = state.phase,
                            style = MiuixTheme.textStyles.title4,
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = spacing.space12),
                        )
                        if (state.running) {
                            Text(
                                text = "%.1f Mbps".format(state.liveMbps),
                                style = MiuixTheme.textStyles.title1,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = spacing.space4),
                            )
                            state.liveNote?.let { note ->
                                Text(
                                    text = note,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                        state.error?.let {
                            Text(
                                text = it,
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.error,
                                modifier = Modifier.padding(top = spacing.space8),
                            )
                        }
                    }
                }
            }
            item {
                Card(modifier = Modifier.padding(vertical = spacing.space4)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space12),
                        verticalArrangement = Arrangement.spacedBy(spacing.space8),
                    ) {
                        SpeedResultRow("延迟（HTTPS 首响应，含建连）", state.pingMs?.let { "$it ms" })
                        SpeedResultRow("下载（单连接，预热后稳态）", state.downloadMbps?.let { "%.1f Mbps".format(it) })
                        SpeedResultRow("上传（服务端确认后）", state.uploadMbps?.let { "%.1f Mbps".format(it) })
                    }
                }
            }
            item {
                Button(
                    onClick = {
                        if (state.running) {
                            // HOME-28: 先递增代次使旧回调失效，再断开当前连接打断阻塞读/写，
                            // 最后才取消协程；界面显示已停止时后台连接也确实被切断。
                            generation.incrementAndGet()
                            activeConnection.getAndSet(null)?.disconnect()
                            job?.cancel()
                            job = null
                            state = state.copy(running = false, liveMbps = 0.0, liveNote = null, phase = "已停止")
                        } else {
                            val gen = generation.incrementAndGet()
                            state = SpeedUiState(running = true, phase = "测延迟中…")
                            job = scope.launch {
                                runSpeedTest(
                                    isCurrent = { generation.get() == gen },
                                    registerConnection = { conn -> activeConnection.set(conn) },
                                    unregisterConnection = { conn ->
                                        activeConnection.compareAndSet(conn, null)
                                    },
                                ) { updated ->
                                    if (generation.get() == gen) state = updated
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.space12),
                ) {
                    Text(text = if (state.running) "停止" else "开始测速")
                }
            }
            item {
                Text(
                    text = "测速走本机当前网络路径：代理开着、且梦盒自身没被分流排除时，测的就是当前节点的速度。测速点为 Cloudflare，下载最多约 30MB + 上传约 12MB（各阶段有总时长上限，慢链路会提前结束或报超时），注意流量。延迟为 HTTPS 首响应时间（含 DNS/TCP/TLS 建连），不是 ICMP ping；上传实时数字是写入缓冲速度、未经服务端确认，最终上传值以服务端响应为准。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = spacing.space10),
                )
            }
        }
    }
}

@Composable
private fun SpeedResultRow(label: String, value: String?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value ?: "—",
            style = MiuixTheme.textStyles.body1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

// HOME-28: 每阶段总时长上限。下载到时按已接收字节结算（样本有效）；
// 上传到时未获服务端确认则报超时，不拿写入缓冲量冒充送达速度。
private const val DOWNLOAD_MAX_MS = 12_000L
private const val UPLOAD_MAX_MS = 20_000L
private const val DOWNLOAD_BYTES = 30_000_000L
private const val UPLOAD_BYTES = 12_000_000
// HOME-30: 下载先预热 1 秒（慢启动期不计入），之后用稳态窗口结算；
// 若整段在预热期内结束（快线路），退回首字节起的整段平均。
private const val DOWNLOAD_WARMUP_MS = 1_000L

private suspend fun runSpeedTest(
    isCurrent: () -> Boolean,
    registerConnection: (HttpURLConnection) -> Unit,
    unregisterConnection: (HttpURLConnection) -> Unit,
    update: (SpeedUiState) -> Unit,
) {
    var state = SpeedUiState(running = true, phase = "测延迟中…")
    update(state)
    try {
        val ping = withContext(Dispatchers.IO) {
            measurePingMs(registerConnection, unregisterConnection)
        }
        if (!isCurrent()) return
        state = state.copy(pingMs = ping, phase = "测下载中…")
        update(state)
        val downState = state
        val down = withContext(Dispatchers.IO) {
            measureDownloadMbps(registerConnection, unregisterConnection) { live ->
                if (isCurrent()) update(downState.copy(liveMbps = live))
            }
        }
        if (!isCurrent()) return
        state = state.copy(downloadMbps = down, liveMbps = 0.0, liveNote = null, phase = "测上传中…")
        update(state)
        val upState = state
        val up = withContext(Dispatchers.IO) {
            measureUploadMbps(registerConnection, unregisterConnection) { live ->
                if (isCurrent()) {
                    update(
                        upState.copy(
                            liveMbps = live,
                            liveNote = "写入缓冲速度，未经服务端确认送达；最终值以服务端响应为准",
                        )
                    )
                }
            }
        }
        if (!isCurrent()) return
        state = state.copy(
            uploadMbps = up,
            liveMbps = 0.0,
            liveNote = null,
            running = false,
            phase = "测速完成",
        )
        update(state)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        // HOME-28: 停止时 disconnect 引发的 IO 异常属于取消，不报失败、不覆盖已停止状态。
        if (!isCurrent()) return
        update(
            state.copy(
                running = false,
                liveMbps = 0.0,
                liveNote = null,
                phase = "测速失败",
                error = e.message ?: e.javaClass.simpleName,
            )
        )
    }
}

private fun openSpeedConnection(url: String): HttpURLConnection {
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.connectTimeout = 10_000
    // 单次读超时小于阶段总上限，避免一次阻塞读拖过总时长太久（HOME-28）。
    conn.readTimeout = 10_000
    conn.useCaches = false
    conn.setRequestProperty("User-Agent", "DreamBox SpeedTest")
    return conn
}

/**
 * 在阻塞 IO 期间登记连接：协程取消或用户点停止时 disconnect 打断读/写。
 * invokeOnCancellation 在取消时同步执行，disconnect 本身不阻塞。
 */
private suspend fun <T> withRegisteredConnection(
    conn: HttpURLConnection,
    registerConnection: (HttpURLConnection) -> Unit,
    unregisterConnection: (HttpURLConnection) -> Unit,
    block: () -> T,
): T {
    registerConnection(conn)
    val handle = currentCoroutineContext()[Job]?.invokeOnCancellation { conn.disconnect() }
    try {
        return block()
    } finally {
        handle?.dispose()
        unregisterConnection(conn)
        conn.disconnect()
    }
}

private suspend fun measurePingMs(
    registerConnection: (HttpURLConnection) -> Unit,
    unregisterConnection: (HttpURLConnection) -> Unit,
): Long {
    var best = Long.MAX_VALUE
    var lastError: Exception? = null
    repeat(3) {
        currentCoroutineContext().ensureActive()
        val conn = openSpeedConnection("https://speed.cloudflare.com/__down?bytes=0")
        // HOME-28: 延迟探测单次超时收紧，3 次最坏总时长有界。
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        try {
            val elapsed = withRegisteredConnection(conn, registerConnection, unregisterConnection) {
                val started = System.nanoTime()
                val code = conn.responseCode
                // HOME-29: 非 2xx（403/500 等错误页）不计入延迟样本。
                if (code !in 200..299) throw IOException("延迟探测返回 HTTP $code")
                (System.nanoTime() - started) / 1_000_000
            }
            if (elapsed < best) best = elapsed
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            lastError = e
        }
    }
    if (best == Long.MAX_VALUE) {
        throw IOException("延迟探测失败：${lastError?.message ?: "无可用样本"}")
    }
    return best
}

private suspend fun measureDownloadMbps(
    registerConnection: (HttpURLConnection) -> Unit,
    unregisterConnection: (HttpURLConnection) -> Unit,
    onLive: (Double) -> Unit,
): Double {
    val conn = openSpeedConnection("https://speed.cloudflare.com/__down?bytes=$DOWNLOAD_BYTES")
    val job = currentCoroutineContext()[Job]
    return withRegisteredConnection(conn, registerConnection, unregisterConnection) {
        val code = conn.responseCode
        // HOME-29: 错误页不按下载速度结算。
        if (code !in 200..299) throw IOException("下载测速返回 HTTP $code")
        val expectedBytes = conn.contentLengthLong.takeIf { it > 0 }
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        // HOME-30: 计时从首字节到达开始，排除 DNS/TCP/TLS/TTFB。
        var firstByteAtNs = 0L
        var warmupBytes = -1L
        var warmupAtNs = 0L
        var lastReportMs = 0L
        var reachedTimeCap = false
        conn.inputStream.use { input ->
            while (true) {
                // 阻塞读靠 disconnect 打断；每块再查取消，避免断开未生效时继续耗流量（HOME-28）。
                if (job?.isActive == false) throw kotlinx.coroutines.CancellationException("speed test cancelled")
                val read = input.read(buffer)
                if (read <= 0) break
                if (firstByteAtNs == 0L) firstByteAtNs = System.nanoTime()
                total += read
                val elapsedMs = (System.nanoTime() - firstByteAtNs) / 1_000_000
                if (warmupBytes < 0 && elapsedMs >= DOWNLOAD_WARMUP_MS) {
                    warmupBytes = total
                    warmupAtNs = System.nanoTime()
                }
                if (elapsedMs - lastReportMs >= 200 && elapsedMs > 0) {
                    lastReportMs = elapsedMs
                    onLive(steadyMbps(total, firstByteAtNs, warmupBytes, warmupAtNs))
                }
                if (elapsedMs >= DOWNLOAD_MAX_MS) {
                    reachedTimeCap = true
                    break
                }
            }
        }
        if (total <= 0L || firstByteAtNs == 0L) throw IOException("下载测速未收到数据")
        // HOME-29: 未到时上限就提前 EOF 且字节数少于 Content-Length = 截断流，不当成功样本。
        if (!reachedTimeCap && expectedBytes != null && total < expectedBytes) {
            throw IOException("下载测速连接提前结束（收到 $total / $expectedBytes 字节）")
        }
        val mbps = steadyMbps(total, firstByteAtNs, warmupBytes, warmupAtNs)
        // HOME-29: 异常快结束不再返回假 0.0。
        if (mbps <= 0.0) throw IOException("下载测速样本过短，结果不可靠，请重试")
        mbps
    }
}

/** 预热后稳态速度；预热未完成时退回首字节起整段平均。样本过短返回 0 由调用方报错。 */
private fun steadyMbps(totalBytes: Long, firstByteAtNs: Long, warmupBytes: Long, warmupAtNs: Long): Double {
    val nowNs = System.nanoTime()
    val warmupSeconds = if (warmupBytes >= 0 && warmupAtNs > 0) {
        (nowNs - warmupAtNs) / 1_000_000_000.0
    } else {
        0.0
    }
    return if (warmupSeconds > 0.2) {
        (totalBytes - warmupBytes) * 8.0 / warmupSeconds / 1_000_000.0
    } else {
        val seconds = (nowNs - firstByteAtNs) / 1_000_000_000.0
        if (seconds > 0.2) totalBytes * 8.0 / seconds / 1_000_000.0 else 0.0
    }
}

private suspend fun measureUploadMbps(
    registerConnection: (HttpURLConnection) -> Unit,
    unregisterConnection: (HttpURLConnection) -> Unit,
    onLive: (Double) -> Unit,
): Double {
    val conn = openSpeedConnection("https://speed.cloudflare.com/__up")
    val job = currentCoroutineContext()[Job]
    return withRegisteredConnection(conn, registerConnection, unregisterConnection) {
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(UPLOAD_BYTES)
        val chunk = ByteArray(64 * 1024)
        var sent = 0
        val startedNs = System.nanoTime()
        var lastReportMs = 0L
        conn.outputStream.use { out ->
            while (sent < UPLOAD_BYTES) {
                if (job?.isActive == false) throw kotlinx.coroutines.CancellationException("speed test cancelled")
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
                // HOME-28: 上传总时长上限；超时未送达确认，明确报错而非继续耗流量。
                if (elapsedMs >= UPLOAD_MAX_MS) {
                    throw IOException("上传测速超时（${UPLOAD_MAX_MS / 1000} 秒内未完成，未获服务端确认）")
                }
                val n = minOf(chunk.size, UPLOAD_BYTES - sent)
                out.write(chunk, 0, n)
                sent += n
                val afterMs = (System.nanoTime() - startedNs) / 1_000_000
                if (afterMs - lastReportMs >= 200 && afterMs > 0) {
                    lastReportMs = afterMs
                    // HOME-27: 这是写入 socket 缓冲的速度，UI 侧已标注未经服务端确认。
                    onLive(sent * 8.0 / (afterMs / 1000.0) / 1_000_000.0)
                }
            }
            out.flush()
        }
        val code = conn.responseCode
        // HOME-29: 非 2xx 不结算上传速度；响应体只读有限字节防异常大响应。
        if (code !in 200..299) throw IOException("上传测速返回 HTTP $code")
        conn.inputStream.use { input ->
            val drain = ByteArray(8 * 1024)
            var drained = 0
            while (drained < 64 * 1024) {
                val read = input.read(drain)
                if (read <= 0) break
                drained += read
            }
        }
        val seconds = (System.nanoTime() - startedNs) / 1_000_000_000.0
        if (seconds <= 0.2) throw IOException("上传测速样本过短，结果不可靠，请重试")
        UPLOAD_BYTES * 8.0 / seconds / 1_000_000.0
    }
}
