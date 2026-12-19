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

package com.suanran.dreambox.presentation.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.LocalDetailNavigator
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Route
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class ToolEntry(val title: String, val summary: String, val route: Route)

private data class ToolSection(val title: String, val entries: List<ToolEntry>)

/**
 * 工具（底栏第 3 项）：出站与规则 / 模块 / 诊断三节，入口来自原来散在设置里的覆写、
 * Providers、模块、Meta 功能、功能包，和原来挂在"工具箱"子路由下的十二个排查工具。
 *
 * TODO: 现在每条还是 BocchiCard 文字列表，没按 Surge 的彩色图标方块来画——这堆功能此前
 * 一直用的是整个 App 统一的波奇粉/蓝两色基调（BocchiBlueBg/BocchiPinkBg 等），Surge 那种
 * 一项一个高饱和强调色的方块会破坏这个基调。要不要为工具页单独引入一套多色图标方案、
 * 还是仍然收在两色基调里只靠图标形状区分，这个等你拍板再来改这页的视觉，分节和路由先落地。
 */
@Composable
fun ToolsPager(mainInnerPadding: PaddingValues) {
    val scrollBehavior = MiuixScrollBehavior()
    val rootNavigator = LocalNavigator.current
    val detailNavigator = LocalDetailNavigator.current
    val openSecondary: (Route) -> Unit = { route ->
        if (detailNavigator != null) {
            detailNavigator.replaceAll(listOf(route))
        } else {
            rootNavigator.push(route)
        }
    }

    val sections = listOf(
        ToolSection(
            title = "出站与规则",
            entries = listOf(
                ToolEntry("覆写", "对配置里的规则、代理组、DNS 等做二次编辑", Route.Override),
                ToolEntry("Providers", "规则集 / 节点 Provider 的来源与更新状态", Route.Providers),
                ToolEntry("临时规则", "域名/IP/应用临时直连、代理或拒绝，过期自动失效，重启清掉", Route.ToolboxTempRules),
            ),
        ),
        ToolSection(
            title = "模块",
            entries = listOf(
                ToolEntry("模块", "覆写模块的启停与顺序", Route.Modules),
                ToolEntry("Meta 功能", "mihomo 内核的实验性/扩展特性开关", Route.MetaFeature),
                ToolEntry("功能包", "一键节点等打包功能的管理入口", Route.FeaturePacks),
                ToolEntry("实验室", "插件 · 模块 · 密钥", Route.Lab),
                ToolEntry("动态资源管理", "规则集、GeoIP/GeoSite、模块的更新时间、大小、手动刷新与回滚", Route.ToolboxDynamicResources),
            ),
        ),
        ToolSection(
            title = "诊断",
            entries = listOf(
                ToolEntry("网络诊断包", "一键跑 DNS、TCP、TLS、首字节、出口 IP 与 ASN、直连 generate_204、IPv6、STUN 与 NAT 类型、规则命中，结果可复制", Route.ToolboxNetDiagnostics),
                ToolEntry("DNS 工具", "查域名实际解析、上游与 Fake-IP 映射，一键清 DNS/Fake-IP 缓存", Route.ToolboxDnsTools),
                ToolEntry("路由表查看", "看 TUN 实际下发的 IPv4/IPv6 路由与 DNS 劫持状态，验漏不漏", Route.ToolboxRouteTable),
                ToolEntry("吞吐量测速", "选当前出口/DIRECT/指定节点多并发测速，逐秒出速度，10 秒与数据量双封顶", Route.ToolboxIperf),
                ToolEntry("流量排行", "今日按出口与按域名各取前 10 名，紧凑版排行", Route.ToolboxTrafficRanking),
                ToolEntry("事件时间线", "启停、切节点、切配置、隔离熔断、订阅失败、网络切换按时间记成线", Route.ToolboxEventTimeline),
                ToolEntry("密钥库 + 指纹锁", "订阅令牌、SSH 密钥、节点凭据集中保管，进梦盒先验指纹", Route.ToolboxKeyVault),
                ToolEntry("云通知", "节点挂了、隔离熔断、订阅到期推到 TG 机器人或 Webhook", Route.ToolboxCloudNotify),
                ToolEntry("配置版本记录", "每次保存配置自动留一版，能看 diff、能回滚", Route.ToolboxConfigVersions),
                ToolEntry("实时浮窗", "下行 / 上行 / 请求数悬在所有应用上面，每秒刷新，可拖动、长按收起", Route.ToolboxFloatWindow),
            ),
        ),
    )

    Scaffold(
        topBar = { TopBar(title = FlyTxt.Component.BottomBar.Tools, scrollBehavior = scrollBehavior) },
    ) { innerPadding ->
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(innerPadding, mainInnerPadding),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            sections.forEach { section ->
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = section.title,
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                        section.entries.forEach { entry ->
                            BocchiCard {
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable { openSecondary(entry.route) }
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = entry.title,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MiuixTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = entry.summary,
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
        }
    }
}
