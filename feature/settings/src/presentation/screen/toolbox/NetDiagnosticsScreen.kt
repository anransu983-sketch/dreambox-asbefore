package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.suanran.dreambox.presentation.navigation.Route
import com.suanran.dreambox.presentation.theme.AppTheme
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 网络诊断包（工具箱第 4 项）。
 * 一键跑 DNS 系统解析、TCP 建连、TLS 握手、HTTPS 首字节、出口 IP、
 * 出口信息（ASN/运营商）、直连 generate_204、IPv6、STUN 映射 + NAT 类型
 * 比对、规则命中。结果可复制；跑完记一条诊断事件。
 * 规则命中读本地 mihomo external-controller（127.0.0.1:9090）：本配置没开时
 * 该项报未核，不硬编一个答案。NAT 类型只做单点映射比对，完整分类要双 STUN
 * 探测，本版结论一律标推测。
 * 下载/上传带宽两行（1.255）只显示上次吞吐测速结果（SpeedTestStore），
 * 本页不自动跑测速防烧流量，点击进吞吐量测速页。
 */
@Composable
fun NetDiagnosticsScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf("www.google.com") }
    var running by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<String>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var lastSpeed by remember { mutableStateOf<SpeedTestLast?>(null) }

    LaunchedEffect(Unit) {
        lastSpeed = withContext(Dispatchers.IO) { SpeedTestStore.load(context.filesDir) }
    }

    fun runAll() {
        val domain = target.trim().removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (domain.isBlank() || !domain.contains('.')) {
            message = "先填一个域名，如 www.google.com"
            return
        }
        running = true
        results = emptyList()
        message = ""
        scope.launch {
            val out = withContext(Dispatchers.IO) { diagnose(domain) }
            results = out
            running = false
            withContext(Dispatchers.IO) {
                ToolboxEvents.record(
                    context,
                    "diagnostics",
                    "网络诊断",
                    "$domain：${out.count { it.startsWith("✅") }} 通过 / ${out.size} 项",
                )
            }
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "网络诊断包",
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
                    text = "一次跑完 DNS、TCP、TLS、首字节、出口 IP 与 ASN、直连 generate_204、IPv6、STUN 与 NAT 类型、规则命中；代理开着时，结果走的就是当前出口。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { navigator.push(Route.ToolboxIperf) }
                            .padding(horizontal = spacing.space16, vertical = spacing.space14),
                    ) {
                        val last = lastSpeed
                        val whenText = if (last == null) {
                            "未测试，点这里去测"
                        } else {
                            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)
                            "上次 ${fmt.format(Date(last.timeMillis))} · ${last.policyLabel}，点这里重测"
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(text = "下载带宽", modifier = Modifier.weight(1f))
                            Text(text = last?.downText ?: "未测试")
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(text = "上传带宽", modifier = Modifier.weight(1f))
                            Text(text = last?.upText ?: "未测试")
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = whenText,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        TextField(
                            value = target,
                            onValueChange = { target = it },
                            label = "目标域名",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Button(colors = ButtonDefaults.buttonColorsPrimary(), onClick = { if (!running) runAll() }) {
                                Text(text = if (running) "诊断中…" else "开始诊断", color = MiuixTheme.colorScheme.onPrimary)
                            }
                            Button(
                                onClick = {
                                    if (results.isNotEmpty()) {
                                        clipboard.setText(AnnotatedString(results.joinToString("\n")))
                                        message = "已复制结果"
                                    }
                                },
                            ) {
                                Text(text = "复制结果", color = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                        if (message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(text = message)
                        }
                    }
                }
            }
            results.forEach { line ->
                item {
                    BocchiCard {
                        Text(
                            text = line,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
        }
    }
}

private fun isFakeIp(addr: String): Boolean {
    if (addr.startsWith("198.18.")) return true
    val bytes = runCatching { InetAddress.getByName(addr).address }.getOrNull() ?: return false
    return bytes.size == 16 && bytes[0] == 0xFC.toByte() && (bytes[1].toInt() and 0xC0) == 0
}

private fun diagnose(domain: String): List<String> {
    val out = ArrayList<String>()
    var addrs: Array<InetAddress> = emptyArray()
    // 1. DNS 系统解析
    runCatching {
        val start = System.nanoTime()
        addrs = InetAddress.getAllByName(domain)
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val list = addrs.map { it.hostAddress ?: "?" }
        val fake = list.any { isFakeIp(it) }
        out.add("✅ DNS 系统解析：${list.joinToString("、")}（${ms}ms）" + if (fake) "——含 Fake-IP，不是真实 IP" else "")
    }.onFailure { out.add("❌ DNS 系统解析失败：${it.message}") }
    val first = addrs.firstOrNull()
    // 2. TCP 建连 + 3. TLS 握手
    if (first != null) {
        runCatching {
            val start = System.nanoTime()
            Socket().use { s ->
                s.connect(InetSocketAddress(first, 443), 3_000)
            }
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            out.add("✅ TCP 建连 ${first.hostAddress}:443：${ms}ms")
        }.onFailure { out.add("❌ TCP 建连失败：${it.message}") }
        runCatching {
            val start = System.nanoTime()
            val factory = SSLSocketFactory.getDefault()
            // 必须按域名建连（带 SNI）：按 Fake-IP 裸连时服务端不给正确证书链，
            // 验签报 Trust anchor not found——1.252 真机实测的教训。
            val socket = factory.createSocket(domain, 443) as SSLSocket
            socket.soTimeout = 5_000
            socket.startHandshake()
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            val session = socket.session
            val cert = (session.peerCertificates.firstOrNull() as? X509Certificate)
            val certInfo = if (cert != null) {
                val days = TimeUnit.MILLISECONDS.toDays(cert.notAfter.time - System.currentTimeMillis())
                "，证书 ${cert.subjectX500Principal.name.take(48)}，剩余 $days 天"
            } else ""
            val cipher = session.cipherSuite
            socket.close()
            out.add("✅ TLS 握手：${ms}ms，$cipher$certInfo")
        }.onFailure { out.add("❌ TLS 握手失败：${it.message}") }
    } else {
        out.add("➖ TCP/TLS：DNS 未解析，跳过")
    }
    // 4. HTTPS 首字节
    runCatching {
        val start = System.nanoTime()
        val conn = URL("https://$domain/").openConnection() as HttpsURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.setRequestProperty("User-Agent", "DreamBox-NetDiag")
        conn.connect()
        val code = conn.responseCode
        val ttfb = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        var bytes = 0
        conn.inputStream.use { input ->
            val buf = ByteArray(1024)
            var total = 0
            var n = input.read(buf)
            while (n > 0 && total < 4096) {
                total += n
                if (total >= 4096) break
                n = input.read(buf)
            }
            bytes = total
        }
        val totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        conn.disconnect()
        out.add("✅ HTTPS 首字节：HTTP $code，首字节 ${ttfb}ms，全程 ${totalMs}ms（读了 ${bytes}B）")
    }.onFailure { out.add("❌ HTTPS 首字节失败：${it.message}") }
    // 5. 出口 IP + ASN/运营商（1.254：Surge 首页“外部 IP + ASN + NAT 类型”卡的借鉴）
    var publicIp: String? = null
    runCatching {
        val conn = URL("https://api.ipify.org").openConnection() as HttpsURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        val ip = conn.inputStream.bufferedReader().readText().trim()
        conn.disconnect()
        publicIp = ip
        out.add("✅ 出口 IP：$ip（经当前代理出口看到的地址）")
    }.onFailure { out.add("❌ 出口 IP 查询失败：${it.message}") }
    runCatching {
        val conn = URL("https://ip-api.com/json/?fields=status,query,country,isp,org,as").openConnection() as HttpsURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        val text = conn.inputStream.bufferedReader().readText()
        conn.disconnect()
        val json = JSONObject(text)
        if (json.optString("status") == "success") {
            val ip = json.optString("query", "")
            val country = json.optString("country", "")
            val isp = json.optString("isp", "")
            val org = json.optString("org", "")
            val asn = json.optString("as", "")
            out.add("✅ 出口信息：$ip · $country · $isp" + if (org.isNotBlank() && org != isp) "（$org）" else "" + if (asn.isNotBlank()) " · $asn" else "")
        } else {
            out.add("➖ 出口信息未核：ip-api 未返回成功结果（出口 IP 本身已出）")
        }
    }.onFailure { out.add("➖ 出口信息未核：ip-api 查询失败（${it.message}），出口 IP 本身已出") }
    // 5b. 直连 generate_204（Surge 网络诊断同款探测：204 才算直连通）
    runCatching {
        val start = System.nanoTime()
        val conn = URL("https://www.gstatic.com/generate_204").openConnection() as HttpsURLConnection
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.connect()
        val code = conn.responseCode
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        conn.disconnect()
        if (code == 204) {
            out.add("✅ 直连 generate_204：HTTP 204，${ms}ms")
        } else {
            out.add("⚠️ 直连 generate_204：HTTP $code（${ms}ms），不是 204——直连探测失败，不代表节点炸了")
        }
    }.onFailure { out.add("❌ 直连 generate_204 失败：${it.message}（直连探测失败，不代表节点炸了）") }
    // 6. IPv6
    runCatching {
        val v6 = java.net.NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.inetAddresses.asSequence() }
            .filter { it is Inet6Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .map { it.hostAddress ?: "?" }
            .toList()
        val local = if (v6.isEmpty()) "本机无全局 IPv6 地址" else "本机 IPv6：${v6.joinToString("、")}"
        val reachable = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(InetAddress.getByName("2606:4700:4700::1111"), 80), 3_000)
            }
            true
        }.getOrDefault(false)
        out.add(if (reachable) "✅ IPv6：$local；到 2606:4700:4700::1111:80 可达" else "⚠️ IPv6：$local；到 2606:4700:4700::1111:80 不可达")
    }.onFailure { out.add("❌ IPv6 检查失败：${it.message}") }
    // 7. STUN + NAT 类型判断（1.254）
    // 只做单点映射比对：映射 IP/端口 vs 出口 IP/本地端口。完整锥形/受限/对称
    // 分类要双 STUN 探测，本版不编一个确定的类型，只给比对结论并标推测。
    runCatching {
        val result = stunBinding("stun.l.google.com", 19302)
        if (result == null) {
            out.add("❌ STUN 无响应（stun.l.google.com:19302 超时）")
        } else {
            val mapped = "${result.mappedIp}:${result.mappedPort}"
            val nat = when {
                publicIp == null -> "NAT 类型未核（出口 IP 没查到，比对不了）"
                result.mappedIp == publicIp && result.mappedPort == result.localPort ->
                    "NAT：映射与出口一致且端口保留——无 NAT 或全锥形（推测）"
                result.mappedIp == publicIp ->
                    "NAT：映射 IP 与出口一致、端口被改写——对称型可能（推测，需双 STUN 探测确认）"
                else ->
                    "NAT：映射地址与出口 IP 不一致——多层 NAT 或 STUN 与出口走的不同出口（推测）"
            }
            out.add("✅ STUN 映射：$mapped（本地端口 ${result.localPort}）；$nat")
        }
    }.onFailure { out.add("❌ STUN 失败：${it.message}") }
    // 8. 规则命中（本地 external-controller）
    runCatching {
        val versionConn = URL("http://127.0.0.1:9090/version").openConnection() as java.net.HttpURLConnection
        versionConn.connectTimeout = 1_500
        versionConn.readTimeout = 1_500
        val version = versionConn.inputStream.bufferedReader().readText().trim()
        versionConn.disconnect()
        val rulesConn = URL("http://127.0.0.1:9090/rules").openConnection() as java.net.HttpURLConnection
        rulesConn.connectTimeout = 2_000
        rulesConn.readTimeout = 2_000
        val rulesJson = rulesConn.inputStream.bufferedReader().readText()
        rulesConn.disconnect()
        val ruleCount = runCatching { JSONObject(rulesJson).optJSONArray("rules")?.length() ?: 0 }.getOrDefault(0)
        val chains = runCatching {
            val c = URL("http://127.0.0.1:9090/connections").openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 2_000
            c.readTimeout = 2_000
            val text = c.inputStream.bufferedReader().readText()
            c.disconnect()
            val arr = JSONObject(text).optJSONArray("connections") ?: JSONArray()
            buildList {
                for (i in 0 until minOf(arr.length(), 5)) {
                    val o = arr.getJSONObject(i)
                    val chainsArr = o.optJSONArray("chains")
                    val rule = o.optString("rule", "")
                    val chain = (0 until (chainsArr?.length() ?: 0)).joinToString(" → ") { chainsArr!!.getString(it) }
                    val meta = o.optJSONObject("metadata")
                    val host = meta?.optString("host", "")?.takeIf { it.isNotBlank() }
                        ?: meta?.optString("destinationIP", "")
                    add("$host $rule $chain".trim())
                }
            }
        }.getOrDefault(emptyList())
        val chainText = if (chains.isEmpty()) "当前无活跃连接" else chains.joinToString("；")
        out.add("✅ 规则命中：本地控制器可达（$version），规则 $ruleCount 条；$chainText")
    }.onFailure {
        out.add("➖ 规则命中未核：本地 external-controller（127.0.0.1:9090）不可达，本配置可能没开控制器")
    }
    return out
}

