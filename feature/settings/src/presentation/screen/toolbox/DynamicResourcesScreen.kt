package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.contract.NetworkSettingsControllerContract
import com.suanran.dreambox.core.model.geoXItems
import com.suanran.dreambox.core.util.path.runtimeHomeDir
import com.suanran.dreambox.feature.settings.presentation.pack.PackDef
import com.suanran.dreambox.feature.settings.presentation.pack.PackStore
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
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 动态资源管理（工具箱第 6 项）。
 * 三块集中一处：Geo 文件（更新时间/大小/手动刷新/回滚）、运行目录其他文件、
 * 功能包（安装/更新/卸载）。Geo 下载先下到临时文件并校验（魔数/大小/截断），
 * 校验通过后才备份旧文件并替换；刷新/回滚成功后请求代理重载。
 */
@Composable
fun DynamicResourcesScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller: NetworkSettingsControllerContract = koinInject()
    val packStore = remember { PackStore(context) }
    var tick by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var pendingUninstall by remember { mutableStateOf<PackDef?>(null) }
    var showReloadConfirm by remember { mutableStateOf(false) }
    // TB-E4：Geo 下载可取消。
    val cancelRequested = remember { AtomicBoolean(false) }

    // TB-E7：stat/列目录/查功能包全部移后台，组合期不再做 IO。
    var loaded by remember { mutableStateOf(false) }
    var geoFiles by remember { mutableStateOf<List<GeoRow>>(emptyList()) }
    var otherFiles by remember { mutableStateOf<List<RuleRow>>(emptyList()) }
    var otherTotal by remember { mutableStateOf(0) }
    var packStates by remember { mutableStateOf<Map<String, PackState>>(emptyMap()) }
    val packs = PackStore.REGISTRY

    LaunchedEffect(tick) {
        val snapshot = withContext(Dispatchers.IO) {
            val homeDir = context.runtimeHomeDir
            val geo = geoXItems.map { item ->
                val f = File(homeDir, item.fileName)
                GeoRow(
                    item.fileName, item.url,
                    if (f.isFile) f.length() else -1L,
                    if (f.isFile) f.lastModified() else 0L,
                )
            }
            // TB-A15：运行目录里不只有规则集缓存（还有配置/缓存库/日志），
            // 不再冒充“规则集缓存”；总数与截断都明说。
            val geoNames = geoXItems.map { it.fileName }.toSet()
            val others = homeDir.listFiles()
                ?.filter { it.isFile && it.name !in geoNames && !it.name.endsWith(".tmp") }
                ?.sortedByDescending { it.lastModified() }
                ?: emptyList()
            val packMap = packs.associate { def ->
                def.id to PackState(
                    installed = packStore.isInstalled(def),
                    size = packStore.installedSize(def.id),
                )
            }
            Snapshot(
                geo = geo,
                others = others.take(20).map { RuleRow(it.name, it.length(), it.lastModified()) },
                otherTotal = others.size,
                packs = packMap,
            )
        }
        geoFiles = snapshot.geo
        otherFiles = snapshot.others
        otherTotal = snapshot.otherTotal
        packStates = snapshot.packs
        loaded = true
    }

    fun refreshGeo(name: String, url: String) {
        if (busy.isNotEmpty()) return
        busy = "geo:$name"
        message = ""
        cancelRequested.set(false)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                downloadGeo(context, name, url) { cancelRequested.get() }
            }
            // TB-D1：刷新成功后请求重载；未运行时不宣称已重载。
            message = if (result.success) {
                controller.requestRestartIfRunning()
                result.message + "；已请求代理重载（未运行时下次启动生效，现有连接可能断开）"
            } else {
                result.message
            }
            busy = ""
            tick++
        }
    }

    fun rollbackGeo(name: String) {
        if (busy.isNotEmpty()) return
        busy = "geo:$name"
        message = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) { restoreGeoBackup(context, name) }
            message = if (result.success) {
                controller.requestRestartIfRunning()
                result.message + "；已请求代理重载（未运行时下次启动生效，现有连接可能断开）"
            } else {
                result.message
            }
            busy = ""
            tick++
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "动态资源管理",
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
                    text = "Geo 文件、运行目录文件、功能包的更新时间、大小、刷新与回滚都在这里。Geo 下载校验通过后才备份并替换旧文件，成功后请求代理重载。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            if (message.isNotBlank()) {
                item {
                    BocchiCard {
                        Text(
                            text = message,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Text(text = "Geo 文件")
                        Spacer(modifier = Modifier.height(8.dp))
                        if (!loaded) {
                            Text(text = "正在读取…")
                        }
                        geoFiles.forEach { row ->
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Text(text = row.name)
                                Text(
                                    text = if (row.size < 0) "未下载" else "${formatSize(row.size)} · ${formatTime(row.mtime)}",
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(colors = ButtonDefaults.buttonColorsPrimary(), onClick = { refreshGeo(row.name, row.url) }) {
                                        Text(
                                            text = if (busy == "geo:${row.name}") "下载中…" else "刷新",
                                            color = MiuixTheme.colorScheme.onPrimary,
                                        )
                                    }
                                    Button(onClick = { rollbackGeo(row.name) }) {
                                        Text(text = "回滚", color = MiuixTheme.colorScheme.onSurface)
                                    }
                                    if (busy == "geo:${row.name}") {
                                        Button(onClick = { cancelRequested.set(true) }) {
                                            Text(text = "取消下载", color = MiuixTheme.colorScheme.onSurface)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        // TB-A15：如实命名 + 总数/截断口径。
                        Text(
                            text = if (otherTotal > otherFiles.size) {
                                "运行目录其他文件（共 $otherTotal 个，显示最近 ${otherFiles.size} 个）"
                            } else {
                                "运行目录其他文件（$otherTotal 个）"
                            },
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "含规则集缓存，也可能有配置、缓存库与日志，不能逐个断定用途。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (!loaded) {
                            Text(text = "正在读取…")
                        } else if (otherFiles.isEmpty()) {
                            Text(text = "运行目录里暂无其他文件：规则集可能由订阅内联，或核心还没下载过。")
                        } else {
                            otherFiles.forEach { row ->
                                Text(text = "${row.name} · ${formatSize(row.size)} · ${formatTime(row.mtime)}")
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            colors = ButtonDefaults.buttonColorsPrimary(),
                            // TB-B4：重启前确认，明示断连。
                            onClick = { showReloadConfirm = true },
                        ) {
                            Text(text = "重载代理以刷新规则集", color = MiuixTheme.colorScheme.onPrimary)
                        }
                    }
                }
            }
            packs.forEach { def ->
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "${def.name}（功能包 v${def.version}）")
                            val state = packStates[def.id]
                            val installed = state?.installed == true
                            Text(
                                text = when {
                                    state == null -> "正在读取… · ${def.sizeText}"
                                    installed -> "已安装 · ${formatSize(state.size)} · ${def.sizeText}"
                                    else -> "未安装 · ${def.sizeText}"
                                },
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    colors = ButtonDefaults.buttonColorsPrimary(),
                                    onClick = {
                                        if (busy.isNotEmpty()) return@Button
                                        busy = "pack:${def.id}"
                                        scope.launch {
                                            val result = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    packStore.install(def) { }
                                                    // TB-S7：安装后提示可能需重启。
                                                    "${def.name} 已安装/更新到 v${def.version}；如需核心配合，可能要重启代理或应用后才生效"
                                                }.getOrElse { "安装失败：${it.message}" }
                                            }
                                            message = result
                                            busy = ""
                                            tick++
                                        }
                                    },
                                ) {
                                    Text(
                                        text = if (busy == "pack:${def.id}") "安装中…" else if (installed) "更新" else "安装",
                                        color = MiuixTheme.colorScheme.onPrimary,
                                    )
                                }
                                if (installed) {
                                    Button(
                                        // TB-S7：卸载 busy guard + 确认，防安装中竞态。
                                        onClick = { if (busy.isEmpty()) pendingUninstall = def },
                                    ) {
                                        Text(text = "卸载", color = MiuixTheme.colorScheme.onSurface)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        AppDialog(
            show = showReloadConfirm,
            title = "重载代理？",
            onDismissRequest = { showReloadConfirm = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "请求代理重载后，核心按规则集自己的 interval 重新拉取；运行中现有连接可能断开。代理未运行时不会生效，下次启动时才拉取。",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        showReloadConfirm = false
                        controller.requestRestartIfRunning()
                        // TB-B4：不宣称已重载/已刷新，只说已请求。
                        message = "已请求代理重载（未运行时下次启动生效）；规则集是否已更新请看上方文件时间核对"
                        tick++
                    },
                ) {
                    Text(text = "重载", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
        val uninstallDef = pendingUninstall
        AppDialog(
            show = uninstallDef != null,
            title = "卸载功能包？",
            onDismissRequest = { pendingUninstall = null },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "卸载 ${uninstallDef?.name ?: ""} 后，该功能包提供的能力将不可用；如需核心配合，可能要重启代理或应用。",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        val def = uninstallDef
                        pendingUninstall = null
                        if (def != null && busy.isEmpty()) {
                            busy = "pack:${def.id}"
                            scope.launch {
                                val removed = withContext(Dispatchers.IO) { packStore.uninstall(def.id) }
                                message = if (removed) {
                                    "${def.name} 已卸载；如需核心配合，可能要重启代理或应用后才完全生效"
                                } else {
                                    "卸载 ${def.name} 失败，文件可能仍占用空间，请稍后重试"
                                }
                                busy = ""
                                tick++
                            }
                        }
                    },
                ) {
                    Text(text = "卸载", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
    }
}

private data class GeoRow(val name: String, val url: String, val size: Long, val mtime: Long)
private data class RuleRow(val name: String, val size: Long, val mtime: Long)
private data class PackState(val installed: Boolean, val size: Long)
private data class Snapshot(
    val geo: List<GeoRow>,
    val others: List<RuleRow>,
    val otherTotal: Int,
    val packs: Map<String, PackState>,
)
private data class GeoResult(val success: Boolean, val message: String)

private fun formatSize(bytes: Long): String {
    if (bytes < 0) return "—"
    if (bytes < 1024) return "$bytes B"
    if (bytes < 1024 * 1024) return "%.1f KB".format(bytes / 1024.0)
    return "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

private fun formatTime(millis: Long): String {
    if (millis <= 0) return "—"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}

private fun geoBackupDir(context: android.content.Context): File =
    File(context.filesDir, "toolbox/geo-backup").apply { mkdirs() }

// TB-E4：总时长与大小上限。Geo 文件最大约几十 MB，256MB 是宽松上限。
private const val GEO_MAX_BYTES = 256L * 1024 * 1024
private const val GEO_TOTAL_TIMEOUT_MS = 180_000L
private const val GEO_MIN_BYTES = 1024L

/**
 * TB-D1：内容校验。mmdb 查 MaxMind 元数据魔数；dat/bin 是二进制 protobuf/模型，
 * 至少拒绝 HTML/JSON 错误页与过小文件。无上游哈希可验，这是能做的上限。
 */
private fun validateGeoFile(name: String, file: File): String? {
    if (!file.isFile || file.length() < GEO_MIN_BYTES) return "文件过小（${file.length()} B），疑似错误页或截断"
    if (file.length() > GEO_MAX_BYTES) return "文件超过大小上限"
    val head = ByteArray(64)
    val headLen = file.inputStream().use { it.read(head) }
    if (headLen <= 0) return "文件读不到内容"
    val headText = String(head, 0, headLen, Charsets.UTF_8).trimStart()
    if (headText.startsWith("<") || headText.startsWith("{") || headText.startsWith("[")) {
        return "内容像 HTML/JSON 错误页，不是 Geo 数据"
    }
    if (name.endsWith(".mmdb", ignoreCase = true)) {
        // MaxMind DB 元数据标记位于文件尾部。
        val tailSize = minOf(file.length(), 128L * 1024).toInt()
        val tail = ByteArray(tailSize)
        file.inputStream().use { input ->
            input.skip(file.length() - tailSize)
            var read = 0
            while (read < tailSize) {
                val n = input.read(tail, read, tailSize - read)
                if (n < 0) break
                read += n
            }
        }
        if (!String(tail, Charsets.ISO_8859_1).contains("MaxMind.com")) {
            return "mmdb 魔数（MaxMind 元数据标记）缺失，疑似坏文件"
        }
    }
    return null
}

/**
 * TB-D2：替换文件并检查每一步 rename 结果。先把旧目标挪到 .old 暂存，
 * 新文件就位失败就把旧的挪回来；绝不删目标后假装成功。
 */
private fun replaceFile(tmp: File, target: File): Boolean {
    if (tmp.renameTo(target)) return target.isFile && target.length() > 0
    val old = File(target.parentFile, target.name + ".old")
    old.delete()
    val hadTarget = target.isFile
    if (hadTarget && !target.renameTo(old)) return false
    if (tmp.renameTo(target) && target.isFile && target.length() > 0) {
        old.delete()
        return true
    }
    // 新文件没就位：恢复旧文件。
    target.delete()
    if (hadTarget) old.renameTo(target)
    return false
}

/**
 * 下载 Geo 文件（TB-D1/D2/E4）：
 * 先下到 .tmp 并校验（https/状态码/Content-Type/长度/魔数/总超时/大小上限/可取消），
 * 校验通过后才备份当前文件（备份失败则不替换），最后原子式替换并核对大小。
 */
private fun downloadGeo(
    context: android.content.Context,
    name: String,
    url: String,
    isCancelled: () -> Boolean,
): GeoResult {
    if (!url.startsWith("https://", ignoreCase = true)) {
        return GeoResult(false, "下载失败：Geo 地址不是 https，已拒绝")
    }
    val homeDir = context.runtimeHomeDir
    homeDir.mkdirs()
    val target = File(homeDir, name)
    val tmp = File(homeDir, "$name.tmp")
    tmp.delete()
    var conn: HttpsURLConnection? = null
    try {
        conn = URL(url).openConnection() as HttpsURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        conn.setRequestProperty("User-Agent", "DreamBox-GeoRefresh")
        val code = conn.responseCode
        if (code !in 200..299) return GeoResult(false, "下载失败：HTTP $code")
        val contentType = conn.contentType?.lowercase(Locale.ROOT).orEmpty()
        if (contentType.contains("text/html")) {
            return GeoResult(false, "下载失败：上游返回 HTML 错误页")
        }
        val expected = conn.contentLengthLong
        if (expected > GEO_MAX_BYTES) {
            return GeoResult(false, "下载失败：文件超过大小上限（${formatSize(expected)}）")
        }
        val deadline = System.currentTimeMillis() + GEO_TOTAL_TIMEOUT_MS
        var total = 0L
        conn.inputStream.use { input ->
            tmp.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (isCancelled()) return GeoResult(false, "已取消下载，旧文件未改动")
                    if (System.currentTimeMillis() > deadline) {
                        return GeoResult(false, "下载失败：超过总时长上限，旧文件未改动")
                    }
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > GEO_MAX_BYTES) {
                        return GeoResult(false, "下载失败：超过大小上限，旧文件未改动")
                    }
                    output.write(buffer, 0, read)
                }
            }
        }
        if (expected > 0 && total != expected) {
            return GeoResult(false, "下载失败：文件截断（$total/$expected B），旧文件未改动")
        }
        validateGeoFile(name, tmp)?.let {
            return GeoResult(false, "下载校验失败：$it，旧文件未改动")
        }
        // TB-D2：校验通过后才备份，坏下载不许顶掉唯一好备份；备份失败不替换。
        var backedUp = false
        if (target.isFile && target.length() > 0) {
            val backupTmp = File(geoBackupDir(context), "$name.bak.tmp")
            backupTmp.delete()
            target.copyTo(backupTmp, overwrite = true)
            if (backupTmp.length() != target.length() ||
                !replaceFile(backupTmp, File(geoBackupDir(context), name))
            ) {
                backupTmp.delete()
                return GeoResult(false, "备份旧文件失败，已取消替换，旧文件未改动")
            }
            backedUp = true
        }
        if (!replaceFile(tmp, target) || target.length() != total) {
            return GeoResult(false, "替换 Geo 文件失败，旧文件已尽量恢复")
        }
        return GeoResult(
            true,
            "$name 已刷新：${formatSize(target.length())}" +
                if (backedUp) "，旧文件已备份，可回滚" else "（此前无旧文件，无备份）",
        )
    } catch (e: Exception) {
        return GeoResult(false, "下载失败：${e.message}，旧文件未改动")
    } finally {
        conn?.disconnect()
        tmp.delete()
    }
}

/** TB-D1：回滚先校验备份非空且魔数对，再经临时文件原子替换；空备份不算成功。 */
private fun restoreGeoBackup(context: android.content.Context, name: String): GeoResult {
    return runCatching {
        val backup = File(geoBackupDir(context), name)
        if (!backup.isFile) {
            return GeoResult(false, "没有 $name 的备份（刷新过一次后才有备份）")
        }
        validateGeoFile(name, backup)?.let {
            return GeoResult(false, "回滚失败：备份校验不过（$it），当前文件未改动")
        }
        val homeDir = context.runtimeHomeDir
        homeDir.mkdirs()
        val target = File(homeDir, name)
        val tmp = File(homeDir, "$name.rollback.tmp")
        tmp.delete()
        backup.copyTo(tmp, overwrite = true)
        if (tmp.length() != backup.length()) {
            tmp.delete()
            return GeoResult(false, "回滚失败：复制备份不完整，当前文件未改动")
        }
        if (!replaceFile(tmp, target) || target.length() != backup.length()) {
            tmp.delete()
            return GeoResult(false, "回滚失败：替换未成功，当前文件已尽量恢复")
        }
        GeoResult(true, "$name 已回滚到备份版本：${formatSize(target.length())}")
    }.getOrElse { GeoResult(false, "回滚失败：${it.message}") }
}
