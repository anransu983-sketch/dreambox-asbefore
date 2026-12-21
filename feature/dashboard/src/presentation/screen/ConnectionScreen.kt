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
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.feature.dashboard.presentation.screen

import kotlinx.serialization.json.jsonPrimitive
import com.suanran.dreambox.presentation.util.toast
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.feature.dashboard.presentation.component.ConnectionDetailSheet
import com.suanran.dreambox.feature.dashboard.presentation.component.ConnectionLeadingIcon
import com.suanran.dreambox.feature.dashboard.presentation.component.getProtocolColor
import com.suanran.dreambox.feature.dashboard.presentation.viewmodel.ConnectionCardItem
import com.suanran.dreambox.feature.dashboard.presentation.viewmodel.ConnectionSort
import com.suanran.dreambox.feature.dashboard.presentation.viewmodel.ConnectionTab
import com.suanran.dreambox.feature.dashboard.presentation.viewmodel.ConnectionViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TabRowWithContour
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Scaffold
import com.suanran.dreambox.presentation.component.misc.BocchiBlueFg
import com.suanran.dreambox.presentation.component.misc.BocchiPink
import com.suanran.dreambox.presentation.component.misc.BocchiStar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.extended.Delete
import top.yukonga.miuix.kmp.icon.extended.Sort
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.overlay.OverlayListPopup
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SinkFeedback
import top.yukonga.miuix.kmp.utils.pressable

private val SortModes =
    listOf(ConnectionSort.Time, ConnectionSort.Upload, ConnectionSort.Download, ConnectionSort.Host)

private fun ConnectionSort.getDisplayName(): String =
    when (this) {
        ConnectionSort.Time -> FlyTxt.Connection.Sort.Time
        ConnectionSort.Upload -> FlyTxt.Connection.Sort.Upload
        ConnectionSort.Download -> FlyTxt.Connection.Sort.Download
        ConnectionSort.Host -> FlyTxt.Connection.Sort.Host
    }

