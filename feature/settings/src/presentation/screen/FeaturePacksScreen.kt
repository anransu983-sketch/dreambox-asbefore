package com.suanran.dreambox.feature.settings.presentation.screen

import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.contract.OverrideApplier
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.contract.ProfileBindingReader
import com.suanran.dreambox.feature.settings.presentation.module.ModuleDef
import com.suanran.dreambox.feature.settings.presentation.module.ModuleOverrideBridge
import com.suanran.dreambox.feature.settings.presentation.module.ModuleStore
import com.suanran.dreambox.feature.settings.presentation.module.PanelDef
import com.suanran.dreambox.feature.settings.presentation.module.PanelScriptRunner
import com.suanran.dreambox.feature.settings.presentation.module.SeedModules
import com.suanran.dreambox.feature.settings.presentation.pack.PACKS_VISIBILITY_SCOPE
import com.suanran.dreambox.feature.settings.presentation.pack.PackDef
import com.suanran.dreambox.feature.settings.presentation.pack.PackStore
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
import com.suanran.dreambox.presentation.component.sortable.loadHiddenSections
import com.tencent.mmkv.MMKV
import org.koin.compose.koinInject
import org.koin.core.qualifier.named
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiTextDark
import com.suanran.dreambox.presentation.component.misc.BocchiTextGray
import com.suanran.dreambox.presentation.component.misc.bocchiSummaryColor
import com.suanran.dreambox.presentation.component.misc.bocchiTitleColor
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

private fun formatSize(bytes: Long): String = when {
    bytes <= 0L -> "0 MB"
    bytes < 1024L * 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}

private fun packIcon(id: String): String = when (id) {
    "nodeforge" -> "🚀"
    else -> "🧩"
}

/** 卡片底部的大按钮（磁吸模块式，和设置页的大卡片语言对齐）。 */
@Composable
private fun PackActionButton(
    text: String,
    filled: Boolean,
    danger: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val primary = MiuixTheme.colorScheme.primary
    val shape = RoundedCornerShape(12.dp)
    val bg = when {
        !enabled -> primary.copy(alpha = 0.35f)
        filled -> primary
        else -> Color.Transparent
    }
    val fg = when {
        filled -> Color.White
        danger -> ColorDanger
        else -> primary
    }
    Box(
        modifier = modifier
            .height(46.dp)
            .clip(shape)
            .background(bg)
            .then(if (filled) Modifier else Modifier.border(1.dp, fg.copy(alpha = 0.55f), shape))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
        )
    }
}

/** 状态小圆点 + 文案。 */
@Composable
private fun PackStatusLine(text: String, ok: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(if (ok) ColorGreen else BocchiTextGray.copy(alpha = 0.5f)),
        )
        Spacer(modifier = Modifier.width(7.dp))
        Text(
            text = text,
            fontSize = 12.5.sp,
            color = if (ok) ColorGreen else BocchiTextGray,
        )
    }
}

/**
 * 功能包：本体只带核心代理，重型功能按需下载。
 * 下完立刻能用，删掉立刻腾空间（包目录整体移除）。
 * 卡片布局对齐设置主页：圆角图标贴片 + 标题/状态 + 大按钮，间距拉开。
 */
