package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 事件时间线（1.251，真实现）：启停、切节点、切配置、隔离熔断、网络切换、
 * 临时规则按时间记成一条线，出问题不用翻原始日志猜。
 *
 * 记点位置：SessionRuntime（启停/隔离熔断）、ClashGateway（用户点选切节点）、
 * ServiceNetworkObserver（网络/DNS 切换）、临时规则页（增删规则）。
 * 切配置会走一次启动，记为「启动代理 + 配置名」。订阅更新失败暂未接入：
 * 订阅更新没有统一入口，本版不编造记录。
 */
@Composable
fun EventTimelineScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var events by remember { mutableStateOf<List<ToolboxEvents.Event>>(emptyList()) }
    var tick by remember { mutableStateOf(0) }

    LaunchedEffect(tick) {
        events = withContext(Dispatchers.IO) { ToolboxEvents.list(context) }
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
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "最近 ${events.size} 条，最多留 500 条" +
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
            if (events.isEmpty()) {
                item {
                    Text(
                        text = "暂无事件。启停、切节点、切配置、隔离熔断、网络切换发生后会记在这里。",
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            items(events.size) { index ->
                val event = events[index]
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
                                fontSize = 12.sp,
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
                        // 1.254：网络事件多一行“该状态持续多久”（到下一条更新的网络事件为止，
                        // 没有下一条就是持续至今）——Surge Wi-Fi 时间轴“关了多久”的对等写法。
                        if (event.kind == "network") {
                            val newerNetwork = events.subList(0, index)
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
    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(timeMillis))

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
