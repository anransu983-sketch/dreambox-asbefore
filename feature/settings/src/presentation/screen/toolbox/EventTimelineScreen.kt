package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val timelineCategories = listOf(
    "all" to "全部",
    "start_stop" to "启停",
    "node" to "节点",
    "config" to "配置",
    "network" to "网络",
    "isolation" to "熔断",
    "rule" to "规则",
    "other" to "其他",
)

/**
 * 事件时间线（1.251，真实现；1.283 新增日期分组与分类筛选）：
 * 启停、切节点、切配置、隔离熔断、网络切换、临时规则按时间记成一条线。
 */
@Composable
fun EventTimelineScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var events by remember { mutableStateOf<List<ToolboxEvents.Event>>(emptyList()) }
    var selectedCategory by remember { mutableStateOf("all") }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(tick) {
        events = withContext(Dispatchers.IO) { ToolboxEvents.list(context) }
    }

    val filteredEvents = remember(events, selectedCategory) {
        when (selectedCategory) {
            "all" -> events
            "other" -> events.filter { it.kind !in setOf("start_stop", "node", "config", "network", "isolation", "rule") }
            else -> events.filter { it.kind == selectedCategory }
        }
    }

    val groupedByDate = remember(filteredEvents) {
        filteredEvents.groupBy { dateGroupLabel(it.timeMillis) }.entries.toList()
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "事件时间线",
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
            item(key = "timeline_header") {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "显示 ${filteredEvents.size} / ${events.size} 条" +
                            events.count { it.kind == "network" }.let { n -> if (n > 0) " · 网络切换 $n 次" else "" },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = "刷新",
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.clickable { tick++ },
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(
                        text = "清空",
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.clickable {
                            scope.launch {
                                withContext(Dispatchers.IO) { ToolboxEvents.clear(context) }
                                tick++
                            }
                        },
                    )
                }
            }
            item(key = "timeline_chips") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    timelineCategories.forEach { (key, label) ->
                        val active = selectedCategory == key
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (active) {
                                        MiuixTheme.colorScheme.primary
                                    } else {
                                        MiuixTheme.colorScheme.surfaceContainer
                                    },
                                )
                                .clickable { selectedCategory = key }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (active) {
                                    MiuixTheme.colorScheme.onPrimary
                                } else {
                                    MiuixTheme.colorScheme.onSurfaceVariantSummary
                                },
                            )
                        }
                    }
                }
            }
            if (filteredEvents.isEmpty()) {
                item(key = "timeline_empty") {
                    Text(
                        text = if (events.isEmpty()) {
                            "暂无事件。启停、切节点、切配置、隔离熔断、网络切换发生后会记在这里。"
                        } else {
                            "当前分类下暂无事件。"
                        },
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            groupedByDate.forEach { (dayLabel, dayEvents) ->
                item(key = "day_$dayLabel") {
                    Text(
                        text = dayLabel,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp),
                    )
                }
                items(dayEvents.size) { idx ->
                    val event = dayEvents[idx]
                    val globalIndex = events.indexOf(event)
                    BocchiCard {
                        Column(
                            modifier = Modifier.fillMaxWidth()
                                .padding(horizontal = spacing.space16, vertical = spacing.space12),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = kindLabel(event.kind),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = formatTime(event.timeMillis),
                                    style = MiuixTheme.textStyles.footnote1.copy(
                                        fontSize = 12.sp,
                                        fontFeatureSettings = "tnum",
                                    ),
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = event.title,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            if (event.detail.isNotBlank()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = event.detail,
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                            if (event.kind == "network" && globalIndex >= 0) {
                                val newerNetwork = events.subList(0, globalIndex)
                                    .firstOrNull { it.kind == "network" }
                                val durationText = if (newerNetwork != null) {
                                    "该状态持续 ${formatDuration(newerNetwork.timeMillis - event.timeMillis)}"
                                } else {
                                    "该状态持续至今"
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = durationText,
                                    fontSize = 12.sp,
                                    color = MiuixTheme.colorScheme.primary,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun dateGroupLabel(timeMillis: Long): String {
    val target = Calendar.getInstance().apply { timeInMillis = timeMillis }
    val today = Calendar.getInstance()
    val sameYear = target.get(Calendar.YEAR) == today.get(Calendar.YEAR)
    if (sameYear && target.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)) {
        return "今天"
    }
    today.add(Calendar.DAY_OF_YEAR, -1)
    if (target.get(Calendar.YEAR) == today.get(Calendar.YEAR) &&
        target.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)
    ) {
        return "昨天"
    }
    return SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(timeMillis))
}

private fun kindLabel(kind: String): String = when (kind) {
    "start_stop" -> "启停"
    "node" -> "切节点"
    "config" -> "配置"
    "isolation" -> "隔离熔断"
    "subscription" -> "订阅"
    "network" -> "网络"
    "rule" -> "临时规则"
    "diagnostics" -> "诊断"
    else -> "其他"
}

private fun formatTime(timeMillis: Long): String =
    SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timeMillis))

/** 毫秒转“X天X小时 / X小时X分 / X分X秒 / X秒”，负数按 0 算。 */
private fun formatDuration(millis: Long): String {
    val totalSeconds = (millis.coerceAtLeast(0L) / 1000L)
    val days = totalSeconds / 86400
    val hours = (totalSeconds % 86400) / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return when {
        days > 0 -> "${days}天${hours}小时"
        hours > 0 -> "${hours}小时${minutes}分"
        minutes > 0 -> "${minutes}分${seconds}秒"
        else -> "${seconds}秒"
    }
}
