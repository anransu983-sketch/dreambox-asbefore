/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c) YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.feature.proxy.presentation.screen

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.util.AppBinding
import com.suanran.dreambox.feature.proxy.presentation.viewmodel.ProxyViewModel
import com.suanran.dreambox.presentation.component.dialog.AppActionBottomSheet
import com.suanran.dreambox.presentation.component.dialog.AppConfirmDialog
import com.suanran.dreambox.presentation.component.rememberAppIconBitmap
import com.suanran.dreambox.presentation.theme.LocalSpacing
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.koin.compose.koinInject

/** 只有真实出站节点能当隔离目标；策略组与内置节点不给绑（绑到组等于允许在组内切换）。 */
internal fun Proxy.isBindableLeaf(): Boolean =
    !isGroup &&
        type !in
            setOf(
                Proxy.Type.Direct,
                Proxy.Type.Reject,
                Proxy.Type.RejectDrop,
                Proxy.Type.Compatible,
                Proxy.Type.Pass,
                Proxy.Type.Dns,
                Proxy.Type.PassRule,
                Proxy.Type.Unknown,
            )

private enum class BindingStep {
    Overview,
    PickApp,
    PickNode,
}

/**
 * 应用隔离总览抽屉：列出全部绑定（状态、暂停开关、解绑），并提供「选应用 → 选节点」的添加流程。
 * [leafNodeNames] 是当前配置的真实节点名集合，用来判断绑定节点在不在当前配置里。
 */
