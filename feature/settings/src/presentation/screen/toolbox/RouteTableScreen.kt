package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 路由表查看（工具箱第 5 项）。
 * 读 /proc/net/route 与 /proc/net/ipv6_route 的真实内核路由（不是配置里写的），
 * 标出默认路由走哪个网卡、TUN 在不在表里；再列 DNS 服务器（区分 VPN/TUN
 * 下发与物理网络，TB-S5），并拿 www.google.com 的系统解析与 DoH 对照，
 * 判断 DNS 是否被劫持。读文件与查网络都在后台线程（TB-E7）。
 */
@Composable
fun RouteTableScreen(navigator: Navigator) {
    val spacing = AppTheme.spacing
    val scrollBehavior = MiuixScrollBehavior()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var v4 by remember { mutableStateOf<RoutesResult>(RoutesResult(emptyList(), null)) }
    var v6 by remember { mutableStateOf<RoutesResult>(RoutesResult(emptyList(), null)) }
    var dnsLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var verdict by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }

    fun load() {
        if (loading) return
        loading = true
        scope.launch {
            try {
                val (r4, r6, dns) = withContext(Dispatchers.IO) {
                    Triple(readV4Routes(), readV6Routes(), readDnsLines(context))
                }
                v4 = r4
                v6 = r6
                dnsLines = dns
                loaded = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                verdict = "读取路由表失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                loading = false
            }
        }
    }

    fun checkHijack() {
        if (checking) return
        checking = true
        verdict = ""
        scope.launch {
            try {
                verdict = withContext(Dispatchers.IO) { hijackVerdict() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                verdict = "检查失败：${e.message ?: e.javaClass.simpleName}，判不了"
            } finally {
                checking = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "路由表查看",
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
                    text = "内核里实际装的路由，不是配置里写的。默认路由走 tun 说明流量进了代理；走 wlan/rmnet 说明有直连或漏网。DNS 劫持拿系统解析和 DoH 对照来判；对照失败时不下结论。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Button(colors = ButtonDefaults.buttonColorsPrimary(), onClick = { load() }) {
                            Text(
                                text = when {
                                    loading -> "读取中…"
                                    loaded -> "刷新路由表"
                                    else -> "读取路由表"
                                },
                                color = MiuixTheme.colorScheme.onPrimary,
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(onClick = { if (!checking) checkHijack() }) {
                            Text(text = if (checking) "检查中…" else "检查 DNS 劫持", color = MiuixTheme.colorScheme.onSurface)
                        }
                        if (verdict.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(text = verdict)
                        }
                    }
                }
            }
            if (loaded) {
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "DNS 服务器")
                            Spacer(modifier = Modifier.height(8.dp))
                            if (dnsLines.isEmpty()) {
                                Text(text = "读不到 DNS 服务器信息")
                            } else {
                                dnsLines.forEach { Text(text = it) }
                            }
                        }
                    }
                }
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "IPv4 路由（${v4.rows.size} 条）")
                            Spacer(modifier = Modifier.height(8.dp))
                            when {
                                v4.error != null -> Text(text = "读取失败：${v4.error}（与「无路由」不同）")
                                v4.rows.isEmpty() -> Text(text = "已读到 /proc/net/route，但没有 IPv4 路由条目")
                                else -> v4.rows.forEach { r ->
                                    Text(text = "${if (r.isDefault) "★ 默认 " else ""}${r.iface}  ${r.dest}  via ${r.gateway}  metric ${r.metric?.toString() ?: "未知"}")
                                }
                            }
                        }
                    }
                }
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "IPv6 路由（共 ${v6.rows.size} 条）")
                            Spacer(modifier = Modifier.height(8.dp))
                            when {
                                v6.error != null -> Text(text = "读取失败：${v6.error}（与「无路由」不同）")
                                v6.rows.isEmpty() -> Text(text = "已读到 /proc/net/ipv6_route，但没有 IPv6 路由条目")
                                else -> {
                                    v6.rows.take(30).forEach { r ->
                                        Text(text = "${if (r.isDefault) "★ 默认 " else ""}${r.iface}  ${r.dest}  via ${r.gateway}  metric ${r.metric?.toString() ?: "未知"}")
                                    }
                                    if (v6.rows.size > 30) {
                                        Text(text = "仅显示前 30 条，共 ${v6.rows.size} 条，其余已截断未展示")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

data class RouteRow(
    val iface: String,
    val dest: String,
    val gateway: String,
    /** 解析失败为 null，展示「未知」，不假报 0（TB-A16）。 */
    val metric: Int?,
    val isDefault: Boolean,
)

/** rows 与 error 分开：读失败 ≠ 无路由（TB-A16）。 */
private data class RoutesResult(val rows: List<RouteRow>, val error: String?)

private fun parseHexLeIp(hex: String): String {
    // /proc/net/route 的地址是小端序十六进制：0101A8C0 -> 192.168.1.1
    val bytes = runCatching {
        ByteArray(4) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }.getOrNull() ?: return hex
    return InetAddress.getByAddress(bytes.reversedArray()).hostAddress ?: hex
}

/** 掩码（小端十六进制）转前缀长；非连续掩码返回 null。 */
private fun maskPrefixLen(maskHex: String): Int? {
    val bytes = runCatching {
        ByteArray(4) { i -> maskHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }.getOrNull() ?: return null
    val mask = bytes.reversedArray().fold(0L) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF).toLong() }
    val bits = java.lang.Long.bitCount(mask)
    val expected = if (bits == 0) 0L else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
    return if (mask == expected) bits else null
}

private fun readV4Routes(): RoutesResult {
    return try {
        val rows = File("/proc/net/route").readLines().drop(1).mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 8) return@mapNotNull null
            val destHex = parts[1]
            val gwHex = parts[2]
            val metric = parts[6].toIntOrNull()
            val destIp = parseHexLeIp(destHex)
            val prefix = maskPrefixLen(parts[7])
            // 默认路由须 dest 与掩码同为 0（0.0.0.0/0），只看 dest 会误标（TB-A16）
            val isDefault = destHex == "00000000" && prefix == 0
            val destText = if (prefix != null) "$destIp/$prefix" else "$destIp（掩码 ${parseHexLeIp(parts[7])}，非标准掩码）"
            RouteRow(
                iface = parts[0],
                dest = destText,
                gateway = if (gwHex == "00000000") "-" else parseHexLeIp(gwHex),
                metric = metric,
                isDefault = isDefault,
            )
        }
        RoutesResult(rows, null)
    } catch (e: Exception) {
        RoutesResult(emptyList(), "/proc/net/route ${e.message ?: "不可读"}")
    }
}

