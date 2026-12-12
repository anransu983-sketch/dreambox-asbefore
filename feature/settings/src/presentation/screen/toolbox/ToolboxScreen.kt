package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.navigation.Route
import com.suanran.dreambox.presentation.theme.AppTheme
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class ToolboxEntry(
    val title: String,
    val summary: String,
    val route: Route,
)

/**
 * 工具箱（1.251）：实验室里的排查/运维工具集合。只加入口，不动四页天空之城布局。
 * 每一项一个独立 Screen 文件，见同目录各文件。
 */
@Composable
fun ToolboxScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val entries = listOf(
        ToolboxEntry("临时规则", "域名/IP/应用临时直连、代理或拒绝，过期自动失效，重启清掉", Route.ToolboxTempRules),
        ToolboxEntry("事件时间线", "启停、切节点、切配置、隔离熔断、订阅失败、网络切换按时间记成线", Route.ToolboxEventTimeline),
        ToolboxEntry("DNS 工具", "查域名实际解析、上游与 Fake-IP 映射，一键清 DNS/Fake-IP 缓存", Route.ToolboxDnsTools),
        ToolboxEntry("网络诊断包", "一键跑 DNS、TCP、TLS、首字节、出口 IP 与 ASN、直连 generate_204、IPv6、STUN 与 NAT 类型、规则命中，结果可复制", Route.ToolboxNetDiagnostics),
        ToolboxEntry("路由表查看", "看 TUN 实际下发的 IPv4/IPv6 路由与 DNS 劫持状态，验漏不漏", Route.ToolboxRouteTable),
        ToolboxEntry("动态资源管理", "规则集、GeoIP/GeoSite、模块的更新时间、大小、手动刷新与回滚", Route.ToolboxDynamicResources),
        ToolboxEntry("密钥库 + 指纹锁", "订阅令牌、SSH 密钥、节点凭据集中保管，进梦盒先验指纹", Route.ToolboxKeyVault),
        ToolboxEntry("吞吐量测速", "选当前出口/DIRECT/指定节点多并发测速，逐秒出速度，10 秒与数据量双封顶", Route.ToolboxIperf),
        ToolboxEntry("云通知", "节点挂了、隔离熔断、订阅到期推到 TG 机器人或 Webhook", Route.ToolboxCloudNotify),
        ToolboxEntry("配置版本记录", "每次保存配置自动留一版，能看 diff、能回滚", Route.ToolboxConfigVersions),
        ToolboxEntry("流量排行", "今日按出口与按域名各取前 10 名，紧凑版排行", Route.ToolboxTrafficRanking),
        ToolboxEntry("实时浮窗", "下行 / 上行 / 请求数悬在所有应用上面，每秒刷新，可拖动、长按收起", Route.ToolboxFloatWindow),
    )
    Scaffold(
        topBar = {
            TopBar(
                title = "工具箱",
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
                    text = "排查与运维工具，稳定后会移到外面",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            items(entries.size) { index ->
                val e = entries[index]
                BocchiCard {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .clickable { navigator.push(e.route) }
                            .padding(horizontal = spacing.space16, vertical = spacing.space14),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = e.title,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = e.summary,
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = Icons.Filled.ChevronRight,
                            contentDescription = null,
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}
