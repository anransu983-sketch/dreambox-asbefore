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

package com.suanran.dreambox.feature.proxy.presentation.screen

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyDisplayMode
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import com.suanran.dreambox.feature.proxy.presentation.screen.ProxyChainIndicator
import com.suanran.dreambox.feature.proxy.presentation.screen.node.NodeGroupSheetContent
import com.suanran.dreambox.feature.proxy.presentation.screen.node.NodeSearchToolbar
import com.suanran.dreambox.feature.proxy.presentation.screen.node.NodeSheetContent
import com.suanran.dreambox.feature.proxy.presentation.screen.node.NodeSortPopup
import com.suanran.dreambox.feature.proxy.presentation.screen.node.NodeTestPullToRefresh
import com.suanran.dreambox.feature.proxy.presentation.screen.node.rememberNodeSheetHeight
import com.suanran.dreambox.feature.proxy.presentation.screen.rememberProxyGroupSelectionState
import com.suanran.dreambox.feature.proxy.presentation.viewmodel.ProxyViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.dialog.AppBottomSheetAction
import com.suanran.dreambox.presentation.component.dialog.AppBottomSheetIconAction
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.ListChevronsUpDown
import com.suanran.dreambox.presentation.icon.flycat.Search
import com.suanran.dreambox.presentation.icon.flycat.Speed
import com.suanran.dreambox.presentation.theme.AnimationSpecs
import com.suanran.dreambox.presentation.theme.UiDp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowBottomSheet

private const val NOTIFICATION_PROXY_SHEET_HEIGHT_FRACTION = 0.55f

private fun proxySheetTransition(
    enterSlideMillis: Int, exitSlideMillis: Int,
    enterOffsetX: (Int) -> Int,
    exitOffsetX: (Int) -> Int,
    enterFadeMillis: Int = AnimationSpecs.Proxy.SheetFadeInDuration
): ContentTransform = (slideInHorizontally(
    animationSpec = tween(durationMillis = enterSlideMillis, easing = AnimationSpecs.Legacy),
    initialOffsetX = enterOffsetX,
) + fadeIn(animationSpec = tween(durationMillis = enterFadeMillis))) togetherWith
    (slideOutHorizontally(
        animationSpec = tween(durationMillis = exitSlideMillis, easing = AnimationSpecs.Legacy),
        targetOffsetX = exitOffsetX,
    ) + fadeOut(animationSpec = tween(durationMillis = AnimationSpecs.Proxy.SheetFadeOutDuration)))

private fun LazyListState.isScrolledFromTop(): Boolean = firstVisibleItemIndex > 0 || firstVisibleItemScrollOffset > 0

