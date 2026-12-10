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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.contract.NetworkSettingsControllerContract
import com.suanran.dreambox.core.model.geoXItems
import com.suanran.dreambox.core.util.path.runtimeHomeDir
import com.suanran.dreambox.feature.settings.presentation.pack.PackStore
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
 * 三块集中一处：Geo 文件（更新时间/大小/手动刷新/回滚）、规则集缓存文件、
 * 功能包（安装/更新/卸载）。Geo 刷新前先把旧文件备份到
 * toolbox/geo-backup，回滚即恢复备份；规则集刷新是请求代理重载，让核心
 * 按规则集自己的 interval 重新拉取。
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

    val homeDir = context.runtimeHomeDir
    val geoFiles = geoXItems.map { item ->
        val f = File(homeDir, item.fileName)
        GeoRow(item.fileName, item.url, if (f.isFile) f.length() else -1L, if (f.isFile) f.lastModified() else 0L)
    }
    val ruleFiles = remember(tick) {
        val geoNames = geoXItems.map { it.fileName }.toSet()
        homeDir.listFiles()
            ?.filter { it.isFile && it.name !in geoNames }
            ?.sortedByDescending { it.lastModified() }
            ?.take(20)
            ?.map { RuleRow(it.name, it.length(), it.lastModified()) }
            ?: emptyList()
    }
    val packs = PackStore.REGISTRY

    fun refreshGeo(name: String, url: String) {
        busy = "geo:$name"
        message = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) { downloadGeo(context, name, url) }
            message = result
            busy = ""
            tick++
        }
    }

    fun rollbackGeo(name: String) {
        busy = "geo:$name"
        scope.launch {
            val result = withContext(Dispatchers.IO) { restoreGeoBackup(context, name) }
            message = result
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
                    text = "Geo 文件、规则集缓存、功能包的更新时间、大小、刷新与回滚都在这里。Geo 刷新前自动备份旧文件，回滚即恢复。",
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
                        geoFiles.forEach { row ->
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Text(text = row.name)
                                Text(
                                    text = if (row.size < 0) "未下载" else "${formatSize(row.size)} · ${formatTime(row.mtime)}",
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(colors = ButtonDefaults.buttonColorsPrimary(), onClick = { if (busy.isEmpty()) refreshGeo(row.name, row.url) }) {
                                        Text(
                                            text = if (busy == "geo:${row.name}") "下载中…" else "刷新",
                                            color = MiuixTheme.colorScheme.onPrimary,
                                        )
                                    }
                                    Button(onClick = { if (busy.isEmpty()) rollbackGeo(row.name) }) {
                                        Text(text = "回滚", color = MiuixTheme.colorScheme.onSurface)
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
                        Text(text = "规则集缓存（${ruleFiles.size} 个文件）")
                        Spacer(modifier = Modifier.height(8.dp))
                        if (ruleFiles.isEmpty()) {
                            Text(text = "暂无规则集缓存文件：规则集可能由订阅内联，或核心还没下载过。")
                        } else {
                            ruleFiles.forEach { row ->
                                Text(text = "${row.name} · ${formatSize(row.size)} · ${formatTime(row.mtime)}")
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(colors = ButtonDefaults.buttonColorsPrimary(), 
                            onClick = {
                                scope.launch {
                                    controller.requestRestartIfRunning()
                                    message = "已请求代理重载，核心将按规则集自己的 interval 重新拉取"
                                }
                            },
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
                            val installed = packStore.isInstalled(def)
                            Text(
                                text = if (installed) {
                                    "已安装 · ${formatSize(packStore.installedSize(def.id))} · ${def.sizeText}"
                                } else {
                                    "未安装 · ${def.sizeText}"
                                },
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(colors = ButtonDefaults.buttonColorsPrimary(), 
                                    onClick = {
                                        if (busy.isNotEmpty()) return@Button
                                        busy = "pack:${def.id}"
                                        scope.launch {
                                            val result = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    packStore.install(def) { }
                                                    "${def.name} 已安装/更新到 v${def.version}"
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
                                        onClick = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { packStore.uninstall(def.id) }
                                                message = "${def.name} 已卸载"
                                                tick++
                                            }
                                        },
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
    }
}

private data class GeoRow(val name: String, val url: String, val size: Long, val mtime: Long)
private data class RuleRow(val name: String, val size: Long, val mtime: Long)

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

/** 下载 Geo 文件：先备份旧文件，成功才覆盖；失败返回原因。 */
private fun downloadGeo(context: android.content.Context, name: String, url: String): String {
    return runCatching {
        val homeDir = context.runtimeHomeDir
        homeDir.mkdirs()
        val target = File(homeDir, name)
        if (target.isFile && target.length() > 0) {
            target.copyTo(File(geoBackupDir(context), name), overwrite = true)
        }
        val conn = URL(url).openConnection() as HttpsURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.setRequestProperty("User-Agent", "DreamBox-GeoRefresh")
        val code = conn.responseCode
        if (code !in 200..299) return "下载失败：HTTP $code"
        val tmp = File(homeDir, "$name.tmp")
        conn.inputStream.use { input -> tmp.outputStream().use { output -> input.copyTo(output) } }
        conn.disconnect()
        if (tmp.length() <= 0) {
            tmp.delete()
            return "下载失败：文件为空"
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            tmp.renameTo(target)
        }
        "$name 已刷新：${formatSize(target.length())}，旧文件已备份，可回滚"
    }.getOrElse { "下载失败：${it.message}" }
}

private fun restoreGeoBackup(context: android.content.Context, name: String): String {
    return runCatching {
        val backup = File(geoBackupDir(context), name)
        if (!backup.isFile) return "没有 $name 的备份（刷新过一次后才有备份）"
        val target = File(context.runtimeHomeDir, name)
        backup.copyTo(target, overwrite = true)
        "$name 已回滚到备份版本：${formatSize(target.length())}"
    }.getOrElse { "回滚失败：${it.message}" }
}