private fun readV6Routes(): RoutesResult {
    return try {
        val rows = File("/proc/net/ipv6_route").readLines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 10) return@mapNotNull null
            val destHex = parts[0]
            val prefix = parts[1].toIntOrNull(16)?.takeIf { it in 0..128 }
            val nextHex = parts[4]
            val metric = parts[5].toIntOrNull(16)
            val iface = parts[9]
            val destBytes = runCatching {
                ByteArray(16) { i -> destHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }.getOrNull() ?: return@mapNotNull null
            val destIp = InetAddress.getByAddress(destBytes).hostAddress ?: destHex
            val nextBytes = runCatching {
                ByteArray(16) { i -> nextHex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }.getOrNull()
            val nextIp = nextBytes?.let { InetAddress.getByAddress(it).hostAddress } ?: "-"
            val isDefault = destHex.all { it == '0' } && prefix == 0
            RouteRow(
                iface = iface,
                dest = if (prefix != null) "$destIp/$prefix" else "$destIp（前缀长解析失败）",
                gateway = nextIp,
                metric = metric,
                isDefault = isDefault,
            )
        }
        RoutesResult(rows, null)
    } catch (e: Exception) {
        RoutesResult(emptyList(), "/proc/net/ipv6_route ${e.message ?: "不可读"}")
    }
}

/**
 * DNS 服务器分开标（TB-S5）：活动网络是 VPN 时，其 LinkProperties 里的是
 * TUN 下发 DNS，不是物理 DNS；另找一个非 VPN 物理网络对照展示。
 */
