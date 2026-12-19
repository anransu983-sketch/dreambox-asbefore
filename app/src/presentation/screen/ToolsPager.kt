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

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.navigation.LocalDetailNavigator
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.Activity
import com.suanran.dreambox.presentation.icon.flycat.ChartColumn
import com.suanran.dreambox.presentation.icon.flycat.CircleGauge
import com.suanran.dreambox.presentation.icon.flycat.Close
import com.suanran.dreambox.presentation.icon.flycat.Cloud
import com.suanran.dreambox.presentation.icon.flycat.Diff
import com.suanran.dreambox.presentation.icon.flycat.Eye
import com.suanran.dreambox.presentation.icon.flycat.FlaskConical
import com.suanran.dreambox.presentation.icon.flycat.Folders
import com.suanran.dreambox.presentation.icon.flycat.GitMerge
import com.suanran.dreambox.presentation.icon.flycat.LayoutPanelLeft
import com.suanran.dreambox.presentation.icon.flycat.List
import com.suanran.dreambox.presentation.icon.flycat.ListCollapse
import com.suanran.dreambox.presentation.icon.flycat.Meta
import com.suanran.dreambox.presentation.icon.flycat.PackageCheck
import com.suanran.dreambox.presentation.icon.flycat.Repeat
import com.suanran.dreambox.presentation.icon.flycat.Search
import com.suanran.dreambox.presentation.icon.flycat.UserKey
import com.suanran.dreambox.presentation.icon.flycat.chevron
import com.suanran.dreambox.presentation.icon.flycat.clock
import com.suanran.dreambox.presentation.navigation.Route
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class ToolEntry(val title: String, val summary: String, val route: Route, val icon: ImageVector, val color: Color)

private data class ToolSection(val title: String, val entries: List<ToolEntry>)

