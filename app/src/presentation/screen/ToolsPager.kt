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
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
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
    // PM-18 同款：颜色全走 colorScheme 角色，不按 background 亮度判深浅+浅色硬编码。
    val cardBg = MiuixTheme.colorScheme.surface
    val cardBorder = MiuixTheme.colorScheme.outline.copy(alpha = 0.35f)
    val dividerColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.35f)
    val searchBg = MiuixTheme.colorScheme.surfaceContainer

    // 文案全部走 FlyTxt 且不 remember 缓存：切语言时重组即刷新，搜索也按当前语言匹配。
    val txt = FlyTxt.Settings.ToolsPage
    val allSections =
        listOf(
            ToolSection(
                title = txt.SectionOutbound,
                entries = listOf(
                    ToolEntry(txt.Override, txt.OverrideSummary, Route.Override, FlyCat.GitMerge, Color(0xFF5E5CE6)),
                    ToolEntry(txt.Providers, txt.ProvidersSummary, Route.Providers, FlyCat.Folders, Color(0xFF0A84FF)),
                    ToolEntry(txt.TempRules, txt.TempRulesSummary, Route.ToolboxTempRules, FlyCat.clock, Color(0xFFFF9F0A)),
                ),
            ),
            ToolSection(
                title = txt.SectionModules,
                entries = listOf(
                    ToolEntry(txt.Modules, txt.ModulesSummary, Route.Modules, FlyCat.LayoutPanelLeft, Color(0xFFBF5AF2)),
                    ToolEntry(txt.MetaFeatures, txt.MetaFeaturesSummary, Route.MetaFeature, FlyCat.Meta, Color(0xFF64D2FF)),
                    ToolEntry(txt.FeaturePacks, txt.FeaturePacksSummary, Route.FeaturePacks, FlyCat.PackageCheck, Color(0xFF30D158)),
                    ToolEntry(txt.Lab, txt.LabSummary, Route.Lab, FlyCat.FlaskConical, Color(0xFFFF375F)),
                    ToolEntry(txt.DynamicResources, txt.DynamicResourcesSummary, Route.ToolboxDynamicResources, FlyCat.Repeat, Color(0xFF66D4CF)),
                ),
            ),
            ToolSection(
                title = txt.SectionDiagnostics,
                entries = listOf(
                    ToolEntry(txt.NetDiagnostics, txt.NetDiagnosticsSummary, Route.ToolboxNetDiagnostics, FlyCat.Activity, Color(0xFFFF453A)),
                    ToolEntry(txt.DnsTools, txt.DnsToolsSummary, Route.ToolboxDnsTools, FlyCat.Search, Color(0xFF0A84FF)),
                    ToolEntry(txt.RouteTable, txt.RouteTableSummary, Route.ToolboxRouteTable, FlyCat.List, Color(0xFF5E5CE6)),
                    ToolEntry(txt.Iperf, txt.IperfSummary, Route.ToolboxIperf, FlyCat.CircleGauge, Color(0xFFFF9F0A)),
                    ToolEntry(txt.TrafficRanking, txt.TrafficRankingSummary, Route.ToolboxTrafficRanking, FlyCat.ChartColumn, Color(0xFF30D158)),
                    ToolEntry(txt.EventTimeline, txt.EventTimelineSummary, Route.ToolboxEventTimeline, FlyCat.ListCollapse, Color(0xFFBF5AF2)),
                    ToolEntry(txt.KeyVault, txt.KeyVaultSummary, Route.ToolboxKeyVault, FlyCat.UserKey, Color(0xFFFFD60A)),
                    ToolEntry(txt.CloudNotify, txt.CloudNotifySummary, Route.ToolboxCloudNotify, FlyCat.Cloud, Color(0xFF64D2FF)),
                    ToolEntry(txt.ConfigVersions, txt.ConfigVersionsSummary, Route.ToolboxConfigVersions, FlyCat.Diff, Color(0xFFFF6482)),
                    ToolEntry(txt.FloatWindow, txt.FloatWindowSummary, Route.ToolboxFloatWindow, FlyCat.Eye, Color(0xFF66D4CF)),
                ),
            ),
        )

    val trimmedQuery = searchQuery.trim()
    val filteredSections = remember(trimmedQuery, allSections) {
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
                val searchFocusRequester = remember { FocusRequester() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(searchBg)
                        // 整行可点聚焦，不只输入框本体
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { searchFocusRequester.requestFocus() }
                        .height(52.dp)
                        .padding(horizontal = 12.dp),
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
                                text = txt.SearchHint,
                                fontSize = 13.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.72f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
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
                            modifier = Modifier.fillMaxWidth().focusRequester(searchFocusRequester),
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        // 48dp 热区，图标本身仍 16dp
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .semantics {
                                    role = Role.Button
                                    contentDescription = FlyTxt.Component.Button.Clear
                                }
                                .clickable { searchQuery = "" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = FlyCat.Close,
                                contentDescription = null,
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            if (filteredSections.isEmpty()) {
                item(key = "tools_empty") {
                    Text(
                        text = txt.NoResults.format(trimmedQuery),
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
