package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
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
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.util.ConfigSaveMode
import com.suanran.dreambox.core.util.ConfigVersionStore
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.core.util.ToolboxPrefs
import com.suanran.dreambox.presentation.component.dialog.AppDialog
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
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
 * 配置版本记录（工具箱第 10 项）。
 * 每次配置成功保存/更新后自动留一版快照（config.yaml 原文），每个配置
 * 最多 20 版。点一版看它与当前配置的行级 diff，点回滚把快照写回并请求
 * 代理重载；下次手动更新订阅会重新拉取并产生新快照。
 */
@Composable
fun ConfigVersionsScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profilesRepo: ProfileRepositoryContract = koinInject()
    val controller: NetworkSettingsControllerContract = koinInject()

    var profiles by remember { mutableStateOf<List<Profile>>(emptyList()) }
    var selectedUuid by remember { mutableStateOf<String?>(null) }
    var versions by remember { mutableStateOf<List<ConfigVersionStore.Version>>(emptyList()) }
    var selectedTs by remember { mutableStateOf<Long?>(null) }
    var diffLines by remember { mutableStateOf<List<ConfigVersionStore.DiffLine>>(emptyList()) }
    var diffLoaded by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    // 1.254：保存方式（询问 / 总是保存 / 先看预览）+ 确认弹窗状态。
    // 只管手动留版与回滚：保存配置时的自动快照不受影响，仍是每次成功保存都留版。
    var saveMode by remember { mutableStateOf(ConfigSaveMode.ASK) }
    var showSnapshotConfirm by remember { mutableStateOf(false) }
    var previewArmed by remember { mutableStateOf(false) }
    var rollbackConfirmTs by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(Unit) {
        saveMode = ToolboxPrefs.getConfigSaveMode(context)
        profiles = withContext(Dispatchers.IO) {
            runCatching { profilesRepo.queryAllProfiles() }.getOrDefault(emptyList())
        }
        profiles.firstOrNull { it.active }?.let { selectedUuid = it.uuid.toString() }
    }

    LaunchedEffect(selectedUuid) {
        val uuid = selectedUuid ?: return@LaunchedEffect
        versions = withContext(Dispatchers.IO) { ConfigVersionStore.list(context.filesDir, uuid) }
        selectedTs = null
        diffLines = emptyList()
        diffLoaded = false
        previewArmed = false
    }

    fun loadDiff(ts: Long) {
        val uuid = selectedUuid ?: return
        selectedTs = ts
        diffLoaded = false
        scope.launch {
            val lines = withContext(Dispatchers.IO) {
                val old = ConfigVersionStore.readContent(context.filesDir, uuid, ts) ?: ""
                val cur = ConfigVersionStore.currentContent(context.filesDir, uuid) ?: ""
                if (old.isEmpty() && cur.isEmpty()) emptyList() else ConfigVersionStore.diff(old, cur)
            }
            diffLines = lines
            diffLoaded = true
        }
    }

    fun rollback(ts: Long) {
        val uuid = selectedUuid ?: return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                ConfigVersionStore.rollback(context.filesDir, uuid, ts)
            }
            if (ok) {
                controller.requestRestartIfRunning()
                val profileName = profiles.firstOrNull { it.uuid.toString() == uuid }?.name ?: uuid
                withContext(Dispatchers.IO) {
                    ToolboxEvents.record(context, "config", "配置回滚", "$profileName → ${ConfigVersionStore.formatTime(ts)}")
                }
                message = "已回滚到 ${ConfigVersionStore.formatTime(ts)}，代理在运行时已请求重载"
                loadDiff(ts)
            } else {
                message = "回滚失败：快照文件不在了"
            }
        }
    }

    fun doSnapshot() {
        val uuid = selectedUuid ?: return
        scope.launch {
            val v = withContext(Dispatchers.IO) {
                val name = profiles.firstOrNull { it.uuid.toString() == uuid }?.name ?: ""
                ConfigVersionStore.snapshot(context.filesDir, uuid, name)
            }
            message = if (v != null) "已手动留一版：${ConfigVersionStore.formatTime(v.timestampMillis)}" else "快照失败：当前 config.yaml 不在或为空"
            versions = withContext(Dispatchers.IO) {
                ConfigVersionStore.list(context.filesDir, uuid)
            }
        }
    }

    /** 按保存方式决定手动留版的流程：询问先弹确认，预览先看与上一版的 diff 再点一次。 */
    fun requestSnapshot() {
        when (saveMode) {
            ConfigSaveMode.ALWAYS -> doSnapshot()
            ConfigSaveMode.ASK -> showSnapshotConfirm = true
            ConfigSaveMode.PREVIEW -> {
                if (previewArmed) {
                    previewArmed = false
                    doSnapshot()
                } else {
                    val latest = versions.firstOrNull()
                    if (latest == null) {
                        doSnapshot()
                    } else {
                        loadDiff(latest.timestampMillis)
                        previewArmed = true
                        message = "预览：页面最下方是与上一版的 diff，确认没问题再点一次“手动留一版”。"
                    }
                }
            }
        }
    }

    fun requestRollback(ts: Long) {
        if (saveMode == ConfigSaveMode.ASK) {
            rollbackConfirmTs = ts
        } else {
            rollback(ts)
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "配置版本记录",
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
                    text = "每次保存/更新配置自动留一版，最多 20 版。点一版看与当前配置的 diff，点回滚写回并重载代理。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            // 1.254：保存方式只管手动留版与回滚（询问 / 总是保存 / 先看预览）。
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Text(text = "保存方式（只管手动留版与回滚）")
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ToolboxChip(
                                label = "询问",
                                selected = saveMode == ConfigSaveMode.ASK,
                                onClick = {
                                    saveMode = ConfigSaveMode.ASK
                                    ToolboxPrefs.setConfigSaveMode(context, ConfigSaveMode.ASK)
                                },
                            )
                            ToolboxChip(
                                label = "总是保存",
                                selected = saveMode == ConfigSaveMode.ALWAYS,
                                onClick = {
                                    saveMode = ConfigSaveMode.ALWAYS
                                    ToolboxPrefs.setConfigSaveMode(context, ConfigSaveMode.ALWAYS)
                                },
                            )
                            ToolboxChip(
                                label = "先看预览",
                                selected = saveMode == ConfigSaveMode.PREVIEW,
                                onClick = {
                                    saveMode = ConfigSaveMode.PREVIEW
                                    ToolboxPrefs.setConfigSaveMode(context, ConfigSaveMode.PREVIEW)
                                },
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = when (saveMode) {
                                ConfigSaveMode.ASK -> "手动留版、回滚前先弹确认。"
                                ConfigSaveMode.ALWAYS -> "手动留版、回滚直接执行，不确认。"
                                ConfigSaveMode.PREVIEW -> "手动留版前先看与上一版的 diff，确认后再点一次。"
                            },
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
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
                        Text(text = "配置")
                        Spacer(modifier = Modifier.height(8.dp))
                        if (profiles.isEmpty()) {
                            Text(text = "没有读到配置。")
                        } else {
                            profiles.forEach { p ->
                                val isSelected = selectedUuid == p.uuid.toString()
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(
                                            if (isSelected) MiuixTheme.colorScheme.primary.copy(alpha = 0.08f)
                                            else Color.Transparent,
                                        )
                                        .clickable { selectedUuid = p.uuid.toString() }
                                        .padding(horizontal = 12.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (isSelected) "●" else "○",
                                        fontSize = 13.sp,
                                        color = if (isSelected) MiuixTheme.colorScheme.primary
                                        else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = p.name + if (p.active) "（当前）" else "",
                                        fontSize = 15.sp,
                                        color = MiuixTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(colors = ButtonDefaults.buttonColorsPrimary(),
                                onClick = { requestSnapshot() },
                            ) {
                                Text(
                                    text = if (saveMode == ConfigSaveMode.PREVIEW && previewArmed) "确认留版" else "手动留一版",
                                    color = MiuixTheme.colorScheme.onPrimary,
                                )
                            }
                        }
                    }
                }
            }
            if (versions.isEmpty() && selectedUuid != null) {
                item {
                    BocchiCard {
                        Text(
                            text = "这个配置还没有版本：下次保存/更新成功后会自动留一版，也可以点“手动留一版”。",
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
            versions.forEach { v ->
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "${ConfigVersionStore.formatTime(v.timestampMillis)} · ${formatSize(v.sizeBytes)} · ${v.sha8}")
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { loadDiff(v.timestampMillis) }) {
                                    Text(text = "看 diff", color = MiuixTheme.colorScheme.onSurface)
                                }
                                Button(colors = ButtonDefaults.buttonColorsPrimary(), onClick = { requestRollback(v.timestampMillis) }) {
                                    Text(text = "回滚到这版", color = MiuixTheme.colorScheme.onPrimary)
                                }
                            }
                        }
                    }
                }
            }
            if (diffLoaded && selectedTs != null) {
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            // 1.254：diff 头带改动行数（+N −M），一眼知道这版改了多少，
                            // 不用逐行数。
                            val added = diffLines.count { it.kind == '+' }
                            val removed = diffLines.count { it.kind == '-' }
                            Text(text = "与当前配置的 diff（${ConfigVersionStore.formatTime(selectedTs!!)}）")
                            if (diffLines.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "+$added 行 −$removed 行 · 共 ${added + removed} 行改动",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            if (diffLines.isEmpty()) {
                                Text(text = "内容没有变化（可能已经是这版）。")
                            } else {
                                diffLines.forEach { line ->
                                    Text(text = "${line.kind} ${line.text}")
                                }
                            }
                        }
                    }
                }
            }
        }

        // 1.254：询问模式的确认弹窗（手动留版 / 回滚）。
        AppDialog(
            show = showSnapshotConfirm,
            title = "留一版快照？",
            onDismissRequest = { showSnapshotConfirm = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "把当前配置留一版快照，之后可以看 diff、回滚。",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        showSnapshotConfirm = false
                        doSnapshot()
                    },
                ) {
                    Text(text = "留一版", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
        val confirmRollbackTs = rollbackConfirmTs
        AppDialog(
            show = confirmRollbackTs != null,
            title = "回滚到这版？",
            onDismissRequest = { rollbackConfirmTs = null },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "把 ${confirmRollbackTs?.let { ConfigVersionStore.formatTime(it) } ?: ""} 的快照写回当前配置，代理在运行时会请求重载。",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        val ts = confirmRollbackTs
                        rollbackConfirmTs = null
                        if (ts != null) rollback(ts)
                    },
                ) {
                    Text(text = "回滚", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    if (bytes < 1024 * 1024) return "%.1f KB".format(bytes / 1024.0)
    return "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
