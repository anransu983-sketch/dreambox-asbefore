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
import com.suanran.dreambox.presentation.component.dialog.AppDialog
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.navigation.Route
import com.suanran.dreambox.presentation.theme.AppTheme
import com.tencent.mmkv.MMKV
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * 出口信息（ASN/运营商）、generate_204、IPv6、STUN 映射 + NAT 类型
 * 比对、规则命中。结果可复制；跑完记一条诊断事件。
 *
 * 口径（TB-A2）：本页所有探测都走当前网络，未绑定物理网卡；TUN 开启时
 * TCP/TLS/HTTPS/generate_204/IPv6/STUN 都可能经代理，通了只证明当前
 * 出口通，不证明直连通，文案一律按此标注，不宣称「直连」。
 * 规则命中读本地 mihomo external-controller（127.0.0.1:9090）的 /rules，
 * 拿目标域名按顺序真匹配 DOMAIN/DOMAIN-SUFFIX/DOMAIN-KEYWORD/
 * DOMAIN-REGEX/MATCH；遇到本地判不了的规则类型（GEOIP、RULE-SET 等）
 * 或解析失败，明确报「无法判定」，不打 ✅、不假 0。控制器 secret 只读
 * MMKV 约定键（id=settings、key=localControllerSecret，多进程模式）——
 * 本模块不依赖 runtime:service，不能 import ExternalControllerOverride；
 * 这里只读不生成/不写入，非空时带 Authorization: Bearer，401 明示。
 * NAT 类型只做单点映射比对，完整分类要双 STUN 探测，结论标推测。
 * 下载/上传带宽两行只显示上次吞吐测速结果（SpeedTestStore）并标时间，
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
    var diagJob by remember { mutableStateOf<Job?>(null) }
    var showCopyConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        lastSpeed = withContext(Dispatchers.IO) { SpeedTestStore.load(context.filesDir) }
    }

    fun runAll() {
        val domain = target.trim().removePrefix("https://").removePrefix("http://").substringBefore('/')
        if (domain.isBlank() || !domain.contains('.')) {
            message = "先填一个域名，如 www.google.com"
            return
        }
        if (running) return
        running = true
        results = emptyList()
        message = ""
        diagJob = scope.launch {
            try {
                // 总超时 45 秒：diagnose 在每项之间查 deadline，单项各自有超时。
                val deadline = System.currentTimeMillis() + 45_000
                val out = withContext(Dispatchers.IO) { diagnose(domain, deadline) }
                results = out
                withContext(Dispatchers.IO) {
                    ToolboxEvents.record(
                        context,
                        "diagnostics",
                        "网络诊断",
                        "$domain：${out.count { it.startsWith("✅") }} 通过 / ${out.size} 项",
                    )
                }
            } catch (e: CancellationException) {
                message = "诊断已取消（正在阻塞的单项探测会在其自身超时后结束，结果已丢弃）"
                throw e
            } catch (e: Exception) {
                message = "诊断失败：${e.message ?: e.javaClass.simpleName}"
            } finally {
                running = false
                diagJob = null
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
                    text = "一次跑完 DNS、TCP、TLS、首字节、出口 IP 与 ASN、generate_204、IPv6、STUN 与 NAT 类型、规则命中。所有探测走当前网络、未绑物理网卡：TUN 开启时可能经代理，通了只证明当前出口通，不证明直连通。",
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
                            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                            val ageMs = System.currentTimeMillis() - last.timeMillis
                            val age = when {
                                ageMs < 0 -> "时间在未来，数据不可信"
                                ageMs < 3_600_000 -> "旧数据（${ageMs / 60_000} 分钟前测的，非实时）"
                                ageMs < 86_400_000 -> "旧数据（${ageMs / 3_600_000} 小时前测的，非实时）"
                                else -> "旧数据（${ageMs / 86_400_000} 天前测的，非实时）"
                            }
                            "上次 ${fmt.format(Date(last.timeMillis))} · ${last.policyLabel} · $age，点这里重测"
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(text = "下载带宽（上次测速）", modifier = Modifier.weight(1f))
                            Text(text = last?.downText ?: "未测试")
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(text = "上传带宽（上次测速）", modifier = Modifier.weight(1f))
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
                            if (running) {
                                Button(onClick = { diagJob?.cancel() }) {
                                    Text(text = "取消", color = MiuixTheme.colorScheme.onSurface)
                                }
                            }
                            Button(
                                onClick = { if (results.isNotEmpty()) showCopyConfirm = true },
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
        // TB-C6：结果含出口 IP、本机 IPv6、连接 host，复制前提醒并提供脱敏版。
        AppDialog(
            show = showCopyConfirm,
            title = "复制诊断结果？",
            onDismissRequest = { showCopyConfirm = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "结果里含出口 IP、本机 IPv6、正在连接的域名等信息。发给别人求助建议用脱敏版（IP 打码）；原样复制只适合自己留存。",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        showCopyConfirm = false
                        clipboard.setText(AnnotatedString(redactForCopy(results.joinToString("\n"))))
                        message = "已复制脱敏版结果（IP 已打码）"
                    },
                ) {
                    Text(text = "脱敏复制（推荐）", color = MiuixTheme.colorScheme.onPrimary)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        showCopyConfirm = false
                        clipboard.setText(AnnotatedString(results.joinToString("\n")))
                        message = "已原样复制（含出口 IP 等信息，注意不要外发）"
                    },
                ) {
                    Text(text = "原样复制", color = MiuixTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

/** 复制脱敏：IPv4 只留前两段、IPv6 只留首组，其余打码。 */
private fun redactForCopy(text: String): String {
    val v4 = Regex("""\b(\d{1,3})\.(\d{1,3})\.\d{1,3}\.\d{1,3}\b""")
        .replace(text) { "${it.groupValues[1]}.${it.groupValues[2]}.*.*" }
    return Regex("""\b(?:[0-9a-fA-F]{0,4}:){2,7}[0-9a-fA-F]{0,4}\b""")
        .replace(v4) { m ->
            val head = m.value.substringBefore(':')
            if (head.isEmpty()) "*::*" else "$head::*"
        }
}

/**
 * Fake-IP 已知段（TB-A6）：198.18.0.0/15（含 198.19.x）、
 * fdfe:dcba:9876::/64（mihomo 默认 v6 段）、fc00::/18。
 * 只解析字面量，不触发 DNS。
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
    if (u(0) == 0xFC && (u(1) and 0xC0) == 0) return true // fc00::/18
    // fdfe:dcba:9876::/64
    return u(0) == 0xFD && u(1) == 0xFE && u(2) == 0xDC && u(3) == 0xBA &&
        u(4) == 0x98 && u(5) == 0x76 && u(6) == 0 && u(7) == 0
}

private fun isIpLiteral(s: String): Boolean {
    val a = s.trim()
    if (a.contains(':')) {
        return runCatching { InetAddress.getByName(a) is Inet6Address }.getOrDefault(false)
    }
    val parts = a.split('.')
    return parts.size == 4 && parts.all { p ->
        p.isNotEmpty() && p.all { it.isDigit() } && (p.toIntOrNull() ?: 999) in 0..255
    }
}

/** getAllByName 无原生超时，丢到守护线程池里限时等（TB-E1）。 */
private fun resolveWithTimeout(host: String, timeoutMs: Long): Array<InetAddress> {
    val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "netdiag-dns").apply { isDaemon = true } }
    try {
        return exec.submit<Array<InetAddress>> { InetAddress.getAllByName(host) }
            .get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: TimeoutException) {
        throw IllegalStateException("DNS 解析超时（>${timeoutMs}ms）")
    } finally {
        exec.shutdownNow()
    }
}

/** 限长读响应体，防 readText 无上限（TB-E6）。 */
private fun readLimited(input: InputStream, maxBytes: Int): String {
    val buf = ByteArrayOutputStream()
    val chunk = ByteArray(8192)
    while (buf.size() < maxBytes) {
        val n = input.read(chunk, 0, minOf(chunk.size, maxBytes - buf.size()))
        if (n < 0) break
        buf.write(chunk, 0, n)
    }
    return buf.toString(Charsets.UTF_8.name())
}

private fun diagnose(domain: String, deadlineMs: Long): List<String> {
    val out = ArrayList<String>()
    fun timedOut(): Boolean {
        if (System.currentTimeMillis() > deadlineMs) {
            out.add("⚠️ 诊断总超时（45 秒），剩余项目未跑")
            return true
        }
        return false
    }
    var addrs: Array<InetAddress> = emptyArray()
    // 1. DNS 系统解析（限时）
    runCatching {
        val start = System.nanoTime()
        addrs = resolveWithTimeout(domain, 5_000)
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val list = addrs.map { it.hostAddress ?: "?" }
        val fake = list.any { isFakeIp(it) }
        out.add("✅ DNS 系统解析：${list.joinToString("、")}（${ms}ms）" + if (fake) "——含 Fake-IP，不是真实 IP" else "")
    }.onFailure { out.add("❌ DNS 系统解析失败：${it.message}") }
    if (timedOut()) return out
    val first = addrs.firstOrNull()
    // 2. TCP 建连 + 3. TLS 握手（经当前网络，TUN 开启时可能走代理）
    if (first != null) {
        runCatching {
            val start = System.nanoTime()
            Socket().use { s ->
                s.connect(InetSocketAddress(first, 443), 3_000)
            }
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            out.add("✅ TCP 建连 ${first.hostAddress}:443：${ms}ms（经当前网络，TUN 开启时可能走代理）")
        }.onFailure { out.add("❌ TCP 建连失败：${it.message}") }
        runCatching {
            val start = System.nanoTime()
            // 先裸 TCP 限时建连，再叠 SSLSocket 并显式带 SNI + 主机名校验
            // （TB-F1 endpoint identification；按 Fake-IP 连时 SNI 保证证书链正确）。
            val plain = Socket()
            var tls: SSLSocket? = null
            try {
                plain.connect(InetSocketAddress(first, 443), 5_000)
                plain.soTimeout = 5_000
                val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                tls = factory.createSocket(plain, domain, 443, true) as SSLSocket
                tls.soTimeout = 5_000
                tls.sslParameters = tls.sslParameters.apply {
                    serverNames = listOf(SNIHostName(domain))
                    endpointIdentificationAlgorithm = "HTTPS"
                }
                tls.startHandshake()
                val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                val session = tls.session
                val cert = (session.peerCertificates.firstOrNull() as? X509Certificate)
                val certInfo = if (cert != null) {
                    val days = TimeUnit.MILLISECONDS.toDays(cert.notAfter.time - System.currentTimeMillis())
                    "，证书 ${cert.subjectX500Principal.name.take(48)}，剩余 $days 天"
                } else ""
                out.add("✅ TLS 握手（已做主机名校验）：${ms}ms，${session.cipherSuite}$certInfo（经当前网络，TUN 开启时可能走代理）")
            } finally {
                runCatching { tls?.close() }
                runCatching { plain.close() }
            }
        }.onFailure { out.add("❌ TLS 握手失败（或主机名校验未通过）：${it.message}") }
    } else {
        out.add("➖ TCP/TLS：DNS 未解析，跳过")
    }
    if (timedOut()) return out
    // 4. HTTPS 首字节
    runCatching {
        val start = System.nanoTime()
        val conn = URL("https://$domain/").openConnection() as HttpsURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.setRequestProperty("User-Agent", "DreamBox-NetDiag")
            conn.connect()
            val code = conn.responseCode
            val ttfb = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            var bytes = 0
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            stream?.use { input ->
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
            out.add("✅ HTTPS 首字节：HTTP $code，首字节 ${ttfb}ms，全程 ${totalMs}ms（读了 ${bytes}B；经当前网络，TUN 开启时可能走代理）")
        } finally {
            conn.disconnect()
        }
    }.onFailure { out.add("❌ HTTPS 首字节失败：${it.message}") }
    if (timedOut()) return out
    // 5. 出口 IP + ASN/运营商：验状态码与 IP 格式，两源不一致明示（TB-A7）
    var publicIp: String? = null
    runCatching {
        val conn = URL("https://api.ipify.org").openConnection() as HttpsURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            val code = conn.responseCode
            val ip = readLimited(conn.inputStream, 256).trim()
            check(code == 200) { "HTTP $code" }
            check(isIpLiteral(ip)) { "返回内容不是 IP 地址：${ip.take(64)}" }
            publicIp = ip
            out.add("✅ 出口 IP：$ip（经当前网络/代理出口看到的地址）")
        } finally {
            conn.disconnect()
        }
    }.onFailure { out.add("❌ 出口 IP 查询失败：${it.message}") }
    runCatching {
        val conn = URL("https://ip-api.com/json/?fields=status,query,country,isp,org,as").openConnection() as HttpsURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            val code = conn.responseCode
            val text = readLimited(conn.inputStream, 16_384)
            check(code == 200) { "HTTP $code" }
            val json = JSONObject(text)
            if (json.optString("status") == "success") {
                val ip = json.optString("query", "")
                check(isIpLiteral(ip)) { "ip-api 返回的 query 不是 IP：${ip.take(64)}" }
                val country = json.optString("country", "")
                val isp = json.optString("isp", "")
                val org = json.optString("org", "")
                val asn = json.optString("as", "")
                val sb = StringBuilder("出口信息：$ip · $country · $isp")
                if (org.isNotBlank() && org != isp) sb.append("（$org）")
                if (asn.isNotBlank()) sb.append(" · $asn")
                if (publicIp != null && publicIp != ip) {
                    out.add("⚠️ $sb——与 ipify 出口 $publicIp 不一致，两源看到的出口不同（分流/多出口），NAT 比对以 ipify 为准仅供参考")
                } else {
                    out.add("✅ $sb")
                }
            } else {
                out.add("➖ 出口信息未核：ip-api 未返回成功结果（出口 IP 本身已出）")
            }
        } finally {
            conn.disconnect()
        }
    }.onFailure { out.add("➖ 出口信息未核：ip-api 查询失败（${it.message}），出口 IP 本身已出") }
    if (timedOut()) return out
    // 5b. generate_204：经当前网络，未绑物理网卡，TUN 开启时可能走代理，
    // 204 只证明当前出口通，不证明直连通（TB-A2）。
    runCatching {
        val start = System.nanoTime()
        val conn = URL("https://www.gstatic.com/generate_204").openConnection() as HttpsURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
            conn.connect()
            val code = conn.responseCode
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            if (code == 204) {
                out.add("✅ generate_204（经当前网络，未绑物理网卡，TUN 开启时可能走代理）：HTTP 204，${ms}ms——只证明当前出口通，不证明直连通")
            } else {
                out.add("⚠️ generate_204（经当前网络）：HTTP $code（${ms}ms），不是 204——当前出口探测异常，不代表节点炸了")
            }
        } finally {
            conn.disconnect()
        }
    }.onFailure { out.add("❌ generate_204 失败（经当前网络）：${it.message}（不代表节点炸了）") }
    if (timedOut()) return out
    // 6. IPv6：过滤 ULA（含 TUN 下发）/Fake-IP，只列全局地址（TB-A8）；
    // 可达性探测经当前网络，可能经 TUN/代理，不证明本机原生 IPv6。
    runCatching {
        var filtered = 0
        val v6 = java.net.NetworkInterface.getNetworkInterfaces().asSequence()
            .flatMap { it.inetAddresses.asSequence() }
            .filter { it is Inet6Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .filter { addr ->
                val host = addr.hostAddress ?: ""
                val ula = addr.isSiteLocalAddress || isFakeIp(host)
                if (ula) filtered++
                !ula
            }
            .map { it.hostAddress ?: "?" }
            .toList()
        val local = if (v6.isEmpty()) "本机无全局 IPv6 地址" else "本机全局 IPv6：${v6.joinToString("、")}"
        val filteredText = if (filtered > 0) "（另有 $filtered 个 ULA/TUN 地址已过滤，不算全局 IPv6）" else ""
        val reachable = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress(InetAddress.getByName("2606:4700:4700::1111"), 80), 3_000)
            }
            true
        }.getOrDefault(false)
        out.add(
            if (reachable) {
                "✅ IPv6：$local$filteredText；到 2606:4700:4700::1111:80 可达（经当前网络，TUN 开启时可能经代理" +
                    (if (v6.isEmpty()) "——本机无全局 v6 却可达，多半是经代理，不证明原生 IPv6" else "") + "）"
            } else {
                "⚠️ IPv6：$local$filteredText；到 2606:4700:4700::1111:80 不可达（经当前网络口径）"
            },
        )
    }.onFailure { out.add("❌ IPv6 检查失败：${it.message}") }
    if (timedOut()) return out
    // 7. STUN + NAT 类型判断（单点映射比对，标推测；经当前网络/TUN 可能走代理）
    runCatching {
        val result = stunBinding("stun.l.google.com", 19302)
        if (result == null) {
            out.add("❌ STUN 无响应或应答校验未通过（stun.l.google.com:19302）")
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
            out.add("✅ STUN 映射：$mapped（本地端口 ${result.localPort}，经当前网络，TUN 开启时可能走代理）；$nat")
        }
    }.onFailure { out.add("❌ STUN 失败：${it.message}") }
    if (timedOut()) return out
    // 8. 规则命中：拿目标域名对 /rules 按顺序真匹配（TB-A3）
    out.add(ruleHitLine(domain))
    return out
}

