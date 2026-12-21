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

package com.suanran.dreambox.presentation.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import com.arkivanov.decompose.ComponentContext
import com.arkivanov.decompose.ExperimentalDecomposeApi
import com.arkivanov.decompose.extensions.compose.stack.Children
import com.arkivanov.decompose.extensions.compose.stack.animation.StackAnimation
import com.arkivanov.decompose.extensions.compose.stack.animation.fade
import com.arkivanov.decompose.extensions.compose.stack.animation.plus
import com.arkivanov.decompose.extensions.compose.stack.animation.predictiveback.androidPredictiveBackAnimatableV1
import com.arkivanov.decompose.extensions.compose.stack.animation.predictiveback.predictiveBackAnimation
import com.arkivanov.decompose.extensions.compose.stack.animation.scale
import com.arkivanov.decompose.extensions.compose.stack.animation.slide
import com.arkivanov.decompose.extensions.compose.stack.animation.stackAnimation
import com.arkivanov.decompose.extensions.compose.subscribeAsState
import com.arkivanov.decompose.router.stack.childStack
import com.arkivanov.essenty.backhandler.BackHandler as EssentyBackHandler
import com.suanran.dreambox.R
import com.suanran.dreambox.core.contract.AppSettingsReader
import com.suanran.dreambox.feature.about.presentation.screen.AboutScreen
import com.suanran.dreambox.feature.about.presentation.screen.ModuleGuideScreen
import com.suanran.dreambox.feature.about.presentation.screen.OpenSourceLicensesScreen
import com.suanran.dreambox.feature.dashboard.presentation.screen.ConnectionScreen
import com.suanran.dreambox.feature.dashboard.presentation.screen.SpeedTestScreen
import com.suanran.dreambox.feature.home.presentation.screen.GlobalSearchScreen
import com.suanran.dreambox.feature.dashboard.presentation.screen.CustomRoutingRoute
import com.suanran.dreambox.feature.dashboard.presentation.screen.RulesScreen
import com.suanran.dreambox.feature.dashboard.presentation.screen.TrafficStatisticsContent
import com.suanran.dreambox.feature.log.presentation.screen.LogDetailScreen
import com.suanran.dreambox.feature.log.presentation.screen.LogScreen
import com.suanran.dreambox.feature.settings.presentation.screen.AccessControlScreen
import com.suanran.dreambox.feature.settings.presentation.screen.AppSettingsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.EbpfServiceOptionsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.MetaFeatureScreen
import com.suanran.dreambox.feature.settings.presentation.screen.KernelManagerScreen
import com.suanran.dreambox.feature.settings.presentation.screen.AppIconScreen
import com.suanran.dreambox.feature.settings.presentation.screen.BackButtonIconScreen
import com.suanran.dreambox.feature.settings.presentation.screen.HomePanelsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.IconWorkshopScreen
import com.suanran.dreambox.feature.settings.presentation.screen.ModuleIconsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.NavIconsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.SparklineSettingsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.NetworkSettingsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.ThemeScreen
import com.suanran.dreambox.feature.settings.presentation.screen.LabScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.ToolboxScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.TempRulesScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.EventTimelineScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.DnsToolsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.NetDiagnosticsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.RouteTableScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.DynamicResourcesScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.KeyVaultScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.IperfScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.CloudNotifyScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.ConfigVersionsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.TrafficRankingScreen
import com.suanran.dreambox.feature.settings.presentation.screen.toolbox.FloatWindowScreen
import com.suanran.dreambox.feature.settings.presentation.screen.FeaturePacksScreen
import com.suanran.dreambox.feature.settings.presentation.screen.ModulesScreen
import com.suanran.dreambox.feature.settings.presentation.screen.TunServiceOptionsScreen
import com.suanran.dreambox.feature.settings.presentation.screen.VpnServiceOptionsScreen
import com.suanran.dreambox.presentation.component.layout.KeyValueEditorScreen
import com.suanran.dreambox.presentation.component.layout.StringListEditorScreen
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.screen.MainScreen
import com.suanran.dreambox.presentation.theme.AnimationSpecs
import com.suanran.dreambox.presentation.util.rememberWindowLayoutMode
import kotlinx.coroutines.launch
import org.koin.java.KoinJavaComponent.getKoin

