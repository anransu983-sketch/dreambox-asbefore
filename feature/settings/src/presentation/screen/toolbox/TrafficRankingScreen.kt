package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.contract.TrafficStatisticsRepository
import com.suanran.dreambox.core.model.traffic.StatisticsTimeRange
import com.suanran.dreambox.core.util.format.formatBytes
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 流量排行（1.254，Surge 流量页“按域名/按策略分组排行”的借鉴）。
 *
 * 流量统计页本身已有按应用/按节点/按域名三组排行，这里只做一页紧凑版：
 * 今日按出口（节点/策略）Top 10 + 今日按域名 Top 10，点开即看，不用在
 * 统计页三组之间来回翻。数据复用同一份 TrafficStatisticsRepository，
 * 不新增埋点、不改统计口径。
 */
@Composable
fun TrafficRankingScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val repo: TrafficStatisticsRepository = koinInject()
    val nodes by repo.getRouteUsagesFlow(StatisticsTimeRange.DAY).collectAsStateWithLifecycle(emptyList())
    val hosts by repo.getHostUsagesFlow(StatisticsTimeRange.DAY).collectAsStateWithLifecycle(emptyList())
    val topNodes = nodes.sortedByDescending { it.totalBytes }.take(10)
    val topHosts = hosts.sortedByDescending { it.totalBytes }.take(10)
    val nodeTotal = nodes.sumOf { it.totalBytes }
    val hostTotal = hosts.sumOf { it.totalBytes }

    Scaffold(
        topBar = {
            TopBar(
                title = "流量排行",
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
                    text = "今日排行：按出口（节点/策略）与按域名各取前 10 名。数据与流量统计页同一份。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                Text(
                    text = "按出口排行",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            if (topNodes.isEmpty()) {
                item {
                    BocchiCard {
                        Text(
                            text = "今天还没有出口流量记录。",
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
            topNodes.forEachIndexed { index, usage ->
                item {
                    RankingRow(
                        rank = index + 1,
                        name = usage.nodeName,
                        total = usage.totalBytes,
                        totalAll = nodeTotal,
                        upDown = "↓ ${formatBytes(usage.totalDownload)} · ↑ ${formatBytes(usage.totalUpload)}",
                    )
                }
            }
            item {
                Text(
                    text = "按域名排行",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            if (topHosts.isEmpty()) {
                item {
                    BocchiCard {
                        Text(
                            text = "今天还没有域名流量记录。",
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
            topHosts.forEachIndexed { index, usage ->
                item {
                    RankingRow(
                        rank = index + 1,
                        name = usage.hostKey,
                        total = usage.totalBytes,
                        totalAll = hostTotal,
                        upDown = "↓ ${formatBytes(usage.totalDownload)} · ↑ ${formatBytes(usage.totalUpload)}",
                    )
                }
            }
        }
    }
}

@Composable
private fun RankingRow(
    rank: Int,
    name: String,
    total: Long,
    totalAll: Long,
    upDown: String,
) {
    val spacing = AppTheme.spacing
    val share = if (totalAll > 0L) total.toDouble() / totalAll.toDouble() else 0.0
    BocchiCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space12),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "$rank",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = MiuixTheme.colorScheme.primary,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = upDown,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
            }
            Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                Text(
                    text = formatBytes(total),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "%.1f%%".format(share * 100),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                )
            }
        }
    }
}
