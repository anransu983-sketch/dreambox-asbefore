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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.contract.NetworkSettingsControllerContract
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
import java.io.ByteArrayOutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * DNS 工具（1.251，真实现）：查一个域名实际解析到哪、是不是 Fake-IP，
 * 再拿 DoH（dns.google）做对照，判断是解析污染还是缓存串台。
 *
 * 两路解析：
 * - 系统解析：InetAddress.getAllByName（限时），代理运行时走 TUN、由
 *   mihomo 接管，看到 198.18.0.0/15（含 198.19.x）、fdfe:dcba:9876::/64
 *   或 fc00::/18 即为 Fake-IP；
 * - DoH 对照：https://dns.google/resolve 查 A/AAAA，绕过本地 DNS。
 *   非 200 / Status 非 0（NXDOMAIN、SERVFAIL 等）明确报错，对照没做成
 *   时不给确定结论；按记录 type 过滤，CNAME 不当 IP（TB-A4/A5）。
 * 清缓存：确认后请求代理重载（运行中才重载，会断开全部连接）——
 * mihomo 的 DNS 缓存与 Fake-IP 池在核心进程里，重载即重建；未运行则
 * 下次启动即是干净的。重载请求无同步结果回执，文案如实标注需复查。
 */
@Composable
fun DnsToolsScreen(navigator: Navigator) {
    val spacing = AppTheme.spacing
    val scrollBehavior = MiuixScrollBehavior()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val controller: NetworkSettingsControllerContract = koinInject()

    var domain by remember { mutableStateOf("") }
    var querying by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<DnsResult?>(null) }
    var message by remember { mutableStateOf("") }

    fun query() {
        val input = domain.trim().removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (input.isBlank() || input.contains(' ') || !input.contains('.')) {
            message = "先填一个域名，如 example.com"
            return
        }
        if (querying) return
        domain = input
        querying = true
        message = ""
        scope.launch {
            try {
                val r = withContext(Dispatchers.IO) { lookupDomain(input) }
                result = r
                withContext(Dispatchers.IO) {
                    ToolboxEvents.record(
                        context, "diagnostics", "DNS 查询 $input",
                        "系统 ${r.systemIps.joinToString("、").ifBlank { "无结果" }}；DoH ${r.dohIps.joinToString("、").ifBlank { "无结果" }}",
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "查询失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                querying = false
            }
        }
    }

    fun clearCache() {
        if (clearing) return
        clearing = true
        scope.launch {
            try {
                result = null
                withContext(Dispatchers.IO) {
                    ToolboxEvents.record(context, "diagnostics", "清 DNS 缓存", "请求代理重载")
                }
                controller.requestRestartIfRunning()
                // requestRestartIfRunning 无结果回执：不宣称已成功，提示复查核对。
                message = "已请求代理重载以重建核心 DNS 缓存与 Fake-IP 池（代理未运行时不重载，下次启动即干净）。是否生效请稍等几秒后重新查询核对；重载会断开现有连接。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "清缓存请求失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                clearing = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "DNS 工具",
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
                    text = "系统解析走当前网络 DNS（代理运行时由 mihomo 接管）；DoH 对照走 dns.google。两边不一样，先看是不是缓存或上游问题；对照失败时本页不下结论。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        TextField(
                            value = domain,
                            onValueChange = { domain = it },
                            label = "域名，如 example.com",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(colors = ButtonDefaults.buttonColorsPrimary(), onClick = { if (!querying) query() }) {
                                Text(text = if (querying) "查询中…" else "查询", color = MiuixTheme.colorScheme.onPrimary)
                            }
                            Button(onClick = { if (!clearing) showClearConfirm = true }) {
                                Text(text = if (clearing) "清理中…" else "清缓存", color = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                        if (message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = message,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
            result?.let { r ->
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(
                                text = r.domain,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            DnsSection("系统解析", r.systemIps, r.systemMs, r.systemError)
                            Spacer(modifier = Modifier.height(8.dp))
                            DnsSection("DoH 对照（dns.google）", r.dohIps, r.dohMs, r.dohError)
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = fakeIpVerdict(r),
                                fontSize = 12.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Button(onClick = {
                                clipboard.setText(AnnotatedString(copyText(r)))
                                message = "结果已复制"
                            }) {
                                Text(text = "复制结果", color = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                    }
                }
            }
        }
        // TB-B1：清缓存要重启代理、断全部连接，先确认明示，防误触/连点。
        AppDialog(
            show = showClearConfirm,
            title = "清 DNS 缓存？",
            onDismissRequest = { showClearConfirm = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "这会请求重启代理以重建核心 DNS 缓存与 Fake-IP 池，正在进行的全部连接会被断开（代理未运行时不重启）。确定继续？",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        showClearConfirm = false
                        clearCache()
                    },
                ) {
                    Text(text = "重启代理并清缓存", color = MiuixTheme.colorScheme.onPrimary)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = { showClearConfirm = false }) {
                    Text(text = "取消", color = MiuixTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

private data class DnsResult(
    val domain: String,
    val systemIps: List<String>,
    val systemMs: Long,
    val systemError: String,
    val dohIps: List<String>,
    val dohMs: Long,
    val dohError: String,
)

@Composable
private fun DnsSection(title: String, ips: List<String>, ms: Long, error: String) {
    Text(
        text = title,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        color = MiuixTheme.colorScheme.onSurface,
    )
    Text(
        text = when {
            ips.isNotEmpty() && error.isNotBlank() -> ips.joinToString("\n") + "（${ms}ms；部分查询失败：$error）"
            error.isNotBlank() -> "失败：$error"
            ips.isEmpty() -> "无结果（${ms}ms）"
            else -> ips.joinToString("\n") + "（${ms}ms）"
        },
        fontSize = 13.sp,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

/**
 * Fake-IP 已知段（TB-A6）：198.18.0.0/15（含 198.19.x）、
 * fdfe:dcba:9876::/64（mihomo 默认 v6 段）、fc00::/18。只解析字面量。
 */
private fun isFakeIp(ip: String): Boolean {
    val a = ip.trim().trim('[', ']')
    if (!a.contains(':')) {
        val parts = a.split('.')
        if (parts.size != 4) return false
        val o = parts.map { it.toIntOrNull() ?: return false }
        return o[0] == 198 && (o[1] == 18 || o[1] == 19)
    }
    val bytes = runCatching { InetAddress.getByName(a).address }.getOrNull() ?: return false
    if (bytes.size != 16) return false
    val u = { i: Int -> bytes[i].toInt() and 0xFF }
    if (u(0) == 0xFC && (u(1) and 0xC0) == 0) return true
    return u(0) == 0xFD && u(1) == 0xFE && u(2) == 0xDC && u(3) == 0xBA &&
        u(4) == 0x98 && u(5) == 0x76 && u(6) == 0 && u(7) == 0
}

private fun fakeIpVerdict(r: DnsResult): String {
    val fake = r.systemIps.filter { isFakeIp(it) }
    if (fake.isNotEmpty()) {
        return "系统解析里有 Fake-IP（${fake.joinToString("、")}，198.18.0.0/15、fdfe:dcba:9876::/64 或 fc00::/18）：这是 mihomo 的 Fake-IP 映射，不是真实 IP，属正常；要真 IP 看 DoH 对照。"
    }
    // 对照没做成时不给确定结论（TB-A4）
    if (r.dohIps.isEmpty()) {
        return if (r.dohError.isNotBlank()) {
            "DoH 对照失败（${r.dohError}），对照没做成，无法判断系统结果是否被劫持，不下结论。"
        } else {
            "DoH 无 A/AAAA 结果，对照不完整，无法判断是否被劫持，不下结论。"
        }
    }
    if (r.systemIps.isEmpty()) {
        return "系统解析失败/无结果而 DoH 有结果：这是系统解析没通，不能据此判劫持，先看网络与 DNS 设置。"
    }
    if (r.dohError.isNotBlank()) {
        return "DoH 部分查询失败（${r.dohError}），对照不完整，无法确认两边是否一致，不下结论。"
    }
    return if (r.systemIps.toSet() != r.dohIps.toSet()) {
        "系统与 DoH 结果不一致，可能是本地缓存、上游劫持、CDN 就近调度或分流走了不同出口；点「清缓存」重载后再查一次。"
    } else {
        "系统与 DoH 结果一致，都是真实 IP，未见 Fake-IP 映射。"
    }
}

private fun copyText(r: DnsResult): String =
    "${r.domain}\n系统解析：${r.systemIps.joinToString(", ").ifBlank { r.systemError.ifBlank { "无结果" } }}（${r.systemMs}ms）\nDoH 对照：${r.dohIps.joinToString(", ").ifBlank { r.dohError.ifBlank { "无结果" } }}（${r.dohMs}ms）"

private fun lookupDomain(domain: String): DnsResult {
    val sysStart = System.currentTimeMillis()
    var sysIps: List<String> = emptyList()
    var sysError = ""
    try {
        sysIps = resolveWithTimeout(domain, 5_000)
            .map { it.hostAddress ?: "" }.filter { it.isNotBlank() }.distinct()
    } catch (e: Exception) {
        sysError = e.message ?: "解析失败"
    }
    val sysMs = System.currentTimeMillis() - sysStart

    val dohStart = System.currentTimeMillis()
    val dohIps = ArrayList<String>()
    val dohErrors = ArrayList<String>()
    for (type in listOf("A", "AAAA")) {
        try {
            dohIps += dohQuery(domain, type)
        } catch (e: Exception) {
            dohErrors += "$type：${e.message ?: "DoH 查询失败"}"
        }
    }
    val dohMs = System.currentTimeMillis() - dohStart
    return DnsResult(
        domain, sysIps, sysMs, sysError,
        dohIps.distinct(), dohMs, dohErrors.joinToString("；"),
    )
}

/** getAllByName 无原生超时，丢到守护线程池里限时等（TB-E2）。 */
private fun resolveWithTimeout(host: String, timeoutMs: Long): Array<InetAddress> {
    val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "dns-tools").apply { isDaemon = true } }
    try {
        return exec.submit<Array<InetAddress>> { InetAddress.getAllByName(host) }
            .get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: TimeoutException) {
        throw IllegalStateException("系统解析超时（>${timeoutMs}ms）")
    } finally {
        exec.shutdownNow()
    }
}

/**
 * DoH 查询：非 200 抛错；看 Status（3=NXDOMAIN、2=SERVFAIL 等）；
 * 只收与请求 type 对应的 A(1)/AAAA(28) 记录，CNAME(5) 不当 IP（TB-A5）。
 */
private fun dohQuery(domain: String, type: String): List<String> {
    val encoded = URLEncoder.encode(domain, "UTF-8")
    val url = URL("https://dns.google/resolve?name=$encoded&type=$type")
    val conn = url.openConnection() as javax.net.ssl.HttpsURLConnection
    conn.connectTimeout = 8000
    conn.readTimeout = 8000
    conn.setRequestProperty("Accept", "application/json")
    try {
        val code = conn.responseCode
        if (code != 200) throw IllegalStateException("DoH HTTP $code")
        val body = readLimited(conn.inputStream, 64 * 1024)
        val json = JSONObject(body)
        when (val status = json.optInt("Status", -1)) {
            0 -> Unit
            3 -> throw IllegalStateException("NXDOMAIN（域名不存在）")
            2 -> throw IllegalStateException("SERVFAIL（上游解析失败）")
            -1 -> throw IllegalStateException("DoH 响应缺 Status 字段")
            else -> throw IllegalStateException("DoH Status=$status")
        }
        val wantType = if (type == "AAAA") 28 else 1
        val answers = json.optJSONArray("Answer") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until answers.length()) {
            val ans = answers.optJSONObject(i) ?: continue
            if (ans.optInt("type", -1) != wantType) continue
            val data = ans.optString("data", "").trim().trimEnd('.')
            if (isIpOfFamily(data, type)) out += data
        }
        return out.distinct()
    } finally {
        conn.disconnect()
    }
}

private fun isIpOfFamily(s: String, type: String): Boolean {
    return if (type == "AAAA") {
        s.contains(':') && runCatching { InetAddress.getByName(s) is Inet6Address }.getOrDefault(false)
    } else {
        val parts = s.split('.')
        parts.size == 4 && parts.all { p ->
            p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: 999) in 0..255
        }
    }
}

private fun readLimited(input: java.io.InputStream, maxBytes: Int): String {
    val buf = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (buf.size() < maxBytes) {
        val n = input.read(chunk, 0, minOf(chunk.size, maxBytes - buf.size()))
        if (n < 0) break
        buf.write(chunk, 0, n)
    }
    return buf.toString(Charsets.UTF_8.name())
}