@Composable
fun ConnectionScreen(navigator: Navigator) {
    val viewModel = koinViewModel<ConnectionViewModel>()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val filteredConnections by viewModel.filteredConnections.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val spacing = AppTheme.spacing

    val scrollBehavior = MiuixScrollBehavior()
    var searchText by remember { mutableStateOf(state.searchQuery) }
    var showSortPopup by remember { mutableStateOf(false) }

    var selectedConnection by remember {
        mutableStateOf<com.suanran.dreambox.core.model.ConnectionInfo?>(null)
    }
    var showDetailSheet by remember { mutableStateOf(false) }
    var showCloseAllConfirm by remember { mutableStateOf(false) }
    // 一键加规则：长按连接卡 → 把域名设为直连/代理/拦截（写入「快速规则」覆写）。
    val quickRulesRepo = org.koin.compose.koinInject<com.suanran.dreambox.core.contract.QuickRulesRepository>()
    val screenContext = androidx.compose.ui.platform.LocalContext.current
    var quickRuleTarget by remember { mutableStateOf<ConnectionCardItem?>(null) }

    // 1.254：按出口过滤最近请求（Surge 请求列表按策略分组的借鉴）：null = 全部，
    // 否则只看走该出口的连接。卡片本身已有代理名/规则/域名/速度，这里只加分组。
    var selectedExit by remember { mutableStateOf<String?>(null) }
    val exits = remember(filteredConnections) {
        filteredConnections.map {
            it.connectionInfo.chains.lastOrNull()?.takeIf { s -> s.isNotBlank() }
                ?: FlyTxt.Connection.Direct
        }.distinct()
    }
    val displayedConnections = remember(filteredConnections, selectedExit) {
        if (selectedExit == null) filteredConnections
        else filteredConnections.filter {
            (it.connectionInfo.chains.lastOrNull()?.takeIf { s -> s.isNotBlank() }
                ?: FlyTxt.Connection.Direct) == selectedExit
        }
    }

    val tabs = listOf(FlyTxt.Connection.Tab.Active, FlyTxt.Connection.Tab.Closed)
    var selectedTabIndex by
        rememberSaveable(state.selectedTab) {
            mutableIntStateOf(
                when (state.selectedTab) {
                    ConnectionTab.ACTIVE -> 0
                    ConnectionTab.CLOSED -> 1
                }
            )
        }
    val selectedSortIndex =
        remember(state.sortBy) { SortModes.indexOf(state.sortBy).coerceAtLeast(0) }
    val emptyStateText =
        when {
            state.isLoading -> FlyTxt.Connection.Loading
            // HOME-15: a query failure is not "no connections".
            state.error != null -> "连接查询失败：${state.error}"
            state.searchQuery.isNotEmpty() -> FlyTxt.Connection.NoResults
            else -> FlyTxt.Connection.Empty
        }

    LaunchedEffect(selectedTabIndex) {
        val tab = if (selectedTabIndex == 0) ConnectionTab.ACTIVE else ConnectionTab.CLOSED
        viewModel.setTab(tab)
    }

    LaunchedEffect(searchText) {
        if (searchText != state.searchQuery) {
            viewModel.setSearchQuery(searchText)
        }
    }

    LaunchedEffect(state.searchQuery) {
        if (searchText != state.searchQuery) {
            searchText = state.searchQuery
        }
    }

    LaunchedEffect(showDetailSheet, selectedConnection) {
        if (showDetailSheet && selectedConnection == null) {
            showDetailSheet = false
        }
    }
    LaunchedEffect(state.snapshot, state.selectedTab, showDetailSheet, selectedConnection?.id) {
        if (!showDetailSheet || state.selectedTab != ConnectionTab.ACTIVE) return@LaunchedEffect
        val selectedId = selectedConnection?.id ?: return@LaunchedEffect
        val updated = state.snapshot?.connections?.firstOrNull { it.id == selectedId }
        when {
            updated != null && updated != selectedConnection -> selectedConnection = updated
            updated == null -> showDetailSheet = false
        }
    }
    DisposableEffect(Unit) {
        viewModel.resetHistory()
        viewModel.startPolling()

        onDispose {
            viewModel.stopPolling()
        }
    }
    // Stop polling when app goes to background, resume on foreground.
    // HOME-16: opening the detail sheet no longer pauses polling — the
    // snapshot effect above refreshes the open detail (bytes/duration)
    // from each new snapshot, which only works while polling continues.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> viewModel.pausePolling()
                Lifecycle.Event.ON_RESUME -> viewModel.resumePolling()
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = FlyTxt.Connection.Title,
                scrollBehavior = scrollBehavior,
                navigationIconPadding = 0.dp,
                navigationIcon = { NavigationBackIcon(navigator = navigator) },
                actions = {
                    Box {
                        IconButton(
                            modifier = Modifier.padding(end = spacing.space12),
                            onClick = { showSortPopup = true },
                        ) {
                            Icon(
                                imageVector = MiuixIcons.Sort,
                                contentDescription = FlyTxt.Connection.SortBy.trimEnd(':', '：'),
                                tint = MiuixTheme.colorScheme.onSurface,
                            )
                        }
                        OverlayListPopup(
                            show = showSortPopup,
                            alignment = PopupPositionProvider.Align.BottomEnd,
                            onDismissRequest = { showSortPopup = false },
                        ) {
                            ListPopupColumn {
                                SortModes.forEachIndexed { index, mode ->
                                    DropdownImpl(
                                        text = mode.getDisplayName(),
                                        optionSize = SortModes.size,
                                        isSelected = selectedSortIndex == index,
                                        onSelectedIndexChange = {
                                            if (mode != state.sortBy) viewModel.setSortBy(mode)
                                            showSortPopup = false
                                        },
                                        index = index,
                                    )
                                }
                            }
                        }
                    }
                    // HOME-18: closing every connection needs confirmation;
                    // a stray tap must not drop all traffic.
                    IconButton(onClick = { showCloseAllConfirm = true }) {
                        Icon(
                            imageVector = MiuixIcons.Delete,
                            contentDescription = FlyTxt.Connection.CloseAll,
                            tint = MiuixTheme.colorScheme.onSurface,
                        )
                    }
                },
            )
        }
    ) { innerPadding ->
        val mainLikePadding = rememberStandalonePageMainPadding()
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = innerPadding,
            contentPadding =
                PaddingValues(
                    start = spacing.screenHorizontal,
                    end = spacing.screenHorizontal,
                    top = innerPadding.calculateTopPadding(),
                    bottom = mainLikePadding.calculateBottomPadding() + spacing.space12,
                ),
        ) {
            item {
                TextField(
                    value = searchText,
                    onValueChange = { searchText = it },
                    modifier = Modifier.fillMaxWidth().padding(top = spacing.space20),
                    label = FlyTxt.Connection.SearchHint,
                    singleLine = true,
                )
            }

            item {
                TabRowWithContour(
                    modifier = Modifier.padding(top = spacing.space12),
                    tabs = tabs,
                    selectedTabIndex = selectedTabIndex,
                    onTabSelected = { selectedTabIndex = it },
                )
            }

            // HOME-15: surface polling/close failures; a retained list under
            // an error is stale data, not live state.
            state.error?.let { errorText ->
                item {
                    Text(
                        text = if (state.snapshot == null) {
                            "连接查询失败：$errorText"
                        } else {
                            "刷新失败，下方为上次数据（可能已过期）：$errorText"
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.error,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.clearError() }
                            .padding(top = spacing.space12),
                    )
                }
            }

            // HOME-17: state the scope of the closed list honestly.
            if (state.selectedTab == ConnectionTab.CLOSED) {
                item {
                    Text(
                        text = "仅记录本次运行期间观察到的已关闭连接（最多 100 条），重启应用后清空。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = spacing.space12),
                    )
                }
            }

            if (exits.isNotEmpty()) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(top = spacing.space12),
                        horizontalArrangement = Arrangement.spacedBy(spacing.space8),
                    ) {
                        ExitChip(
                            label = "全部",
                            selected = selectedExit == null,
                            onClick = { selectedExit = null },
                        )
                        exits.forEach { exit ->
                            ExitChip(
                                label = exit,
                                selected = selectedExit == exit,
                                onClick = { selectedExit = exit },
                            )
                        }
                    }
                }
            }

            if (displayedConnections.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(spacing.space32),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (selectedExit != null) "该出口暂无连接" else emptyStateText,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            } else {
                items(
                    items = displayedConnections,
                    key = { it.connectionInfo.id },
                    contentType = { "connection" },
                ) { connection ->
                    StashConnectionCard(
                        item = connection,
                        showCloseAction = state.selectedTab == ConnectionTab.ACTIVE,
                        onClick = {
                            val isSameConnection = selectedConnection?.id == connection.connectionInfo.id
                            if (!isSameConnection || !showDetailSheet) {
                                selectedConnection = connection.connectionInfo
                                showDetailSheet = true
                            }
                        },
                        onLongClick = { quickRuleTarget = connection },
                        onClose = {
                            scope.launch {
                                val closed = viewModel.closeConnection(connection.connectionInfo.id)
                                if (closed) {
                                    if (selectedConnection?.id == connection.connectionInfo.id) {
                                        showDetailSheet = false
                                        selectedConnection = null
                                    }
                                } else {
                                    screenContext.toast("关闭连接失败，连接可能已结束或核心未运行")
                                }
                            }
                        },
                        modifier = Modifier.padding(vertical = spacing.space6),
                    )
                }
            }
        }

        com.suanran.dreambox.presentation.component.dialog.AppConfirmDialog(
            show = showCloseAllConfirm,
            title = FlyTxt.Connection.CloseAll,
            message = "将立即断开当前全部 ${state.totalConnections} 条连接，正在进行的下载/通话会被中断。确定关闭？",
            onDismissRequest = { showCloseAllConfirm = false },
            onConfirm = {
                showCloseAllConfirm = false
                scope.launch {
                    val closed = viewModel.closeAllConnections()
                    if (closed) {
                        showDetailSheet = false
                        selectedConnection = null
                    } else {
                        // HOME-15: failure must be visible, not silent.
                        screenContext.toast("关闭全部连接失败，核心可能未运行")
                    }
                }
            },
            confirmText = "全部关闭",
        )

        // 一键加规则弹窗
        val qrTarget = quickRuleTarget
        val qrHost = remember(qrTarget) { qrTarget?.let { quickRuleHostOf(it.connectionInfo.metadata) } }
        // HOME-19: an unparseable/invalid target host must not silently do
        // nothing on long-press, and must never reach the rule file.
        LaunchedEffect(qrTarget, qrHost) {
            if (qrTarget != null && qrHost == null) {
                screenContext.toast("无法识别该连接的目标主机，未添加规则")
                quickRuleTarget = null
            }
        }
        com.suanran.dreambox.presentation.component.dialog.AppDialog(
            show = qrTarget != null && qrHost != null,
            title = qrHost ?: "",
            onDismissRequest = { quickRuleTarget = null },
        ) {
            if (qrTarget != null && qrHost != null) {
                val isIp = isIpLiteral(qrHost)
                // HOME-19: a policy name containing a comma/newline would
                // corrupt the comma-separated rule line, so it is not
                // offered as a target at all.
                val rawProxyTarget = qrTarget.connectionInfo.chains.lastOrNull()
                    ?.takeIf { it.isNotBlank() }
                val proxyTarget = rawProxyTarget?.takeIf { isSafeRulePolicy(it) }
                Column(modifier = Modifier.fillMaxWidth()) {
                    listOfNotNull(
                        "设为直连" to "DIRECT",
                        proxyTarget?.let { "设为代理（走 $it）" to it },
                        "设为拦截" to "REJECT",
                    ).forEach { (label, policy) ->
                        Text(
                            text = label,
                            style = MiuixTheme.textStyles.body1,
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    val line = quickRuleLine(qrHost, isIp, policy)
                                    quickRuleTarget = null
                                    scope.launch {
                                        val added = runCatching {
                                            quickRulesRepo.addQuickRule(line)
                                        }.getOrNull()
                                        screenContext.toast(
                                            when (added) {
                                                true -> "已写入快速规则：$line"
                                                false -> "这条快速规则已经有了"
                                                null -> "写入快速规则失败，未添加"
                                            },
                                        )
                                    }
                                }
                                .padding(vertical = spacing.space12),
                        )
                    }
                    if (rawProxyTarget != null && proxyTarget == null) {
                        Text(
                            text = "当前出口名称含逗号等字符，无法安全写入规则，已隐藏「设为代理」选项。",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.error,
                            modifier = Modifier.padding(top = spacing.space6),
                        )
                    }
                    Text(
                        text = if (isIp) {
                            "按 IP 精确匹配这一个地址，写入「快速规则」覆写并请求重新应用到当前配置。"
                        } else {
                            "按域名后缀匹配，包含全部子域名，写入「快速规则」覆写并请求重新应用到当前配置。"
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.padding(top = spacing.space6),
                    )
                }
            }
        }

        ConnectionDetailSheet(
            show = showDetailSheet,
            connectionInfo = selectedConnection,
            canInterrupt = state.selectedTab == ConnectionTab.ACTIVE,
            onInterruptConnection = { id -> viewModel.closeConnection(id) },
            onDismiss = { showDetailSheet = false },
            onDismissFinished = { selectedConnection = null },
        )
    }
}

