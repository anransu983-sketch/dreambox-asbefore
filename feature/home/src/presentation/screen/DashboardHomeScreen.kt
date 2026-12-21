package com.suanran.dreambox.feature.home.presentation.screen

import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import com.suanran.dreambox.core.model.tunnel.TunnelState
import com.suanran.dreambox.core.util.format.formatBytesForDisplay
import com.suanran.dreambox.feature.home.presentation.viewmodel.DashboardAggregateSnapshot
import com.suanran.dreambox.feature.home.presentation.viewmodel.DashboardPolicyShortcut
import com.suanran.dreambox.feature.home.presentation.viewmodel.DashboardSpeedSample
import com.suanran.dreambox.feature.home.presentation.viewmodel.DashboardTrafficShare
import com.suanran.dreambox.feature.home.presentation.viewmodel.ExitIpInfo
import com.suanran.dreambox.feature.home.presentation.viewmodel.HomeProxyControlState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.max

/**
 * Surge 6-inspired minimalist dashboard paired with an Egern-style dual-curve
 * real-time speed chart. Every metric is bound strictly to real runtime state;
 * unavailable values render as "--" with zero hardcoded/mock numbers.
 */
private data class DashboardPalette(
    val bg: Color,
    val card: Color,
    val cardBorder: Color,
    val segmentTrack: Color,
    val segmentSelected: Color,
    val divider: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val amber: Color,
    val amberSoftBg: Color,
    val amberSoftFg: Color,
    val blue: Color,
    val blueSoftBg: Color,
    val blueSoftFg: Color,
    val pink: Color,
    val pinkSoftBg: Color,
    val pinkSoftFg: Color,
    val green: Color,
    val greenSoftBg: Color,
    val greenSoftFg: Color,
    val trackEmpty: Color,
    val gridLine: Color,
)

private const val DASHBOARD_PREFS_NAME = "dreambox_dashboard_prefs"
private const val DASHBOARD_ORDER_KEY = "card_order_v1"
private const val DASHBOARD_HIDDEN_KEY = "card_hidden_v1"

private val defaultCardOrder = listOf(
    "connection",
    "outbound_mode",
    "exit_latency",
    "realtime_speed",
    "traffic_share",
    "policy_shortcuts",
)

private fun cardLabel(id: String): String = when (id) {
    "connection" -> "连接开关"
    "outbound_mode" -> "出站模式"
    "exit_latency" -> "出口 IP 与延迟"
    "realtime_speed" -> "实时速率与活动"
    "traffic_share" -> "活跃连接流量占比"
    "policy_shortcuts" -> "策略组快捷"
    else -> id
}

private fun loadCardOrder(context: Context): List<String> {
    val prefs = context.getSharedPreferences(DASHBOARD_PREFS_NAME, Context.MODE_PRIVATE)
    val raw = prefs.getString(DASHBOARD_ORDER_KEY, null) ?: return defaultCardOrder
    val saved = raw.split(",").filter { it in defaultCardOrder }.distinct()
    val missing = defaultCardOrder.filter { it !in saved }
    return saved + missing
}

private fun loadHiddenCards(context: Context): Set<String> {
    val prefs = context.getSharedPreferences(DASHBOARD_PREFS_NAME, Context.MODE_PRIVATE)
    return prefs.getStringSet(DASHBOARD_HIDDEN_KEY, emptySet()) ?: emptySet()
}

