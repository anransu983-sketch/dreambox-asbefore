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

import kotlinx.serialization.Serializable

/**
 * Navigation keys for the whole app, replacing compose-destinations' generated `*Destination`
 * objects. Flat graph; the start route is [AppStart]. The arg-carrying screens are data classes,
 * the rest are objects.
 */
sealed interface Route {
    @Serializable
    data object AppStart : Route

    @Serializable
    data class Main(val initialPage: Int = 0) : Route

    @Serializable
    data object AppSettings : Route

    @Serializable
    data object NetworkSettings : Route

    @Serializable
    data object KernelManager : Route

    @Serializable
    data object VpnServiceOptions : Route

    @Serializable
    data object TunServiceOptions : Route

    @Serializable
    data object EbpfServiceOptions : Route

    @Serializable
    data object AccessControl : Route

    @Serializable
    data object MetaFeature : Route

    @Serializable
    data object Connection : Route

    @Serializable
    data object TrafficStatistics : Route

    @Serializable
    data object Log : Route

    @Serializable
    data object Rules : Route

    @Serializable
    data object SpeedTest : Route

    @Serializable
    data object GlobalSearch : Route

    @Serializable
    data object About : Route

    @Serializable
    data object OpenSourceLicenses : Route

    @Serializable
    data object Override : Route

    /**
     * Generic editor preview whose content/save callback are handed over via
     * OverrideEditorStore (custom routing, profile config). Kept as an object
     * for those callers; override editing uses [OverrideEditor] instead.
     */
    @Serializable
    data object OverrideConfigPreview : Route

    /**
     * ED-12: editing one override config. The route itself carries the
     * [configId] so the editor session can be rebuilt (content reloaded,
     * save callback reconstructed) after the in-process store is lost,
     * e.g. process death while backgrounded, instead of depending solely
     * on OverrideEditorStore.
     */
    @Serializable
    data class OverrideEditor(val configId: String) : Route

    @Serializable
    data object Providers : Route

    @Serializable
    data object ProviderFilePreview : Route

    @Serializable
    data object CustomRouting : Route

    @Serializable
    data object Theme : Route

    @Serializable
    data object AppIcon : Route

    @Serializable
    data object IconWorkshop : Route

    @Serializable
    data object NavIcons : Route

    @Serializable
    data object ModuleIcons : Route

    @Serializable
    data object BackButtonIcon : Route

    @Serializable
    data object HomePanels : Route

    @Serializable
    data object SparklineSettings : Route

    @Serializable
    data object Lab : Route

    @Serializable
    data object Toolbox : Route

    @Serializable
    data object ToolboxTempRules : Route

    @Serializable
    data object ToolboxEventTimeline : Route

    @Serializable
    data object ToolboxDnsTools : Route

    @Serializable
    data object ToolboxNetDiagnostics : Route

    @Serializable
    data object ToolboxRouteTable : Route

    @Serializable
    data object ToolboxDynamicResources : Route

    @Serializable
    data object ToolboxKeyVault : Route

    @Serializable
    data object ToolboxIperf : Route

    @Serializable
    data object ToolboxCloudNotify : Route

    @Serializable
    data object ToolboxConfigVersions : Route

    @Serializable
    data object ToolboxTrafficRanking : Route

    @Serializable
    data object ToolboxFloatWindow : Route

    @Serializable
    data object FeaturePacks : Route

    @Serializable
    data object Modules : Route

    @Serializable
    data object ModuleGuide : Route

    @Serializable
    data object StringListEditor : Route

    @Serializable
    data object KeyValueEditor : Route

    @Serializable
    data class LogDetail(val fileName: String) : Route
}