/**
 * Stash 风格的连接卡片：三行布局
 * 第一行：开始时间（本地 HH:mm:ss）+ 域名:端口
 * 第二行：走的代理名（chains 最后一个，无则为 DIRECT）+ 匹配规则
 * 第三行：↑ 上传速度 ↓ 下载速度
 */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun StashConnectionCard(
    item: ConnectionCardItem,
    showCloseAction: Boolean,
    onClick: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
) {
    val spacing = AppTheme.spacing
    val radii = AppTheme.radii
    val sizes = AppTheme.sizes
    val shape = RoundedCornerShape(radii.radius24)
    val interactionSource = remember { MutableInteractionSource() }
    val info = item.connectionInfo

    val hostPort = item.displayHost
    val startTimeText = remember(info.start) { formatStartTimeHms(info.start) }
    val proxyName = info.chains.lastOrNull().orEmpty().ifEmpty { FlyTxt.Connection.Direct }
    val ruleText = remember(info.rule, info.rulePayload) {
        when {
            info.rule.isNotBlank() && info.rulePayload.isNotBlank() ->
                "${info.rule} · ${info.rulePayload}"
            info.rule.isNotBlank() -> info.rule
            else -> info.rulePayload
        }
    }

    // 深色跟随主题卡面（旧版恒白卡配主题浅字，深色下看不清，1.77 改）
    val dark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    Row(
        modifier = modifier
            .fillMaxWidth()
            .pressable(interactionSource = interactionSource, indication = SinkFeedback())
            .clip(shape)
            .background(if (dark) MiuixTheme.colorScheme.surfaceContainer else Color.White)
            .border(1.dp, BocchiPink.copy(alpha = if (dark) 0.3f else 0.45f), shape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(horizontal = spacing.space16, vertical = spacing.space12),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.space12),
    ) {
        ConnectionLeadingIcon(
            metadata = info.metadata,
            network = item.network,
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(spacing.space4),
        ) {
            // 第一行（Surge 式）：域名:端口做主行大字，右侧总量等宽数字
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.space8),
            ) {
                Text(
                    text = hostPort,
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium),
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .basicMarquee(),
                )
                Text(
                    text = item.totalText,
                    style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }
            // 第二行：出口（代理名）· 应用 · 匹配规则，全小字灰
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.space8),
            ) {
                Text(
                    text = proxyName,
                    style = MiuixTheme.textStyles.footnote1,
                    color = getProtocolColor(item.network),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).basicMarquee(),
                )
                if (item.processName.isNotBlank()) {
                    Text(
                        text = item.processName,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                if (ruleText.isNotBlank()) {
                    Text(
                        text = ruleText,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .basicMarquee(),
                    )
                }
            }
            // 第三行：时间 + 实时速度（等宽数字，扫读不跳动）
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.space12),
            ) {
                if (startTimeText.isNotBlank()) {
                    Text(
                        text = startTimeText,
                        style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
                SpeedText(
                    label = "↑",
                    speedText = item.uploadSpeedText,
                    accentColor = BocchiBlueFg,
                )
                SpeedText(
                    label = "↓",
                    speedText = item.downloadSpeedText,
                    accentColor = BocchiStar,
                )
            }
        }
        if (showCloseAction) {
            Box(
                modifier = Modifier.heightIn(min = sizes.connectionLeadingIconSize),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = MiuixIcons.Delete,
                    contentDescription = FlyTxt.Connection.Detail.Action.Interrupt,
                    tint = MiuixTheme.colorScheme.error,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable(onClick = onClose)
                        .padding(horizontal = spacing.space12, vertical = spacing.space8),
                )
            }
        }
    }
}