@Composable
fun ProxySheetContent(onDismiss: () -> Unit, proxyViewModel: ProxyViewModel = koinViewModel()) {
    // HP-1：抽屉是独立 Activity，主界面的收集在 STARTED 以下暂停，这里单独接提示。
    ProxyEffectToastHost(proxyViewModel)
    val proxyGroups by proxyViewModel.sortedProxyGroups.collectAsStateWithLifecycle()
    val sortMode by proxyViewModel.sortMode.collectAsStateWithLifecycle()
    val displayMode by proxyViewModel.displayMode.collectAsStateWithLifecycle()
    val showSheet = remember { mutableStateOf(true) }
    val showSortPopup = remember { mutableStateOf(false) }
    val groupSelection = rememberProxyGroupSelectionState(
        proxyGroups = proxyGroups,
        onRefreshGroup = proxyViewModel::refreshGroup,
        retainLastKnownGroup = false,
    )
    val selectedGroupName = groupSelection.selectedGroupName
    val selectedGroup = groupSelection.selectedGroup
    val coroutineScope = rememberCoroutineScope()
    val groupListState = rememberLazyListState()
    val nodeListState = rememberSaveable(selectedGroupName, saver = LazyListState.Saver) { LazyListState() }
    var nodeSearchQuery by rememberSaveable(selectedGroupName) { mutableStateOf("") }
    var nodeSearchVisible by rememberSaveable(selectedGroupName) { mutableStateOf(false) }
    // HP-8：只有用户点搜索图标唤出时才自动聚焦弹键盘；抽屉恢复/切回时
    // searchVisible 可能仍为 true，但此标记为 false，不再莫名弹键盘。
    var searchFocusRequested by remember { mutableStateOf(false) }
    // HP-27：无条件收集，不再藏在 AnimatedContent 的条件分支里。
    val testingGroupNames by proxyViewModel.testingGroupNames.collectAsStateWithLifecycle()
    DisposableEffect(Unit) {
        proxyViewModel.ensureCoreLoaded(true, source = "proxy_sheet")
        onDispose { proxyViewModel.ensureCoreLoaded(false, source = "proxy_sheet") }
    }
    val dismissSheet = remember {
        {
            showSortPopup.value = false
            showSheet.value = false
        }
    }
    val triggerTopDelayTest = remember(coroutineScope, groupListState, proxyViewModel) {
        {
            coroutineScope.launch {
                if (groupListState.isScrolledFromTop()) {
                    groupListState.animateScrollToItem(0)
                }
                proxyViewModel.testDelay()
            }
        }
    }
    val triggerSelectedGroupDelayTest = remember(coroutineScope, nodeListState, proxyViewModel, selectedGroupName) {
        {
            val groupName = selectedGroupName ?: return@remember
            coroutineScope.launch {
                if (nodeListState.isScrolledFromTop()) {
                    nodeListState.animateScrollToItem(0)
                }
                proxyViewModel.testDelay(groupName)
            }
        }
    }
    WindowBottomSheet(
        show = showSheet.value,
        title = selectedGroup?.name ?: FlyTxt.Proxy.Title,
        backgroundColor = MiuixTheme.colorScheme.surface,
        startAction = {
            Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp4)) {
                AppBottomSheetIconAction(
                    action = AppBottomSheetAction(
                        icon = FlyCat.Speed,
                        contentDescription = FlyTxt.Proxy.Action.Test,
                        onClick = {
                            if (selectedGroup == null) {
                                triggerTopDelayTest()
                            } else {
                                triggerSelectedGroupDelayTest()
                            }
                        },
                    )
                )
                if (selectedGroup != null) {
                    // HP-8：过滤生效时搜索图标主色高亮 + 描述带过滤词，
                    // 滚动收起搜索框后也能看出列表正被过滤。
                    val filterActive = nodeSearchQuery.isNotBlank()
                    AppBottomSheetIconAction(
                        action = AppBottomSheetAction(
                            icon = FlyCat.Search,
                            contentDescription = if (filterActive) {
                                "${FlyTxt.Component.Editor.Action.Search}（已过滤：$nodeSearchQuery）"
                            } else {
                                FlyTxt.Component.Editor.Action.Search
                            },
                            tint = if (filterActive) {
                                MiuixTheme.colorScheme.primary
                            } else {
                                Color.Unspecified
                            },
                            onClick = {
                                nodeSearchVisible = !nodeSearchVisible
                                searchFocusRequested = nodeSearchVisible
                                if (!nodeSearchVisible) nodeSearchQuery = ""
                            },
                        )
                    )
                }
            }
        },
        endAction = {
            // HP-28：排序入口常驻，进节点页不被返回键替换（与返回并列），
            // 与主代理页顶栏恒有排序一致；排序菜单同时含单/双列切换（HP-20）。
            Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp4)) {
                Box {
                    AppBottomSheetIconAction(
                        action = AppBottomSheetAction(
                            icon = FlyCat.ListChevronsUpDown,
                            contentDescription = FlyTxt.Proxy.Action.Sort,
                            onClick = { showSortPopup.value = true },
                        )
                    )
                    NodeSortPopup(
                        show = showSortPopup.value,
                        onDismiss = { showSortPopup.value = false },
                        displayMode = displayMode,
                        sortMode = sortMode,
                        alignment = PopupPositionProvider.Align.BottomEnd,
                        onDisplayModeSelected = proxyViewModel::setDisplayMode,
                        onSortSelected = proxyViewModel::setSortMode,
                    )
                }
                AnimatedVisibility(visible = selectedGroup != null) {
                    AppBottomSheetIconAction(
                        action = AppBottomSheetAction(
                            icon = MiuixIcons.Back,
                            contentDescription = FlyTxt.Component.Navigation.Back,
                            onClick = groupSelection.clearSelection,
                        )
                    )
                }
            }
        },
        onDismissRequest = { dismissSheet() },
        onDismissFinished = onDismiss,
        enableWindowDim = true,
        insideMargin = DpSize(UiDp.dp16, UiDp.dp16),
        enableNestedScroll = false,
    ) {
        AnimatedContent(
            targetState = selectedGroupName,
            transitionSpec = {
                val motion = AnimationSpecs.Proxy
                if (targetState != null) {
                    proxySheetTransition(
                        enterSlideMillis = motion.SheetSlideInDuration,
                        exitSlideMillis = motion.SheetSlideOutDuration,
                        enterOffsetX = { fullWidth -> fullWidth },
                        exitOffsetX = { fullWidth -> -fullWidth / 3 },
                    )
                } else {
                    proxySheetTransition(
                        enterSlideMillis = motion.SheetSlideOutDuration,
                        exitSlideMillis = motion.SheetSlideInDuration - 20,
                        enterOffsetX = { fullWidth -> -fullWidth / 3 },
                        exitOffsetX = { fullWidth -> fullWidth },
                        enterFadeMillis = motion.SheetFadeInDuration - 20,
                    )
                }
            },
            label = "notification_node_sheet_content",
        ) { targetGroupName ->
            val targetGroup = targetGroupName?.let { name ->
                proxyGroups.firstOrNull { group -> group.name == name }
            }
            if (targetGroup == null) {
                NodeGroupSheetContent(
                    groups = proxyGroups,
                    displayMode = displayMode,
                    onGroupClick = groupSelection.selectGroup,
                    testingGroupNames = testingGroupNames,
                    sheetHeightFraction = NOTIFICATION_PROXY_SHEET_HEIGHT_FRACTION,
                    listState = groupListState,
                )
            } else {
                ProxySheetNodeContent(
                    proxyViewModel = proxyViewModel,
                    group = targetGroup,
                    displayMode = displayMode,
                    onTestDelay = triggerSelectedGroupDelayTest,
                    sheetHeightFraction = NOTIFICATION_PROXY_SHEET_HEIGHT_FRACTION,
                    listState = nodeListState,
                    searchQuery = nodeSearchQuery,
                    onSearchQueryChange = { nodeSearchQuery = it },
                    searchVisible = nodeSearchVisible,
                    onSearchVisibleChange = { visible ->
                        nodeSearchVisible = visible
                        if (!visible) searchFocusRequested = false
                    },
                    searchAutoFocus = searchFocusRequested,
                )
            }
        }
    }
}

