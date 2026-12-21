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

import android.content.Context
import com.suanran.dreambox.core.model.profile.ProfileBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

class ProfileBindingStore(context: Context, private val metadataIndexStore: MetadataIndexStore) : ProfileBindingProvider, java.io.Closeable {
    private val bindingsStateFlow = MutableStateFlow<Map<String, ProfileBinding>>(emptyMap())
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * ED-13: serializes every mutation together with its flow publication,
     * so concurrent writers (apply sheet, module sync, quick rules) cannot
     * overwrite each other with a stale whole-table snapshot or regress the
     * flow to an older state. Lock order: this mutex, then the metadata
     * index lock inside updateProfileChains — never the reverse.
     */
    private val mutationMutex = Mutex()

    /** ED-13: initial load failed; mutations must refuse rather than write an empty table back. */
    @Volatile
    private var loadFailed = false

    private val initJob: Job = storeScope.launch { bindingsStateFlow.value = loadBindings() }

    override fun close() { storeScope.cancel() }

    override suspend fun getBinding(profileId: String): ProfileBinding? =
        withContext(Dispatchers.IO) { currentBindings()[profileId] }

    override fun getBindingFlow(profileId: String): Flow<ProfileBinding?> =
        bindingsStateFlow.asStateFlow()
            .onStart {
                // C-07/C-05: first emission must be the loaded (and, after
                // an external restore, reloaded) table, not the initial
                // empty map.
                withContext(Dispatchers.IO) { currentBindings() }
            }
            .map { bindings -> bindings[profileId] }

    override suspend fun setBinding(binding: ProfileBinding) {
        updateBinding(binding.profileId) { binding }
    }

    override suspend fun updateBinding(
        profileId: String,
        transform: (ProfileBinding?) -> ProfileBinding?,
    ): ProfileBinding? = withContext(Dispatchers.IO) {
        initJob.join()
        mutationMutex.withLock {
            // C-05/C-07: pick up an externally replaced metadata.yaml
            // (restore / repair) before deciding writability, so a stale
            // load-failure flag or table never decides the write.
            syncFromMetadataLocked()
            checkLoadSucceeded()
            var result: ProfileBinding? = null
            // Transform is applied to the latest index inside
            // MetadataIndexStore's lock: no lock-outside snapshot is ever
            // written back as a whole table (ED-13).
            val updatedIndex = metadataIndexStore.updateProfileChains { chains ->
                val current = chains[profileId]
                val updated = transform(current)
                result = updated
                when {
                    updated == current -> chains
                    updated == null -> chains - profileId
                    else -> chains + (profileId to updated)
                }
            }
            bindingsStateFlow.value = updatedIndex.profileChains
            result
        }
    }

    override suspend fun removeBinding(profileId: String) {
        updateBinding(profileId) { null }
    }

    override suspend fun getAllBindings(): List<ProfileBinding> =
        withContext(Dispatchers.IO) { currentBindings().values.toList() }

    override fun getAllBindingsFlow(): Flow<List<ProfileBinding>> =
        bindingsStateFlow.asStateFlow()
            .onStart { withContext(Dispatchers.IO) { currentBindings() } }
            .map { bindings -> bindings.values.toList() }

    override suspend fun getProfilesUsingOverride(overrideId: String): List<String> =
        withContext(Dispatchers.IO) {
            currentBindings().values
                .filter { binding -> isOverrideApplied(binding, overrideId) }
                .map { it.profileId }
        }

    override suspend fun isOverrideInUse(overrideId: String): Boolean =
        withContext(Dispatchers.IO) {
            currentBindings().values.any { binding -> isOverrideApplied(binding, overrideId) }
        }

    override suspend fun getOverrideUsageCount(overrideId: String): Int =
        withContext(Dispatchers.IO) {
            currentBindings().values.count { binding -> isOverrideApplied(binding, overrideId) }
        }

    override suspend fun addOverride(profileId: String, overrideId: String, index: Int?) {
        updateBinding(profileId) { existing ->
            existing?.addOverride(overrideId, index)
                ?: ProfileBinding.withOverride(profileId, overrideId)
        }
    }

    override suspend fun removeOverride(profileId: String, overrideId: String) {
        updateBinding(profileId) { existing -> existing?.removeOverride(overrideId) }
    }

    override suspend fun removeOverrideFromAllBindings(overrideId: String) =
        withContext(Dispatchers.IO) {
            initJob.join()
            mutationMutex.withLock {
                syncFromMetadataLocked()
                checkLoadSucceeded()
                val updatedIndex = metadataIndexStore.removeOverrideFromAllBindings(overrideId)
                bindingsStateFlow.value = updatedIndex.profileChains
            }
        }

