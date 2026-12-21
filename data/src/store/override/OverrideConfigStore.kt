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
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.contract.OverrideMetadataRebuildResult
import com.suanran.dreambox.data.model.BuiltInOverrideCatalog
import com.suanran.dreambox.data.model.BuiltInOverrideDefinition
import com.suanran.dreambox.core.model.override.MetadataIndex
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.core.model.override.OverrideInternalConstants
import com.suanran.dreambox.core.model.override.OverrideMetadata
import com.suanran.dreambox.core.util.YamlCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File

class OverrideConfigStore(
    private val context: Context,
    private val metadataIndexStore: MetadataIndexStore,
    private val bindingProvider: ProfileBindingProvider,
) : OverrideConfigRepository {
    companion object {
        const val INTERNAL_RUNTIME_PREFIX = "__runtime__"

        /** ED-05: module aggregate override, owned by ModuleOverrideBridge (feature/settings). */
        const val MODULE_AGGREGATE_ID = "dreambox-modules"

        /** Quick-rules override, owned by QuickRulesStore; user-visible by design (ED-06). */
        const val QUICK_RULES_ID = "dreambox-quick-rules"

        /**
         * Fixed ids that are legitimately re-saved in place by their owning
         * sync path; exempt from the ED-21 id-collision rejection in [save].
         */
        private val FIXED_IDS = setOf(
            MODULE_AGGREGATE_ID,
            QUICK_RULES_ID,
            OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID,
        )

        fun isInternalRuntimeConfig(id: String): Boolean = id.startsWith(INTERNAL_RUNTIME_PREFIX)
    }
    private val configsDir: File get() = metadataIndexStore.getConfigsDirectory()
    private val configExtensions = setOf("yaml", "yml", "js")
    private val cleanupExtensions = configExtensions
    private val configsFlow = MutableStateFlow<List<OverrideConfig>>(emptyList())
    private val builtInFiles = BuiltInOverrideFileStore(context)

    /**
     * C-06/C-08: serializes every file+index+flow mutation (save, delete,
     * saveConfigContent, reorder, external reload) so concurrent writers
     * cannot interleave file writes with index updates or overwrite each
     * other's flow snapshot from a stale base. Lock order: this mutex,
     * then ProfileBindingStore's, then MetadataIndexStore's — never the
     * reverse (no binding/metadata path calls back into this store).
     */
    private val mutationMutex = Mutex()

    private fun updateConfigsFlowSnapshot(
        metadataIndex: MetadataIndex,
        userConfigsById: Map<String, OverrideConfig>,
    ) {
        configsFlow.value =
            metadataIndex.sortedUserMetadata().mapNotNull { metadata ->
                if (isInternalRuntimeConfig(metadata.id) ||
                    BuiltInOverrideCatalog.isBuiltIn(metadata.id)
                ) return@mapNotNull null
                // C-08: a config added concurrently / by an external
                // restore is missing from the caller's snapshot map;
                // load it instead of silently dropping it from the flow.
                userConfigsById[metadata.id] ?: loadConfigContent(metadata)
            }
    }

    suspend fun getAll(): List<OverrideConfig> =
        withContext(Dispatchers.IO) { loadUserConfigs() }

    fun getAllFlow(): Flow<List<OverrideConfig>> =
        configsFlow.asStateFlow().onStart {
            // C-08: trigger a load on collection; previously this flow
            // stayed empty until the first write.
            withContext(Dispatchers.IO) { loadUserConfigs() }
        }

    /**
     * C-05: backup restore replaced `overrides/` on disk. Drop the
     * metadata + binding caches and reload the config list from the
     * restored files, so reads, flows and the next write all start from
     * the restored state instead of overwriting it with the old cache.
     * Single entry point covering all three caches; safe to repeat.
     */
    suspend fun reloadFromDiskAfterExternalChange() =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                metadataIndexStore.invalidateCache()
                bindingProvider.invalidateCache()
                loadUserConfigsLocked()
            }
        }

    /** A-28：见 [MetadataIndexStore.hasCorruptIndex]。 */
    override suspend fun isOverrideMetadataCorrupt(): Boolean =
        withContext(Dispatchers.IO) { metadataIndexStore.hasCorruptIndex() }

    /**
     * A-28：一键重建损坏索引（备份/抢救细节见
     * [MetadataIndexStore.rebuildCorruptIndex]）。与其它写路径共用
     * mutationMutex 串行化；成功后刷新绑定缓存与配置列表 flow，
     * 否则 UI 还拿着损坏时的空/恢复快照。
     */
    override suspend fun rebuildOverrideMetadataIndex(): OverrideMetadataRebuildResult =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock {
                val result = metadataIndexStore.rebuildCorruptIndex()
                if (result.success) {
                    runCatching {
                        bindingProvider.refreshFromMetadata(
                            metadataIndexStore.getIndex().profileChains,
                        )
                    }.onFailure {
                        Timber.w(it, "Failed to refresh bindings after metadata rebuild")
                    }
                    loadUserConfigsLocked()
                }
                result
            }
        }

    override suspend fun getById(id: String): OverrideConfig? =
        withContext(Dispatchers.IO) {
            if (BuiltInOverrideCatalog.isBuiltIn(id)) {
                return@withContext loadBuiltInConfig(id)
            }
            val metadata = metadataIndexStore.getIndex().getById(id) ?: return@withContext null
            loadConfigContent(metadata)
        }

    override suspend fun getUserConfigs(): List<OverrideConfig> =
        withContext(Dispatchers.IO) {
            loadUserConfigs().filter(::isUserOwnedConfig)
        }

    override suspend fun getBuiltInConfigs(): List<OverrideConfig> =
        withContext(Dispatchers.IO) {
            BuiltInOverrideCatalog.all.mapNotNull { def -> loadBuiltInConfig(def.id) }
        }

    override fun getUserConfigsFlow(): Flow<List<OverrideConfig>> =
        configsFlow.asStateFlow().map { configs ->
            configs.filter(::isUserOwnedConfig)
        }.onStart {
            // C-08/C-05: reload on every collection, not only when the
            // flow is empty — a non-empty stale list (e.g. from before a
            // backup restore) previously never refreshed.
            withContext(Dispatchers.IO) { loadUserConfigs() }
        }

    override suspend fun save(config: OverrideConfig) =
        withContext(Dispatchers.IO) { mutationMutex.withLock { saveLocked(config) } }

    private suspend fun saveLocked(config: OverrideConfig) =
        withContext(Dispatchers.IO) {
            if (BuiltInOverrideCatalog.isBuiltIn(config.id)) {
                // ED-04: built-ins are immutable APK templates; customization
                // goes through duplicate(), which copies to a user-owned id.
                Timber.w("Refusing to save over built-in override %s; use duplicate()", config.id)
                return@withContext
            }
            // ED-05 note: MODULE_AGGREGATE_ID is intentionally NOT rejected
            // here — ModuleOverrideBridge.syncEnabled() persists the
            // aggregate through save() (and delete() when all modules are
            // off). User-facing protection is isUserOwnedConfig() hiding it
            // plus the saveConfigContent() rejection below.
            val existingMetadata = metadataIndexStore.getIndex().getById(config.id)
            // C-06/ED-13: refuse before touching the file when the index
            // is corrupt; writing content first and failing on the index
            // update would leave file and index diverged.
            check(!metadataIndexStore.isIndexLoadFailed()) {
                "metadata.yaml 损坏（原文件已备份），拒绝保存覆写以免文件与索引不一致"
            }
            if (existingMetadata != null && config.id !in FIXED_IDS &&
                isIdCollision(existingMetadata, config)
            ) {
                // ED-21: generateId() can collide (same ms + same random).
                // Never silently overwrite a different override; the caller
                // still holds the colliding id, so regenerating here would
                // point it at the other config — reject instead and let the
                // create/import path surface the failure and retry.
                throw IllegalStateException(
                    "Override id ${config.id} already exists for a different config; refusing to overwrite"
                )
            }
            configsDir.mkdirs()
            val targetFile = resolveConfigFile(config.id, config.contentType)
            // ED-14: write the new content (atomically) before touching the
            // index or cleaning stale extensions, and roll the file back if
            // the index update fails, so file and index never diverge.
            val targetExisted = targetFile.exists()
            val previousContent = targetFile.takeIf(File::exists)
                ?.let { runCatching { it.readText() }.getOrNull() }
            targetFile.writeTextAtomically(config.content)
            val updatedIndex = try {
                metadataIndexStore.updateConfigs { existingConfigs ->
                    val existing = existingConfigs[config.id]
                    val metadata = OverrideMetadata(
                        id = config.id,
                        name = config.name,
                        description = config.description,
                        contentType = config.contentType,
                        createdAt = config.createdAt,
                        updatedAt = config.updatedAt,
                        sortOrder = existing?.sortOrder ?: MetadataIndex(existingConfigs).nextUserSortOrder(),
                    )
                    existingConfigs + (config.id to metadata)
                }
            } catch (error: Exception) {
                runCatching {
                    when {
                        previousContent != null -> targetFile.writeTextAtomically(previousContent)
                        // Existed but unreadable: keep the new content rather
                        // than deleting the only copy; index still points here.
                        targetExisted -> Timber.w("Keeping new content for %s after index failure", config.id)
                        else -> targetFile.delete()
                    }
                }.onFailure { Timber.w(it, "Failed to roll back override file %s", config.id) }
                throw error
            }
            cleanupStaleConfigFiles(config.id, keepExtension = config.contentType.extension)
            val userConfigsById =
                configsFlow.value.associateBy(OverrideConfig::id).toMutableMap().apply {
                    put(config.id, config)
                }
            updateConfigsFlowSnapshot(updatedIndex, userConfigsById)
        }

    /**
     * ED-21: distinguish a legitimate in-place update from a generateId()
     * collision. Update paths copy the loaded config (createdAt preserved,
     * updatedAt bumped); create/import/duplicate build a fresh config whose
     * createdAt ≈ updatedAt. A fresh-looking config landing on an existing
     * id whose metadata/content differ is a different override.
     */
    private fun isIdCollision(existing: OverrideMetadata, config: OverrideConfig): Boolean {
        if (existing.createdAt != config.createdAt) return true
        val looksNewlyCreated = config.updatedAt - config.createdAt in 0..1
        if (!looksNewlyCreated) return false
        if (existing.name != config.name ||
            existing.contentType != config.contentType ||
            existing.updatedAt != config.updatedAt
        ) return true
        val onDisk = findConfigFile(existing)?.let { runCatching { it.readText() }.getOrNull() }
        return onDisk != null && onDisk != config.content
    }

    override suspend fun delete(id: String): Boolean =
        withContext(Dispatchers.IO) { mutationMutex.withLock { deleteLocked(id) } }

    private suspend fun deleteLocked(id: String): Boolean =
        withContext(Dispatchers.IO) {
            // Built-ins cannot be deleted from the store (UI also hides the action).
            if (BuiltInOverrideCatalog.isBuiltIn(id)) {
                return@withContext false
            }
            // 删除会拼 <id>.<ext>(.bak) 路径，非法 id 直接拒绝，
            // 防路径穿越误删 configs 目录外文件。
            if (!OverrideMetadata.isSafeId(id)) {
                Timber.w("Refusing to delete override with unsafe id")
                return@withContext false
            }
            // ED-05 note: MODULE_AGGREGATE_ID is intentionally deletable here
            // — ModuleOverrideBridge.syncEnabled(emptyList()) removes the
            // aggregate through delete(). It is hidden from the user list by
            // isUserOwnedConfig(), so the UI cannot trigger this.
            // ED-14: check the index before touching any file. Previously the
            // files were deleted first and an unknown id still lost its file
            // while reporting failure.
            val currentIndex = metadataIndexStore.getIndex()
            if (currentIndex.getById(id) == null) {
                loadUserConfigsLocked()
                return@withContext false
            }
            // Remove index entry + profile bindings in one atomic index
            // write first; if that fails (e.g. corrupt metadata, ED-13)
            // nothing on disk has changed and the config stays usable.
            val updatedIndex = runCatching { metadataIndexStore.removeConfigWithBindings(id) }
                .getOrElse { error ->
                    Timber.w(error, "Refusing to delete override %s: index update failed", id)
                    return@withContext false
                }
            // Index is already committed; a refresh failure must not
            // strand the files or report the delete as failed.
            runCatching { bindingProvider.refreshFromMetadata(updatedIndex.profileChains) }
                .onFailure { Timber.w(it, "Failed to refresh bindings after deleting %s", id) }
            // Files last: a leftover orphan file is inert (recovery only
            // resurrects when the whole index is empty), whereas a dangling
            // index/binding entry would keep pointing at a missing file.
            cleanupStaleConfigFiles(id)
            cleanupExtensions.forEach { extension ->
                runCatching { configsDir.resolve("$id.$extension.bak").delete() }
            }
            val userConfigsById =
                configsFlow.value.associateBy(OverrideConfig::id).toMutableMap().apply {
                    remove(id)
                }
            updateConfigsFlowSnapshot(updatedIndex, userConfigsById)
            true
        }

    override suspend fun duplicate(id: String): OverrideConfig? =
        withContext(Dispatchers.IO) {
            // ED-05: the module aggregate is regenerated by sync; a copy
            // would be a stale snapshot masquerading as a user override.
            if (id == MODULE_AGGREGATE_ID) {
                Timber.w("Refusing to duplicate module aggregate override")
                return@withContext null
            }
            // ED-04: getById() resolves built-ins, and duplicateAsUser()
            // mints a fresh cfg-… id, so copying a built-in yields a normal
            // user-owned config that save()/saveConfigContent() accept and
            // the built-in asset sync never touches.
            val original = getById(id) ?: return@withContext null
            // ED-21: regenerate until the new id is unused instead of
            // letting save() collide with an existing override.
            val existingIds = metadataIndexStore.getIndex().configs.keys
            var newMetadata = original.toMetadata().duplicateAsUser()
            var attempts = 0
            while (newMetadata.id in existingIds && attempts < 16) {
                newMetadata = original.toMetadata().duplicateAsUser()
                attempts++
            }
            if (newMetadata.id in existingIds) return@withContext null
            val duplicated =
                original.copy(
                    id = newMetadata.id,
                    name = newMetadata.name,
                    createdAt = newMetadata.createdAt,
                    updatedAt = newMetadata.updatedAt,
                )
            runCatching { save(duplicated) }
                .onFailure { error -> Timber.w(error, "Failed to duplicate override %s", id) }
                .getOrNull()
                ?.let { duplicated }
        }

    suspend fun exists(id: String): Boolean =
        withContext(Dispatchers.IO) {
            if (BuiltInOverrideCatalog.isBuiltIn(id)) {
                return@withContext loadBuiltInConfig(id) != null
            }
            metadataIndexStore.canRecoverConfig(id)
        }

    override suspend fun loadCustomRoutingContent(): String? =
        withContext(Dispatchers.IO) {
            val file = metadataIndexStore.findConfigFile(OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID) ?: resolveConfigFile(OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID, OverrideContentType.Yaml)
            if (!file.exists()) return@withContext null
            file.readText().takeIf(String::isNotBlank)
        }

    override suspend fun saveCustomRoutingContent(content: String) =
        withContext(Dispatchers.IO) {
            if (content.isBlank()) {
                delete(OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID)
                return@withContext
            }

            val existing = getById(OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID)
            save(
                OverrideConfig(
                    id = OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID,
                    name = OverrideInternalConstants.CUSTOM_ROUTING_FILE_NAME,
                    description = null,
                    contentType = OverrideContentType.Yaml,
                    content = content,
                    createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }

    override fun getConfigContent(id: String): String? {
        if (BuiltInOverrideCatalog.isBuiltIn(id)) {
            return materializeBuiltInFile(id)?.let { file ->
                runCatching { file.readText() }.getOrNull()
            }
        }
        // C-08: load the index synchronously instead of depending on a
        // prior suspend read having populated the cache; a real config
        // previously read as null on cold start.
        val metadata = runCatching { metadataIndexStore.getIndexSync() }
            .getOrNull()?.getById(id) ?: return null
        val file = findConfigFile(metadata) ?: return null
        return runCatching { file.readText() }.getOrNull()
    }

    override suspend fun saveConfigContent(id: String, content: String): Boolean =
        withContext(Dispatchers.IO) { mutationMutex.withLock { saveConfigContentLocked(id, content) } }

    private suspend fun saveConfigContentLocked(id: String, content: String): Boolean = withContext(Dispatchers.IO) {
        // ED-04/ED-05: editor saves must never land on a built-in template
        // (asset sync would revert it) or on the module aggregate (the next
        // module sync would overwrite it). ModuleOverrideBridge writes via
        // save(), not here, so this rejection cannot block normal sync.
        if (BuiltInOverrideCatalog.isBuiltIn(id) || id == MODULE_AGGREGATE_ID) {
            Timber.w("Refusing editor save for read-only override %s", id)
            return@withContext false
        }
        if (!OverrideMetadata.isSafeId(id)) {
            Timber.w("Refusing editor save for unsafe override id")
            return@withContext false
        }
        val metadataIndex = metadataIndexStore.getIndex()
        if (metadataIndexStore.isIndexLoadFailed()) {
            Timber.w("Refusing to save override %s: metadata index is corrupt", id)
            return@withContext false
        }
        val metadata = metadataIndex.getById(id) ?: return@withContext false
        // ED-03 (last line of defence, any caller): never persist blank or
        // unparseable YAML over a working override.
        val valid = when (metadata.contentType) {
            OverrideContentType.Yaml ->
                content.isNotBlank() &&
                runCatching { YamlCodec.loadValue(content) is Map<*, *> }.getOrDefault(false)
            OverrideContentType.JavaScript -> content.isNotBlank()
        }
        if (!valid) {
            Timber.w("Refusing to save invalid override content for %s", id)
            return@withContext false
        }
        val file = findConfigFile(metadata) ?: resolveConfigFile(id, metadata.contentType)
        // Keep the previous content as `<id>.<ext>.bak` before overwriting.
        // The .bak suffix is not a known config extension, so metadata
        // recovery / findConfigFile never pick the backup up as a config.
        val backupFile = file.parentFile?.resolve(file.name + ".bak")
        val fileExisted = file.exists()
        if (fileExisted) {
            val backedUp = backupFile != null &&
                runCatching { backupFile.writeTextAtomically(file.readText()) }.isSuccess
            if (!backedUp) {
                Timber.w("Refusing to overwrite override %s: backup failed", id)
                return@withContext false
            }
        }
        runCatching {
            file.parentFile?.mkdirs()
            // ED-14: atomic replace; the .bak above remains the recovery copy.
            file.writeTextAtomically(content)
            val updatedIndex = metadataIndexStore.updateConfigs { existingConfigs ->
                val existing = existingConfigs[id] ?: return@updateConfigs existingConfigs
                existingConfigs + (id to existing.copy(updatedAt = System.currentTimeMillis()))
            }
            // ED-14: entry deleted concurrently — the index update was a
            // no-op, so report failure and let onFailure restore the file
            // instead of claiming success with diverged state.
            check(updatedIndex.getById(id) != null) { "Override $id disappeared during save" }
            val now = updatedIndex.getById(id)?.updatedAt ?: metadata.updatedAt
            val updatedConfig = OverrideConfig(id = metadata.id, name = metadata.name, description = metadata.description, contentType = metadata.contentType, content = content, createdAt = metadata.createdAt, updatedAt = now)
            val userConfigsById = configsFlow.value.associateBy(OverrideConfig::id).toMutableMap().apply { put(id, updatedConfig) }
            updateConfigsFlowSnapshot(updatedIndex, userConfigsById)
            true
        }.onFailure { error ->
            // Restore the previous content so a failed save never replaces a
            // working override; the .bak copy is kept either way. If the
            // file did not exist before, remove the newly written one so a
            // reported failure leaves no content behind (ED-14).
            Timber.w(error, "Failed to save override %s, restoring backup", id)
            if (backupFile != null && backupFile.exists()) {
                runCatching { file.writeTextAtomically(backupFile.readText()) }
            } else if (!fileExisted) {
                runCatching { file.delete() }
            }
        }.isSuccess
    }

    fun getConfigFilePath(id: String): File? {
        if (BuiltInOverrideCatalog.isBuiltIn(id)) {
            return materializeBuiltInFile(id)
        }
        // Ensure the index is loaded (also runs orphan recovery) before
        // resolving; the file fallback preserves resolution for a bound
        // id whose metadata entry is missing but whose file exists.
        val metadata = runCatching { metadataIndexStore.getIndexSync() }
            .getOrNull()?.getById(id)
        return if (metadata != null) findConfigFile(metadata)
        else metadataIndexStore.findConfigFile(id)
    }

    fun getConfigsDirectory(): File = configsDir

    override suspend fun reorderUserConfigs(orderedIds: List<String>) =
        withContext(Dispatchers.IO) {
            mutationMutex.withLock { reorderUserConfigsLocked(orderedIds) }
        }

    private suspend fun reorderUserConfigsLocked(orderedIds: List<String>) {
        if (orderedIds.isEmpty()) return
        // C-08: compute the new order from the latest configs inside the
        // index lock. The previous form snapshotted the index, then
        // wrote the whole table back, resurrecting configs deleted (or
        // dropping configs added) in between.
        val updatedIndex = metadataIndexStore.updateConfigs { existingConfigs ->
            val sortedUserMetadata = MetadataIndex(existingConfigs).sortedUserMetadata()
            if (sortedUserMetadata.isEmpty()) return@updateConfigs existingConfigs
            val userMetadataById = sortedUserMetadata.associateBy(OverrideMetadata::id)
            val reorderedIds = orderedIds.distinct().filter(userMetadataById::containsKey)
            if (reorderedIds.isEmpty()) return@updateConfigs existingConfigs
            val remainingIds = sortedUserMetadata.map(OverrideMetadata::id)
                .filterNot(reorderedIds::contains)
            val finalOrder = reorderedIds + remainingIds
            var hasChanges = false
            val updatedConfigs = existingConfigs.toMutableMap()
            finalOrder.forEachIndexed { index, id ->
                val metadata = userMetadataById[id] ?: return@forEachIndexed
                val newSortOrder = index.toLong() + 1L
                if (metadata.sortOrder != newSortOrder) {
                    // Key by map key, not metadata.id, in case they differ.
                    val key = existingConfigs.entries
                        .firstOrNull { it.value.id == id }?.key ?: id
                    updatedConfigs[key] = metadata.copy(sortOrder = newSortOrder)
                    hasChanges = true
                }
            }
            if (hasChanges) updatedConfigs else existingConfigs
        }
        val userConfigsById = configsFlow.value.associateBy(OverrideConfig::id)
        updateConfigsFlowSnapshot(updatedIndex, userConfigsById)
    }

    /**
     * Reload the config list from disk and publish it to [configsFlow].
     * Serialized with mutations so a slow reload cannot overwrite a
     * concurrent save's fresher snapshot (C-08).
     */
    private suspend fun loadUserConfigs(): List<OverrideConfig> =
        mutationMutex.withLock { loadUserConfigsLocked() }

    /** Caller must hold [mutationMutex]. */
    private suspend fun loadUserConfigsLocked(): List<OverrideConfig> {
        val loaded = if (!configsDir.exists()) {
            emptyList()
        } else {
            metadataIndexStore.getIndex().sortedUserMetadata().mapNotNull { metadata ->
                if (isInternalRuntimeConfig(metadata.id) || BuiltInOverrideCatalog.isBuiltIn(metadata.id)) return@mapNotNull null
                loadConfigContent(metadata)
            }
        }
        configsFlow.value = loaded
        return loaded
    }

    private fun isUserOwnedConfig(config: OverrideConfig): Boolean =
        config.id != OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID &&
                // ED-05: hide the module aggregate from the user list so it
                // cannot be edited/deleted/applied there; the next module
                // sync would overwrite manual edits anyway. Quick rules
                // (dreambox-quick-rules) stay visible by design (ED-06).
                config.id != MODULE_AGGREGATE_ID &&
                !BuiltInOverrideCatalog.isBuiltIn(config.id) &&
                !isInternalRuntimeConfig(config.id)

    private fun loadBuiltInConfig(id: String): OverrideConfig? {
        val def = BuiltInOverrideCatalog.find(id) ?: return null
        val file = materializeBuiltInFile(def)
        val content =
            file?.let { runCatching { it.readText() }.getOrNull() }
                ?: readBuiltInAsset(def)
                ?: return null
        val now = System.currentTimeMillis()
        return OverrideConfig(
            id = def.id,
            name = def.name,
            description = def.description,
            contentType = def.contentType,
            content = content,
            createdAt = now,
            updatedAt = file?.lastModified()?.takeIf { it > 0L } ?: now,
        )
    }

    private fun readBuiltInAsset(def: BuiltInOverrideDefinition): String? = runCatching {
        context.assets.open(def.assetPath).bufferedReader().use { it.readText() }
    }
        .onFailure { error ->
            Timber.w(error, "Failed to read built-in override asset: %s", def.assetPath)
        }
        .getOrNull()

    private fun materializeBuiltInFile(id: String): File? = builtInFiles.sync(id)

    private fun materializeBuiltInFile(def: BuiltInOverrideDefinition): File? = builtInFiles.sync(def.id)

    private fun loadConfigContent(metadata: OverrideMetadata): OverrideConfig? {
        val file = findConfigFile(metadata) ?: return null
        val content = runCatching { file.readText() }.getOrNull() ?: return null
        return OverrideConfig(
            id = metadata.id,
            name = metadata.name,
            description = metadata.description,
            contentType = metadata.contentType,
            content = content,
            createdAt = metadata.createdAt,
            updatedAt = metadata.updatedAt,
        )
    }

    private fun resolveConfigFile(id: String, contentType: OverrideContentType): File {
        // 路径穿越防线：非法 id 拒绝拼路径。正常 id（cfg-…/固定 id）
        // 恒过 isSafeId；OverrideConfig 构造期也已校验，这里是落盘前
        // 最后一道（metadata 里混入的坏 id 同样拦下）。
        require(OverrideMetadata.isSafeId(id)) { "Invalid override id" }
        return configsDir.resolve("$id.${contentType.extension}")
    }

    private fun findConfigFile(metadata: OverrideMetadata): File? = metadataIndexStore.findConfigFile(metadata.id, metadata.contentType)

    private fun cleanupStaleConfigFiles(id: String, keepExtension: String? = null) {
        // 删除路径同样先查 isSafeId：坏 id 拼出的路径可能指到目录外，
        // 宁可留孤儿文件也不误删。
        if (!OverrideMetadata.isSafeId(id)) {
            Timber.w("Refusing to clean override files for unsafe id")
            return
        }
        cleanupExtensions.forEach { extension ->
            if (keepExtension != null && extension == keepExtension) return@forEach
            runCatching { configsDir.resolve("$id.$extension").delete() }
        }
    }

    private fun OverrideConfig.toMetadata(): OverrideMetadata =
        OverrideMetadata(
            id = id,
            name = name,
            description = description,
            contentType = contentType,
            createdAt = createdAt,
            updatedAt = updatedAt,
        )
}
