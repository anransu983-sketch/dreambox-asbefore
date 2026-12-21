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
import android.app.Activity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import kotlinx.coroutines.Job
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
    var profilesLoaded by remember { mutableStateOf(false) }
    var profilesError by remember { mutableStateOf(false) }
    var selectedUuid by remember { mutableStateOf<String?>(null) }
    var versions by remember { mutableStateOf<List<ConfigVersionStore.Version>>(emptyList()) }
    var selectedTs by remember { mutableStateOf<Long?>(null) }
    var diffLines by remember { mutableStateOf<List<ConfigVersionStore.DiffLine>>(emptyList()) }
    var diffLoaded by remember { mutableStateOf(false) }
    var diffError by remember { mutableStateOf("") }
    var diffTruncated by remember { mutableStateOf(false) }
    var diffNoChange by remember { mutableStateOf(false) }
    // TB-S2：loadDiff 竞态防护，旧协程不许覆盖新选择。
    var diffJob by remember { mutableStateOf<Job?>(null) }
    var diffGeneration by remember { mutableStateOf(0) }
    var message by remember { mutableStateOf("") }
    // 1.254：保存方式（询问 / 总是保存 / 先看预览）+ 确认弹窗状态。
    // 只管手动留版与回滚：保存配置时的自动快照不受影响，仍是每次成功保存都留版。
    var saveMode by remember { mutableStateOf(ConfigSaveMode.ASK) }
    var showSnapshotConfirm by remember { mutableStateOf(false) }
    var previewArmed by remember { mutableStateOf(false) }
    var rollbackConfirmTs by remember { mutableStateOf<Long?>(null) }

    // TB-C3（UI 部分）：本页展示配置内容，禁止截图/录屏（FLAG_SECURE）。
    DisposableEffect(context) {
        val window = (context as? Activity)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    LaunchedEffect(Unit) {
        saveMode = ToolboxPrefs.getConfigSaveMode(context)
        val result = withContext(Dispatchers.IO) {
            runCatching { profilesRepo.queryAllProfiles() }
        }
        profiles = result.getOrDefault(emptyList())
        profilesError = result.isFailure
        profilesLoaded = true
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

    fun loadDiff(ts: Long, uuidOverride: String? = null) {
        val uuid = uuidOverride ?: selectedUuid ?: return
        selectedTs = ts
        diffLoaded = false
        diffError = ""
        diffJob?.cancel()
        val generation = ++diffGeneration
        diffJob = scope.launch {
            // TB-A14：任一侧读不到就明说，不按空串算出“全部新增/删除”。
            val outcome = withContext(Dispatchers.IO) {
                val old = ConfigVersionStore.readContent(context.filesDir, uuid, ts)
                val cur = ConfigVersionStore.currentContent(context.filesDir, uuid)
                when {
                    old == null -> DiffOutcome(error = "快照文件读不到，无法 diff（不按空文件计算）。")
                    cur == null -> DiffOutcome(error = "当前 config.yaml 读不到，无法 diff（不按空文件计算）。")
                    else -> {
                        val lines = ConfigVersionStore.diff(old, cur)
                        DiffOutcome(
                            lines = lines,
                            // core diff 上限 400 行；满 400 即可能被截断。
                            truncated = lines.size >= 400,
                            noChange = old == cur,
                        )
                    }
                }
            }
            // TB-S2：只接受最新一次请求的结果。
            if (generation != diffGeneration || selectedUuid != uuid || selectedTs != ts) return@launch
            diffLines = outcome.lines
            diffError = outcome.error
            diffTruncated = outcome.truncated
            diffNoChange = outcome.noChange
            diffLoaded = true
        }
    }

    fun rollback(ts: Long) {
        val uuid = selectedUuid ?: return
        val profile = profiles.firstOrNull { it.uuid.toString() == uuid }
        scope.launch {
            // TB-D3（UI 部分）：先校验快照非空、回滚前给当前配置留一版快照，
            // 留不下就不回滚（没退路不冒险）。core writeBytes 非原子是残留。
            val preCheck = withContext(Dispatchers.IO) {
                val snap = ConfigVersionStore.readContent(context.filesDir, uuid, ts)
                if (snap.isNullOrBlank()) {
                    "快照为空或读不到，已取消回滚"
                } else {
                    val cur = ConfigVersionStore.currentContent(context.filesDir, uuid)
                    if (!cur.isNullOrBlank() &&
                        ConfigVersionStore.snapshot(context.filesDir, uuid, profile?.name ?: "") == null
                    ) {
                        "回滚前给当前配置留快照失败，已取消回滚"
                    } else {
                        ""
                    }
                }
            }
            if (preCheck.isNotEmpty()) {
                message = preCheck
                return@launch
            }
            val ok = withContext(Dispatchers.IO) {
                ConfigVersionStore.rollback(context.filesDir, uuid, ts)
            }
            if (ok) {
                // 回读校验：当前内容应与快照一致。
                val verified = withContext(Dispatchers.IO) {
                    val snap = ConfigVersionStore.readContent(context.filesDir, uuid, ts)
                    val cur = ConfigVersionStore.currentContent(context.filesDir, uuid)
                    snap != null && snap == cur
                }
                // TB-B3：只有回滚的是当前启用配置才重启代理，不无谓断连。
                val isActive = profile?.active == true
                if (isActive) controller.requestRestartIfRunning()
                withContext(Dispatchers.IO) {
                    ToolboxEvents.record(
                        context, "config", "配置回滚",
                        "${profile?.name ?: uuid} → ${ConfigVersionStore.formatTime(ts)}",
                    )
                }
                message = buildString {
                    append("已回滚到 ${ConfigVersionStore.formatTime(ts)}（回滚前已留当前版快照）")
                    append(if (verified) "，回读校验一致" else "，但回读校验不一致，请检查配置")
                    append(
                        if (isActive) "；已请求代理重载，现有连接可能断开"
                        else "；该配置不是当前启用配置，未重启代理",
                    )
                }
                versions = withContext(Dispatchers.IO) {
                    ConfigVersionStore.list(context.filesDir, uuid)
                }
                loadDiff(ts, uuid)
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
        // TB-D3：PREVIEW 模式回滚也必须确认；只有用户显式选的“总是保存”才直行。
        if (saveMode == ConfigSaveMode.ALWAYS) {
            rollback(ts)
        } else {
            rollbackConfirmTs = ts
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
                    text = "每次保存/更新配置自动留一版，最多 20 版。diff 中敏感行已打码、本页禁截图。回滚当前启用配置会请求重载并可能断开连接；回滚未启用配置不重启代理。",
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
                                ConfigSaveMode.PREVIEW -> "手动留版前先看与上一版的 diff；回滚前弹确认。"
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
                        if (!profilesLoaded) {
                            Text(text = "正在读取配置…")
                        } else if (profilesError) {
                            Text(text = "配置读取失败，无法判断有哪些配置（不是“没有配置”）。")
                        } else if (profiles.isEmpty()) {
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
                            if (diffError.isNotBlank()) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(text = diffError)
                            } else if (diffNoChange || (added == 0 && removed == 0)) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(text = "与当前配置无变化（已经是这版）。")
                            } else {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    // TB-A14：截断时计数只含已显示部分，必须标口径。
                                    text = if (diffTruncated) {
                                        "+$added 行 −$removed 行（仅已显示的前 400 行内，实际改动可能更多）"
                                    } else {
                                        "+$added 行 −$removed 行 · 共 ${added + removed} 行改动"
                                    },
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                                if (diffTruncated) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = "diff 可能已截断：只显示前 400 行，400 行之后的改动看不到。",
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                diffLines.forEach { line ->
                                    // TB-C3（UI 部分）：敏感行打码展示。
                                    Text(text = "${line.kind} ${maskDiffLine(line.text)}")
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
                    text = "把 ${confirmRollbackTs?.let { ConfigVersionStore.formatTime(it) } ?: ""} 的快照写回该配置。回滚前会先给当前内容留一版快照；若该配置是当前启用配置，会请求代理重载、现有连接可能断开，未启用则不重启。",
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

private data class DiffOutcome(
    val lines: List<ConfigVersionStore.DiffLine> = emptyList(),
    val error: String = "",
    val truncated: Boolean = false,
    val noChange: Boolean = false,
)

private val sensitiveKeyRegex = Regex(
    "(?i)(password|passwd|secret|token|uuid|private[-_]?key|authorization|cookie|api[-_]?key|psk|pre[-_]?shared|auth|credential)",
)
private val uuidRegex = Regex(
    "(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
)

/** TB-C3（UI 部分）：diff 敏感行只留键名，值打码；UUID 形态一律打码。 */
private fun maskDiffLine(text: String): String {
    val noUuid = uuidRegex.replace(text, "***")
    if (!sensitiveKeyRegex.containsMatchIn(noUuid)) return noUuid
    val sep = noUuid.indexOfFirst { it == ':' || it == '=' }
    return if (sep >= 0) noUuid.substring(0, sep + 1) + " ***（已打码）" else "***（已打码）"
}