@Composable
fun RouteContent(route: Route, navigator: Navigator, mainPage: Int = 0) {
    when (route) {
        is Route.AppStart -> MainScreen(navigator, initialPage = 0)
        is Route.Main -> MainScreen(navigator, initialPage = mainPage)
        Route.AppSettings -> AppSettingsScreen(navigator)
        Route.NetworkSettings -> NetworkSettingsScreen(navigator)
        Route.KernelManager -> KernelManagerScreen(navigator)
        Route.AppIcon -> AppIconScreen(navigator)
        Route.IconWorkshop -> IconWorkshopScreen(navigator)
        Route.NavIcons -> NavIconsScreen(navigator)
        Route.ModuleIcons -> ModuleIconsScreen(navigator)
        Route.BackButtonIcon -> BackButtonIconScreen(navigator)
        Route.HomePanels -> HomePanelsScreen(navigator)
        Route.SparklineSettings -> SparklineSettingsScreen(navigator)
        Route.VpnServiceOptions -> VpnServiceOptionsScreen(navigator)
        Route.TunServiceOptions -> TunServiceOptionsScreen(navigator)
        Route.EbpfServiceOptions -> EbpfServiceOptionsScreen(navigator)
        Route.AccessControl -> AccessControlScreen(navigator)
        Route.MetaFeature -> MetaFeatureScreen(navigator)
        Route.Connection -> ConnectionScreen(navigator)
        Route.TrafficStatistics -> TrafficStatisticsContent(onBack = { navigator.pop() })
        Route.Log -> LogScreen(navigator)
        Route.Rules -> RulesScreen(navigator)
        Route.SpeedTest -> SpeedTestScreen(navigator)
        Route.GlobalSearch -> GlobalSearchScreen(navigator)
        Route.About -> AboutScreen(navigator, appIconResId = R.drawable.dreambox)
        Route.ModuleGuide -> ModuleGuideScreen(navigator)
        Route.OpenSourceLicenses -> OpenSourceLicensesScreen(navigator, librariesResId = R.raw.aboutlibraries)
        Route.Override -> OverrideScreen(navigator)
        Route.OverrideConfigPreview -> OverrideConfigPreviewRoute(navigator)
        is Route.OverrideEditor -> OverrideConfigPreviewRoute(navigator, configId = route.configId)
        Route.Providers -> ProvidersScreen(navigator)
        Route.ProviderFilePreview -> ProviderFilePreviewRoute(navigator)
        Route.CustomRouting -> CustomRoutingRoute(navigator)
        Route.Theme -> ThemeScreen(navigator)
        Route.Lab -> LabScreen(navigator)
        Route.Toolbox -> ToolboxScreen(navigator)
        Route.ToolboxTempRules -> TempRulesScreen(navigator)
        Route.ToolboxEventTimeline -> EventTimelineScreen(navigator)
        Route.ToolboxDnsTools -> DnsToolsScreen(navigator)
        Route.ToolboxNetDiagnostics -> NetDiagnosticsScreen(navigator)
        Route.ToolboxRouteTable -> RouteTableScreen(navigator)
        Route.ToolboxDynamicResources -> DynamicResourcesScreen(navigator)
        Route.ToolboxKeyVault -> KeyVaultScreen(navigator)
        Route.ToolboxIperf -> IperfScreen(navigator)
        Route.ToolboxCloudNotify -> CloudNotifyScreen(navigator)
        Route.ToolboxConfigVersions -> ConfigVersionsScreen(navigator)
        Route.ToolboxTrafficRanking -> TrafficRankingScreen(navigator)
        Route.ToolboxFloatWindow -> FloatWindowScreen(navigator)
        Route.FeaturePacks -> FeaturePacksScreen(navigator)
        Route.Modules -> ModulesScreen(navigator)
        Route.StringListEditor -> StringListEditorScreen(navigator)
        Route.KeyValueEditor -> KeyValueEditorScreen(navigator)
        is Route.LogDetail -> LogDetailScreen(navigator, fileName = route.fileName)
    }
}

// ── Decompose animation (matches FlyCat: fade 300 + slide 400 + scale 500) ──
internal fun <C : Any, T : Any> flyStackAnimation(): StackAnimation<C, T> = stackAnimation(fade(tween(AnimationSpecs.DURATION_NAV_FADE)) + slide(tween(AnimationSpecs.DURATION_NAV_SLIDE)) + scale(tween(AnimationSpecs.DURATION_NAV_SCALE)))

@OptIn(ExperimentalDecomposeApi::class)
private fun <T : Any> yumeAnimation(
    backHandler: EssentyBackHandler,
    onBack: () -> Unit,
): StackAnimation<Any, T> =
    predictiveBackAnimation(
        backHandler = backHandler,
        onBack = onBack,
        fallbackAnimation = flyStackAnimation(),
        selector = { event, _, _ -> androidPredictiveBackAnimatableV1(event) },
    )

