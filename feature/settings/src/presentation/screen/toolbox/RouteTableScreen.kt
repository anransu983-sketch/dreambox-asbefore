package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import android.content.Context
import android.net.ConnectivityManager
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
import java.io.File
import java.net.InetAddress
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
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 路由表查看（工具箱第 5 项）。
 * 读 /proc/net/route 与 /proc/net/ipv6_route 的真实内核路由（不是配置里写的），
 * 标出默认路由走哪个网卡、TUN 在不在表里；再列当前 DNS 服务器，并拿
 * www.google.com 的系统解析与 DoH 对照，判断 DNS 是否被劫持。
 */
@Composable
fun RouteTableScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var v4 by remember { mutableStateOf<List<RouteRow>>(emptyList()) }
    var v6 by remember { mutableStateOf<List<RouteRow>>(emptyList()) }
    var dnsServers by remember { mutableStateOf<List<String>>(emptyList()) }
    var verdict by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }

    fun load() {
        v4 = readV4Routes()
        v6 = readV6Routes()
        dnsServers = readDnsServers(context)
        loaded = true
    }

    fun checkHijack() {
        checking = true
        verdict = ""
        scope.launch {
            val v = withContext(Dispatchers.IO) { hijackVerdict() }
            verdict = v
            checking = false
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
                    text = "内核里实际装的路由，不是配置里写的。默认路由走 tun 说明流量进了代理；走 wlan/rmnet 说明有直连或漏网。DNS 劫持拿系统解析和 DoH 对照来判。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Button(onClick = { load() }, colors = ButtonDefaults.buttonColorsPrimary()) {
                            Text(text = if (loaded) "刷新路由表" else "读取路由表", color = MiuixTheme.colorScheme.onPrimary)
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
                            Text(text = "DNS 服务器：${dnsServers.joinToString("、").ifBlank { "读不到" }}")
                        }
                    }
                }
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "IPv4 路由（${v4.size} 条）")
                            Spacer(modifier = Modifier.height(8.dp))
                            v4.forEach { r ->
                                Text(text = "${if (r.isDefault) "★ 默认 " else ""}${r.iface}  ${r.dest}  via ${r.gateway}  metric ${r.metric}")
                            }
                            if (v4.isEmpty()) Text(text = "读不到 /proc/net/route")
                        }
                    }
                }
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "IPv6 路由（${v6.size} 条）")
                            Spacer(modifier = Modifier.height(8.dp))
                            v6.take(30).forEach { r ->
                                Text(text = "${if (r.isDefault) "★ 默认 " else ""}${r.iface}  ${r.dest}  via ${r.gateway}  metric ${r.metric}")
                            }
                            if (v6.isEmpty()) Text(text = "读不到 /proc/net/ipv6_route 或无 IPv6 路由")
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
    val metric: Int,
    val isDefault: Boolean,
)

private fun parseHexLeIp(hex: String): String {
    // /proc/net/route 的地址是小端序十六进制：0101A8C0 -> 192.168.1.1
    val bytes = runCatching {
        ByteArray(4) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }.getOrNull() ?: return hex
    return InetAddress.getByAddress(bytes.reversedArray()).hostAddress ?: hex
}

private fun readV4Routes(): List<RouteRow> {
    return runCatching {
        File("/proc/net/route").readLines().drop(1).mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 8) return@mapNotNull null
            val destHex = parts[1]
            val gwHex = parts[2]
            val metric = parts[6].toIntOrNull() ?: 0
            val destIp = parseHexLeIp(destHex)
            val maskIp = parseHexLeIp(parts[7])
            val isDefault = destHex == "00000000"
            val destText = if (isDefault) "0.0.0.0/0" else "$destIp/$maskIp"
            RouteRow(
                iface = parts[0],
                dest = destText,
                gateway = if (gwHex == "00000000") "-" else parseHexLeIp(gwHex),
                metric = metric,
                isDefault = isDefault,
            )
        }
    }.getOrDefault(emptyList())
}

private fun readV6Routes(): List<RouteRow> {
    return runCatching {
        File("/proc/net/ipv6_route").readLines().mapNotNull { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 10) return@mapNotNull null
            val destHex = parts[0]
            val prefix = parts[1].toIntOrNull(16) ?: 0
            val nextHex = parts[4]
            val metric = parts[5].toIntOrNull(16) ?: 0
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
                dest = "$destIp/$prefix",
                gateway = nextIp,
                metric = metric,
                isDefault = isDefault,
            )
        }
    }.getOrDefault(emptyList())
}

private fun readDnsServers(context: Context): List<String> {
    return runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val props = cm.getLinkProperties(cm.activeNetwork) ?: return emptyList()
        props.dnsServers.map { it.hostAddress ?: it.toString() }.distinct()
    }.getOrDefault(emptyList())
}

private fun hijackVerdict(): String {
    val domain = "www.google.com"
    val system = runCatching { InetAddress.getAllByName(domain).map { it.hostAddress ?: "?" } }.getOrNull()
    if (system.isNullOrEmpty()) return "系统解析失败，判不了（先看网络通不通）"
    val fake = system.any { it.startsWith("198.18.") }
    if (fake) return "系统解析出 Fake-IP（198.18.x）：代理接管了 DNS，不是运营商劫持"
    val doh = dohLookup(domain)
    if (doh.isEmpty()) return "系统解析：${system.joinToString("、")}；DoH 查不到，判不了"
    val overlap = system.intersect(doh.toSet())
    return if (overlap.isNotEmpty()) {
        "未见劫持：系统 ${system.joinToString("、")} 与 DoH 有交集 ${overlap.joinToString("、")}"
    } else {
        "⚠️ 疑似劫持或上游差异：系统 ${system.joinToString("、")}，DoH ${doh.joinToString("、")}，完全没交集"
    }
}

private fun dohLookup(domain: String): List<String> {
    return runCatching {
        val url = URL("https://dns.google/resolve?name=$domain&type=A")
        val conn = url.openConnection() as HttpsURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.setRequestProperty("Accept", "application/json")
        val text = conn.inputStream.bufferedReader().readText()
        conn.disconnect()
        val regex = Regex("\"data\"\\s*:\\s*\"([^\"]+)\"")
        regex.findAll(text).map { it.groupValues[1] }
            .filter { it.matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")) }
            .distinct().toList()
    }.getOrDefault(emptyList())
}