@Composable
private fun SpeedText(
    label: String,
    speedText: String,
    accentColor: Color,
) {
    val spacing = AppTheme.spacing
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.space6),
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = accentColor,
            maxLines = 1,
        )
        Text(
            text = speedText,
            style = MiuixTheme.textStyles.footnote1.copy(fontFeatureSettings = "tnum"),
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = 1,
        )
    }
}

private val HmsTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")

/** 把连接 start（ISO 时间）转成本地 HH:mm:ss，解析失败返回空串。 */
private fun formatStartTimeHms(start: String): String {
    if (start.isBlank()) return ""
    return try {
        java.time.OffsetDateTime.parse(start)
            .atZoneSameInstant(java.time.ZoneId.systemDefault())
            .toLocalTime()
            .format(HmsTimeFormatter)
    } catch (_: Exception) {
        ""
    }
}


/**
 * 连接的目标主机：嗅探域名优先，其次 host，再次目标 IP。
 *
 * HOME-19: the result is validated before it can reach a rule line.
 * - IPv6 literals are kept whole (the old substringBefore(':') turned
 *   2001:db8::1 into "2001"); a port is only stripped from bracketed
 *   "[v6]:port" or single-colon "host:port" forms.
 * - IPv4 must be four 0–255 octets (999.999.999.999 is rejected, not
 *   turned into an illegal IP-CIDR).
 * - Domains are IDN-normalized and label-checked; commas, whitespace,
 *   newlines, slashes etc. are rejected instead of being spliced into
 *   the comma-separated rule.
 * Returns null when nothing usable is present.
 */