// ── AppNavigationComponent ──

class AppNavigationComponent(
    val componentContext: ComponentContext,
    val predictiveBackEnabledAtLaunch: Boolean,
) {
    private val mainPageState = mutableIntStateOf(0)
    private var boundMainRoute: Route.Main? = null
    val navigator = Navigator(mutableStateListOf<Any>(Route.AppStart))
    // 横竖屏切换时暂存待迁移到 detailNavigator 的二级路由（整栈，保层级）
    var pendingDetailRoutes by mutableStateOf<List<Route>>(emptyList())
    internal val childStack =
        componentContext.childStack(
            source = navigator.navigation,
            initialConfiguration = Route.AppStart,
            serializer = null,
            handleBackButton = false,
        ) { rawRoute, _ ->
            RouteChild(rawRoute as Route, navigator, this)
        }
    internal fun bindMainRoute(route: Route.Main) {
        if (boundMainRoute != route) {
            mainPageState.intValue = route.initialPage
            boundMainRoute = route
        }
    }
    internal fun updateMainPage(page: Int) {
        mainPageState.intValue = page
    }
    internal val mainPage: Int get() = mainPageState.intValue
}

// ── RouteChild ──

internal class RouteChild(
    private val route: Route,
    private val navigator: Navigator,
    private val navigationComponent: AppNavigationComponent,
) {
    init {
        if (route is Route.Main) navigationComponent.bindMainRoute(route)
    }
    @Composable
    fun Content() {
        CompositionLocalProvider(LocalNavigator provides navigator) {
            when (route) {
                is Route.Main, is Route.AppStart -> MainScreen(
                    navigator = navigator,
                    initialPage = if (route is Route.Main) navigationComponent.mainPage else 0,
                    pendingDetailRoutes = navigationComponent.pendingDetailRoutes,
                    onConsumePendingDetailRoute = { navigationComponent.pendingDetailRoutes = emptyList() },
                )
                else -> RouteContent(route, navigator, navigationComponent.mainPage)
            }
        }
    }
}

// ── AppNavContainer (main navigation host) ──

@Composable
fun AppNavContainer(component: AppNavigationComponent) {
    val navigator = component.navigator
    val predictiveBackEnabled = component.predictiveBackEnabledAtLaunch
    val scope = rememberCoroutineScope()
    @Suppress("UNUSED_EXPRESSION")
    val commitBack: () -> Unit = remember(navigator, scope) {
        {
            scope.launch {
                withFrameNanos { }
                navigator.pop()
            }
            Unit
        }
    }
    val stack by component.childStack.subscribeAsState()
    SideEffect {
        navigator.syncBackStack(stack.items.map { it.configuration })
    }

    // 横竖屏切换时自动迁移二级路由：Split 模式下根 navigator 有二级路由时迁移到 detailNavigator
    val windowLayoutMode = rememberWindowLayoutMode()
    LaunchedEffect(windowLayoutMode) {
        if (windowLayoutMode.usesSplitShell && navigator.backStack.size > 1) {
            // 整栈迁移（不只栈顶），详情栏里返回能逐级退回。
            val secondaryRoutes =
                navigator.backStack.filterIsInstance<Route>().filter {
                    it !is Route.AppStart && it !is Route.Main
                }
            if (secondaryRoutes.isNotEmpty()) {
                component.pendingDetailRoutes = secondaryRoutes
                // 弹出所有二级路由，使 MainScreen 回到栈顶
                repeat(navigator.backStack.size - 1) { navigator.pop() }
            }
        } else if (!windowLayoutMode.usesSplitShell) {
            // 未被消费就转回单栏的待迁移路由直接作废，避免下次进双栏拿旧路由覆盖详情。
            component.pendingDetailRoutes = emptyList()
        }
    }

    if (!predictiveBackEnabled) {
        BackHandler(enabled = stack.backStack.isNotEmpty(), onBack = commitBack)
    }
    val animation: StackAnimation<Any, RouteChild> = remember(component) {
        if (predictiveBackEnabled) {
            yumeAnimation(component.componentContext.backHandler, commitBack)
        } else {
            flyStackAnimation()
        }
    }
    Children(
        stack = stack,
        modifier = Modifier.fillMaxSize(),
        animation = animation,
    ) { child ->
        child.instance.Content()
    }
}
