package com.suanran.dreambox.feature.proxy.presentation.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

    var entryKey by remember { mutableStateOf("") }
    var exitKey by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var nameTouched by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<String?>(null) } // "entry" / "exit" / null
    var createError by remember { mutableStateOf<String?>(null) }

    val entry = candidates.firstOrNull { it.key == entryKey }
    val exit = candidates.firstOrNull { it.key == exitKey }

    LaunchedEffect(show) {
        if (show) onRefresh()
    }
    LaunchedEffect(show, candidates) {
        if (!show) return@LaunchedEffect
        createError = null
        picking = null
        val keys = candidates.map { it.key }.toSet()
        if (entryKey !in keys || exitKey !in keys) {
            val preselect = ChainGroupLogic.smartPreselect(candidates)
            if (preselect != null) {
                entryKey = preselect.first.key
                exitKey = preselect.second.key
                if (!nameTouched) {
                    name = ChainGroupLogic.defaultName(preselect.first.name, preselect.second.name)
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
    val liveError = remember(name, entry, exit, chains) {
        if (entry == null && exit == null) {
            null
        } else {
            ChainGroupLogic.validate(name, entry, exit, chains)
        }
    }

    AppActionBottomSheet(
        show = show,
        title = "链式组",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = spacing.space16, vertical = spacing.space8),
        ) {
            Text(
                text = "手机先连入口节点，再经入口拨号到出口节点出网（港进美出）。" +
                    "入口和出口可以来自不同配置。组内手动选择、断了显示断，不会自动切到别的节点。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(bottom = spacing.space12),
            )

            // 已有链式组
            chains.forEach { chain ->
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
                        if (chain.enabled) {
                            Text(
                                text = if (selfCheck?.running == true) {
                                    "自检中…（依次测入口直连/出口直连/链路，不改当前选择）"
                                } else {
                                    "一键自检（入口/出口/链路三段）"
                                },
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(top = spacing.space12)
                                    .clickable(enabled = selfCheck?.running != true) {
                                        onSelfCheck(chain)
                                    },
                            )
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
                        Text(
                            text = "删除链式组",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.error,
                            modifier = Modifier
                                .padding(top = spacing.space12)
                                .clickable { onDelete(chain.id) },
                        )
                    }
                }
            }

            // 一键创建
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
                                    nameTouched = false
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
        }
    }
}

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
    LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
        grouped.forEach { (profileName, nodes) ->
            item(key = "header-$profileName") {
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
            items(nodes, key = { it.key }) { candidate ->
                Row(
                    modifier = Modifier.fillMaxWidth()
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
