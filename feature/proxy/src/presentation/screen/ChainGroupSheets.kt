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
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.util.ChainGroup
import com.suanran.dreambox.core.util.ChainGroupLogic
import com.suanran.dreambox.presentation.component.dialog.AppActionBottomSheet
import com.suanran.dreambox.presentation.theme.LocalSpacing
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 链式组管理抽屉：已有链式组（状态/停用/删除）+ 一键创建卡片。
 * 创建走磁吸卡片：名字直接在卡片里输入，入口/出口点选，
 * 智能预选香港/hk 当入口、圣何塞/cn2 当出口，用户可改。
 */
@Composable
internal fun ChainGroupsSheet(
    show: Boolean,
    chains: List<ChainGroup>,
    leafNodes: List<Proxy>,
    takenNames: Set<String>,
    onDismiss: () -> Unit,
    onCreate: (
        desiredName: String,
        entryName: String,
        exitName: String,
        candidates: List<ChainGroupLogic.Candidate>,
        takenNames: Set<String>,
    ) -> String?,
    onDelete: (String) -> Unit,
    onSetEnabled: (String, Boolean) -> Unit,
) {
    val spacing = LocalSpacing.current
    val candidates = remember(leafNodes, chains) {
        val chainNames = chains.flatMap { listOf(it.name, it.chainProxyName) }.toSet()
        leafNodes
            .filter { it.name !in chainNames && it.name !in ChainGroupLogic.RESERVED_NODE_NAMES }
            .map { ChainGroupLogic.Candidate(it.name, it.type) }
    }
    val presentNames = remember(leafNodes) { leafNodes.map { it.name }.toSet() }

    var entryName by remember { mutableStateOf("") }
    var exitName by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var nameTouched by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf<String?>(null) } // "entry" / "exit" / null
    var createError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(show, candidates) {
        if (!show) return@LaunchedEffect
        createError = null
        picking = null
        val preselect = ChainGroupLogic.smartPreselect(candidates)
        if (preselect != null &&
            (entryName !in candidates.map { it.name } || exitName !in candidates.map { it.name })
        ) {
            entryName = preselect.first
            exitName = preselect.second
            if (!nameTouched) name = ChainGroupLogic.defaultName(entryName, exitName)
        }
    }

    fun pickNode(nodeName: String) {
        when (picking) {
            "entry" -> entryName = nodeName
            "exit" -> exitName = nodeName
        }
        picking = null
        createError = null
        if (!nameTouched && entryName.isNotBlank() && exitName.isNotBlank()) {
            name = ChainGroupLogic.defaultName(entryName, exitName)
        }
    }

    val exitType = candidates.firstOrNull { it.name == exitName }?.type.orEmpty()
    val udpWarning = ChainGroupLogic.udpExitWarning(exitType)
    val liveError = remember(name, entryName, exitName, candidates, chains) {
        if (entryName.isBlank() && exitName.isBlank()) {
            null
        } else {
            ChainGroupLogic.validate(name, entryName, exitName, candidates, chains)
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
                    "组内手动选择、断了显示断，不会自动切到别的节点。",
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
                                    text = "入口 ${chain.entryName} → 出口 ${chain.exitName}",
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
                            ChainGroupLogic.invalidReason(chain, presentNames)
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
                            text = "当前配置真实节点不足两个，先导入含入口和出口节点的配置。",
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
                            value = entryName,
                            expanded = picking == "entry",
                            onClick = { picking = if (picking == "entry") null else "entry" },
                        )
                        if (picking == "entry") {
                            NodePickList(candidates, entryName) { pickNode(it) }
                        }
                        NodePickRow(
                            label = "出口节点（网站看到的 IP）",
                            value = exitName,
                            expanded = picking == "exit",
                            onClick = { picking = if (picking == "exit") null else "exit" },
                        )
                        if (picking == "exit") {
                            NodePickList(candidates, exitName) { pickNode(it) }
                        }
                        if (udpWarning != null) {
                            Text(
                                text = udpWarning,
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
                                val error = onCreate(
                                    name,
                                    entryName,
                                    exitName,
                                    candidates,
                                    takenNames,
                                )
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

@Composable
private fun NodePickList(
    candidates: List<ChainGroupLogic.Candidate>,
    selected: String,
    onPick: (String) -> Unit,
) {
    val spacing = LocalSpacing.current
    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
        items(candidates, key = { it.name }) { candidate ->
            Row(
                modifier = Modifier.fillMaxWidth()
                    .clickable { onPick(candidate.name) }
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
                if (candidate.name == selected) {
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