private fun quickRuleHostOf(metadata: kotlinx.serialization.json.JsonObject): String? {
    fun field(key: String): String? =
        metadata[key]?.let { runCatching { it.jsonPrimitive.content }.getOrNull() }
            ?.trim()?.takeIf { it.isNotBlank() }
    val raw = field("sniffHost") ?: field("host") ?: field("destinationIP") ?: return null
    return normalizeQuickRuleHost(raw)
}

private fun normalizeQuickRuleHost(raw: String): String? {
    var host = raw.trim()
    if (host.isEmpty() || host.any { it.isWhitespace() || it.isISOControl() }) return null
    if (host.contains("://") || host.contains('/') || host.contains('@') ||
        host.contains(',') || host.contains('#') || host.contains('?')
    ) {
        return null
    }
    if (host.startsWith("[")) {
        // [IPv6] or [IPv6]:port
        val close = host.indexOf(']')
        if (close < 0) return null
        val inside = host.substring(1, close)
        val rest = host.substring(close + 1)
        if (rest.isNotEmpty() && !(rest.startsWith(":") && isValidPort(rest.drop(1)))) return null
        return inside.lowercase().takeIf { isValidIpv6(it) }
    }
    val colonCount = host.count { it == ':' }
    if (colonCount >= 2) {
        // Bare IPv6 literal (no port): keep whole, validate strictly.
        // Zone ids (%eth0) are not valid in rules.
        if (host.contains('%')) return null
        return host.lowercase().takeIf { isValidIpv6(it) }
    }
    if (colonCount == 1) {
        val port = host.substringAfter(':')
        if (!isValidPort(port)) return null
        host = host.substringBefore(':')
    }
    host = host.lowercase().trimEnd('.')
    if (host.isEmpty()) return null
    if (host.all { it.isDigit() || it == '.' }) {
        return host.takeIf { isValidIpv4(it) }
    }
    return normalizeDomain(host)
}

