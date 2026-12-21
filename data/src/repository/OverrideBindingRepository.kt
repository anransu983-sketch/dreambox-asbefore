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

package com.suanran.dreambox.data.repository

import com.suanran.dreambox.core.contract.ProfileBindingReader
import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.model.override.OverrideMetadata
import com.suanran.dreambox.core.model.profile.ProfileBinding
import com.suanran.dreambox.data.store.OverrideConfigStore
import com.suanran.dreambox.data.store.ProfileBindingProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

class OverrideBindingRepository(private val configStore: OverrideConfigStore, private val bindingProvider: ProfileBindingProvider) : ProfileBindingReader {
    override fun getAllBindingsFlow(): Flow<List<ProfileBinding>> = bindingProvider.getAllBindingsFlow()

    /**
     * C-05: call after backup restore replaces the `overrides/`
     * directory on disk. Reloads the metadata index, profile bindings
     * and override config list from the restored files; without it the
     * pre-restore in-memory caches would be written back over the
     * restored data on the next mutation.
     */
    suspend fun reloadFromDiskAfterExternalChange() =
        configStore.reloadFromDiskAfterExternalChange()

    suspend fun resolveIds(profileId: String): List<String> { val binding = bindingProvider.getBinding(profileId); return resolveBindingIds(binding) }

    suspend fun resolveSpecs(overrideIds: List<String>): List<OverrideSpec> = resolveOrderedSpecs(overrideIds)

    suspend fun exists(overrideId: String): Boolean = configStore.exists(overrideId)

    suspend fun getProfilesUsingOverride(overrideId: String): List<String> = bindingProvider.getProfilesUsingOverride(overrideId)

    override suspend fun isOverrideInUse(overrideId: String): Boolean = bindingProvider.isOverrideInUse(overrideId)

    override suspend fun getOverrideUsageCount(overrideId: String): Int = bindingProvider.getOverrideUsageCount(overrideId)

    override suspend fun getBinding(profileId: String) = bindingProvider.getBinding(profileId)

    suspend fun bindOverride(profileId: String, overrideId: String, index: Int? = null) { bindingProvider.addOverride(profileId, overrideId, index) }

    suspend fun setOverrides(profileId: String, overrideIds: List<String>) {
        // ED-13: atomic read-modify-write inside the store lock instead of
        // getBinding()+setBinding() on a possibly stale snapshot.
        bindingProvider.updateBinding(profileId) { binding ->
            binding?.setOverrides(overrideIds)
                ?: ProfileBinding.withOverrides(profileId, overrideIds)
        }
    }

    suspend fun clearBinding(profileId: String) { bindingProvider.removeBinding(profileId) }

    override suspend fun setBinding(binding: ProfileBinding) = bindingProvider.setBinding(binding)

    private suspend fun resolveBindingIds(binding: ProfileBinding?): List<String> {
        if (binding == null) { return emptyList() }
        return withContext(Dispatchers.IO) {
            buildList {
                binding.overrideIds.forEach { overrideId ->
                    if (isLegacyPresetOverrideId(overrideId) || OverrideConfigStore.isInternalRuntimeConfig(overrideId)) { return@forEach }
                    if (configStore.getConfigFilePath(overrideId) != null) { add(overrideId) }
                }
            }.distinct()
        }
    }

    private suspend fun resolveOrderedSpecs(overrideIds: List<String>): List<OverrideSpec> {
        return withContext(Dispatchers.IO) {
            overrideIds.mapNotNull { overrideId ->
                val config = configStore.getById(overrideId) ?: return@mapNotNull null
                val file = configStore.getConfigFilePath(overrideId) ?: return@mapNotNull null
                OverrideSpec(path = file.absolutePath, ext = config.contentType.extension)
            }
        }
    }

    private fun isLegacyPresetOverrideId(overrideId: String): Boolean =
        overrideId.startsWith(OverrideMetadata.LEGACY_SYSTEM_PREFIX)
}
