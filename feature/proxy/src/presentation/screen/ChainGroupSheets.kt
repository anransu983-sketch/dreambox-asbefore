package com.suanran.dreambox.feature.proxy.presentation.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.suanran.dreambox.core.util.ChainGroup
import com.suanran.dreambox.core.util.ChainGroupLogic
import com.suanran.dreambox.core.util.ChainNodeCatalog
import com.suanran.dreambox.feature.proxy.presentation.viewmodel.ProxyViewModel
import com.suanran.dreambox.presentation.component.dialog.AppActionBottomSheet
import com.suanran.dreambox.presentation.component.dialog.AppConfirmDialog
import com.suanran.dreambox.presentation.theme.LocalSpacing
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 链式组管理抽屉：已有链式组（状态/停用/删除）+ 一键创建卡片。
 * 1.276 入口/出口跨全部已导入配置枚举、按配置名分组显示
 * （香港与圣何塞本就是两个独立配置），智能预选香港/hk 入口、
 * 圣何塞/cn2 出口，用户可改。创建走磁吸卡片，名字卡内输入。
 */
@Composable
internal fun ChainGroupsSheet(
    show: Boolean,
    chains: List<ChainGroup>,
    scan: ChainNodeCatalog.Scan,
    onRefresh: () -> Unit,
    takenNames: Set<String>,
    onDismiss: () -> Unit,
    onCreate: (
        desiredName: String,
        entry: ChainGroupLogic.Candidate,
        exit: ChainGroupLogic.Candidate,
        takenNames: Set<String>,
    ) -> String?,
    onDelete: (String) -> Unit,
    onSetEnabled: (String, Boolean) -> Unit,
    onRebind: (String) -> Unit = {},
    selfChecks: Map<String, ProxyViewModel.ChainSelfCheckState> = emptyMap(),
    onSelfCheck: (ChainGroup) -> Unit = {},
) {
    val spacing = LocalSpacing.current
    val candidates = remember(scan, chains) {
        val chainNames = chains.flatMap {
            listOf(it.name, it.chainProxyName, it.entryDirectName, it.exitDirectName)
        }.toSet()
        scan.candidates.filter { it.name !in chainNames }
    }

    // HP-14：创建表单状态随抽屉开关重置，不跨次残留（旧链名/旧选择/nameTouched）。
    var entryKey by remember(show) { mutableStateOf("") }
    var exitKey by remember(show) { mutableStateOf("") }
    var name by remember(show) { mutableStateOf("") }
    var nameTouched by remember(show) { mutableStateOf(false) }
    var picking by remember(show) { mutableStateOf<String?>(null) } // "entry" / "exit" / null
    var createError by remember(show) { mutableStateOf<String?>(null) }
    // HP-15：删除先确认，不再一点即删。
    var pendingDelete by remember(show) { mutableStateOf<ChainGroup?>(null) }
    // HP-24：自检结果只认本次打开后亲自触发的，带时间；链定义变更后失效。
    var pendingSelfChecks by remember(show) { mutableStateOf<Set<String>>(emptySet()) }
    var selfCheckShownAt by remember(show) { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var selfCheckFingerprint by remember(show) { mutableStateOf<Map<String, String>>(emptyMap()) }

    val entry = candidates.firstOrNull { it.key == entryKey }
    val exit = candidates.firstOrNull { it.key == exitKey }

    fun resetCreateForm() {
        entryKey = ""
        exitKey = ""
        name = ""
        nameTouched = false
        picking = null
        createError = null
    }

    LaunchedEffect(show) {
        if (show) onRefresh()
    }
    // HP-14：candidates 刷新只补失效的那一侧，不关 picking、不清错误、
    // 不整对重预选覆盖用户已选好的另一侧。
    LaunchedEffect(show, candidates) {
        if (!show) return@LaunchedEffect
        val keys = candidates.map { it.key }.toSet()
        val entryValid = entryKey in keys
        val exitValid = exitKey in keys
        if (entryValid && exitValid) return@LaunchedEffect
        val preselect = ChainGroupLogic.smartPreselect(candidates) ?: return@LaunchedEffect
        if (!entryValid) {
            entryKey =
                if (exitValid && preselect.first.key == exitKey) {
                    preselect.second.key
                } else {
                    preselect.first.key
                }
        }
        if (!exitValid) {
            exitKey =
                if (entryKey.isNotBlank() && preselect.second.key == entryKey) {
                    preselect.first.key
                } else {
                    preselect.second.key
                }
        }
        if (!nameTouched) {
            val e = candidates.firstOrNull { it.key == entryKey }
            val x = candidates.firstOrNull { it.key == exitKey }
            if (e != null && x != null) {
                name = ChainGroupLogic.defaultName(e.name, x.name)
            }
        }
    }
    // HP-24：本次触发的自检跑完才盖时间戳并绑定当时的链定义指纹。
    LaunchedEffect(show, selfChecks) {
        if (!show) return@LaunchedEffect
        selfChecks.forEach { (id, state) ->
            if (
                id in pendingSelfChecks && !state.running &&
                (state.conclusion != null || state.segments.isNotEmpty()) &&
                id !in selfCheckShownAt
            ) {
                val chain = chains.firstOrNull { it.id == id }
                selfCheckShownAt = selfCheckShownAt + (id to System.currentTimeMillis())
                if (chain != null) {
                    selfCheckFingerprint =
                        selfCheckFingerprint + (id to chainFingerprint(chain))
                }
            }
        }
    }

    fun pickNode(candidate: ChainGroupLogic.Candidate) {
        when (picking) {
            "entry" -> entryKey = candidate.key
            "exit" -> exitKey = candidate.key
        }
        picking = null
        createError = null
        if (!nameTouched) {
            val e = candidates.firstOrNull { it.key == entryKey }
            val x = candidates.firstOrNull { it.key == exitKey }
            if (e != null && x != null) name = ChainGroupLogic.defaultName(e.name, x.name)
        }
    }

    val udpWarning = ChainGroupLogic.udpExitWarning(exit?.type.orEmpty())
    val familyWarning = ChainGroupLogic.addressFamilyWarning(entry, exit)
    val liveError = remember(name, entry, exit, chains, takenNames) {
        if (entry == null && exit == null) {
            null
        } else if (name.isBlank()) {
            // 空名不走 uniqueName 的兜底名，照常报「名字不能为空」。
            ChainGroupLogic.validate(name, entry, exit, chains)
        } else {
            // C-12 接线：实时校验传 externalNames=takenNames，但先按
            // createChainGroup 同一口径 uniqueName 定名再 validate，
            // 撞现存组/节点名时界面不报错、创建时自动改名（体验不变），
            // 成员名/保留名冲突仍能实时拦下。
            val taken = takenNames + chains.flatMap {
                listOf(it.name, it.chainProxyName, it.entryDirectName, it.exitDirectName)
            }
            val prospectiveName = ChainGroupLogic.uniqueName(name, taken)
            ChainGroupLogic.validate(
                prospectiveName, entry, exit, chains,
                externalNames = takenNames,
            )
        }
    }

    // HP-16：单层 LazyColumn 滚动（不再外层 verticalScroll 套内层 LazyColumn），
    // 内容高度封顶、创建按钮固定在底部，横屏/小屏也恒可见。
    val sheetMaxHeight = (LocalConfiguration.current.screenHeightDp * 0.78f).dp
    AppActionBottomSheet(
        show = show,
        title = "链式组",
        onDismissRequest = {
            resetCreateForm()
            onDismiss()
        },
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(max = sheetMaxHeight)
                    .padding(horizontal = spacing.space16, vertical = spacing.space8),
        ) {
          LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
            item(key = "intro") {
            Text(
                text = "手机先连入口节点，再经入口拨号到出口节点出网（港进美出）。" +
                    "入口和出口可以来自不同配置。组内手动选择、断了显示断，不会自动切到别的节点。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(bottom = spacing.space12),
            )
            }

            // 已有链式组
            items(chains, key = { it.id }) { chain ->
                top.yukonga.miuix.kmp.basic.Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space12),
                ) {
                    Column(modifier = Modifier.padding(spacing.space16)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = chain.name,
                                    style = MiuixTheme.textStyles.body2.copy(
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = MiuixTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "入口 ${sideLabel(chain.entryProfileName, chain.entryName)}" +
                                        " → 出口 ${sideLabel(chain.exitProfileName, chain.exitName)}",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = ChainGroupLogic.scopeLabel(chain, scan.profileNames),
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Switch(
                                checked = chain.enabled,
                                onCheckedChange = { onSetEnabled(chain.id, it) },
                            )
                        }
                        val invalid = if (chain.enabled) {
                            ChainGroupLogic.invalidReason(
                                chain, scan.candidates, scan.profileNames, scan.profileErrors,
                            )
                        } else {
                            null
                        }
                        Text(
                            text = when {
                                !chain.enabled -> "已停用：注入已移除，组不在代理页出现"
                                invalid != null -> "失效：$invalid"
                                else -> "正常：去代理页选「${chain.name}」组里的链式节点"
                            },
                            style = MiuixTheme.textStyles.footnote1,
                            color = if (invalid != null) {
                                MiuixTheme.colorScheme.error
                            } else {
                                MiuixTheme.colorScheme.onSurfaceVariantSummary
                            },
                            modifier = Modifier.padding(top = spacing.space8),
                        )
                        // A-34：空 profileUuid 是旧定义，按节点名在所有配置匹配，
                        // 可能串到同名节点且 invalidReason 不报——明示+重新绑定入口。
                        if (chain.entryProfileUuid.isBlank() || chain.exitProfileUuid.isBlank()) {
                            val blankSides = buildList {
                                if (chain.entryProfileUuid.isBlank()) add("入口")
                                if (chain.exitProfileUuid.isBlank()) add("出口")
                            }.joinToString("、")
                            Text(
                                text = "来源未绑定（${blankSides}无来源配置，旧定义）：当前按节点名在" +
                                    "所有配置里匹配，可能串到同名节点。点「重新绑定来源」按唯一" +
                                    "同名节点补上来源；不唯一时请删除后按来源配置重新创建。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                                modifier = Modifier.padding(top = spacing.space8),
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable { onRebind(chain.id) }
                                    .padding(vertical = spacing.space12),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text(
                                    text = "重新绑定来源",
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                        }
                        val entryCandidate = scan.candidates.firstOrNull {
                            it.key == chain.entryKey
                        }
                        val exitCandidate = scan.candidates.firstOrNull {
                            it.key == chain.exitKey
                        }
                        val chainFamilyWarning = ChainGroupLogic.addressFamilyWarning(
                            entryCandidate, exitCandidate,
                        )
                        if (chain.enabled && chainFamilyWarning != null) {
                            Text(
                                text = chainFamilyWarning,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                                modifier = Modifier.padding(top = spacing.space8),
                            )
                        }
                        val selfCheck = selfChecks[chain.id]
                        // HP-24：只展示本次打开后触发的结果；定义变了就标过期不展示旧结论。
                        val selfCheckFresh =
                            chain.id in pendingSelfChecks &&
                                selfCheckFingerprint[chain.id] == chainFingerprint(chain)
                        val selfCheckStale =
                            chain.id in selfCheckShownAt && !selfCheckFresh &&
                                selfCheck?.running != true
                        if (chain.enabled) {
                            // HP-15：padding 入 clickable，热区 ≥48dp。
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable(enabled = selfCheck?.running != true) {
                                        pendingSelfChecks = pendingSelfChecks + chain.id
                                        selfCheckShownAt = selfCheckShownAt - chain.id
                                        selfCheckFingerprint =
                                            selfCheckFingerprint - chain.id
                                        onSelfCheck(chain)
                                    }
                                    .padding(vertical = spacing.space12),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text(
                                    text = if (selfCheck?.running == true) {
                                        "自检中…（依次测入口直连/出口直连/链路，不改当前选择）"
                                    } else {
                                        "一键自检（入口/出口/链路三段）"
                                    },
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                            if (selfCheckStale) {
                                Text(
                                    text = "上次自检结果已过期（链式组已变更），重新自检再看。",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.padding(top = spacing.space4),
                                )
                            }
                            if (selfCheckFresh) {
                            selfCheckShownAt[chain.id]?.let { shownAt ->
                                Text(
                                    text = "自检于 ${formatCheckTime(shownAt)}",
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    modifier = Modifier.padding(top = spacing.space4),
                                )
                            }
                            selfCheck?.segments?.forEach { segment ->
                                Text(
                                    text = segment.display +
                                        if (segment.proxyName.isNotBlank()) {
                                            "（${segment.proxyName}）"
                                        } else {
                                            ""
                                        },
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = if (segment.ok) {
                                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    } else {
                                        MiuixTheme.colorScheme.error
                                    },
                                    modifier = Modifier.padding(top = spacing.space4),
                                )
                            }
                            if (selfCheck?.conclusion != null) {
                                Text(
                                    text = selfCheck.conclusion,
                                    style = MiuixTheme.textStyles.footnote1.copy(
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = MiuixTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(top = spacing.space8),
                                )
                            }
                            }
                        }
                        // HP-15：删除先确认；padding 入 clickable，热区 ≥48dp。
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .clickable { pendingDelete = chain }
                                .padding(vertical = spacing.space12),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = "删除链式组",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            // 一键创建
            item(key = "create") {
            top.yukonga.miuix.kmp.basic.Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space12),
            ) {
                Column(modifier = Modifier.padding(spacing.space16)) {
                    Text(
                        text = "一键创建链式组",
                        style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Bold),
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(bottom = spacing.space12),
                    )
                    if (candidates.size < 2) {
                        Text(
                            text = "全部配置里真实节点不足两个，先导入含入口和出口节点的配置。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.error,
                        )
                    } else {
                        top.yukonga.miuix.kmp.basic.TextField(
                            value = name,
                            onValueChange = {
                                name = it
                                nameTouched = true
                                createError = null
                            },
                            label = "链式组名字",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space12),
                        )
                        NodePickRow(
                            label = "入口节点（离你近）",
                            value = entry?.display.orEmpty(),
                            expanded = picking == "entry",
                            onClick = { picking = if (picking == "entry") null else "entry" },
                        )
                        if (picking == "entry") {
                            NodePickList(candidates, entryKey) { pickNode(it) }
                        }
                        NodePickRow(
                            label = "出口节点（网站看到的 IP）",
                            value = exit?.display.orEmpty(),
                            expanded = picking == "exit",
                            onClick = { picking = if (picking == "exit") null else "exit" },
                        )
                        if (picking == "exit") {
                            NodePickList(candidates, exitKey) { pickNode(it) }
                        }
                        if (udpWarning != null) {
                            Text(
                                text = udpWarning,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                                modifier = Modifier.padding(top = spacing.space8),
                            )
                        }
                        if (familyWarning != null) {
                            Text(
                                text = familyWarning,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                                modifier = Modifier.padding(top = spacing.space8),
                            )
                        }
                    }
                }
            }
            }
          }
            // HP-16：错误与创建按钮固定在底部，不随列表滚走；HP-14 成功后清表单。
            if (candidates.size >= 2) {
                val errorText = createError ?: liveError
                if (errorText != null) {
                    Text(
                        text = errorText,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.error,
                        modifier = Modifier.padding(top = spacing.space8),
                    )
                }
                top.yukonga.miuix.kmp.basic.Button(
                    onClick = {
                        val e = entry
                        val x = exit
                        val error = if (e == null || x == null) {
                            "先选入口节点和出口节点"
                        } else {
                            onCreate(name, e, x, takenNames)
                        }
                        if (error != null) {
                            createError = error
                        } else {
                            resetCreateForm()
                            onDismiss()
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.space12),
                ) {
                    Text(text = "创建链式组")
                }
            }
        }
    }
    AppConfirmDialog(
        show = pendingDelete != null,
        title = "删除链式组",
        message = "删除「${pendingDelete?.name.orEmpty()}」后注入会被移除并触发重载，" +
            "绑定它的应用隔离/规则可能断网。确定删除？",
        confirmText = "删除",
        onDismissRequest = { pendingDelete = null },
        onConfirm = {
            pendingDelete?.let { onDelete(it.id) }
            pendingDelete = null
        },
    )
}

private fun chainFingerprint(chain: ChainGroup): String =
    listOf(
        chain.name, chain.enabled.toString(), chain.entryKey, chain.exitKey,
        chain.entryName, chain.exitName,
    ).joinToString("|")

private fun formatCheckTime(epochMs: Long): String =
    java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
        .format(java.util.Date(epochMs))

private fun sideLabel(profileName: String, nodeName: String): String =
    if (profileName.isBlank()) nodeName else "$profileName · $nodeName"

@Composable
private fun NodePickRow(
    label: String,
    value: String,
    expanded: Boolean,
    onClick: () -> Unit,
) {
    val spacing = LocalSpacing.current
    Row(
        modifier = Modifier.fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable { onClick() }
            .padding(vertical = spacing.space8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Text(
                text = value.ifBlank { "点选节点" },
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = if (expanded) "收起" else "选择",
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.primary,
        )
    }
}

/** 按配置名分组的节点列表：配置名作小标题，行内 节点名+协议。 */
@Composable
private fun NodePickList(
    candidates: List<ChainGroupLogic.Candidate>,
    selectedKey: String,
    onPick: (ChainGroupLogic.Candidate) -> Unit,
) {
    val spacing = LocalSpacing.current
    val grouped = remember(candidates) {
        candidates.groupBy { it.profileName.ifBlank { "当前配置" } }
    }
    // HP-16：不再内嵌 LazyColumn 与外层同向嵌套滚动，行直接进外层单列表。
    Column(modifier = Modifier.fillMaxWidth()) {
        grouped.forEach { (profileName, nodes) ->
            run {
                Text(
                    text = profileName,
                    style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Bold),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(
                        top = spacing.space12, bottom = spacing.space4,
                        start = spacing.space8,
                    ),
                )
            }
            nodes.forEach { candidate ->
                Row(
                    modifier = Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable { onPick(candidate) }
                        .padding(vertical = spacing.space8, horizontal = spacing.space8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = candidate.name,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = candidate.type,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    if (candidate.key == selectedKey) {
                        Text(
                            text = "  ✓",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}