/** STUN 单点映射结果：映射出的公网 IP:端口 + 本地 UDP 端口（供 NAT 比对）。 */
private data class StunResult(val mappedIp: String, val mappedPort: Int, val localPort: Int)

/** 最小 STUN Binding 请求（RFC 5389），返回映射结果，超时返回 null。 */
private fun stunBinding(host: String, port: Int): StunResult? {
    val txId = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
    val req = ByteArrayOutputStream().apply {
        write(byteArrayOf(0x00, 0x01)) // Binding Request
        write(byteArrayOf(0x00, 0x00)) // 长度 0
        write(byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)) // Magic Cookie
        write(txId)
    }.toByteArray()
    DatagramSocket().use { socket ->
        socket.soTimeout = 3_000
        val addr = InetAddress.getByName(host)
        socket.send(DatagramPacket(req, req.size, addr, port))
        val buf = ByteArray(512)
        val packet = DatagramPacket(buf, buf.size)
        socket.receive(packet)
        val data = packet.data.copyOf(packet.length)
        if (data.size < 20 || data[0] != 0x01.toByte() || data[1] != 0x01.toByte()) return null
        var i = 20
        while (i + 4 <= data.size) {
            val type = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            val len = ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF)
            val value = data.copyOfRange(i + 4, minOf(i + 4 + len, data.size))
            if ((type == 0x0020 || type == 0x0001) && value.size >= 8) {
                val family = value[1].toInt()
                if (family != 0x01) return null
                val portRaw = ((value[2].toInt() and 0xFF) shl 8) or (value[3].toInt() and 0xFF)
                val mappedPort = if (type == 0x0020) portRaw xor 0x2112 else portRaw
                val ipBytes = if (type == 0x0020) {
                    byteArrayOf(
                        (value[4].toInt() xor 0x21).toByte(),
                        (value[5].toInt() xor 0x12).toByte(),
                        (value[6].toInt() xor 0xA4).toByte(),
                        (value[7].toInt() xor 0x42).toByte(),
                    )
                } else {
                    value.copyOfRange(4, 8)
                }
                val ip = InetAddress.getByAddress(ipBytes).hostAddress ?: return null
                return StunResult(ip, mappedPort, socket.localPort)
            }
            i += 4 + ((len + 3) / 4 * 4)
        }
        return null
    }
}