/**
 * 工具（底栏第 3 项）：Surge 6 式分组内嵌白卡片（每节一张卡片 + 0.5dp 内缩分隔线）
 * + 顶部快捷搜索过滤栏，保持全部现有路由不变。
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

    var searchQuery by remember { mutableStateOf("") }
    val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val cardBg = if (isDark) MiuixTheme.colorScheme.surface else Color.White
    val cardBorder = if (isDark) Color.White.copy(alpha = 0.08f) else Color(0xFFEAEAEF)
    val dividerColor = if (isDark) Color.White.copy(alpha = 0.08f) else Color(0xFFECECF1)
    val searchBg = if (isDark) Color.White.copy(alpha = 0.07f) else Color(0xFFEEEEF3)

    val allSections = remember {
        listOf(
            ToolSection(
                title = "出站与规则",
                entries = listOf(
                    ToolEntry("覆写", "对配置里的规则、代理组、DNS 等做二次编辑", Route.Override, FlyCat.GitMerge, Color(0xFF5E5CE6)),
                    ToolEntry("Providers", "规则集 / 节点 Provider 的来源与更新状态", Route.Providers, FlyCat.Folders, Color(0xFF0A84FF)),
                    ToolEntry("临时规则", "域名/IP/应用临时直连、代理或拒绝，过期自动失效，重启清掉", Route.ToolboxTempRules, FlyCat.clock, Color(0xFFFF9F0A)),
                ),
            ),
            ToolSection(
                title = "模块",
                entries = listOf(
                    ToolEntry("模块", "覆写模块的启停与顺序", Route.Modules, FlyCat.LayoutPanelLeft, Color(0xFFBF5AF2)),
                    ToolEntry("Meta 功能", "mihomo 内核的实验性/扩展特性开关", Route.MetaFeature, FlyCat.Meta, Color(0xFF64D2FF)),
                    ToolEntry("功能包", "一键节点等打包功能的管理入口", Route.FeaturePacks, FlyCat.PackageCheck, Color(0xFF30D158)),
                    ToolEntry("实验室", "插件 · 模块 · 密钥", Route.Lab, FlyCat.FlaskConical, Color(0xFFFF375F)),
                    ToolEntry("动态资源管理", "规则集、GeoIP/GeoSite、模块的更新时间、大小、手动刷新与回滚", Route.ToolboxDynamicResources, FlyCat.Repeat, Color(0xFF66D4CF)),
                ),
            ),
            ToolSection(
                title = "诊断",
                entries = listOf(
                    ToolEntry("网络诊断包", "一键跑 DNS、TCP、TLS、首字节、出口 IP 与 ASN、IPv6、STUN 与 NAT 类型、规则命中", Route.ToolboxNetDiagnostics, FlyCat.Activity, Color(0xFFFF453A)),
                    ToolEntry("DNS 工具", "查域名实际解析、上游与 Fake-IP 映射，一键清 DNS/Fake-IP 缓存", Route.ToolboxDnsTools, FlyCat.Search, Color(0xFF0A84FF)),
                    ToolEntry("路由表查看", "看 TUN 实际下发的 IPv4/IPv6 路由与 DNS 劫持状态，验漏不漏", Route.ToolboxRouteTable, FlyCat.List, Color(0xFF5E5CE6)),
                    ToolEntry("吞吐量测速", "选当前出口/DIRECT/指定节点多并发测速，逐秒出速度，10 秒与数据量双封顶", Route.ToolboxIperf, FlyCat.CircleGauge, Color(0xFFFF9F0A)),
                    ToolEntry("流量排行", "今日按出口与按域名各取前 10 名，紧凑版排行", Route.ToolboxTrafficRanking, FlyCat.ChartColumn, Color(0xFF30D158)),
                    ToolEntry("事件时间线", "启停、切节点、切配置、隔离熔断、网络切换按时间记成线", Route.ToolboxEventTimeline, FlyCat.ListCollapse, Color(0xFFBF5AF2)),
                    ToolEntry("密钥库 + 指纹锁", "订阅令牌、SSH 密钥、节点凭据集中保管，进梦盒先验指纹", Route.ToolboxKeyVault, FlyCat.UserKey, Color(0xFFFFD60A)),
                    ToolEntry("云通知", "节点挂了、隔离熔断、订阅到期推到 TG 机器人或 Webhook", Route.ToolboxCloudNotify, FlyCat.Cloud, Color(0xFF64D2FF)),
                    ToolEntry("配置版本记录", "每次保存配置自动留一版，能看 diff、能回滚", Route.ToolboxConfigVersions, FlyCat.Diff, Color(0xFFFF6482)),
                    ToolEntry("实时浮窗", "下行 / 上行 / 请求数悬在所有应用上面，每秒刷新，可拖动、长按收起", Route.ToolboxFloatWindow, FlyCat.Eye, Color(0xFF66D4CF)),
                ),
            ),
        )
    }

    val trimmedQuery = searchQuery.trim()
    val filteredSections = remember(trimmedQuery) {
        if (trimmedQuery.isEmpty()) {
            allSections
        } else {
            val q = trimmedQuery.lowercase()
            allSections.mapNotNull { section ->
                val matches = section.entries.filter {
                    it.title.lowercase().contains(q) || it.summary.lowercase().contains(q)
                }
                if (matches.isEmpty()) null else section.copy(entries = matches)
            }
        }
    }

    Scaffold(
        topBar = { TopBar(title = FlyTxt.Component.BottomBar.Tools, scrollBehavior = scrollBehavior) },
    ) { innerPadding ->
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(innerPadding, mainInnerPadding),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "tools_search") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(searchBg)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = FlyCat.Search,
                        contentDescription = null,
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(modifier = Modifier.weight(1f)) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = "搜索工具或诊断功能",
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
                                maxLines = 1,
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            singleLine = true,
                            textStyle = TextStyle(
                                color = MiuixTheme.colorScheme.onSurface,
                                fontSize = 13.sp,
                            ),
                            cursorBrush = SolidColor(MiuixTheme.colorScheme.primary),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        Icon(
                            imageVector = FlyCat.Close,
                            contentDescription = "清除",
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable { searchQuery = "" },
                        )
                    }
                }
            }

            if (filteredSections.isEmpty()) {
                item(key = "tools_empty") {
                    Text(
                        text = "未找到匹配「$trimmedQuery」的工具",
                        fontSize = 13.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    )
                }
            }

            filteredSections.forEach { section ->
                item(key = "section_${section.title}") {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = section.title,
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        )
                        val shape = RoundedCornerShape(20.dp)
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(cardBg)
                                .border(1.dp, cardBorder, shape),
                        ) {
                            section.entries.forEachIndexed { index, entry ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { openSecondary(entry.route) }
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(entry.color),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = entry.icon,
                                            contentDescription = null,
                                            tint = Color.White,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = entry.title,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MiuixTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Spacer(modifier = Modifier.height(2.dp))
                                        Text(
                                            text = entry.summary,
                                            fontSize = 12.sp,
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(
                                        imageVector = FlyCat.chevron,
                                        contentDescription = null,
                                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.7f),
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                if (index < section.entries.lastIndex) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 62.dp)
                                            .height(0.5.dp)
                                            .background(dividerColor),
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