    override suspend fun clearOverrides(profileId: String) {
        updateBinding(profileId) { existing -> existing?.clearOverrides() }
    }

    suspend fun clearAll() =
        withContext(Dispatchers.IO) {
            initJob.join()
            mutationMutex.withLock {
                syncFromMetadataLocked()
                checkLoadSucceeded()
                val updatedIndex = metadataIndexStore.updateProfileChains { emptyMap() }
                bindingsStateFlow.value = updatedIndex.profileChains
            }
        }

    override suspend fun refreshFromMetadata(chains: Map<String, ProfileBinding>) =
        withContext(Dispatchers.IO) {
            initJob.join()
            mutationMutex.withLock {
                // ED-13: the passed snapshot may already be stale if another
                // writer landed after it was taken; re-read the latest index
                // so the flow can never regress behind the persisted state.
                syncFromMetadataLocked(fallback = chains)
            }
        }

    /**
     * C-05: backup restore replaced `overrides/` on disk. Drop the
     * metadata cache and this store's table, then reload both from the
     * restored files so neither reads nor the next write can resurrect
     * the pre-restore bindings. Safe to call repeatedly.
     */
    override suspend fun invalidateCache() =
        withContext(Dispatchers.IO) {
            initJob.join()
            mutationMutex.withLock {
                metadataIndexStore.invalidateCache()
                loadFailed = false
                bindingsStateFlow.value = loadBindings()
            }
        }

    /**
     * Latest bindings, waiting for the initial load and picking up an
     * externally replaced metadata.yaml (C-05/C-07). Serialized with
     * mutations so the flow never regresses behind a concurrent write.
     */
    private suspend fun currentBindings(): Map<String, ProfileBinding> {
        initJob.join()
        return mutationMutex.withLock {
            syncFromMetadataLocked()
            bindingsStateFlow.value
        }
    }

    /**
     * Re-read the index (its stamp check detects an external replace)
     * and align the flow + load-failure flag with what is on disk now.
     * Caller must hold [mutationMutex]. On read failure the current
     * table is kept (or [fallback] adopted) and writes stay refused.
     */
    private suspend fun syncFromMetadataLocked(
        fallback: Map<String, ProfileBinding>? = null,
    ) {
        val chains = runCatching { metadataIndexStore.getIndex().profileChains }
            .getOrElse { error ->
                loadFailed = true
                Timber.e(error, "Failed to reload bindings from metadata.yaml; binding writes are refused")
                if (fallback != null) bindingsStateFlow.value = fallback
                return
            }
        // A repaired/restored file clears a previous load failure; a
        // newly corrupt one sets it. Either way it reflects disk now.
        loadFailed = metadataIndexStore.isIndexLoadFailed()
        if (chains != bindingsStateFlow.value) {
            bindingsStateFlow.value = chains
        }
    }

    suspend fun setOverrides(profileId: String, overrideIds: List<String>) {
        updateBinding(profileId) { existing ->
            existing?.setOverrides(overrideIds)
                ?: ProfileBinding.withOverrides(profileId, overrideIds)
        }
    }

    suspend fun moveOverride(profileId: String, fromIndex: Int, toIndex: Int) {
        updateBinding(profileId) { existing -> existing?.moveOverride(fromIndex, toIndex) }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun loadBindings(): Map<String, ProfileBinding> =
        try {
            val chains = metadataIndexStore.getIndex().profileChains
            if (metadataIndexStore.isIndexLoadFailed()) {
                // ED-13: metadata.yaml is corrupt (original backed up by
                // MetadataIndexStore). The recovered chains are unknown, so
                // mark the failure: reads degrade, writes refuse instead of
                // persisting this empty view over the original bindings.
                loadFailed = true
                Timber.e("Override metadata index failed to load; binding writes are refused")
            } else {
                loadFailed = false
            }
            chains
        } catch (error: Exception) {
            loadFailed = true
            Timber.e(error, "Failed to load bindings from metadata.yaml; binding writes are refused")
            emptyMap()
        }

    private fun checkLoadSucceeded() {
        check(!loadFailed && !metadataIndexStore.isIndexLoadFailed()) {
            "绑定数据加载失败（metadata.yaml 损坏，原文件已备份），拒绝写入以免清空已有绑定"
        }
    }

    private fun isOverrideApplied(binding: ProfileBinding, overrideId: String): Boolean =
        binding.overrideIds.contains(overrideId)
}