private fun saveCardLayout(context: Context, order: List<String>, hidden: Set<String>) {
    context.getSharedPreferences(DASHBOARD_PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(DASHBOARD_ORDER_KEY, order.joinToString(","))
        .putStringSet(DASHBOARD_HIDDEN_KEY, hidden)
        .apply()
}

@Composable
private fun rememberDashboardPalette(): DashboardPalette {
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    return if (isDark) {
        DashboardPalette(
            bg = MiuixTheme.colorScheme.background,
            card = MiuixTheme.colorScheme.surface,
            cardBorder = Color.White.copy(alpha = 0.08f),
            segmentTrack = Color.White.copy(alpha = 0.07f),
            segmentSelected = Color.White.copy(alpha = 0.16f),
            divider = Color.White.copy(alpha = 0.08f),
            textPrimary = MiuixTheme.colorScheme.onSurface,
            textSecondary = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textMuted = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
            amber = Color(0xFFF59E0B),
            amberSoftBg = Color(0xFFF59E0B).copy(alpha = 0.18f),
            amberSoftFg = Color(0xFFFBBF24),
            blue = Color(0xFF60A5FA),
            blueSoftBg = Color(0xFF3B82F6).copy(alpha = 0.18f),
            blueSoftFg = Color(0xFF93C5FD),
            pink = Color(0xFFF472B6),
            pinkSoftBg = Color(0xFFEC4899).copy(alpha = 0.18f),
            pinkSoftFg = Color(0xFFF9A8D4),
            green = Color(0xFF34D399),
            greenSoftBg = Color(0xFF10B981).copy(alpha = 0.18f),
            greenSoftFg = Color(0xFF6EE7B7),
            trackEmpty = Color.White.copy(alpha = 0.09f),
            gridLine = Color.White.copy(alpha = 0.07f),
        )
    } else {
        // HP-32：浅色仪表盘跟随主题（背景/卡面/轨道/文字取主题色），
        // 不再整套硬编码 #F5F5F7/白卡无视自定义主题。深色判定口径不变。
        DashboardPalette(
            bg = MiuixTheme.colorScheme.background,
            card = MiuixTheme.colorScheme.surface,
            cardBorder = MiuixTheme.colorScheme.outline.copy(alpha = 0.35f),
            segmentTrack = MiuixTheme.colorScheme.surfaceVariant,
            segmentSelected = MiuixTheme.colorScheme.surface,
            divider = MiuixTheme.colorScheme.outline.copy(alpha = 0.3f),
            textPrimary = MiuixTheme.colorScheme.onSurface,
            textSecondary = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textMuted = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
            amber = Color(0xFFF59E0B),
            amberSoftBg = Color(0xFFFEF3C7),
            amberSoftFg = Color(0xFFB45309),
            blue = Color(0xFF3B82F6),
            blueSoftBg = Color(0xFFDBEAFE),
            blueSoftFg = Color(0xFF1D4ED8),
            pink = Color(0xFFEC4899),
            pinkSoftBg = Color(0xFFFCE7F3),
            pinkSoftFg = Color(0xFFBE185D),
            green = Color(0xFF10B981),
            greenSoftBg = Color(0xFFD1FAE5),
            greenSoftFg = Color(0xFF047857),
            trackEmpty = MiuixTheme.colorScheme.surfaceVariant,
            gridLine = MiuixTheme.colorScheme.outline.copy(alpha = 0.3f),
        )
    }
}

@Composable
fun DashboardHomeScreen(
    mainInnerPadding: PaddingValues,
    controlState: HomeProxyControlState,
    statusText: String,
    activeNodeName: String?,
    profileName: String?,
    tunnelMode: TunnelState.Mode?,
    exitIpInfo: ExitIpInfo?,
    exitIpLoading: Boolean,
    exitIpRefreshFailed: Boolean = false,
    aggregate: DashboardAggregateSnapshot,
    connectionCount: Int = 0,
    totalTrafficBytes: Long = 0L,
    proxyGroups: List<ProxyGroupInfo> = emptyList(),
    onToggleConnection: () -> Unit,
    onSelectTunnelMode: (TunnelState.Mode) -> Unit,
    onRefreshExitIp: () -> Unit,
    onTestPrimaryDelay: () -> Unit = {},
    // HOME-12：异步结果回调，成功才关弹窗；未受理/失败保持打开并已报错。
    onSelectNode: (String, String, (Boolean) -> Unit) -> Unit = { _, _, result -> result(false) },
    onOpenConnections: () -> Unit = {},
    onOpenProxyTab: () -> Unit,
    onOpenTraffic: () -> Unit,
    onOpenDashboardPanel: (() -> Unit)?,
    isRemoteController: Boolean = false,
    isTestingDelay: Boolean = false,
) {
    val context = LocalContext.current
    val palette = rememberDashboardPalette()
    val isRunning = controlState == HomeProxyControlState.Running
    val isBusy = controlState == HomeProxyControlState.Connecting ||
        controlState == HomeProxyControlState.Disconnecting

    var cardOrder by remember { mutableStateOf(loadCardOrder(context)) }
    var hiddenCards by remember { mutableStateOf(loadHiddenCards(context)) }
    var showCustomizeDialog by remember { mutableStateOf(false) }
    var quickSelectGroupName by remember { mutableStateOf<String?>(null) }

    val visibleCardIds = remember(cardOrder, hiddenCards) {
        cardOrder.filter { it !in hiddenCards }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
            .statusBarsPadding(),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 12.dp,
            bottom = mainInnerPadding.calculateBottomPadding() + 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Minimal Surge 6 header row
        item("header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = "仪表盘",
                        color = palette.textPrimary,
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (!profileName.isNullOrBlank()) {
                        Text(
                            text = profileName,
                            color = palette.textMuted,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    HeaderPillBadge(
                        label = "自定义",
                        bg = palette.segmentTrack,
                        fg = palette.textSecondary,
                        onClick = { showCustomizeDialog = true },
                    )
                    if (onOpenDashboardPanel != null) {
                        HeaderPillBadge(
                            label = "面板",
                            bg = palette.blueSoftBg,
                            fg = palette.blueSoftFg,
                            onClick = onOpenDashboardPanel,
                        )
                    }
                    HeaderPillBadge(
                        // HP-23：与流量占比卡入口区分命名（药丸=流量统计页，
                        // 卡片=占比详情，同去处但不再两个入口一个名字）。
                        label = "流量统计",
                        bg = palette.pinkSoftBg,
                        fg = palette.pinkSoftFg,
                        onClick = onOpenTraffic,
                    )
                }
            }
        }

        visibleCardIds.forEach { cardId ->
            when (cardId) {
                "connection" -> item("connection") {
                    ConnectionCard(
                        palette = palette,
                        isRunning = isRunning,
                        isBusy = isBusy,
                        controlState = controlState,
                        isRemoteController = isRemoteController,
                        statusText = statusText,
                        activeNodeName = if (isRunning) activeNodeName else null,
                        uptimeText = if (isRunning) aggregate.uptimeHms else null,
                        onToggle = onToggleConnection,
                    )
                }
                "outbound_mode" -> item("outbound_mode") {
                    OutboundModeCard(
                        palette = palette,
                        // HOME-11：未运行时不残留高亮旧模式。
                        currentMode = if (isRunning) tunnelMode else null,
                        enabled = isRunning,
                        onSelect = onSelectTunnelMode,
                    )
                }
                "exit_latency" -> item("exit_latency") {
                    ExitIpLatencyCard(
                        palette = palette,
                        isRunning = isRunning,
                        exitIpInfo = if (isRunning) exitIpInfo else null,
                        isLoading = exitIpLoading,
                        refreshFailed = exitIpRefreshFailed,
                        // HOME-07：未运行不显示旧延迟（聚合快照可能滞后一拍）。
                        latencyMs = if (isRunning) aggregate.latencyMs else null,
                        isTestingDelay = isTestingDelay,
                        onRefresh = onRefreshExitIp,
                        onTestDelay = onTestPrimaryDelay,
                    )
                }
                "realtime_speed" -> item("realtime_speed") {
                    RealtimeSpeedCard(
                        palette = palette,
                        isRunning = isRunning,
                        samples = aggregate.speed.samples,
                        currentDownloadBps = aggregate.speed.currentDownloadBps,
                        currentUploadBps = aggregate.speed.currentUploadBps,
                        peakBps = aggregate.speed.peakBps,
                        connectionCount = connectionCount,
                        totalTrafficBytes = totalTrafficBytes,
                        onOpenConnections = onOpenConnections,
                    )
                }
                "traffic_share" -> item("traffic_share") {
                    TrafficShareCard(
                        palette = palette,
                        // HOME-07：未运行清零占比，不留旧数据。
                        share = if (isRunning) {
                            aggregate.trafficShare
                        } else {
                            DashboardTrafficShare()
                        },
                        onClick = onOpenTraffic,
                    )
                }
                "policy_shortcuts" -> item("policy_shortcuts") {
                    PolicyGroupShortcutsCard(
                        palette = palette,
                        // HOME-07：未运行不显示各组旧延迟。
                        shortcuts = if (isRunning) {
                            aggregate.shortcuts
                        } else {
                            aggregate.shortcuts.map { it.copy(delayMs = null) }
                        },
                        onGroupClick = { groupName ->
                            val hasGroup = proxyGroups.any { it.name == groupName }
                            if (hasGroup) {
                                quickSelectGroupName = groupName
                            } else {
                                onOpenProxyTab()
                            }
                        },
                        onOpenProxyTab = onOpenProxyTab,
                    )
                }
            }
        }
    }

    if (showCustomizeDialog) {
        CustomizeDashboardDialog(
            palette = palette,
            order = cardOrder,
            hidden = hiddenCards,
            onDismiss = { showCustomizeDialog = false },
            onSave = { newOrder, newHidden ->
                cardOrder = newOrder
                hiddenCards = newHidden
                saveCardLayout(context, newOrder, newHidden)
                showCustomizeDialog = false
            },
        )
    }

    val targetGroup = quickSelectGroupName?.let { name -> proxyGroups.firstOrNull { it.name == name } }
    if (targetGroup != null) {
        QuickNodeSelectDialog(
            palette = palette,
            group = targetGroup,
            isRunning = isRunning,
            onSelect = { nodeName ->
                // HOME-12：等异步切换结果，成功才关窗。
                onSelectNode(targetGroup.name, nodeName) { ok ->
                    if (ok) quickSelectGroupName = null
                }
            },
            onOpenFullProxy = {
                quickSelectGroupName = null
                onOpenProxyTab()
            },
            onDismiss = { quickSelectGroupName = null },
        )
    }
}

@Composable
private fun DashboardCard(
    palette: DashboardPalette,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(palette.card)
            .border(1.dp, palette.cardBorder, shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(16.dp),
    ) {
        content()
    }
}

@Composable
private fun HeaderPillBadge(
    label: String,
    bg: Color,
    fg: Color,
    onClick: () -> Unit,
) {
    // HP-17/30：热区 ≥48dp（padding 入 clickable），带 Button 语义。
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(50))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun ConnectionCard(
    palette: DashboardPalette,
    isRunning: Boolean,
    isBusy: Boolean,
    controlState: HomeProxyControlState,
    isRemoteController: Boolean,
    statusText: String,
    activeNodeName: String?,
    uptimeText: String?,
    onToggle: () -> Unit,
) {
    val dotColor by animateColorAsState(
        targetValue = when {
            isRunning -> palette.amber
            isBusy -> palette.blue
            else -> palette.textMuted.copy(alpha = 0.55f)
        },
        animationSpec = tween(220),
        label = "statusDot",
    )

    DashboardCard(palette = palette) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = statusText,
                        color = palette.textPrimary,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        // HP-29：大字号下状态行不与运行时长 pill 挤压，状态先省略。
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (isRunning) palette.amberSoftBg else palette.segmentTrack)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            text = uptimeText ?: "--",
                            style = MiuixTheme.textStyles.footnote1.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = if (isRunning) palette.amberSoftFg else palette.textMuted,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                // HP-11：开关点不动时说明原因（远程/Lost），视觉与行为一致。
                val toggleHint = when {
                    isRemoteController -> "远程控制中，连接开关由远程端控制"
                    controlState == HomeProxyControlState.Lost ->
                        "连接已丢失，请检查远程控制器或重启应用后重试"
                    else -> null
                }
                Text(
                    text = toggleHint ?: activeNodeName?.takeIf { it.isNotBlank() } ?: "--",
                    color = palette.textSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            AmberToggleSwitch(
                checked = isRunning,
                // HOME-62：启动中可点停，只有停止中禁用。
                enabled = controlState != HomeProxyControlState.Disconnecting &&
                    !isRemoteController &&
                    controlState != HomeProxyControlState.Lost,
                palette = palette,
                onClick = onToggle,
            )
        }
    }
}

