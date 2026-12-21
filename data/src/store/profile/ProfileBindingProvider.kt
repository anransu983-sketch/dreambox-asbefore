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

import com.suanran.dreambox.core.model.profile.ProfileBinding
import kotlinx.coroutines.flow.Flow

interface ProfileBindingProvider {
    suspend fun getBinding(profileId: String): ProfileBinding?

    fun getBindingFlow(profileId: String): Flow<ProfileBinding?>

    suspend fun setBinding(binding: ProfileBinding)

    /**
     * ED-13: atomically read-modify-write one profile's binding under the
     * store lock. [transform] receives the current binding (or null) and
     * returns the replacement, or null to remove the entry. It must be pure:
     * it runs inside the metadata index lock. Prefer this over
     * getBinding()+setBinding(), which races concurrent writers.
     */
    suspend fun updateBinding(
        profileId: String,
        transform: (ProfileBinding?) -> ProfileBinding?,
    ): ProfileBinding?

    suspend fun removeBinding(profileId: String)

    suspend fun getAllBindings(): List<ProfileBinding>

    fun getAllBindingsFlow(): Flow<List<ProfileBinding>>

    suspend fun getProfilesUsingOverride(overrideId: String): List<String>

    suspend fun isOverrideInUse(overrideId: String): Boolean

    suspend fun getOverrideUsageCount(overrideId: String): Int

    suspend fun addOverride(profileId: String, overrideId: String, index: Int? = null)

    suspend fun removeOverride(profileId: String, overrideId: String)

    suspend fun removeOverrideFromAllBindings(overrideId: String)

    suspend fun clearOverrides(profileId: String)

    /** Refresh in-memory cache from the given snapshot. Used after MetadataIndexStore direct mutations. */
    suspend fun refreshFromMetadata(chains: Map<String, ProfileBinding>)

    /**
     * C-05: drop every in-memory binding cache and reload from disk.
     * Must be called after the `overrides/` directory is replaced
     * externally (backup restore); otherwise the next binding write
     * persists the pre-restore table over the restored one. Default is a
     * no-op for providers without a cache.
     */
    suspend fun invalidateCache() {}
}
