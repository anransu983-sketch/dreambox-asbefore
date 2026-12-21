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

package com.suanran.dreambox.feature.override.presentation.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.ProfileBindingReader
import com.suanran.dreambox.core.contract.ProfileStoreReader
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.feature.override.domain.OverrideCrudUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class OverrideConfigViewModel(
    private val bindingReader: ProfileBindingReader,
    private val profileStore: ProfileStoreReader,
    private val overrideCrud: OverrideCrudUseCase,
) : ViewModel() {
    companion object {
        private const val TAG = "OverrideConfigViewModel"

        // ED-05 (defence in depth): the module aggregate override is managed by
        // ModuleOverrideBridge and must never surface as an editable user or
        // built-in config, even if the store leaks it into either list.
        private const val AGGREGATE_OVERRIDE_ID = "dreambox-modules"
    }

    private val _userConfigs = MutableStateFlow<List<OverrideConfig>>(emptyList())
    val userConfigs: StateFlow<List<OverrideConfig>> = _userConfigs.asStateFlow()

    private val _builtInConfigs = MutableStateFlow<List<OverrideConfig>>(emptyList())
    val builtInConfigs: StateFlow<List<OverrideConfig>> = _builtInConfigs.asStateFlow()

    /** Backed by [_userConfigs]; used for internal lookups (e.g. usage counts). */
    private val configs: List<OverrideConfig> get() = _userConfigs.value

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _usageCountMap = MutableStateFlow<Map<String, Int>>(emptyMap())
    val usageCountMap: StateFlow<Map<String, Int>> = _usageCountMap.asStateFlow()

    private val _pendingRevealConfigId = MutableStateFlow<String?>(null)
    val pendingRevealConfigId: StateFlow<String?> = _pendingRevealConfigId.asStateFlow()

    // ED-16: a new refresh cancels the previous one so a slow stale load can
    // never overwrite a newer snapshot (e.g. resurrecting a deleted config).
    private var refreshJob: Job? = null
    private var refreshGeneration = 0

    init {
        refresh()
        viewModelScope.launch {
            bindingReader.getAllBindingsFlow().collectLatest { loadUsageCounts() }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    fun refresh() {
        refreshJob?.cancel()
        val generation = ++refreshGeneration
        refreshJob =
            viewModelScope.launch {
                _isLoading.value = true
                try {
                    val (builtIns, users) = withContext(Dispatchers.IO) { overrideCrud.loadConfigs() }
                    if (generation != refreshGeneration) return@launch
                    _builtInConfigs.value =
                        builtIns.filterNot { it.id == AGGREGATE_OVERRIDE_ID }.distinctBy { it.id }
                    _userConfigs.value =
                        users.filterNot { it.id == AGGREGATE_OVERRIDE_ID }.distinctBy { it.id }
                    loadUsageCounts()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) { // fault barrier: top-level ViewModel load handler, log and reset loading
                    Timber.tag(TAG).e(error, "Failed to load overrides")
                } finally {
                    if (generation == refreshGeneration) {
                        _isLoading.value = false
                    }
                }
            }
    }

    suspend fun getConfigContent(configId: String): String? = withContext(Dispatchers.IO) { overrideCrud.getConfigContent(configId) }

    /**
     * ED-12: reload everything an editor session needs from its configId
     * alone (metadata + stored content), for restoring the session after
     * the in-process editor store was lost. Null when the config no longer
     * exists or its content cannot be read.
     */
    suspend fun loadConfigForEdit(configId: String): Pair<OverrideConfig, String>? =
        withContext(Dispatchers.IO) {
            val config = overrideCrud.getConfigById(configId) ?: return@withContext null
            val content = overrideCrud.getConfigContent(configId) ?: return@withContext null
            config to content
        }

    suspend fun saveConfigContent(configId: String, content: String): Boolean {
        val saved = withContext(Dispatchers.IO) { overrideCrud.saveConfigContent(configId, content) }
        if (saved) refresh()
        return saved
    }

    // ED-16: mutations are suspend + Result so the UI only reports success
    // (and only closes its dialog) after the write actually finished, and can
    // toast a fixed failure message instead of failing silently in a log.
    @Suppress("TooGenericExceptionCaught")
    suspend fun createConfig(
        name: String,
        description: String? = null,
        contentType: OverrideContentType,
    ): Result<OverrideConfig> =
        try {
            val config =
                withContext(Dispatchers.IO) { overrideCrud.createConfig(name, description, contentType) }
            _pendingRevealConfigId.value = config.id
            refresh()
            Result.success(config)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to create override")
            Result.failure(error)
        }

    @Suppress("TooGenericExceptionCaught")
    suspend fun deleteConfig(id: String): Result<Unit> =
        try {
            val deleted = withContext(Dispatchers.IO) { overrideCrud.deleteConfig(id) }
            check(deleted) { "Override $id was not deleted" }
            refresh()
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to delete override")
            Result.failure(error)
        }

    /**
     * ED-04: built-ins are immutable templates, so "editing" one goes through
     * duplication. Returns the user-owned copy so the UI can open it in the
     * editor, or a failure the UI can surface.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun duplicateConfig(id: String): Result<OverrideConfig> =
        try {
            val duplicated =
                withContext(Dispatchers.IO) { overrideCrud.duplicateConfig(id) }
                    ?: error("Override $id could not be duplicated")
            _pendingRevealConfigId.value = duplicated.id
            refresh()
            Result.success(duplicated)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to duplicate override")
            Result.failure(error)
        }

    /**
     * ED-15: [fromIndex]/[toIndex] are indices into [userConfigs] (the UI
     * already subtracted the tab-bar item). The use case persists the new
     * sortOrder and syncs every profile binding chain to the same order,
     * reapplying the active profile, so dragging really changes the
     * runtime apply priority.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun reorderUserConfigs(fromIndex: Int, toIndex: Int): Result<Unit> {
        val currentConfigs = _userConfigs.value
        if (fromIndex !in currentConfigs.indices || toIndex !in currentConfigs.indices) {
            return Result.failure(
                IndexOutOfBoundsException("Reorder $fromIndex -> $toIndex for ${currentConfigs.size} configs")
            )
        }
        if (fromIndex == toIndex) return Result.success(Unit)
        val reorderedConfigs =
            currentConfigs.toMutableList().also { configs ->
                val moving = configs.removeAt(fromIndex)
                configs.add(toIndex, moving)
            }
        _userConfigs.value = reorderedConfigs
        return try {
            withContext(Dispatchers.IO) {
                overrideCrud.reorderUserConfigs(reorderedConfigs.map(OverrideConfig::id))
            }
            Result.success(Unit)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to reorder overrides")
            refresh()
            Result.failure(error)
        }
    }

    /**
     * ED-16: validate + save complete before success is returned; previously
     * success was reported while the save ran unguarded in a fire-and-forget
     * launch. ED-07: the save runs on IO.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun importConfig(content: String, sourceName: String?): Result<OverrideConfig> =
        try {
            val config =
                withContext(Dispatchers.IO) {
                    overrideCrud.importConfig(content, sourceName).getOrThrow()
                }
            _pendingRevealConfigId.value = config.id
            refresh()
            Result.success(config)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to import override")
            Result.failure(error)
        }

    /** ED-07: network fetch + save run on IO, never on the caller's (main) thread. */
    @Suppress("TooGenericExceptionCaught")
    suspend fun importConfigFromUrl(rawUrl: String): Result<OverrideConfig> =
        try {
            val config =
                withContext(Dispatchers.IO) {
                    overrideCrud.importConfigFromUrl(rawUrl).getOrThrow()
                }
            _pendingRevealConfigId.value = config.id
            refresh()
            Result.success(config)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.tag(TAG).e(error, "Failed to import override from URL")
            Result.failure(error)
        }

    suspend fun isConfigInUse(id: String): Boolean = bindingReader.isOverrideInUse(id)

    data class OverrideApplySnapshot(
        val overrideId: String,
        val profiles: List<Profile>,
        val selectedProfileIds: Set<String>,
    )

    suspend fun loadApplySnapshot(overrideId: String): Result<OverrideApplySnapshot> =
        withContext(Dispatchers.IO) {
            runCatching {
                val snapshot = overrideCrud.loadApplySnapshot(overrideId)
                OverrideApplySnapshot(
                    overrideId = snapshot.overrideId,
                    profiles = snapshot.profiles,
                    selectedProfileIds = snapshot.selectedProfileIds,
                )
            }.onFailure { error ->
                Timber.tag(TAG).e(error, "Failed to load apply snapshot for %s", overrideId)
            }
        }

    /**
     * ED-17: [knownProfileIds] is the set of profiles that existed when the
     * apply sheet took its snapshot; profiles created since then must not be
     * treated as "unselected" and unbound. Null keeps the legacy behaviour.
     */
    suspend fun applyOverrideToProfiles(
        overrideId: String,
        selectedProfileIds: Set<String>,
        knownProfileIds: Set<String>? = null,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                overrideCrud.applyOverrideToProfiles(overrideId, selectedProfileIds, knownProfileIds)
                loadUsageCounts()
            }.onFailure { error ->
                Timber.tag(TAG).e(error, "Failed to apply override %s to profiles", overrideId)
            }
        }

    fun consumePendingRevealConfig(configId: String) {
        if (_pendingRevealConfigId.value == configId) {
            _pendingRevealConfigId.value = null
        }
    }

    private suspend fun loadUsageCounts() {
        val countMap = mutableMapOf<String, Int>()
        (configs + _builtInConfigs.value).forEach { config ->
            countMap[config.id] = bindingReader.getOverrideUsageCount(config.id)
        }
        _usageCountMap.value = countMap
    }
}