@Composable
fun FeaturePacksScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val context = LocalContext.current
    val store = remember { PackStore(context) }
    val mmkv: MMKV = koinInject(named("settings"))
    val scope = rememberCoroutineScope()
    var refreshTick by remember { mutableStateOf(0) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var progressText by remember { mutableStateOf("") }
    // ── 轻模块（Loon 式模块市场，v1）──
    // 聚合覆写桥：已启用模块的规则聚成一份覆写，照 QuickRules 的路子绑定 + 重应用。
    val moduleStore = remember { ModuleStore(context) }
    val moduleConfigRepo: OverrideConfigRepository = koinInject()
    val moduleApplier: OverrideApplier = koinInject()
    val moduleBindingReader: ProfileBindingReader = koinInject()
    val moduleProfilesRepo: ProfileRepositoryContract = koinInject()
    val connectionRepo: com.suanran.dreambox.core.contract.ConnectionRepository = koinInject()
    val moduleBridge = remember {
        ModuleOverrideBridge(
            configRepo = moduleConfigRepo,
            bindingReader = moduleBindingReader,
            applier = moduleApplier,
            queryActiveProfile = { moduleProfilesRepo.queryActiveProfile() },
            queryAllProfiles = { moduleProfilesRepo.queryAllProfiles() },
            mitmCredentials = {
                com.suanran.dreambox.feature.settings.presentation.module.MitmManager
                    .credentials(context)
            },
        )
    }
    var marketModules by remember { mutableStateOf(SeedModules.ALL) }
    var marketFromRemote by remember { mutableStateOf(false) }
    var moduleUrlText by remember { mutableStateOf("") }
    var busyModuleId by remember { mutableStateOf<String?>(null) }
    // 开关乐观状态：点下立刻翻开关，后台再写盘+重算规则；写完用磁盘真实值对账。
    // 之前开关完全等后台协程跑完才翻，桥里任何一步卡住都会让开关看起来“点不动”。
    var moduleEnabledOverride by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    // 最后点到的那个模块，下面详情卡就讲它。
    var selectedModuleId by remember { mutableStateOf<String?>(null) }
    val panelRunner = remember { PanelScriptRunner(context) }
    var panelBusyId by remember { mutableStateOf<String?>(null) }
    var panelResultText by remember { mutableStateOf<String?>(null) }
    // 1.200 分页签：0=模块市场，1=功能包。两区不再叠在一页里滑到底，默认停模块市场。
    var selectedTab by remember { mutableStateOf(0) }
    // A-21：远程索引只在进页/手动刷新时拉，不再每次拨开关都重拉。
    var marketTick by remember { mutableStateOf(0) }
    LaunchedEffect(marketTick) {
        val (list, fromRemote) = moduleStore.fetchMarket()
        marketModules = list
        marketFromRemote = fromRemote
    }
    // A-30：已装列表读盘解析移出 composition 主线程。
    var installedModules by remember {
        mutableStateOf<List<ModuleStore.InstalledModule>>(emptyList())
    }
    LaunchedEffect(refreshTick) {
        val installedResult = withContext(Dispatchers.IO) {
            runCatching { moduleStore.listInstalled() }
        }
        installedModules = installedResult.getOrElse {
            // Toast 必须在主线程（IO 线程无 Looper 会失败）。
            Toast.makeText(context, "模块状态读取失败：${it.message}", Toast.LENGTH_LONG).show()
            emptyList()
        }
    }
    // A-14：安装前权限预览（待确认的模块定义），确认后才落盘+启用。
    var pendingInstall by remember { mutableStateOf<ModuleDef?>(null) }
    // A-07：模块操作全局串行，防并发拨动/安装/删除互相覆盖。
    val moduleMutex = remember { Mutex() }
    // 市场里没有、但已从 URL 装上的模块也要显示出来。
    val displayModuleDefs = remember(marketModules, installedModules) {
        val marketIds = marketModules.map { it.id }.toSet()
        marketModules + installedModules.filter { it.def.id !in marketIds }.map { it.def }
    }

    /**
     * 按已装模块的开关状态重算聚合覆写并同步引擎。失败抛异常，调用方回滚。
     * A-08 顺序：有脚本先启引擎再下路由（路由不指向无人监听端口）；
     * 无脚本先撤路由再停引擎。A-05：桥/引擎任一失败都抛，不假成功。
     * 超时用 withTimeout 抛错回滚，不再 withTimeoutOrNull 吞掉。
     */
    suspend fun syncModules(): ModuleOverrideBridge.SyncResult {
        val enabled = withContext(Dispatchers.IO) { moduleStore.listInstalled() }
            .filter { it.enabled }.map { it.def }
        return withTimeout(30_000) {
            if (enabled.any { it.scriptings.isNotEmpty() }) {
                withContext(Dispatchers.IO) {
                    com.suanran.dreambox.feature.settings.presentation.module.MitmManager
                        .sync(context, enabled)
                }
                moduleBridge.syncEnabled(enabled)
            } else {
                val result = moduleBridge.syncEnabled(enabled)
                withContext(Dispatchers.IO) {
                    com.suanran.dreambox.feature.settings.presentation.module.MitmManager
                        .sync(context, enabled)
                }
                result
            }
        }
    }

    /** 同步失败后尽力把路由/引擎同步回回滚后的磁盘状态。 */
    suspend fun resyncBestEffort() {
        runCatching { syncModules() }
            .onFailure { Log.w("ModuleToggle", "回滚后重同步仍失败", it) }
    }

    fun installModule(def: ModuleDef) {
        scope.launch {
            moduleMutex.withLock {
                busyModuleId = def.id
                // 回滚快照：原定义与开关（重装场景）。
                val snapshot = withContext(Dispatchers.IO) {
                    moduleStore.installedDef(def.id) to moduleStore.isEnabled(def.id)
                }
                try {
                    moduleStore.install(def)
                    moduleStore.setEnabled(def.id, true)
                    val result = syncModules()
                    Toast.makeText(
                        context,
                        if (result.reapplied) {
                            "${def.name} 已安装并启用"
                        } else {
                            "${def.name} 已安装并启用（当前无活动配置，选定配置后生效）"
                        },
                        Toast.LENGTH_SHORT,
                    ).show()
                } catch (t: Throwable) {
                    // A-06：同步失败回滚文件与开关，不留“已启用但没生效”。
                    if (snapshot.first != null) {
                        runCatching { moduleStore.restore(snapshot.first!!, snapshot.second) }
                    } else {
                        runCatching { moduleStore.uninstall(def.id) }
                    }
                    resyncBestEffort()
                    Toast.makeText(context, "安装失败，已回滚：${t.message}", Toast.LENGTH_LONG)
                        .show()
                } finally {
                    busyModuleId = null
                    refreshTick++
                }
            }
        }
    }

    fun toggleModule(def: ModuleDef, on: Boolean, enabledBefore: Boolean) {
        scope.launch {
            moduleMutex.withLock {
                busyModuleId = def.id
                try {
                    // A-06：先写盘成功才乐观翻转；写盘失败开关不动。
                    moduleStore.setEnabled(def.id, on)
                    moduleEnabledOverride = moduleEnabledOverride + (def.id to on)
                    val result = syncModules()
                    if (!result.reapplied && on) {
                        Toast.makeText(
                            context,
                            "${def.name} 已启用（当前无活动配置，选定配置后生效）",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                } catch (t: Throwable) {
                    // A-06：同步失败/超时回滚开关到拨动前状态并重同步。
                    runCatching { moduleStore.setEnabled(def.id, enabledBefore) }
                    resyncBestEffort()
                    Toast.makeText(
                        context,
                        "切换失败，已回滚：${t.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                } finally {
                    busyModuleId = null
                    moduleEnabledOverride = moduleEnabledOverride - def.id
                    refreshTick++
                }
            }
        }
    }

    fun runPanel(def: ModuleDef, panel: PanelDef) {
        panelBusyId = panel.id
        panelResultText = null
        scope.launch {
            try {
                val result = panelRunner.run(def, panel)
                // A-23：脚本 console 日志一并展示，排障能看到。
                val logsText = if (result.logs.isEmpty()) {
                    ""
                } else {
                    "\n— 日志 —\n" + result.logs.joinToString("\n")
                }
                panelResultText = when {
                    result.ok && result.content.isNotBlank() ->
                        "${result.title}\n${result.content}$logsText"
                    result.ok -> result.title + logsText
                    else -> "面板运行失败：${result.error ?: "未知错误"}$logsText"
                }
            } catch (t: Throwable) {
                panelResultText = "面板运行失败：${t.message}"
            } finally {
                panelBusyId = null
            }
        }
    }

    fun deleteModule(def: ModuleDef) {
        scope.launch {
            moduleMutex.withLock {
                busyModuleId = def.id
                val snapshot = withContext(Dispatchers.IO) {
                    moduleStore.installedDef(def.id) to moduleStore.isEnabled(def.id)
                }
                try {
                    moduleStore.uninstall(def.id)
                    syncModules()
                    Toast.makeText(context, "已删除 ${def.name}", Toast.LENGTH_SHORT).show()
                } catch (t: Throwable) {
                    if (snapshot.first != null) {
                        runCatching { moduleStore.restore(snapshot.first!!, snapshot.second) }
                        resyncBestEffort()
                    }
                    Toast.makeText(context, "删除失败，已回滚：${t.message}", Toast.LENGTH_LONG)
                        .show()
                } finally {
                    busyModuleId = null
                    refreshTick++
                }
            }
        }
    }

    fun updateModule(def: ModuleDef) {
        scope.launch {
            moduleMutex.withLock {
                busyModuleId = def.id
                val snapshot = withContext(Dispatchers.IO) {
                    moduleStore.installedDef(def.id) to moduleStore.isEnabled(def.id)
                }
                try {
                    moduleStore.update(def)
                    syncModules()
                    Toast.makeText(
                        context,
                        "${def.name} 已更新到 v${def.version}",
                        Toast.LENGTH_SHORT,
                    ).show()
                } catch (t: Throwable) {
                    if (snapshot.first != null) {
                        runCatching { moduleStore.restore(snapshot.first!!, snapshot.second) }
                        resyncBestEffort()
                    }
                    Toast.makeText(context, "更新失败，已回滚：${t.message}", Toast.LENGTH_LONG)
                        .show()
                } finally {
                    busyModuleId = null
                    refreshTick++
                }
            }
        }
    }

    // A-04：进模块页时按磁盘开关重同步一次（切配置/重启后绑定与引擎对齐；
    // 聚合覆写已绑全部配置，这里主要补引擎与链尾位置）。
    LaunchedEffect(Unit) {
        val anyEnabled = withContext(Dispatchers.IO) {
            runCatching { moduleStore.listInstalled().any { it.enabled } }
                .getOrDefault(false)
        }
        if (anyEnabled) {
            runCatching { moduleMutex.withLock { syncModules() } }
                .onFailure {
                    Toast.makeText(
                        context,
                        "模块规则重同步失败：${it.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
        }
    }

    // 模块页关掉显示开关的包不在这里出现（去模块页或已隐藏的模块页恢复）。
    val packHidden = remember(refreshTick) { loadHiddenSections(mmkv, PACKS_VISIBILITY_SCOPE) }
    val visiblePacks = PackStore.REGISTRY.filter { it.id !in packHidden }.distinctBy { it.id }

    fun openPack(def: PackDef) {
        // 未装/版本不符/文件损坏时不打开空包目录，先提示去下载（isInstalled 校验 marker+dex+index）。
        if (!store.isInstalled(def)) {
            Toast.makeText(context, "${def.name} 未安装或文件不完整，请先下载", Toast.LENGTH_LONG).show()
            refreshTick++
            return
        }
        val intent = Intent().apply {
            setClassName(context.packageName, "com.suanran.dreambox.presentation.pack.PackHostActivity")
            putExtra("pack_id", def.id)
            putExtra("pack_name", def.name)
            putExtra("pack_dir", store.dirOf(def.id).absolutePath)
            putExtra("pack_entry_class", def.entryClass)
        }
        context.startActivity(intent)
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "插件",
                scrollBehavior = scrollBehavior,
                navigationIcon = { NavigationBackIcon(navigator = navigator) },
                actions = { com.suanran.dreambox.presentation.component.help.ModuleHelpAction("packs") },
            )
        },
    ) { innerPadding ->
        val mainLikePadding = rememberStandalonePageMainPadding()
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(innerPadding, mainLikePadding),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Text(
                    text = "本体只带核心代理功能，重型功能按需下载。下完立刻能用，删掉立刻腾空间。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            // 1.200 分页签：点一下直达，不用滑过另一区。复用 PackActionButton 当页签，选中实心、未选描边。
            item {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                ) {
                    PackActionButton(
                        text = "模块市场 ${displayModuleDefs.size}",
                        filled = selectedTab == 0,
                        modifier = Modifier.weight(1f),
                    ) { selectedTab = 0 }
                    PackActionButton(
                        text = "功能包 ${visiblePacks.size}",
                        filled = selectedTab == 1,
                        modifier = Modifier.weight(1f),
                    ) { selectedTab = 1 }
                }
            }
            // ── 模块市场（Loon 式轻模块）：纯规则包，开关即生效 ──
            if (selectedTab == 0) {
            item {
                Text(
                    text = "模块市场",
                    style = MiuixTheme.textStyles.title4,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            item {
                Text(
                    text = if (marketFromRemote) "轻模块是纯规则包：一键安装，开关当场生效，删掉就干净移除。"
                    else "轻模块是纯规则包：一键安装，开关当场生效，删掉就干净移除。（远程索引暂不可达，当前显示内置种子）",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) {
                        TextField(
                            value = moduleUrlText,
                            onValueChange = { moduleUrlText = it },
                            label = "粘贴模块 https 链接安装…",
                            useLabelAsPlaceholder = true,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        PackActionButton(
                            text = if (busyModuleId == "__url__") "安装中…" else "从链接安装",
                            filled = true,
                            enabled = busyModuleId == null && moduleUrlText.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val url = moduleUrlText.trim()
                            busyModuleId = "__url__"
                            scope.launch {
                                try {
                                    // A-14：先拉取解析，进权限预览，确认后才安装启用。
                                    pendingInstall = moduleStore.fetchFromUrl(url)
                                    moduleUrlText = ""
                                } catch (t: Throwable) {
                                    Toast.makeText(context, "拉取失败：${t.message}", Toast.LENGTH_LONG).show()
                                } finally {
                                    busyModuleId = null
                                }
                            }
                        }
                    }
                }
            }
            // A-14：安装前权限预览——解密域名、脚本、远程规则源先说清，确认才装。
            pendingInstall?.let { pending ->
                item {
                    GlassCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) {
                            Text(
                                text = "确认安装「${pending.name}」v${pending.version}？",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = bocchiTitleColor(),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = buildString {
                                    append("规则 ${pending.rules.size} 条")
                                    if (pending.ruleProviders.isNotEmpty()) {
                                        append("\n远程规则源：")
                                        append(
                                            pending.ruleProviders.values
                                                .joinToString("、") { it.url },
                                        )
                                    }
                                    if (pending.scriptings.isNotEmpty()) {
                                        append("\nMITM 脚本 ${pending.scriptings.size} 条")
                                        append("\n将解密域名：")
                                        append(pending.mitmIncludes.joinToString("、"))
                                        if (pending.mitmExcludes.isNotEmpty()) {
                                            append("\n排除域名：")
                                            append(pending.mitmExcludes.joinToString("、"))
                                        }
                                        val remoteScripts = pending.scriptings
                                            .map { it.scriptUrl }
                                            .filter { it.isNotEmpty() }
                                        if (remoteScripts.isNotEmpty()) {
                                            append("\n远程脚本（运行时拉取，源站可更新内容）：")
                                            append(remoteScripts.joinToString("、"))
                                        }
                                    }
                                    if (pending.panels.isNotEmpty()) {
                                        append("\n面板脚本 ${pending.panels.size} 个")
                                    }
                                },
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = bocchiSummaryColor(),
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                PackActionButton(
                                    text = "确认安装并启用",
                                    filled = true,
                                    enabled = busyModuleId == null,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    pendingInstall = null
                                    installModule(pending)
                                }
                                PackActionButton(
                                    text = "取消",
                                    filled = false,
                                    enabled = busyModuleId == null,
                                    modifier = Modifier.weight(1f),
                                ) { pendingInstall = null }
                            }
                        }
                    }
                }
            }
            // ── 简单列表（1.202）：一行一卡，点行预览安装/拨开关。──
            item {
                val enabledCount = displayModuleDefs.count { def ->
                    moduleEnabledOverride[def.id]
                        ?: (installedModules.find { it.def.id == def.id }?.enabled == true)
                }
                Text(
                    text = "共 ${displayModuleDefs.size} 个模块 · 已启用 $enabledCount 个 · 规则 ${displayModuleDefs.sumOf { it.rules.size }} 条",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            items(displayModuleDefs.size, key = { displayModuleDefs[it].id }) { index ->
                val def = displayModuleDefs[index]
                val installed = installedModules.any { it.def.id == def.id }
                val enabled = (moduleEnabledOverride[def.id]
                    ?: (installedModules.find { it.def.id == def.id }?.enabled == true)) && installed
                // A-07：任一模块操作进行中，全部行禁用，防并发覆盖。
                val busy = busyModuleId != null
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    ModuleSimpleRow(
                        def = def,
                        enabled = enabled,
                        installed = installed,
                        busy = busy,
                        onTap = {
                            if (selectedModuleId != def.id) panelResultText = null
                            selectedModuleId = def.id
                            // A-14：未装先预览权限，确认后才安装启用。
                            if (installed) {
                                toggleModule(def, !enabled, enabled)
                            } else {
                                pendingInstall = def
                            }
                        },
                    )
                }
            }
            // ── 选中模块的详情卡（玻璃卡）──
            item {
                val selectedDef = displayModuleDefs.find { it.id == selectedModuleId }
                    ?: displayModuleDefs.firstOrNull()
                if (selectedDef != null) {
                    val installed = installedModules.find { it.def.id == selectedDef.id }
                    val enabled = moduleEnabledOverride[selectedDef.id]
                        ?: (installed?.enabled == true)
                    val busy = busyModuleId != null
                    // A-20：只有市场版本更新才提示更新，旧版不提示（防降级）。
                    val hasUpdate = installed != null &&
                        ModuleDef.compareVersions(selectedDef.version, installed.def.version) > 0
                    ModuleDetailCard(
                        def = installed?.def ?: selectedDef,
                        installed = installed != null,
                        enabled = enabled,
                        hasUpdate = hasUpdate,
                        updateVersion = if (hasUpdate) selectedDef.version else null,
                        busy = busy,
                        onInstall = { pendingInstall = selectedDef },
                        onUpdate = { updateModule(selectedDef) },
                        onToggle = { toggleModule(selectedDef, !enabled, enabled) },
                        onDelete = { deleteModule(selectedDef) },
                        panelBusyId = panelBusyId,
                        panelResultText = panelResultText,
                        // A-23/A-29：面板用已装定义运行（参数值/版本与脚本一致）。
                        onRunPanel = { panel ->
                            runPanel(installed?.def ?: selectedDef, panel)
                        },
                        onArgumentChange = { key, value ->
                            val base = installed?.def ?: selectedDef
                            scope.launch {
                                moduleMutex.withLock {
                                    busyModuleId = base.id
                                    try {
                                        moduleStore.saveDef(
                                            base.copy(
                                                argumentValues =
                                                    base.argumentValues + (key to value),
                                            ),
                                        )
                                        syncModules()
                                    } catch (t: Throwable) {
                                        runCatching {
                                            moduleStore.restore(
                                                base,
                                                moduleStore.isEnabled(base.id),
                                            )
                                        }
                                        resyncBestEffort()
                                        Toast.makeText(
                                            context,
                                            "参数保存失败，已回滚：${t.message}",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    } finally {
                                        busyModuleId = null
                                        refreshTick++
                                    }
                                }
                            }
                        },
                        onInstallCa = {
                            scope.launch {
                                val message = try {
                                    withContext(Dispatchers.IO) {
                                        com.suanran.dreambox.feature.settings.presentation.module
                                            .MitmManager.installCaToSystemStore(context)
                                    }
                                } catch (t: Throwable) {
                                    "装 CA 失败：${t.message}"
                                }
                                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                            }
                        },
                        onMitmSelfCheck = {
                            scope.launch {
                                val report = try {
                                    // 不查运行时规则表：queryRules 会 connectCurrentBackend，
                                    // 真机实测点自检就把连接断了（2026-12-14）。
                                    moduleBridge.selfCheck() +
                                        "\n代理运行中：" + (if (connectionRepo.isRunning.value) "是" else "否") +
                                        "\n" + withContext(Dispatchers.IO) {
                                            com.suanran.dreambox.feature.settings.presentation.module
                                                .MitmManager.selfCheck(context)
                                        }
                                } catch (t: Throwable) {
                                    "自检失败：${t.message}"
                                }
                                val clipboard = context.getSystemService(
                                    android.content.Context.CLIPBOARD_SERVICE,
                                ) as android.content.ClipboardManager
                                clipboard.setPrimaryClip(
                                    android.content.ClipData.newPlainText("Dreambox MITM selfcheck", report),
                                )
                                Toast.makeText(context, report, Toast.LENGTH_LONG).show()
                            }
                        },
                        onCopyMitmLog = {
                            scope.launch {
                                val log = withContext(Dispatchers.IO) {
                                    com.suanran.dreambox.feature.settings.presentation.module
                                        .MitmManager.logTail(context)
                                }
                                val clipboard = context.getSystemService(
                                    android.content.Context.CLIPBOARD_SERVICE,
                                ) as android.content.ClipboardManager
                                clipboard.setPrimaryClip(
                                    android.content.ClipData.newPlainText("Dreambox MITM log", log),
                                )
                                Toast.makeText(context, "MITM 日志已复制", Toast.LENGTH_SHORT).show()
                            }
                        },
                        onCopyCa = {
                            scope.launch {
                                try {
                                    val pem = withContext(Dispatchers.IO) {
                                        com.suanran.dreambox.feature.settings.presentation.module
                                            .MitmManager.ensureCa(context)
                                    }
                                    val clipboard = context.getSystemService(
                                        android.content.Context.CLIPBOARD_SERVICE,
                                    ) as android.content.ClipboardManager
                                    clipboard.setPrimaryClip(
                                        android.content.ClipData.newPlainText("Dreambox MITM CA", pem),
                                    )
                                    Toast.makeText(
                                        context,
                                        "CA 证书已复制，装进系统证书库后 MITM 脚本才能解密",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                } catch (t: Throwable) {
                                    Toast.makeText(context, "CA 生成失败：${t.message}", Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                    )
                }
            }
            } // selectedTab == 0：模块市场
            // ── 功能包（原有重型功能包，原样保留）──
            if (selectedTab == 1) {
            item {
                Text(
                    text = "功能包",
                    style = MiuixTheme.textStyles.title4,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            if (PackStore.REGISTRY.isEmpty()) {
                item {
                    Text(
                        text = "暂无可用插件。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    )
                }
            }
            if (visiblePacks.isEmpty() && PackStore.REGISTRY.isNotEmpty()) {
                item {
                    Text(
                        text = "插件都已隐藏，去「模块」页把开关打开就能恢复。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    )
                }
            }
            items(visiblePacks.size, key = { visiblePacks[it].id }) { index ->
                val def = visiblePacks[index]
                @Suppress("UNUSED_EXPRESSION") refreshTick
                val installed = remember(refreshTick, def.id) { store.isInstalled(def) }
                val installedBytes = remember(refreshTick, def.id) { store.installedSize(def.id) }
                val hasOldVersion = !installed && installedBytes > 0L
                val busy = busyId == def.id
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.13f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(text = packIcon(def.id), fontSize = 23.sp)
                            }
                            Spacer(modifier = Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = def.name,
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = BocchiTextDark,
                                )
                                Spacer(modifier = Modifier.height(3.dp))
                                when {
                                    busy -> PackStatusLine(progressText.ifBlank { "处理中…" }, ok = false)
                                    installed -> PackStatusLine("已安装", ok = true)
                                    hasOldVersion -> PackStatusLine("可更新", ok = false)
                                    else -> PackStatusLine("未安装", ok = false)
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(BocchiTextGray.copy(alpha = 0.12f))
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = "v${def.version}",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = BocchiTextGray,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = def.summary,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = BocchiTextGray,
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = if (installed || hasOldVersion) "占用 ${formatSize(installedBytes)}" else "下载 ${def.sizeText}",
                                fontSize = 12.5.sp,
                                color = BocchiTextGray,
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        if (installed) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                PackActionButton(
                                    text = "打开",
                                    filled = true,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                ) { openPack(def) }
                                PackActionButton(
                                    text = "删除",
                                    filled = false,
                                    danger = true,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    // uninstall 返回是否真删干净，失败不假报已删除。
                                    val removed = store.uninstall(def.id)
                                    refreshTick++
                                    Toast.makeText(
                                        context,
                                        if (removed) "已删除 ${def.name}"
                                        else "删除 ${def.name} 失败，文件可能仍占用空间，请稍后重试",
                                        if (removed) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                        } else {
                            PackActionButton(
                                text = when {
                                    busy -> progressText.ifBlank { "下载中…" }
                                    hasOldVersion -> "更新到 v${def.version}"
                                    else -> "下载"
                                },
                                filled = true,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                busyId = def.id
                                progressText = "下载中…"
                                scope.launch {
                                    try {
                                        store.install(def) { p ->
                                            progressText = if (p >= 0f) "下载中 ${(p * 100).toInt()}%" else "下载中…"
                                        }
                                        Toast.makeText(context, "${def.name} 已安装", Toast.LENGTH_SHORT).show()
                                    } catch (t: Throwable) {
                                        Toast.makeText(context, "下载失败：${t.message}", Toast.LENGTH_LONG).show()
                                    } finally {
                                        busyId = null
                                        refreshTick++
                                    }
                                }
                            }
                        }
                    }
                }
            }
            } // selectedTab == 1：功能包
        }
    }
}

/** 玻璃磁吸悬浮卡（1.202，插件页专用）：半透明卡面 + 20dp 圆角 + 细亮边 + 悬浮阴影。
 * 卡与卡之间靠列表 16dp 间距隔开，不连成一长条；只在插件页内用，不动全 App 主题。 */
@Composable
private fun GlassCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier = modifier
            .shadow(8.dp, shape)
            .clip(shape)
            .background(MiuixTheme.colorScheme.surface.copy(alpha = 0.55f))
            .border(1.dp, Color.White.copy(alpha = 0.18f), shape),
    ) {
        content()
    }
}

private val ModuleSwitchGold = Color(0xFFF2C46B)
private val ModulePink = Color(0xFFF48FB1)

/** 开关只画样子，不接点按（1.190 教训：父子双 clickable 嵌套会丢点按；整行点按只走 Row 的 onTap）。 */
@Composable
private fun ModuleSwitchVisual(on: Boolean) {
    Box(
        modifier = Modifier
            .size(40.dp, 24.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(
                brush = if (on) Brush.horizontalGradient(listOf(ModuleSwitchGold, ModulePink))
                else SolidColor(Color(0xFF82808C).copy(alpha = 0.45f))
            ),
    ) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .offset(x = if (on) 19.dp else 3.dp, y = 3.dp)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

/** 模块简单行（1.202）：名字 + 规则数/状态 + 右边开关，无分类、无仓鼠、无动画。 */
@Composable
private fun ModuleSimpleRow(
    def: ModuleDef,
    enabled: Boolean,
    installed: Boolean,
    busy: Boolean,
    onTap: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !busy, onClick = onTap)
            .padding(horizontal = 18.dp, vertical = 14.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = def.name,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = bocchiTitleColor(),
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = when {
                    busy -> "处理中…"
                    enabled -> "已启用 · 规则 ${def.rules.size} 条"
                    installed -> "未启用 · 规则 ${def.rules.size} 条"
                    else -> "未安装 · 规则 ${def.rules.size} 条"
                },
                fontSize = 13.sp,
                color = if (enabled) ColorGreen else bocchiSummaryColor(),
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        ModuleSwitchVisual(on = enabled)
    }
}

@Composable
private fun ModuleDetailCard(
    def: ModuleDef,
    installed: Boolean,
    enabled: Boolean,
    hasUpdate: Boolean,
    updateVersion: String? = null,
    busy: Boolean,
    onInstall: () -> Unit,
    onUpdate: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    panelBusyId: String? = null,
    panelResultText: String? = null,
    onRunPanel: (PanelDef) -> Unit = {},
    onArgumentChange: (String, String) -> Unit = { _, _ -> },
    onCopyCa: () -> Unit = {},
    onInstallCa: () -> Unit = {},
    onCopyMitmLog: () -> Unit = {},
    onMitmSelfCheck: () -> Unit = {},
) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.fillMaxWidth().padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.13f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "🧩", fontSize = 23.sp)
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = def.name,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = bocchiTitleColor(),
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    when {
                        busy -> PackStatusLine("处理中…", ok = false)
                        installed && enabled -> PackStatusLine("已安装 · 已启用", ok = true)
                        installed -> PackStatusLine("已安装 · 未启用", ok = false)
                        else -> PackStatusLine("未安装", ok = false)
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(BocchiTextGray.copy(alpha = 0.12f))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = "v${def.version}",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = BocchiTextGray,
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = def.desc,
                fontSize = 13.sp,
                lineHeight = 20.sp,
                color = bocchiSummaryColor(),
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "${def.category} · 规则 ${def.rules.size} 条 · ${def.author}",
                fontSize = 12.5.sp,
                color = bocchiSummaryColor(),
            )
            if (def.scriptings.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = buildString {
                        append("MITM 脚本 ${def.scriptings.size} 条 · 解密 ")
                        append(def.mitmIncludes.joinToString("、"))
                        if (def.mitmExcludes.isNotEmpty()) {
                            append("\n排除 ")
                            append(def.mitmExcludes.joinToString("、"))
                        }
                        val remoteScripts = def.scriptings.map { it.scriptUrl }
                            .filter { it.isNotEmpty() }
                        if (remoteScripts.isNotEmpty()) {
                            append("\n远程脚本：")
                            append(remoteScripts.joinToString("、"))
                        }
                    },
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = bocchiSummaryColor(),
                )
            }
            if (def.ruleProviders.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "远程规则源：" +
                        def.ruleProviders.values.joinToString("、") { it.url },
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = bocchiSummaryColor(),
                )
            }
            if (installed && def.arguments.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = "参数（点值切换）",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = bocchiTitleColor(),
                )
                def.arguments.forEach { argument ->
                    val current = def.argumentValues[argument.key] ?: argument.defaultValue
                    Spacer(modifier = Modifier.height(8.dp))
                    PackActionButton(
                        text = "${argument.name}：$current",
                        filled = false,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val choices = argument.options.ifEmpty {
                            if (argument.defaultValue == "true" || argument.defaultValue == "false") {
                                listOf("true", "false")
                            } else {
                                listOf(argument.defaultValue)
                            }
                        }
                        val next = choices[(choices.indexOf(current) + 1).mod(choices.size)]
                        onArgumentChange(argument.key, next)
                    }
                }
            }
            if (installed && def.scriptings.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                var mitmStatus by remember(def.id) { mutableStateOf("MITM 状态读取中…") }
                LaunchedEffect(def.id) {
                    mitmStatus = withContext(Dispatchers.IO) {
                        com.suanran.dreambox.feature.settings.presentation.module
                            .MitmManager.statusText()
                    }
                }
                Text(
                    text = mitmStatus,
                    fontSize = 12.5.sp,
                    lineHeight = 18.sp,
                    color = bocchiSummaryColor(),
                )
                Spacer(modifier = Modifier.height(8.dp))
                PackActionButton(
                    text = "装 CA 到系统证书库（root）",
                    filled = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { onInstallCa() }
                Spacer(modifier = Modifier.height(8.dp))
                PackActionButton(
                    text = "复制 MITM CA 证书",
                    filled = false,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { onCopyCa() }
                Spacer(modifier = Modifier.height(8.dp))
                PackActionButton(
                    text = "复制 MITM 日志",
                    filled = false,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { onCopyMitmLog() }
                Spacer(modifier = Modifier.height(8.dp))
                PackActionButton(
                    text = "MITM 自检（复制结果）",
                    filled = false,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { onMitmSelfCheck() }
            }
            if (installed) {
                Spacer(modifier = Modifier.height(12.dp))
                // 开关只用 PackActionButton（Box + clickable），这是卡片里唯一一直能点的按钮。
                PackActionButton(
                    text = if (enabled) "已启用，点击关闭" else "启用",
                    filled = !enabled,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { onToggle() }
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (hasUpdate) {
                        PackActionButton(
                            // A-29：显示市场新版本号，不是已装旧版。
                            text = "更新到 v${updateVersion ?: def.version}",
                            filled = true,
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                        ) { onUpdate() }
                    }
                    PackActionButton(
                        text = "删除",
                        filled = false,
                        danger = true,
                        enabled = !busy,
                        modifier = Modifier.weight(1f),
                    ) { onDelete() }
                }
                if (def.panels.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    def.panels.forEach { panel ->
                        PackActionButton(
                            text = if (panelBusyId == panel.id) "运行中…" else "面板：${panel.title}",
                            filled = false,
                            enabled = !busy && panelBusyId == null,
                            modifier = Modifier.fillMaxWidth(),
                        ) { onRunPanel(panel) }
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    panelResultText?.let { resultText ->
                        Text(
                            text = resultText,
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = bocchiTitleColor(),
                        )
                    }
                }
            } else {
                Spacer(modifier = Modifier.height(12.dp))
                PackActionButton(
                    text = if (busy) "安装中…" else "安装",
                    filled = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { onInstall() }
            }
        }
    }
}


private val ColorGreen = Color(0xFF43A047)
private val ColorDanger = Color(0xFFD9534F)