@Composable
private fun ProxySheetNodeContent(
    proxyViewModel: ProxyViewModel,
    group: com.suanran.dreambox.core.model.proxy.ProxyGroupInfo,
    displayMode: ProxyDisplayMode,
    onTestDelay: () -> Unit,
    sheetHeightFraction: Float,
    listState: LazyListState,
    searchQuery: String = "",
    onSearchQueryChange: (String) -> Unit = {},
    searchVisible: Boolean = false,
    onSearchVisibleChange: (Boolean) -> Unit = {},
    searchAutoFocus: Boolean = false,
) {
    val groupProxyNames = remember(group.proxies) { group.proxies.mapTo(linkedSetOf()) { it.name } }
    val filteredGroup = remember(group, searchQuery) {
        if (searchQuery.isBlank()) group
        else group.copy(proxies = group.filterNodes(searchQuery))
    }
    val isDelayTesting by remember(group.name, proxyViewModel) {
        proxyViewModel.testingGroupNames.map { testingGroupNames -> testingGroupNames.contains(group.name) }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = false)
    val testingProxyNames by remember(group.name, groupProxyNames, proxyViewModel) {
        if (groupProxyNames.isEmpty()) {
            flowOf(emptySet<String>())
        } else {
            proxyViewModel.testingProxyNames.map { names ->
                names.filterTo(linkedSetOf()) { proxyName ->
                    proxyName in groupProxyNames
                }
            }.distinctUntilChanged()
        }
    }
    .collectAsStateWithLifecycle(initialValue = emptySet())
    val onSelectProxy = remember(group.name, group.type, proxyViewModel, onTestDelay) {
        { proxyName: String ->
            if (Proxy.Type.canonicalGroupType(group.type) == Proxy.Type.Selector) {
                proxyViewModel.selectProxy(group.name, proxyName)
            } else {
                onTestDelay()
            }
        }
    }
    val onForceSelectProxy = remember(group.name, proxyViewModel) { { proxyName: String -> proxyViewModel.forceSelectProxy(group.name, proxyName) } }
    val onSingleNodeTestClick = remember(group.name, proxyViewModel) { { proxyName: String -> proxyViewModel.testProxyDelay(group.name, proxyName) } }
    val sheetHeight = rememberNodeSheetHeight(sheetHeightFraction)
    val delayTestProgress by proxyViewModel.delayTestProgress.collectAsStateWithLifecycle()
    Column {
        if (group.chainPath.isNotEmpty()) {
            ProxyChainIndicator(
                chain = group.chainPath,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (searchVisible) {
            LaunchedEffect(listState) {
                snapshotFlow { listState.isScrollInProgress }
                    .collect { scrolling -> if (scrolling) onSearchVisibleChange(false) }
            }
        }
        AnimatedVisibility(visible = searchVisible) {
            NodeSearchToolbar(
                query = searchQuery,
                onQueryChange = onSearchQueryChange,
                modifier = Modifier.fillMaxWidth().padding(top = UiDp.dp12, bottom = UiDp.dp4),
                autoFocus = searchAutoFocus,
            )
        }
        // HP-8：滚动收起搜索框后过滤仍生效时，显式提示并可一键清除，
        // 不再让节点「不见了」却看不出是被过滤。
        if (!searchVisible && searchQuery.isNotBlank()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = UiDp.dp8)
                    .clickable { onSearchQueryChange("") }
                    .padding(horizontal = UiDp.dp4, vertical = UiDp.dp8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "已过滤：$searchQuery",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = FlyTxt.Component.Button.Clear,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }
        }
        Box(modifier = Modifier.fillMaxWidth().height(sheetHeight).clipToBounds()) {
            if (filteredGroup.proxies.isEmpty()) {
                // HP-8：过滤无结果/空组给空态 + 清除入口，不再整页空白。
                Column(
                    modifier = Modifier.fillMaxSize().padding(UiDp.dp16),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = if (searchQuery.isBlank()) {
                            FlyTxt.Proxy.Empty.NoNodes
                    } else {
                        "无匹配节点"
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
                if (searchQuery.isNotBlank()) {
                    Text(
                        text = FlyTxt.Component.Button.Clear,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.primary,
                        maxLines = 1,
                        modifier = Modifier
                            .padding(top = UiDp.dp8)
                            .clickable { onSearchQueryChange("") }
                            .padding(horizontal = UiDp.dp12, vertical = UiDp.dp8),
                    )
                }
            }
            } else {
              NodeTestPullToRefresh(
                  isRefreshing = isDelayTesting,
                  onRefresh = onTestDelay,
                  tested = delayTestProgress?.tested ?: 0,
                  total = delayTestProgress?.total ?: 0,
                  modifier = Modifier.fillMaxSize(),
              ) {
                  NodeSheetContent(
                      group = filteredGroup,
                      displayMode = displayMode,
                      isDelayTesting = isDelayTesting,
                      testingProxyNames = testingProxyNames,
                      onSelectProxy = onSelectProxy,
                      onForceSelectProxy = onForceSelectProxy,
                      onTestDelay = onTestDelay,
                      onTestProxyDelay = onSingleNodeTestClick,
                      listState = listState,
                      pinnedProxyName = group.fixed,
                  )
              }
            }
        }
    }
}

