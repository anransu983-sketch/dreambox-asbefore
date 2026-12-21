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

package com.suanran.dreambox.data.store

import com.suanran.dreambox.core.contract.BulkStoreReset
import com.suanran.dreambox.core.contract.StoreSynchronizer
import com.tencent.mmkv.MMKV
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class MMKVProvider : BulkStoreReset, StoreSynchronizer {
    companion object {
        const val ID_PROFILES = "profiles"
        const val ID_SETTINGS = "settings"
        const val ID_NETWORK_SETTINGS = "network_settings"
        const val ID_SUBSTORE = "substore"
        const val ID_PROXY_DISPLAY = "proxy_display"
        const val ID_TRAFFIC_STATISTICS = "traffic_statistics"
        const val ID_PROFILE_LINKS = "profile_links"
        const val ID_SERVICE_CACHE = "service_cache"
        const val ID_OVERRIDE_BINDINGS = "override_bindings"
        const val ID_CHINA_APP_DETECTOR_CACHE = "china_app_detector_cache_v2"
        const val ID_REMOTE_CONTROLLER = "remote_controller"

        /** Every store id used in the app, including ones opened directly via mmkvWithID. */
        private val KNOWN_IDS = listOf(
            ID_PROFILES, ID_SETTINGS, ID_NETWORK_SETTINGS, ID_SUBSTORE, ID_PROXY_DISPLAY,
            ID_TRAFFIC_STATISTICS, ID_PROFILE_LINKS, ID_SERVICE_CACHE, ID_OVERRIDE_BINDINGS,
            ID_CHINA_APP_DETECTOR_CACHE, ID_REMOTE_CONTROLLER,
            "service", "vps_test", "geo_extract_state",
        )
    }
    // C-26: concurrent first access from UI/service threads must not race the instance table.
    private val activeInstances = ConcurrentHashMap<String, MMKV>()

    fun getMMKV(id: String): MMKV =
        activeInstances.computeIfAbsent(id) { MMKV.mmkvWithID(it, MMKV.MULTI_PROCESS_MODE) }

    override fun clearStore(id: String) {
        val mmkv = getMMKV(id)
        mmkv.clearAll()
        // C-26: live Preference StateFlows would otherwise keep showing pre-clear values.
        MMKVPreferenceRegistry.refreshStore(mmkv)
    }

    /** Synchronize all MMKV data to disk. Call before [kotlin.system.exitProcess]. */
    override fun syncAll() {
        val ids = KNOWN_IDS + activeInstances.keys
        ids.forEach { id ->
            // Only touch stores that already exist on disk (or are already open) so syncing
            // does not create empty MMKV files for features the user never used. This also
            // covers stores built directly via mmkvWithID outside this provider (C-26).
            val existing = activeInstances[id]
            val onDisk = runCatching { File(MMKV.getRootDir(), id).isFile }.getOrDefault(false)
            if (existing != null || onDisk) {
                runCatching { getMMKV(id).sync() }
            }
        }
        // Also sync the default instance which may hold data from non-managed stores
        runCatching { MMKV.defaultMMKV().sync() }
    }
}
