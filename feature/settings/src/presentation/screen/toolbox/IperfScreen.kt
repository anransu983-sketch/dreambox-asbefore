package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import java.io.OutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * iPerf 测速（工具箱第 8 项）。
 * 测真实吞吐，不只是延迟：下行从目标 URL 拉数据、上行 POST 数据，算 MB/s 与 Mbps。
 * 默认测速点是 Cloudflare（走当前代理出口，测的是这条代理链的真实吞吐）；
 * 下行 URL 换成自己 VPS 上的文件地址，就是对自己 VPS 的吞吐。
 * 说明：这是 HTTP 吞吐实测；真 iperf3 协议要服务端装 iperf3、客户端带
 * iperf3 二进制，后续可做成功能包，本版先把吞吐测准。
 */
@Composable
fun IperfScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var downUrl by remember { mutableStateOf("https://speed.cloudflare.com/__down?bytes=100000000") }
    var upUrl by remember { mutableStateOf("https://speed.cloudflare.com/__up") }
    var running by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf("") }
    var result by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }

    fun runTest() {
        val down = downUrl.trim()
        val up = upUrl.trim()
        if (down.isBlank() || up.isBlank()) {
            message = "上下行地址都要填"
            return
        }
        running = true
        result = ""
        message = ""
        progress = "开始…"
        scope.launch {
            val downRes = withContext(Dispatchers.IO) {
                measureDownload(down) { done, total -> progress = "下行 ${formatMb(done)} / ${formatMb(total)}" }
            }
            val upRes = withContext(Dispatchers.IO) {
                measureUpload(up, 20L * 1024 * 1024) { done, total -> progress = "上行 ${formatMb(done)} / ${formatMb(total)}" }
            }
            progress = ""
            running = false
            result = "下行：$downRes\n上行：$upRes"
            withContext(Dispatchers.IO) {
                ToolboxEvents.record(context, "diagnostics", "吞吐测速", "下行 $downRes；上行 $upRes")
            }
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "iPerf 测速",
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
                    text = "测真实吞吐：下行拉文件、上行发数据。默认走 Cloudflare 测速点（经当前代理出口）；把下行地址换成自己 VPS 上的文件，就是对自己 VPS 的吞吐。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        TextField(
                            value = downUrl,
                            onValueChange = { downUrl = it },
                            label = "下行地址（默认 Cloudflare 100MB）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        TextField(
                            value = upUrl,
                            onValueChange = { upUrl = it },
                            label = "上行地址（默认 Cloudflare，固定发 20MB）",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { if (!running) runTest() }, colors = ButtonDefaults.buttonColorsPrimary()) {
                                Text(text = if (running) "测速中…" else "开始测速", color = MiuixTheme.colorScheme.onPrimary)
                            }
                            Button(
                                onClick = {
                                    if (result.isNotBlank()) {
                                        clipboard.setText(AnnotatedString(result))
                                        message = "已复制结果"
                                    }
                                },
                            ) {
                                Text(text = "复制结果", color = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                        if (progress.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(text = progress)
                        }
                        if (message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(text = message)
                        }
                    }
                }
            }
            if (result.isNotBlank()) {
                item {
                    BocchiCard {
                        Text(
                            text = result,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
        }
    }
}

private fun formatMb(bytes: Long): String = "%.1f MB".format(bytes / (1024.0 * 1024.0))

private fun formatSpeed(bytes: Long, millis: Long): String {
    if (millis <= 0) return "—"
    val mbps = bytes * 8.0 / (millis / 1000.0) / 1_000_000.0
    val mbs = bytes / (millis / 1000.0) / (1024.0 * 1024.0)
    return "%.2f MB/s（%.1f Mbps），${formatMb(bytes)} 用时 %.1fs".format(mbs, mbps, millis / 1000.0)
}

/** 下行：读满整个响应体，返回速度描述。 */
private fun measureDownload(url: String, onProgress: (Long, Long) -> Unit): String {
    return runCatching {
        val conn = URL(url).openConnection() as HttpsURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "DreamBox-SpeedTest")
        // 先看状态码再读体：非 2xx 时 getInputStream() 抛 FileNotFoundException，
        // 它的 message 就是 URL 本身——1.252 真机下行失败只剩一行 URL 就是这么来的。
        val code = conn.responseCode
        if (code !in 200..299) return "失败：HTTP $code"
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: -1L
        val start = System.currentTimeMillis()
        var done = 0L
        var lastReport = 0L
        conn.inputStream.use { input ->
            val buf = ByteArray(64 * 1024)
            var n = input.read(buf)
            while (n > 0) {
                done += n
                val now = System.currentTimeMillis()
                if (now - lastReport > 200) {
                    lastReport = now
                    onProgress(done, total)
                }
                n = input.read(buf)
            }
        }
        val millis = System.currentTimeMillis() - start
        conn.disconnect()
        if (done <= 0) return "失败：没读到数据"
        formatSpeed(done, millis)
    }.getOrElse { "失败：${it.message}" }
}

/** 上行：POST 指定字节数（分块写，不一次占满内存），返回速度描述。 */
private fun measureUpload(url: String, bytesToSend: Long, onProgress: (Long, Long) -> Unit): String {
    return runCatching {
        val conn = URL(url).openConnection() as HttpsURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setFixedLengthStreamingMode(bytesToSend)
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        conn.setRequestProperty("User-Agent", "DreamBox-SpeedTest")
        val chunk = ByteArray(1024 * 1024).also { java.security.SecureRandom().nextBytes(it) }
        val start = System.currentTimeMillis()
        var done = 0L
        var lastReport = 0L
        conn.outputStream.use { out: OutputStream ->
            while (done < bytesToSend) {
                val n = minOf(chunk.size.toLong(), bytesToSend - done).toInt()
                out.write(chunk, 0, n)
                done += n
                val now = System.currentTimeMillis()
                if (now - lastReport > 200) {
                    lastReport = now
                    onProgress(done, bytesToSend)
                }
            }
            out.flush()
        }
        val code = conn.responseCode
        val millis = System.currentTimeMillis() - start
        conn.disconnect()
        if (code !in 200..299) return "失败：HTTP $code"
        formatSpeed(done, millis)
    }.getOrElse { "失败：${it.message}" }
}