private fun isValidPort(port: String): Boolean {
    if (port.isEmpty() || port.length > 5 || !port.all { it.isDigit() }) return false
    return port.toInt() in 1..65535
}

private fun isValidIpv4(host: String): Boolean {
    val parts = host.split('.')
    if (parts.size != 4) return false
    return parts.all { part ->
        part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
            // Reject leading zeros ("010") — parsers disagree on octal.
            (part.length == 1 || part[0] != '0') &&
            part.toInt() in 0..255
    }
}

private fun isValidIpv6(host: String): Boolean {
    if (host.isEmpty() || host.contains(":::")) return false
    val doubleColon = host.indexOf("::")
    if (doubleColon >= 0 && host.indexOf("::", doubleColon + 2) >= 0) return false
    if (doubleColon < 0 && (host.startsWith(":") || host.endsWith(":"))) return false

    fun groupCount(part: String): Int? {
        if (part.isEmpty()) return 0
        val groups = part.split(':')
        var count = 0
        for ((index, group) in groups.withIndex()) {
            when {
                group.contains('.') -> {
                    // Embedded IPv4 tail counts as two groups, must be last.
                    if (index != groups.lastIndex || !isValidIpv4(group)) return null
                    count += 2
                }
                group.length in 1..4 && group.all {
                    it.isDigit() || it in 'a'..'f' || it in 'A'..'F'
                } -> count += 1
                else -> return null
            }
        }
        return count
    }

    return if (doubleColon >= 0) {
        val left = groupCount(host.substring(0, doubleColon)) ?: return false
        val right = groupCount(host.substring(doubleColon + 2)) ?: return false
        // "::" must compress at least one group of zeros.
        left + right < 8
    } else {
        groupCount(host) == 8
    }
}

private fun normalizeDomain(host: String): String? {
    val ascii = runCatching { java.net.IDN.toASCII(host) }.getOrNull() ?: return null
    if (ascii.length > 253) return null
    val labels = ascii.split('.')
    if (labels.isEmpty()) return null
    // An all-numeric final label is a malformed IP, not a domain.
    if (labels.last().all { it.isDigit() }) return null
    val labelOk = labels.all { label ->
        label.length in 1..63 &&
            !label.startsWith("-") && !label.endsWith("-") &&
            label.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }
    return if (labelOk) ascii.lowercase() else null
}

private fun isIpLiteral(host: String): Boolean = isValidIpv4(host) || isValidIpv6(host)

/**
 * HOME-19: policy names are spliced into a comma-separated rule line, so
 * commas, quotes and control characters (incl. newlines) are unsafe.
 * Leading/trailing whitespace would also change the referenced name.
 */
private fun isSafeRulePolicy(policy: String): Boolean =
    policy.isNotBlank() && policy == policy.trim() &&
        policy.none { it == ',' || it == '"' || it == '\'' || it.isISOControl() }

private fun quickRuleLine(host: String, isIp: Boolean, policy: String): String =
    when {
        isIp && host.contains(':') -> "IP-CIDR6,$host/128,$policy"
        isIp -> "IP-CIDR,$host/32,$policy"
        else -> "DOMAIN-SUFFIX,$host,$policy"
    }

/** 按出口过滤用的小芯片（1.254）：选中实心主色、未选描边。 */
@Composable
private fun ExitChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val primary = MiuixTheme.colorScheme.primary
    val shape = RoundedCornerShape(17.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) primary else Color.Transparent)
            .then(
                if (selected) Modifier
                else Modifier.border(1.dp, primary.copy(alpha = 0.55f), shape),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = if (selected) Color.White else primary,
            maxLines = 1,
        )
    }
}