/** 本地控制器 GET：只读 MMKV 约定键的 secret，非空带 Bearer；限长读、finally disconnect。 */
private fun controllerGet(path: String): Pair<Int, String> {
    val conn = URL("http://127.0.0.1:9090$path").openConnection() as HttpURLConnection
    try {
        conn.connectTimeout = 1_500
        conn.readTimeout = 2_000
        val secret = runCatching {
            MMKV.mmkvWithID("settings", MMKV.MULTI_PROCESS_MODE)
                .decodeString("localControllerSecret", "").orEmpty().trim()
        }.getOrDefault("")
        if (secret.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer $secret")
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.let { readLimited(it, 512 * 1024) } ?: ""
        return code to text
    } finally {
        conn.disconnect()
    }
}

private fun ruleHitLine(domain: String): String {
    val (code, text) = runCatching { controllerGet("/rules") }
        .getOrElse { return "➖ 规则命中未核：本地 external-controller（127.0.0.1:9090）不可达（${it.message}），本配置可能没开控制器或代理未运行" }
    if (code == 401) {
        return "⚠️ 规则命中无法判定：本地控制器返回 401（secret 不匹配或未带 secret），不给结论"
    }
    if (code != 200) return "⚠️ 规则命中无法判定：本地控制器 /rules 返回 HTTP $code，不给结论"
    val rules = runCatching { JSONObject(text).optJSONArray("rules") }.getOrNull()
        ?: return "⚠️ 规则命中无法判定：/rules 响应解析失败或缺 rules 数组，不给结论（不假报 0 条）"
    val host = domain.lowercase()
    for (i in 0 until rules.length()) {
        val rule = rules.optJSONObject(i)
            ?: return "⚠️ 规则命中无法判定：第 ${i + 1} 条规则解析失败，顺序匹配中断"
        val type = rule.optString("type", "").uppercase().replace("-", "").replace("_", "")
        val payload = rule.optString("payload", "")
        val proxy = rule.optString("proxy", "").ifBlank { "（目标为空）" }
        val desc = "第 ${i + 1} 条 ${rule.optString("type", "?")}${if (payload.isNotBlank()) ",$payload" else ""} → $proxy"
        val matched: Boolean? = when (type) {
            "DOMAIN" -> host == payload.lowercase()
            "DOMAINSUFFIX" -> host == payload.lowercase() || host.endsWith(".${payload.lowercase()}")
            "DOMAINKEYWORD" -> payload.isNotBlank() && host.contains(payload.lowercase())
            "DOMAINREGEX" -> runCatching { Regex(payload, RegexOption.IGNORE_CASE).containsMatchIn(host) }.getOrNull()
            "MATCH", "FINAL" -> true
            else -> null // GEOIP/IP-CIDR/RULE-SET/PROCESS 等本地判不了
        }
        if (matched == null) {
            return "⚠️ 规则命中无法判定：$domain 在命中任何域名规则前，先遇到本地无法判定的规则（$desc），实际走向需核心判定；共 ${rules.length()} 条规则"
        }
        if (matched) {
            return "✅ 规则命中：$domain 命中 $desc（共 ${rules.length()} 条规则，按顺序本地匹配）" + activeConnectionNote(domain)
        }
    }
    return "⚠️ 规则命中无法判定：$domain 未命中任何域名/MATCH 规则（共 ${rules.length()} 条），核心实际走向未知"
}

/** 只报与目标域名相关的活跃连接（不展示无关 host，TB-C6）；失败不影响规则结论。 */
private fun activeConnectionNote(domain: String): String {
    val (code, text) = runCatching { controllerGet("/connections") }.getOrNull() ?: return ""
    if (code != 200) return ""
    val arr = runCatching { JSONObject(text).optJSONArray("connections") }.getOrNull() ?: return ""
    for (i in 0 until arr.length()) {
        val o = arr.optJSONObject(i) ?: continue
        val meta = o.optJSONObject("metadata") ?: continue
        val host = meta.optString("host", "")
        if (host.equals(domain, ignoreCase = true)) {
            val chainsArr = o.optJSONArray("chains") ?: JSONArray()
            val chain = (0 until chainsArr.length()).joinToString(" → ") { chainsArr.optString(it) }
            val rule = o.optString("rule", "")
            return "；当前有该域名活跃连接（规则 $rule，链路 $chain）"
        }
    }
    return "；当前无该域名活跃连接（不代表规则未命中）"
}

/** STUN 单点映射结果：映射出的公网 IP:端口 + 本地 UDP 端口（供 NAT 比对）。 */
private data class StunResult(val mappedIp: String, val mappedPort: Int, val localPort: Int)

/**
 * 最小 STUN Binding 请求（RFC 5389），返回映射结果，超时/校验失败返回 null。
 * 验魔数、transaction ID 与来源地址/端口（TB-F2），防伪造/串话应答。
 */
private fun stunBinding(host: String, port: Int): StunResult? {
    val txId = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
    val req = ByteArrayOutputStream().apply {
        write(byteArrayOf(0x00, 0x01)) // Binding Request
        write(byteArrayOf(0x00, 0x00)) // 长度 0
        write(byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)) // Magic Cookie
        write(txId)
    }.toByteArray()
    val addr = resolveWithTimeout(host, 3_000).firstOrNull() ?: return null
    DatagramSocket().use { socket ->
        socket.soTimeout = 3_000
        socket.send(DatagramPacket(req, req.size, addr, port))
        val buf = ByteArray(512)
        val packet = DatagramPacket(buf, buf.size)
        socket.receive(packet)
        // 来源校验：必须是刚请求的服务器地址与端口
        if (packet.address != addr || packet.port != port) return null
        val data = packet.data.copyOf(packet.length)
        if (data.size < 20 || data[0] != 0x01.toByte() || data[1] != 0x01.toByte()) return null
        // 魔数 + transaction ID 校验
        val cookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
        if (!data.copyOfRange(4, 8).contentEquals(cookie)) return null
        if (!data.copyOfRange(8, 20).contentEquals(txId)) return null
        val msgLen = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val limit = minOf(data.size, 20 + msgLen)
        var i = 20
        while (i + 4 <= limit) {
            val type = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            val len = ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF)
            if (i + 4 + len > limit) return null
            val value = data.copyOfRange(i + 4, i + 4 + len)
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