private fun readDnsLines(context: Context): List<String> {
    return runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val lines = ArrayList<String>()
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        val activeIsVpn = activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        val activeDns = active?.let { cm.getLinkProperties(it)?.dnsServers }
            ?.map { it.hostAddress ?: it.toString() }?.distinct().orEmpty()
        lines += if (activeIsVpn) {
            "当前活动网络（VPN/TUN 下发，非物理 DNS）：${activeDns.joinToString("、").ifBlank { "读不到" }}"
        } else {
            "当前活动网络（物理网络）：${activeDns.joinToString("、").ifBlank { "读不到" }}"
        }
        if (activeIsVpn) {
            val physical = cm.allNetworks.firstOrNull { net ->
                net != active &&
                    cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == false
            }
            val physicalDns = physical?.let { cm.getLinkProperties(it)?.dnsServers }
                ?.map { it.hostAddress ?: it.toString() }?.distinct().orEmpty()
            lines += "物理网络 DNS（对照）：${physicalDns.joinToString("、").ifBlank { "读不到（可能无非 VPN 网络或系统未下发）" }}"
        }
        lines
    }.getOrDefault(listOf("读取 DNS 服务器失败"))
}

/**
 * Fake-IP 已知段（TB-A6）：198.18.0.0/15（含 198.19.x）、
 * fdfe:dcba:9876::/64、fc00::/18。只解析字面量。
 */
private fun isFakeIp(addr: String): Boolean {
    val a = addr.trim().trim('[', ']')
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

/** getAllByName 无原生超时，丢到守护线程池里限时等（TB-E2）。 */
private fun resolveWithTimeout(host: String, timeoutMs: Long): Array<InetAddress> {
    val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "route-dns").apply { isDaemon = true } }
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

private fun hijackVerdict(): String {
    val domain = "www.google.com"
    val system = runCatching {
        resolveWithTimeout(domain, 5_000).map { it.hostAddress ?: "?" }
    }.getOrElse { return "系统解析失败（${it.message}），判不了（先看网络通不通；系统没通不能判劫持）" }
    if (system.isEmpty()) return "系统解析无结果，判不了（先看网络通不通）"
    if (system.any { isFakeIp(it) }) {
        return "系统解析出 Fake-IP（${system.joinToString("、")}，198.18.0.0/15、fdfe:dcba:9876::/64 或 fc00::/18）：代理接管了 DNS，不是运营商劫持"
    }
    val doh = runCatching { dohLookup(domain) }
        .getOrElse { return "系统解析：${system.joinToString("、")}；DoH 对照失败（${it.message}），对照没做成，判不了，不下结论" }
    if (doh.isEmpty()) return "系统解析：${system.joinToString("、")}；DoH 无 A 记录，对照不完整，判不了"
    val systemV4 = system.filter { !it.contains(':') }
    if (systemV4.isEmpty()) return "系统只解析出 IPv6（${system.joinToString("、")}），DoH 对照的是 A 记录，口径不同，判不了"
    val overlap = systemV4.intersect(doh.toSet())
    return if (overlap.isNotEmpty()) {
        "未见劫持：系统 ${system.joinToString("、")} 与 DoH 有交集 ${overlap.joinToString("、")}"
    } else {
        "⚠️ 疑似劫持或上游/CDN 差异：系统 ${system.joinToString("、")}，DoH ${doh.joinToString("、")}，完全没交集"
    }
}

/**
 * DoH A 记录查询（TB-A5）：非 200 抛错、看 Status、只收 type=1 的 A 记录，
 * CNAME 不当 IP。
 */
private fun dohLookup(domain: String): List<String> {
    val encoded = URLEncoder.encode(domain, "UTF-8")
    val url = URL("https://dns.google/resolve?name=$encoded&type=A")
    val conn = url.openConnection() as HttpsURLConnection
    conn.connectTimeout = 8_000
    conn.readTimeout = 8_000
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
        val answers = json.optJSONArray("Answer") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until answers.length()) {
            val ans = answers.optJSONObject(i) ?: continue
            if (ans.optInt("type", -1) != 1) continue
            val data = ans.optString("data", "").trim().trimEnd('.')
            val parts = data.split('.')
            if (parts.size == 4 && parts.all { p ->
                    p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: 999) in 0..255
                }
            ) {
                out += data
            }
        }
        return out.distinct()
    } finally {
        conn.disconnect()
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