@Composable
internal fun AppBindingsSheet(
    show: Boolean,
    bindings: List<AppBinding>,
    apps: List<ProxyViewModel.BindableApp>,
    appsLoading: Boolean,
    leafNodes: List<Proxy>,
    bypassWarning: (String) -> String?,
    onDismiss: () -> Unit,
    onEnsureAppsLoaded: () -> Unit,
    onBindApp: (ProxyViewModel.BindableApp, String) -> Unit,
    onUnbindApp: (String) -> Unit,
    onSetBindingEnabled: (String, Boolean) -> Unit,
    onConfirmEnvironment: (String) -> Unit,
    onRegenerateBaseline: (String) -> Unit = {},
    forceStopOnTrip: Boolean = false,
    onSetForceStopOnTrip: (Boolean) -> Unit = {},
    freezeOnTrip: Boolean = false,
    onSetFreezeOnTrip: (Boolean) -> Unit = {},
    privilegeChecked: Boolean = false,
    rootGranted: Boolean = false,
    shizukuGranted: Boolean = false,
    onRefreshPrivilege: () -> Unit = {},
    selfCheckRunning: Boolean = false,
    selfCheckItems: List<ProxyViewModel.IsolationSelfCheckItem> = emptyList(),
    onRunSelfCheck: () -> Unit = {},
) {
    val privilegeAvailable = rootGranted || shizukuGranted
    val spacing = LocalSpacing.current
    var step by remember { mutableStateOf(BindingStep.Overview) }
    var pendingApp by remember { mutableStateOf<ProxyViewModel.BindableApp?>(null) }
    // HP-27：remember 提升到条件分支外，分支切换不串位。
    val leafNodeNames = remember(leafNodes) { leafNodes.map { it.name }.toSet() }
    // HP-23：「已生效」要看运行态；与 Proxy.kt 同路经 koin 读运行状态，不改签名。
    val proxyControl =
        koinInject<com.suanran.dreambox.runtime.api.contract.ProxyControlContract>()
    val isRunning by proxyControl.isRunning.collectAsStateWithLifecycle()
    // HP-15：解绑先确认。
    var pendingUnbind by remember(show) { mutableStateOf<AppBinding?>(null) }
    // HP-24：自检结果只认本次打开后触发的，带时间；绑定/开关变更后失效。
    var selfCheckPending by remember(show) { mutableStateOf(false) }
    var selfCheckShownAt by remember(show) { mutableStateOf<Long?>(null) }
    var selfCheckFingerprint by remember(show) { mutableStateOf<String?>(null) }
    val currentFingerprint =
        remember(bindings, forceStopOnTrip, freezeOnTrip, privilegeAvailable, isRunning) {
            bindings.joinToString("|") {
                "${it.packageName}:${it.nodeName}:${it.enabled}:${it.guardTripped}"
            } + "#$forceStopOnTrip#$freezeOnTrip#$privilegeAvailable#$isRunning"
        }
    LaunchedEffect(show) {
        if (show) {
            step = BindingStep.Overview
            pendingApp = null
            onRefreshPrivilege()
        }
    }
    // HP-27：组合期不写状态，pendingApp 为空时经 effect 回总览。
    LaunchedEffect(step, pendingApp) {
        if (step == BindingStep.PickNode && pendingApp == null) {
            step = BindingStep.Overview
        }
    }
    LaunchedEffect(show, selfCheckRunning, selfCheckItems) {
        if (!show) return@LaunchedEffect
        if (selfCheckRunning) {
            // 自检中清旧结果，不让旧结论冒充进行中的状态。
            selfCheckShownAt = null
            selfCheckFingerprint = null
        } else if (selfCheckPending && selfCheckItems.isNotEmpty() && selfCheckShownAt == null) {
            selfCheckShownAt = System.currentTimeMillis()
            selfCheckFingerprint = currentFingerprint
        }
    }
    val selfCheckFresh =
        selfCheckPending && selfCheckShownAt != null &&
            selfCheckFingerprint == currentFingerprint
    val selfCheckStale =
        selfCheckPending && selfCheckShownAt != null && !selfCheckFresh && !selfCheckRunning
    AppActionBottomSheet(
        show = show,
        title =
            when (step) {
                BindingStep.Overview -> "应用隔离"
                BindingStep.PickApp -> "选择应用"
                BindingStep.PickNode -> "选择节点"
            },
        onDismissRequest = onDismiss,
    ) {
        // HP-16：高度封顶 + 单层滚动 + 底部按钮固定，横屏/键盘弹起也不溢出。
        val sheetMaxHeight = (LocalConfiguration.current.screenHeightDp * 0.78f).dp
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(max = sheetMaxHeight)
                    .padding(horizontal = spacing.space16, vertical = spacing.space8),
        ) {
            when (step) {
                BindingStep.Overview -> {
                  LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                    item(key = "status") {
                    top.yukonga.miuix.kmp.basic.Card(
                        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                    ) {
                        Column(modifier = Modifier.padding(spacing.space16)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "状态",
                            style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Bold),
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        // HP-23/32：有启用绑定+运行+节点都在才「已生效」，否则报真实状态；
                        // 颜色取主题色（primary/error/surfaceVariant），深色下不再是浅绿块。
                        val enabledBindings = bindings.filter { it.enabled }
                        val pillText =
                            when {
                                !privilegeChecked -> "检测中"
                                enabledBindings.isEmpty() ->
                                    if (bindings.isEmpty()) "未绑定" else "已暂停"
                                enabledBindings.any { it.guardTripped } -> "已断网·待确认"
                                enabledBindings.any { it.nodeName !in leafNodeNames } ->
                                    "节点缺失·已断网"
                                !isRunning -> "未运行·守护断网"
                                !privilegeAvailable -> "已生效·强隔离降级"
                                else -> "已生效"
                            }
                        val pillOk = pillText.startsWith("已生效")
                        val pillBad =
                            pillText.contains("断网") && pillText != "未运行·守护断网"
                        Box(
                            modifier =
                                Modifier.background(
                                    when {
                                        pillOk ->
                                            MiuixTheme.colorScheme.primary.copy(alpha = 0.15f)
                                        pillBad ->
                                            MiuixTheme.colorScheme.error.copy(alpha = 0.15f)
                                        else -> MiuixTheme.colorScheme.surfaceVariant
                                    },
                                    androidx.compose.foundation.shape.RoundedCornerShape(50),
                                ).padding(horizontal = spacing.space8, vertical = 2.dp),
                        ) {
                            Text(
                                text = pillText,
                                style = MiuixTheme.textStyles.footnote1,
                                color =
                                    when {
                                        pillOk -> MiuixTheme.colorScheme.primary
                                        pillBad -> MiuixTheme.colorScheme.error
                                        else ->
                                            MiuixTheme.colorScheme.onSurfaceVariantSummary
                                    },
                            )
                        }
                    }
                    Text(
                        text = "绑定的应用只走指定节点，节点不在或不通就断网，不会切到别的 IP。出口 IP 或运营商一变也会立刻断网，确认新环境后才恢复。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(bottom = spacing.space8),
                    )
                    Text(
                        text =
                            if (!privilegeChecked) {
                                "正在检测 root / Shizuku 状态…"
                            } else {
                                "强隔离权限：root ${if (rootGranted) "已授权" else "未授权"} · Shizuku ${if (shizukuGranted) "已授权" else "未授权"}" +
                                    when {
                                        rootGranted -> "，常驻内核规则生效"
                                        privilegeAvailable -> "，强隔离降级（无常驻内核规则）"
                                        else -> "，强隔离降级，强停与冻结暂不可用"
                                    }
                            },
                        style = MiuixTheme.textStyles.footnote1,
                        color =
                            if (privilegeChecked && !privilegeAvailable) {
                                MiuixTheme.colorScheme.error
                            } else {
                                MiuixTheme.colorScheme.onSurfaceVariantSummary
                            },
                        modifier = Modifier.padding(bottom = spacing.space8),
                    )
                        }
                    }
                    }
                    item(key = "selfcheck") {
                    top.yukonga.miuix.kmp.basic.Card(
                        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                    ) {
                        Column(modifier = Modifier.padding(spacing.space16)) {
                    top.yukonga.miuix.kmp.basic.Button(
                        onClick = {
                            if (!selfCheckRunning) {
                                selfCheckPending = true
                                selfCheckShownAt = null
                                selfCheckFingerprint = null
                                onRunSelfCheck()
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                    ) {
                        Text(text = if (selfCheckRunning) "自检中…" else "一键自检")
                    }
                    if (selfCheckStale) {
                        Text(
                            text = "上次自检结果已过期（绑定或运行状态已变更），重新自检再看。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(bottom = spacing.space8),
                        )
                    }
                    if (selfCheckFresh && selfCheckItems.isNotEmpty()) {
                        Text(
                            text = "自检结果 · " + java.text.SimpleDateFormat(
                                "HH:mm:ss", java.util.Locale.getDefault(),
                            ).format(java.util.Date(selfCheckShownAt ?: 0L)),
                            style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Bold),
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(bottom = spacing.space8),
                        )
                        Column(modifier = Modifier.padding(bottom = spacing.space8)) {
                            selfCheckItems.forEach { item ->
                                Row(
                                    modifier = Modifier.padding(bottom = spacing.space8),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier =
                                            Modifier.size(20.dp)
                                                .background(
                                                    when (item.status) {
                                                        "过" -> Color(0xFF2E9E5B)
                                                        "不过" -> MiuixTheme.colorScheme.error
                                                        else -> Color(0xFF9AA0A6)
                                                    },
                                                    androidx.compose.foundation.shape.CircleShape,
                                                ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            text =
                                                when (item.status) {
                                                    "过" -> "✓"
                                                    "不过" -> "✗"
                                                    else -> "?"
                                                },
                                            style = MiuixTheme.textStyles.footnote1,
                                            color = Color.White,
                                        )
                                    }
                                    Text(
                                        text = "${item.name}：${item.status}（${item.detail}）",
                                        style = MiuixTheme.textStyles.footnote1,
                                        color =
                                            when (item.status) {
                                                "过" -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                                                "不过" -> MiuixTheme.colorScheme.error
                                                else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
                                            },
                                        modifier = Modifier.padding(start = spacing.space8),
                                    )
                                }
                            }
                        }
                    }
                        }
                    }
                    }
                    item(key = "trigger") {
                    top.yukonga.miuix.kmp.basic.Card(
                        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                    ) {
                        Column(modifier = Modifier.padding(spacing.space16)) {
                    Text(
                        text = "触发行为",
                        style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Bold),
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(bottom = spacing.space8),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "触发时强停应用",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "需 root/Shizuku；环境变化或守护期间直接强停绑定应用",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Switch(
                            checked = forceStopOnTrip,
                            onCheckedChange = onSetForceStopOnTrip,
                            enabled = privilegeAvailable || forceStopOnTrip,
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "触发时冻结应用",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "需 root/Shizuku；冻结进程并压待机，恢复时解冻",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Switch(
                            checked = freezeOnTrip,
                            onCheckedChange = onSetFreezeOnTrip,
                            enabled = privilegeAvailable || freezeOnTrip,
                        )
                    }
                        }
                    }
                    }
                    item(key = "bindings") {
                    if (bindings.isEmpty()) {
                        Text(
                            text = "还没有隔离绑定。",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(bottom = spacing.space8),
                        )
                    } else {
                        top.yukonga.miuix.kmp.basic.Card(
                            modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
                        ) {
                        // HP-16：绑定行直接进外层单列表，不再内嵌 LazyColumn。
                        Column(modifier = Modifier.padding(spacing.space16)) {
                            bindings.forEach { binding ->
                                BindingOverviewRow(
                                    binding = binding,
                                    nodePresent = binding.nodeName in leafNodeNames,
                                    warning = bypassWarning(binding.packageName),
                                    onSetEnabled = { enabled ->
                                        onSetBindingEnabled(binding.packageName, enabled)
                                    },
                                    onUnbind = { pendingUnbind = binding },
                                    onConfirmEnvironment = {
                                        onConfirmEnvironment(binding.packageName)
                                    },
                                    onRegenerateBaseline = {
                                        onRegenerateBaseline(binding.packageName)
                                    },
                                )
                            }
                        }
                        }
                    }
                    }
                    item(key = "note") {
                    Text(
                        text = "隔离在规则模式下生效，模式被切走会自动切回。梦盒关闭后隔离守护让绑定应用保持断网；有 root 时绑定应用只允许经 TUN 出口、其余出站由内核拦截，梦盒被强停也继续断网。重启手机后内核规则消失，重新取得 root 后自动恢复。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = spacing.space8, bottom = spacing.space8),
                    )
                    }
                  }
                    // HP-16：添加绑定固定在底部，不随列表滚走。
                    top.yukonga.miuix.kmp.basic.Button(
                        onClick = {
                            onEnsureAppsLoaded()
                            step = BindingStep.PickApp
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = spacing.space8),
                    ) {
                        Text(text = "添加绑定")
                    }
                }

                BindingStep.PickApp -> {
                    AppPickList(
                        apps = apps,
                        appsLoading = appsLoading,
                        bindings = bindings,
                        listModifier = Modifier.weight(1f, fill = false),
                        onPick = { app ->
                            pendingApp = app
                            step = BindingStep.PickNode
                        },
                    )
                    top.yukonga.miuix.kmp.basic.TextButton(
                        text = "返回",
                        onClick = { step = BindingStep.Overview },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .padding(top = spacing.space8),
                    )
                }

                BindingStep.PickNode -> {
                    val app = pendingApp
                    if (app == null) {
                        // HP-27：回总览由 LaunchedEffect 做，组合期不写状态。
                        Text(
                            text = "正在返回…",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    } else {
                        Text(
                            text = "把「${app.label}」隔离到哪个节点？",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(bottom = spacing.space8),
                        )
                        if (leafNodes.isEmpty()) {
                            Text(
                                text = "当前配置没有可绑定的节点，先连接一次或换一个有节点的配置。",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        } else {
                            LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                                items(leafNodes, key = { it.name }) { node ->
                                    Row(
                                        modifier =
                                            Modifier.fillMaxWidth()
                                                .heightIn(min = 48.dp)
                                                .clickable {
                                                    onBindApp(app, node.name)
                                                    step = BindingStep.Overview
                                                }
                                                .padding(vertical = spacing.space8),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = node.name,
                                                style = MiuixTheme.textStyles.body2,
                                                color = MiuixTheme.colorScheme.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (node.subtitle.isNotBlank()) {
                                                Text(
                                                    text = node.subtitle,
                                                    style = MiuixTheme.textStyles.footnote1,
                                                    color =
                                                        MiuixTheme.colorScheme
                                                            .onSurfaceVariantSummary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                        Text(
                                            text = "绑定",
                                            style = MiuixTheme.textStyles.body2,
                                            color = MiuixTheme.colorScheme.primary,
                                        )
                                    }
                                }
                            }
                        }
                        top.yukonga.miuix.kmp.basic.TextButton(
                            text = "返回",
                            onClick = { step = BindingStep.PickApp },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .padding(top = spacing.space8),
                        )
                    }
                }
            }
        }
    }
    // HP-15：解绑确认（复用现有 AppConfirmDialog 模式）。
    AppConfirmDialog(
        show = pendingUnbind != null,
        title = "解绑应用隔离",
        message = "解绑「${pendingUnbind?.appLabel?.ifBlank { pendingUnbind?.packageName.orEmpty() } ?: pendingUnbind?.packageName.orEmpty()}」" +
            "后它不再只走「${pendingUnbind?.nodeName.orEmpty()}」，会恢复普通出网。确定解绑？",
        confirmText = "解绑",
        onDismissRequest = { pendingUnbind = null },
        onConfirm = {
            pendingUnbind?.let { onUnbindApp(it.packageName) }
            pendingUnbind = null
        },
    )
}