@Composable
private fun AmberToggleSwitch(
    checked: Boolean,
    enabled: Boolean,
    palette: DashboardPalette,
    onClick: () -> Unit,
) {
    val trackColor by animateColorAsState(
        targetValue = if (checked) palette.amber else palette.segmentTrack,
        animationSpec = tween(220),
        label = "switchTrack",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 24.dp else 2.dp,
        animationSpec = tween(220),
        label = "switchThumb",
    )
    // HP-30：toggleable + Role.Switch 暴露开/关状态；外层 48dp 热区。
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = { onClick() },
            )
            .semantics { contentDescription = "代理连接开关" },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(56.dp)
                .height(32.dp)
                .clip(RoundedCornerShape(50))
                .background(
                    if (enabled) trackColor else trackColor.copy(alpha = 0.45f),
                ),
            contentAlignment = Alignment.CenterStart,
        ) {
            Box(
                modifier = Modifier
                    .offset(x = thumbOffset)
                    .size(28.dp)
                    .shadow(2.dp, CircleShape)
                    .clip(CircleShape)
                    .background(Color.White),
            )
        }
    }
}

@Composable
private fun OutboundModeCard(
    palette: DashboardPalette,
    currentMode: TunnelState.Mode?,
    enabled: Boolean,
    onSelect: (TunnelState.Mode) -> Unit,
) {
    val options = listOf(
        TunnelState.Mode.Rule to "规则",
        TunnelState.Mode.Global to "全局",
        TunnelState.Mode.Direct to "直连",
    )
    DashboardCard(palette = palette) {
        Column {
            Text(
                text = "出站模式",
                color = palette.textMuted,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            )
            if (!enabled) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "连接后可切换出站模式",
                    color = palette.textMuted,
                    fontSize = 11.sp,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.segmentTrack)
                    .selectableGroup()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                options.forEach { (mode, label) ->
                    val selected = currentMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(11.dp))
                            .then(
                                if (selected) {
                                    Modifier
                                        .shadow(1.dp, RoundedCornerShape(11.dp))
                                        .background(palette.segmentSelected)
                                } else {
                                    Modifier
                                },
                            )
                            // HP-11/30：未运行禁用且变淡；selectable 暴露选中语义。
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = selected,
                                enabled = enabled,
                                role = Role.RadioButton,
                            ) { onSelect(mode) }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            color = when {
                                !enabled -> palette.textMuted.copy(alpha = 0.6f)
                                selected -> palette.textPrimary
                                else -> palette.textSecondary
                            },
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ExitIpLatencyCard(
    palette: DashboardPalette,
    isRunning: Boolean,
    exitIpInfo: ExitIpInfo?,
    isLoading: Boolean,
    refreshFailed: Boolean = false,
    latencyMs: Int?,
    isTestingDelay: Boolean,
    onRefresh: () -> Unit,
    onTestDelay: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Exit IP / region / ISP card
        DashboardCard(
            palette = palette,
            modifier = Modifier.weight(1.4f),
            onClick = if (isRunning) onRefresh else null,
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "出口 IP",
                        color = palette.textMuted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!exitIpInfo?.countryCode.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(palette.blueSoftBg)
                                .padding(horizontal = 6.dp, vertical = 1.dp),
                        ) {
                            Text(
                                text = exitIpInfo!!.countryCode!!,
                                color = palette.blueSoftFg,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                // HP-29：IP/ISP 可长按选中复制全文，IPv6/长 ISP 允许换行看全，
                // 不再单行省略且无查看途径（卡片点击仍是刷新）。
                SelectionContainer {
                    Column {
                        Text(
                            text = when {
                                !isRunning -> "--"
                                isLoading && exitIpInfo == null -> "探测中..."
                                exitIpInfo != null -> exitIpInfo.ip
                                else -> "--"
                            },
                            style = MiuixTheme.textStyles.body1.copy(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                fontFeatureSettings = "tnum",
                            ),
                            color = palette.textPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        val subtitle = listOfNotNull(
                            exitIpInfo?.regionLabel?.takeIf { it.isNotBlank() },
                            exitIpInfo?.isp?.takeIf { it.isNotBlank() },
                        ).joinToString(" · ")
                        Text(
                            text = subtitle.ifBlank {
                                if (isRunning) "点击刷新" else "--"
                            },
                            color = palette.textMuted,
                            fontSize = 11.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (isRunning) {
                    // HOME-01：刷新中/刷新失败明确标注，旧 IP 不冒充新结果；
                    // HOME-03：标注探测口径与第三方服务。
                    Text(
                        text = when {
                            isLoading && exitIpInfo != null -> "刷新中…以下为上次结果"
                            refreshFailed && exitIpInfo != null ->
                                "刷新失败，显示上次结果 · 点击重试"
                            refreshFailed -> "探测失败 · 点击重试"
                            exitIpInfo != null -> "长按复制 · 点击刷新"
                            else -> "经 ip-api.com 探测"
                        },
                        color = palette.textMuted,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                    Text(
                        text = "本机探测，若本应用被分流排除可能为直连 IP",
                        color = palette.textMuted,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }
        }

        // Latency card (tappable to re-test primary node delay)
        DashboardCard(
            palette = palette,
            modifier = Modifier.weight(0.9f),
            // HP-12：测速中禁用点击防连点，状态上屏。
            onClick = if (isRunning && !isTestingDelay) onTestDelay else null,
        ) {
            val badgeBg = when {
                latencyMs == null -> palette.segmentTrack
                latencyMs < 150 -> palette.greenSoftBg
                latencyMs < 400 -> palette.amberSoftBg
                else -> palette.pinkSoftBg
            }
            val badgeFg = when {
                latencyMs == null -> palette.textMuted
                latencyMs < 150 -> palette.greenSoftFg
                latencyMs < 400 -> palette.amberSoftFg
                else -> palette.pinkSoftFg
            }
            Column {
                Text(
                    // HOME-04：无测速时间戳，标注为上次测速而非实时延迟。
                    text = "延迟（上次测速）",
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = latencyMs?.toString() ?: "--",
                        style = MiuixTheme.textStyles.title2.copy(
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            fontFeatureSettings = "tnum",
                        ),
                        color = palette.textPrimary,
                    )
                    if (latencyMs != null) {
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            text = "ms",
                            color = palette.textMuted,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(badgeBg)
                            .padding(horizontal = 6.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = when {
                                latencyMs == null -> "--"
                                latencyMs < 150 -> "流畅"
                                latencyMs < 400 -> "一般"
                                else -> "偏高"
                            },
                            color = badgeFg,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    if (isRunning) {
                        Text(
                            text = if (isTestingDelay) "测速中…" else "点按测速",
                            color = palette.textMuted,
                            fontSize = 10.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RealtimeSpeedCard(
    palette: DashboardPalette,
    isRunning: Boolean,
    samples: List<DashboardSpeedSample>,
    currentDownloadBps: Long,
    currentUploadBps: Long,
    peakBps: Long,
    connectionCount: Int,
    totalTrafficBytes: Long,
    onOpenConnections: () -> Unit,
) {
    DashboardCard(palette = palette) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "实时速率",
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = if (isRunning && peakBps > 0) "峰值 ${formatRate(peakBps)}" else "--",
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 11.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = palette.textMuted,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SpeedStatPill(
                    label = "↓ 下行",
                    value = if (isRunning) formatRate(currentDownloadBps) else "--",
                    bg = palette.blueSoftBg,
                    fg = palette.blueSoftFg,
                    modifier = Modifier.weight(1f),
                )
                SpeedStatPill(
                    label = "↑ 上行",
                    value = if (isRunning) formatRate(currentUploadBps) else "--",
                    bg = palette.pinkSoftBg,
                    fg = palette.pinkSoftFg,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            EgernDualCurveChart(
                samples = samples,
                isRunning = isRunning,
                downloadColor = palette.blue,
                uploadColor = palette.pink,
                gridColor = palette.gridLine,
                emptyTextColor = palette.textMuted,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp),
            )
            Spacer(modifier = Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(palette.divider),
            )
            Spacer(modifier = Modifier.height(10.dp))
            // HP-23：请求与连接原是同一个 connectionCount 冒充两个指标，
            // 合并为「连接」一格，只剩连接/流量两个真实口径。
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onOpenConnections)
                    .padding(vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LiveSummaryCell(
                    label = "连接",
                    value = if (isRunning) "$connectionCount 活跃" else "--",
                    palette = palette,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .width(0.5.dp)
                        .height(22.dp)
                        .background(palette.divider),
                )
                LiveSummaryCell(
                    label = "流量",
                    value = if (isRunning && totalTrafficBytes > 0L) formatTotalBytes(totalTrafficBytes) else "--",
                    palette = palette,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun LiveSummaryCell(
    label: String,
    value: String,
    palette: DashboardPalette,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            color = palette.textMuted,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MiuixTheme.textStyles.body1.copy(
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                fontFeatureSettings = "tnum",
            ),
            color = palette.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SpeedStatPill(
    label: String,
    value: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        Text(
            text = value,
            style = MiuixTheme.textStyles.footnote1.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                fontFeatureSettings = "tnum",
            ),
            color = fg,
            // HP-29：速率值不挤压标签，大字号下省略而不是溢出。
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier.weight(1f).padding(start = 6.dp),
        )
    }
}

@Composable
private fun EgernDualCurveChart(
    samples: List<DashboardSpeedSample>,
    isRunning: Boolean,
    downloadColor: Color,
    uploadColor: Color,
    gridColor: Color,
    emptyTextColor: Color,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 8f), 0f)
            for (frac in listOf(0.25f, 0.5f, 0.75f)) {
                drawLine(
                    color = gridColor,
                    start = Offset(0f, h * frac),
                    end = Offset(w, h * frac),
                    strokeWidth = 1.dp.toPx(),
                    pathEffect = dashEffect,
                )
            }
            if (!isRunning || samples.size < 2) return@Canvas

            val maxVal = max(
                samples.maxOf { max(it.downloadBps, it.uploadBps) }.toFloat(),
                1024f,
            )
            val topPad = 6.dp.toPx()
            val usableH = (h - topPad * 2).coerceAtLeast(1f)
            val stepX = w / (samples.size - 1).coerceAtLeast(1)

            fun buildCurvePoints(values: List<Long>): List<Offset> =
                values.mapIndexed { idx, v ->
                    val x = idx * stepX
                    val y = h - topPad - (v.toFloat() / maxVal).coerceIn(0f, 1f) * usableH
                    Offset(x, y)
                }

            fun drawSmoothArea(points: List<Offset>, color: Color) {
                if (points.size < 2) return
                val strokePath = Path().apply {
                    moveTo(points.first().x, points.first().y)
                    for (i in 0 until points.lastIndex) {
                        val p0 = points[i]
                        val p1 = points[i + 1]
                        val cx = (p0.x + p1.x) * 0.5f
                        cubicTo(cx, p0.y, cx, p1.y, p1.x, p1.y)
                    }
                }
                val fillPath = Path().apply {
                    addPath(strokePath)
                    lineTo(points.last().x, h)
                    lineTo(points.first().x, h)
                    close()
                }
                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(color.copy(alpha = 0.28f), color.copy(alpha = 0.02f)),
                        startY = topPad,
                        endY = h,
                    ),
                )
                drawPath(
                    path = strokePath,
                    color = color,
                    style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round),
                )
            }

            drawSmoothArea(buildCurvePoints(samples.map { it.downloadBps }), downloadColor)
            drawSmoothArea(buildCurvePoints(samples.map { it.uploadBps }), uploadColor)
        }

        if (!isRunning || samples.size < 2) {
            Text(
                text = if (isRunning) "等待速率采样..." else "--",
                color = emptyTextColor,
                fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun TrafficShareCard(
    palette: DashboardPalette,
    share: DashboardTrafficShare,
    onClick: () -> Unit,
) {
    DashboardCard(palette = palette, onClick = onClick) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    // HOME-08：只统计活跃连接累计字节，标题如实标注口径。
                    text = "活跃连接流量占比",
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    // HP-23：卡片入口标明去向，与顶栏「流量统计」药丸区分。
                    text = (if (share.hasData) formatTotalBytes(share.totalBytes) else "--") +
                        " · 详情 ›",
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 11.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = palette.textMuted,
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp)
                    .clip(RoundedCornerShape(6.dp)),
            ) {
                drawRoundRect(
                    color = palette.trackEmpty,
                    size = size,
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                )
                if (!share.hasData) return@Canvas
                var x = 0f
                val proxyW = (size.width * share.proxyRatio.toFloat()).coerceIn(0f, size.width)
                val directW = (size.width * share.directRatio.toFloat()).coerceIn(0f, (size.width - x - proxyW).coerceAtLeast(0f))
                val rejectW = (size.width * share.rejectRatio.toFloat()).coerceAtLeast(0f)
                if (proxyW > 0f) {
                    drawRect(palette.blue, Offset(x, 0f), Size(proxyW, size.height))
                    x += proxyW
                }
                if (directW > 0f) {
                    drawRect(palette.amber, Offset(x, 0f), Size(directW, size.height))
                    x += directW
                }
                if (rejectW > 0f) {
                    val clampedW = rejectW.coerceIn(0f, (size.width - x).coerceAtLeast(0f))
                    if (clampedW > 0f) {
                        drawRect(palette.pink, Offset(x, 0f), Size(clampedW, size.height))
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                ShareLegendItem(
                    label = "代理",
                    pctText = if (share.hasData) formatPct(share.proxyRatio) else "--",
                    dotColor = palette.blue,
                    textColor = palette.textSecondary,
                )
                ShareLegendItem(
                    label = "直连",
                    pctText = if (share.hasData) formatPct(share.directRatio) else "--",
                    dotColor = palette.amber,
                    textColor = palette.textSecondary,
                )
                ShareLegendItem(
                    label = "拦截",
                    pctText = if (share.hasData) formatPct(share.rejectRatio) else "--",
                    dotColor = palette.pink,
                    textColor = palette.textSecondary,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                // HOME-08：连接关闭后字节即退出统计，占比会跳变；
                // 与上方「流量」总量口径不同，特此标注不混同。
                text = "仅当前活跃连接的累计字节，连接关闭后不计；与上方流量总量口径不同",
                color = palette.textMuted,
                fontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun ShareLegendItem(
    label: String,
    pctText: String,
    dotColor: Color,
    textColor: Color,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Text(
            text = "$label $pctText",
            style = MiuixTheme.textStyles.footnote1.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum",
            ),
            color = textColor,
        )
    }
}

@Composable
private fun PolicyGroupShortcutsCard(
    palette: DashboardPalette,
    shortcuts: List<DashboardPolicyShortcut>,
    onGroupClick: (String) -> Unit,
    onOpenProxyTab: () -> Unit,
) {
    DashboardCard(palette = palette) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "策略组快捷",
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = onOpenProxyTab)
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "查看全部",
                        color = palette.amberSoftFg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            if (shortcuts.isEmpty()) {
                Text(
                    text = "--",
                    color = palette.textMuted,
                    fontSize = 13.sp,
                )
            } else {
                // Balanced 2-column Surge 6 grid
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    shortcuts.chunked(2).forEach { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            pair.forEach { group ->
                                PolicyShortcutCell(
                                    palette = palette,
                                    group = group,
                                    onClick = { onGroupClick(group.name) },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            if (pair.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PolicyShortcutCell(
    palette: DashboardPalette,
    group: DashboardPolicyShortcut,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val delayLabel = group.delayMs?.let { "${it}ms" } ?: "--"
    val delayBg = when {
        group.delayMs == null -> palette.segmentTrack
        group.delayMs < 150 -> palette.greenSoftBg
        group.delayMs < 400 -> palette.amberSoftBg
        else -> palette.pinkSoftBg
    }
    val delayFg = when {
        group.delayMs == null -> palette.textMuted
        group.delayMs < 150 -> palette.greenSoftFg
        group.delayMs < 400 -> palette.amberSoftFg
        else -> palette.pinkSoftFg
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .background(palette.segmentTrack.copy(alpha = 0.65f))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = group.name,
                color = palette.textPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 6.dp),
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(delayBg)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            ) {
                Text(
                    text = delayLabel,
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = delayFg,
                )
            }
        }
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = group.selected.ifBlank { "--" },
            color = palette.textSecondary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun QuickNodeSelectDialog(
    palette: DashboardPalette,
    group: ProxyGroupInfo,
    isRunning: Boolean,
    onSelect: (String) -> Unit,
    onOpenFullProxy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val shape = RoundedCornerShape(22.dp)
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(palette.card)
                .border(1.dp, palette.cardBorder, shape)
                .padding(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = group.name,
                        color = palette.textPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${group.type} · ${group.proxies.size} 个节点",
                        color = palette.textMuted,
                        fontSize = 11.sp,
                    )
                }
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button, onClick = onOpenFullProxy)
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "在代理页查看",
                        color = palette.blueSoftFg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
            // HOME-12：不支持手动选的组/未运行时预先禁用并说明，
            // 不让用户点完才发现没生效。
            val manuallySelectable =
                Proxy.Type.isManuallySelectableType(group.type)
            val selectEnabled = isRunning && manuallySelectable
            if (!selectEnabled) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = if (!isRunning) {
                        "连接后才能切换节点"
                    } else {
                        "该组由核心自动选节点，不支持手动切换"
                    },
                    color = palette.textMuted,
                    fontSize = 11.sp,
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            // HP-29：打开即定位到已选节点所在行，长列表不用从头滚找。
            val selectedRow = group.proxies.indexOfFirst { it.name == group.now }
                .takeIf { it >= 0 }?.div(2) ?: 0
            val listState = rememberLazyListState(
                initialFirstVisibleItemIndex = selectedRow,
            )
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(group.proxies.chunked(2)) { pair ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        pair.forEach { proxy ->
                            val isSelected = proxy.name == group.now
                            val delay = proxy.delay
                            // HP-22：65535 是失败哨兵，显示「失败」不显示 65535ms；
                            // 未测速明确标「未测速」。
                            val delayLabel = when {
                                delay == null || delay == 0 -> "未测速"
                                delay < 0 || delay > 5000 -> "失败"
                                else -> "${delay}ms"
                            }
                            val delayColor = when {
                                delay == null || delay == 0 -> palette.textMuted
                                delay < 0 || delay > 5000 -> palette.pinkSoftFg
                                delay < 150 -> palette.greenSoftFg
                                delay < 400 -> palette.amberSoftFg
                                else -> palette.pinkSoftFg
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (isSelected) palette.blueSoftBg else palette.segmentTrack.copy(alpha = 0.65f))
                                    .clickable(enabled = selectEnabled) { onSelect(proxy.name) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    text = proxy.name,
                                    color = if (isSelected) palette.blueSoftFg else palette.textPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = if (isSelected) {
                                            "✓ 已选 · ${proxy.type}"
                                        } else {
                                            proxy.type
                                        },
                                        color = if (isSelected) {
                                            palette.blueSoftFg
                                        } else {
                                            palette.textMuted
                                        },
                                        fontSize = 10.sp,
                                        maxLines = 1,
                                    )
                                    Text(
                                        text = delayLabel,
                                        style = MiuixTheme.textStyles.footnote1.copy(
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            fontFeatureSettings = "tnum",
                                        ),
                                        color = delayColor,
                                    )
                                }
                            }
                        }
                        if (pair.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.segmentTrack)
                    .clickable(onClick = onDismiss)
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = "关闭", color = palette.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
private fun CustomizeDashboardDialog(
    palette: DashboardPalette,
    order: List<String>,
    hidden: Set<String>,
    onDismiss: () -> Unit,
    onSave: (List<String>, Set<String>) -> Unit,
) {
    var draftOrder by remember(order) { mutableStateOf(order) }
    var draftHidden by remember(hidden) { mutableStateOf(hidden) }
    val shape = RoundedCornerShape(22.dp)

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(palette.card)
                .border(1.dp, palette.cardBorder, shape)
                .padding(16.dp),
        ) {
            Text(
                text = "自定义首页",
                color = palette.textPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "切换卡片显示或调整顺序",
                color = palette.textMuted,
                fontSize = 12.sp,
            )
            Spacer(modifier = Modifier.height(12.dp))
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                draftOrder.forEachIndexed { index, id ->
                    val isVisible = id !in draftHidden
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.segmentTrack.copy(alpha = 0.6f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = cardLabel(id),
                            color = if (isVisible) palette.textPrimary else palette.textMuted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        // HP-17/30：↑↓ 热区 48dp，带上移/下移 contentDescription。
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clickable(enabled = index > 0, role = Role.Button) {
                                    val mutable = draftOrder.toMutableList()
                                    val item = mutable.removeAt(index)
                                    mutable.add(index - 1, item)
                                    draftOrder = mutable
                                }
                                .semantics {
                                    contentDescription = "上移${cardLabel(id)}"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "↑",
                                color = if (index > 0) palette.textSecondary else palette.textMuted.copy(alpha = 0.3f),
                                fontSize = 14.sp,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clickable(
                                    enabled = index < draftOrder.lastIndex,
                                    role = Role.Button,
                                ) {
                                    val mutable = draftOrder.toMutableList()
                                    val item = mutable.removeAt(index)
                                    mutable.add(index + 1, item)
                                    draftOrder = mutable
                                }
                                .semantics {
                                    contentDescription = "下移${cardLabel(id)}"
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "↓",
                                color = if (index < draftOrder.lastIndex) palette.textSecondary else palette.textMuted.copy(alpha = 0.3f),
                                fontSize = 14.sp,
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isVisible) palette.blueSoftBg else palette.segmentTrack)
                                .clickable {
                                    draftHidden = if (isVisible) draftHidden + id else draftHidden - id
                                }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = if (isVisible) "显示" else "隐藏",
                                color = if (isVisible) palette.blueSoftFg else palette.textMuted,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.segmentTrack)
                        .clickable(onClick = onDismiss)
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "取消", color = palette.textSecondary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.amber)
                        .clickable { onSave(draftOrder, draftHidden) }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "保存", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private fun formatRate(bps: Long): String {
    if (bps <= 0L) return "0 B/s"
    return formatBytesForDisplay(bps).let { (v, u) -> "$v $u/s" }
}

private fun formatTotalBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    return formatBytesForDisplay(bytes).let { (v, u) -> "$v $u" }
}

private fun formatPct(ratio: Double): String {
    val pct = (ratio * 100.0).coerceIn(0.0, 100.0)
    return "%.1f%%".format(pct)
}
