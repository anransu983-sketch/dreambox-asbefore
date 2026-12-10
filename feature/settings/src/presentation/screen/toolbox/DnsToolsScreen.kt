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
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
 * - 系统解析：InetAddress.getAllByName，代理运行时走 TUN、由 mihomo 接管，
 *   看到 198.18.0.0/16（默认 Fake-IP 段）或 fc00::/18 即为 Fake-IP；
 * - DoH 对照：https://dns.google/resolve 查 A/AAAA，绕过本地 DNS，
 *   对照结果不同一般是本地缓存或上游劫持。
 * 清缓存：清掉本页结果，并请求代理重载（运行中才重载）——mihomo 的 DNS
 * 缓存与 Fake-IP 池在核心进程里，重载即重建；未运行则下次启动即是干净的。
 */
@Composable
fun DnsToolsScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val controller: NetworkSettingsControllerContract = koinInject()

    var domain by remember { mutableStateOf("") }
    var querying by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<DnsResult?>(null) }
    var message by remember { mutableStateOf("") }

    fun query() {
        val input = domain.trim().removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (input.isBlank() || input.contains(' ') || !input.contains('.')) {
            message = "先填一个域名，如 example.com"
            return
        }
        domain = input
        querying = true
        message = ""
        scope.launch {
            val r = withContext(Dispatchers.IO) { lookupDomain(input) }
            result = r
            querying = false
            withContext(Dispatchers.IO) {
                ToolboxEvents.record(
                    context, "diagnostics", "DNS 查询 $input",
                    "系统 ${r.systemIps.joinToString("、").ifBlank { "无结果" }}；DoH ${r.dohIps.joinToString("、").ifBlank { "无结果" }}",
                )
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
                    text = "系统解析走当前网络 DNS（代理运行时由 mihomo 接管）；DoH 对照走 dns.google。两边不一样，先看是不是缓存或上游问题。",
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
                            Button(onClick = { if (!querying) query() }, colors = ButtonDefaults.buttonColorsPrimary()) {
                                Text(text = if (querying) "查询中…" else "查询", color = MiuixTheme.colorScheme.onPrimary)
                            }
                            Button(onClick = {
                                scope.launch {
                                    result = null
                                    message = "已清本页结果；代理在运行时已请求重载以重建核心 DNS 缓存与 Fake-IP 池"
                                    withContext(Dispatchers.IO) {
                                        ToolboxEvents.record(context, "diagnostics", "清 DNS 缓存", "请求代理重载")
                                    }
                                    controller?.requestRestartIfRunning()
                                }
                            }) {
                                Text(text = "清缓存", color = MiuixTheme.colorScheme.onSurface)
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
            error.isNotBlank() -> "失败：$error"
            ips.isEmpty() -> "无结果（${ms}ms）"
            else -> ips.joinToString("\n") + "（${ms}ms）"
        },
        fontSize = 13.sp,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    )
}

private fun isFakeIp(ip: String): Boolean {
    if (ip.startsWith("198.18.")) return true
    return runCatching {
        val bytes = InetAddress.getByName(ip).address
        // fc00::/18：首字节 0xFC，且第二字节高 2 位为 00
        bytes.size == 16 && bytes[0] == 0xFC.toByte() && (bytes[1].toInt() and 0xC0) == 0
    }.getOrDefault(false)
}

private fun fakeIpVerdict(r: DnsResult): String {
    val all = r.systemIps + r.dohIps
    if (all.isEmpty()) return "两边都没解析出来，先看网络通不通。"
    val fake = all.filter { isFakeIp(it) }
    return if (fake.isNotEmpty()) {
        "系统解析里有 Fake-IP（${fake.joinToString("、")}，198.18.0.0/16 或 fc00::/18）：这是 mihomo 的 Fake-IP 映射，不是真实 IP，属正常；要真 IP 看 DoH 对照。"
    } else if (r.systemIps.toSet() != r.dohIps.toSet() && r.dohIps.isNotEmpty()) {
        "系统与 DoH 结果不一致，可能是本地缓存、上游劫持或分流走了不同出口；点「清缓存」重载后再查一次。"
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
        sysIps = InetAddress.getAllByName(domain).map { it.hostAddress ?: "" }.filter { it.isNotBlank() }.distinct()
    } catch (e: Exception) {
        sysError = e.message ?: "解析失败"
    }
    val sysMs = System.currentTimeMillis() - sysStart

    val dohStart = System.currentTimeMillis()
    var dohIps: List<String> = emptyList()
    var dohError = ""
    try {
        dohIps = (dohQuery(domain, "A") + dohQuery(domain, "AAAA")).distinct()
    } catch (e: Exception) {
        dohError = e.message ?: "DoH 查询失败"
    }
    val dohMs = System.currentTimeMillis() - dohStart
    return DnsResult(domain, sysIps, sysMs, sysError, dohIps, dohMs, dohError)
}

private fun dohQuery(domain: String, type: String): List<String> {
    val encoded = URLEncoder.encode(domain, "UTF-8")
    val url = URL("https://dns.google/resolve?name=$encoded&type=$type")
    val conn = url.openConnection() as javax.net.ssl.HttpsURLConnection
    conn.connectTimeout = 8000
    conn.readTimeout = 8000
    conn.setRequestProperty("Accept", "application/json")
    return try {
        if (conn.responseCode != 200) return emptyList()
        val body = conn.inputStream.bufferedReader().readText()
        Regex("\"data\"\\s*:\\s*\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList()
    } finally {
        conn.disconnect()
    }
}