@Composable
private fun BindingOverviewRow(
    binding: AppBinding,
    nodePresent: Boolean,
    warning: String?,
    onSetEnabled: (Boolean) -> Unit,
    onUnbind: () -> Unit,
    onConfirmEnvironment: () -> Unit,
    onRegenerateBaseline: () -> Unit = {},
) {
    val spacing = LocalSpacing.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = spacing.space6),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BindingAppIcon(packageName = binding.packageName)
            Column(modifier = Modifier.weight(1f).padding(start = spacing.space10)) {
                Text(
                    text = binding.appLabel.ifBlank { binding.packageName },
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text =
                        if (binding.userIds.size > 1) {
                            "${binding.packageName} · 多用户"
                        } else {
                            binding.packageName
                        },
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(checked = binding.enabled, onCheckedChange = onSetEnabled)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 46.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val statusText =
                when {
                    !binding.enabled -> "已暂停 · → ${binding.nodeName}"
                    binding.guardTripped -> "环境已变化 · 已断网 · → ${binding.nodeName}"
                    nodePresent -> "隔离中 · → ${binding.nodeName}"
                    else -> "节点不在当前配置 · 已断网 · → ${binding.nodeName}"
                }
            Text(
                text = statusText,
                style = MiuixTheme.textStyles.footnote1,
                color =
                    if (binding.enabled && (binding.guardTripped || !nodePresent)) {
                        MiuixTheme.colorScheme.error
                    } else {
                        MiuixTheme.colorScheme.primary
                    },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            top.yukonga.miuix.kmp.basic.TextButton(
                text = "解绑",
                onClick = onUnbind,
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
        // A-15：空 baseline 时环境指纹校验被跳过，不能装作隔离完整——明示+恢复入口。
        if (binding.enabled && !binding.guardTripped && binding.baselineEndpoint.isBlank()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 46.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "环境基线未采集：端点指纹校验未启用，节点被换/出口漂移可能察觉不到",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                top.yukonga.miuix.kmp.basic.TextButton(
                    text = "重新采集基线",
                    onClick = onRegenerateBaseline,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        if (binding.guardTripped) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 46.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text =
                        "出口 ${binding.baselineExitIp.ifBlank { binding.baselineIp }} " +
                            "${binding.baselineExitAsn.ifBlank { binding.baselineAsn }} → " +
                            "${binding.observedIp} ${binding.observedAsn}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                top.yukonga.miuix.kmp.basic.TextButton(
                    text = "确认新环境",
                    onClick = onConfirmEnvironment,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
        }
        if (warning != null) {
            Text(
                text = warning,
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.padding(start = 46.dp),
            )
        }
    }
}

/**
 * 节点详情里的「绑定应用」抽屉：勾选要隔离到 [nodeName] 的应用，保存后整表替换该节点的绑定。
 * 已绑在别的节点上的应用会标出来，勾选即改绑。
 */
@Composable
internal fun NodeBindingSheet(
    show: Boolean,
    nodeName: String,
    apps: List<ProxyViewModel.BindableApp>,
    appsLoading: Boolean,
    bindings: List<AppBinding>,
    onDismiss: () -> Unit,
    onEnsureAppsLoaded: () -> Unit,
    onSave: (List<ProxyViewModel.BindableApp>) -> Unit,
) {
    val spacing = LocalSpacing.current
    var selected by remember(nodeName, show) {
        mutableStateOf(
            bindings.filter { it.nodeName == nodeName }.map { it.packageName }.toSet(),
        )
    }
    LaunchedEffect(show) {
        if (show) onEnsureAppsLoaded()
    }
    // HP-4：应用列表没加载完（或加载失败为空）时禁止保存。保存按
    // apps.filter { it.packageName in selected } 整表替换，此时保存会把
    // 该节点已有绑定无声清空。
    val appsReady = !appsLoading && apps.isNotEmpty()
    AppActionBottomSheet(
        show = show,
        title = "绑定应用",
        onDismissRequest = onDismiss,
    ) {
        // HP-16：高度封顶、应用列表占剩余空间滚动、保存行固定底部，
        // 横屏/小屏/键盘弹起时保存与取消不被推出抽屉。
        val sheetMaxHeight = (LocalConfiguration.current.screenHeightDp * 0.78f).dp
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(max = sheetMaxHeight)
                    .padding(horizontal = spacing.space16, vertical = spacing.space8),
        ) {
            Text(
                text = "勾选的应用只走「$nodeName」，节点不在或不通时断网，不会切到别的 IP。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(bottom = spacing.space8),
            )
            AppPickList(
                apps = apps,
                appsLoading = appsLoading,
                bindings = bindings,
                listModifier = Modifier.weight(1f, fill = false),
                selectedPackages = selected,
                onToggle = { app ->
                    selected =
                        if (app.packageName in selected) {
                            selected - app.packageName
                        } else {
                            selected + app.packageName
                        }
                },
            )
            if (!appsReady) {
                Text(
                    text =
                        if (appsLoading) {
                            "应用列表读取中，读完才能保存，已有绑定不会被改动。"
                        } else {
                            "应用列表没读到，暂时不能保存，已有绑定不会被改动；关闭后重新打开重试。"
                        },
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = spacing.space8),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = spacing.space10),
                horizontalArrangement = Arrangement.spacedBy(spacing.space10),
            ) {
                top.yukonga.miuix.kmp.basic.TextButton(
                    text = "取消",
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                )
                top.yukonga.miuix.kmp.basic.Button(
                    onClick = {
                        onSave(apps.filter { it.packageName in selected })
                        onDismiss()
                    },
                    enabled = appsReady,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                ) {
                    Text(text = if (appsLoading) "读取中…" else "保存")
                }
            }
        }
    }
}

/**
 * 应用选择列表：带搜索。给了 [selectedPackages] 时是多选勾选模式（[onToggle]），
 * 否则是单选点选模式（[onPick]）。无搜索词时只显示非系统应用与已绑定应用，搜得到全部。
 */
@Composable
private fun AppPickList(
    apps: List<ProxyViewModel.BindableApp>,
    appsLoading: Boolean,
    bindings: List<AppBinding>,
    listModifier: Modifier = Modifier.heightIn(max = 420.dp),
    selectedPackages: Set<String>? = null,
    onToggle: ((ProxyViewModel.BindableApp) -> Unit)? = null,
    onPick: ((ProxyViewModel.BindableApp) -> Unit)? = null,
) {
    val spacing = LocalSpacing.current
    var query by remember { mutableStateOf("") }
    // HP-27：remember 全部在早返回之前，加载态切换不串位。
    val boundNodeByPackage = remember(bindings) { bindings.associate { it.packageName to it.nodeName } }
    val filtered =
        remember(apps, query, selectedPackages, boundNodeByPackage) {
            val keyword = query.trim()
            if (keyword.isEmpty()) {
                apps.filter {
                    !it.isSystem ||
                        it.packageName in boundNodeByPackage ||
                        (selectedPackages?.contains(it.packageName) == true)
                }
            } else {
                apps.filter {
                    it.label.contains(keyword, ignoreCase = true) ||
                        it.packageName.contains(keyword, ignoreCase = true)
                }
            }
        }
    top.yukonga.miuix.kmp.basic.TextField(
        value = query,
        onValueChange = { query = it },
        label = "搜索应用",
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(bottom = spacing.space8),
    )
    if (appsLoading && apps.isEmpty()) {
        Text(
            text = "正在读取应用列表…",
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(bottom = spacing.space8),
        )
        return
    }
    if (filtered.isEmpty()) {
        Text(
            text = "没有符合的应用。",
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(bottom = spacing.space8),
        )
        return
    }
    LazyColumn(modifier = listModifier) {
        items(filtered, key = { it.packageName }) { app ->
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable {
                            if (selectedPackages != null) onToggle?.invoke(app) else onPick?.invoke(app)
                        }
                        .padding(vertical = spacing.space6),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BindingAppIcon(packageName = app.packageName)
                Column(modifier = Modifier.weight(1f).padding(start = spacing.space10)) {
                    Text(
                        text = app.label,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text =
                            if (app.userBadge.isBlank()) {
                                app.packageName
                            } else {
                                "${app.packageName} · ${app.userBadge}"
                            },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val boundNode = boundNodeByPackage[app.packageName]
                if (boundNode != null && selectedPackages?.contains(app.packageName) != true) {
                    Text(
                        text = "已绑「$boundNode」",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = spacing.space6),
                    )
                }
                if (selectedPackages != null) {
                    Checkbox(
                        state = ToggleableState(app.packageName in selectedPackages),
                        onClick = { onToggle?.invoke(app) },
                    )
                }
            }
        }
    }
}

@Composable
private fun BindingAppIcon(packageName: String) {
    val bitmap = rememberAppIconBitmap(packageName = packageName, bitmapSize = 80)
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            modifier = Modifier.size(36.dp),
        )
    } else {
        Box(modifier = Modifier.size(36.dp))
    }
}
