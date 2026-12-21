/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License.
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
import com.suanran.dreambox.core.contract.OverrideMetadataRebuildResult
import com.suanran.dreambox.core.model.override.MetadataIndex
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.core.model.override.OverrideInternalConstants
import com.suanran.dreambox.core.model.override.OverrideMetadata
import com.suanran.dreambox.core.model.profile.ProfileBinding
import com.suanran.dreambox.core.util.YamlCodec
import timber.log.Timber
import java.io.File

/**
 * Single source of truth for `overrides/metadata.yaml`.
 *
 * Both [OverrideConfigStore] and [ProfileBindingStore] delegate all metadata
 * index reads and writes to this store, eliminating the dual-cache data race
 * that previously existed when both stores independently cached, sanitized,
 * and wrote the same YAML file.
 *
 * All operations are serialized via a monitor lock to guarantee atomic
 * read-modify-write semantics for both the suspend and the synchronous
 * entry points (C-04: the sync variant previously bypassed the mutex and
 * could interleave with a suspend writer / overwrite it with a stale
 * whole-index snapshot). The lock is only ever held for non-suspending
 * work (file IO + pure transforms), so a monitor is safe here.
 */
class MetadataIndexStore(context: Context) {
    private val overridesDir = File(context.filesDir, "overrides")
    private val metadataFile = File(overridesDir, "metadata.yaml")
    private val configsDir = File(overridesDir, "configs")
    private val indexLock = Any()
    @Volatile
    private var cachedIndex: MetadataIndex? = null

    /**
     * C-05: stamp of `metadata.yaml` when [cachedIndex] was loaded/saved.
     * A mismatch on the next access means the file was replaced externally
     * (backup restore swaps the whole `overrides/` directory) and the
     * cache must be dropped instead of being written back over the
     * restored index. Guarded by [indexLock].
     */
    private var cachedStamp: FileStamp? = null

    private data class FileStamp(val exists: Boolean, val length: Long, val lastModified: Long)

    private fun currentStamp(): FileStamp =
        if (metadataFile.isFile) {
            FileStamp(exists = true, length = metadataFile.length(), lastModified = metadataFile.lastModified())
        } else {
            FileStamp(exists = false, length = 0L, lastModified = 0L)
        }

    /**
     * ED-13: true when `metadata.yaml` existed but could not be decoded.
     * Reads then serve a best-effort recovered snapshot (configs rebuilt
     * from files; profile chains unknown), but every mutation is refused
     * so the empty/recovered view is never written back over the original
     * file — that used to silently wipe all profile bindings. The corrupt
     * original is preserved next to it as `metadata.yaml.corrupt.bak`.
     */
    @Volatile
    private var indexLoadFailed = false

    fun isIndexLoadFailed(): Boolean = indexLoadFailed

    /**
     * A-28：主动触发一次加载后报告索引是否损坏。isIndexLoadFailed 只
     * 反映「已经加载过且失败」，冷启动没人读过索引时恒 false，UI
     * 检测损坏必须走这里。
     */
    fun hasCorruptIndex(): Boolean = synchronized(indexLock) {
        loadIndex()
        indexLoadFailed
    }

    /**
     * A-28：一键重建损坏的 metadata 索引。
     * 1) 未损坏：不动任何文件，直接返回。
     * 2) 先把损坏原文件备份为带时间戳的 .bak（备份失败则中止，
     *    绝不无备份覆盖）。
     * 3) configs：先从损坏文件分段抢救（YAML 还能解析、只是某个
     *    字段不合 schema 时），再与 configs/ 目录文件恢复的结果
     *    合并（抢救到的元数据优先）。
     * 4) profileChains：同样分段抢救，过滤掉指向不存在覆写的绑定；
     *    YAML 语法本身坏掉则抢救不了，结果里 chainsRecovered=false
     *    明说绑定链已清空、需重新绑定。
     * 5) 写回新索引并解除写屏障。
     */
    fun rebuildCorruptIndex(): OverrideMetadataRebuildResult = synchronized(indexLock) {
        loadIndex()
        if (!indexLoadFailed) {
            return@synchronized OverrideMetadataRebuildResult(
                success = false,
                wasCorrupt = false,
                message = "覆写元数据未损坏，无需重建",
            )
        }
        val backup = File(
            overridesDir,
            "metadata.yaml.corrupt-${System.currentTimeMillis()}.bak",
        )
        val backedUp = metadataFile.isFile &&
            runCatching { metadataFile.copyTo(backup, overwrite = false) }.isSuccess
        if (!backedUp) {
            return@synchronized OverrideMetadataRebuildResult(
                success = false,
                wasCorrupt = true,
                message = "损坏文件备份失败，已中止重建，原文件未动",
            )
        }
        val corruptText = runCatching { metadataFile.readText() }.getOrNull()
        val salvagedConfigs = salvageSection(corruptText, "configs")?.configs
            ?.filterKeys { OverrideMetadata.isSafeId(it) && !isLegacyPresetId(it) }
            .orEmpty()
        val fileConfigs = recoverConfigsIfNeeded(MetadataIndex()).configs
            .filterKeys { OverrideMetadata.isSafeId(it) }
        val recoveredConfigs = fileConfigs + salvagedConfigs
        val salvagedChains = salvageSection(corruptText, "profileChains")
            ?.profileChains.orEmpty()
        val recoveredChains = salvagedChains.mapNotNull { (profileId, binding) ->
            val keptIds = binding.overrideIds.filter { it in recoveredConfigs }
            if (keptIds.isEmpty()) {
                null
            } else {
                profileId to binding.copy(profileId = profileId, overrideIds = keptIds)
            }
        }.toMap()
        val rebuilt = sanitize(
            MetadataIndex(configs = recoveredConfigs, profileChains = recoveredChains),
        ).normalizeUserSortOrders()
        val saved = runCatching { saveIndex(rebuilt) }.isSuccess
        if (!saved) {
            return@synchronized OverrideMetadataRebuildResult(
                success = false,
                wasCorrupt = true,
                backupFileName = backup.name,
                message = "重建索引写入失败，损坏原文件已备份为 ${backup.name}",
            )
        }
        indexLoadFailed = false
        val chainsRecovered = recoveredChains.isNotEmpty()
        Timber.w(
            "Rebuilt corrupt override metadata index: configs=%d chains=%d backup=%s",
            rebuilt.configs.size, rebuilt.profileChains.size, backup.name,
        )
        OverrideMetadataRebuildResult(
            success = true,
            wasCorrupt = true,
            recoveredConfigCount = rebuilt.configs.size,
            recoveredProfileChainCount = rebuilt.profileChains.size,
            chainsRecovered = chainsRecovered,
            backupFileName = backup.name,
            message = if (chainsRecovered) {
                "已重建覆写索引：恢复 ${rebuilt.configs.size} 个覆写、" +
                    "${rebuilt.profileChains.size} 条配置绑定链，" +
                    "损坏原文件备份为 ${backup.name}"
            } else {
                "已重建覆写索引：恢复 ${rebuilt.configs.size} 个覆写；" +
                    "绑定链未能从损坏文件恢复，已清空，需要重新绑定。" +
                    "损坏原文件备份为 ${backup.name}"
            },
        )
    }

    /**
     * A-28 分段抢救：整文件解码失败时，若 YAML 语法还能解析，单独
     * 取出 [key] 段重新解码——坏字段只毒化自己那一段，另一段还能救。
     * 语法本身损坏或该段不合 schema 时返回 null。
     */
    private fun salvageSection(text: String?, key: String): MetadataIndex? {
        if (text.isNullOrBlank()) return null
        return runCatching {
            val root = YamlCodec.loadValue(text) as? Map<*, *> ?: return null
            val section = root[key] ?: return null
            YamlCodec.decode(
                MetadataIndex.serializer(),
                YamlCodec.dumpMap(mapOf(key to section)),
            )
        }.getOrNull()
    }
    // ── Read-only access ─────────────────────────────────────────────────
    /**
     * Returns the cached metadata index, loading from disk on first access.
     * The returned snapshot is immutable; callers must not assume it stays
     * current across suspension points.
     */
    suspend fun getIndex(): MetadataIndex = synchronized(indexLock) { loadIndex() }

    /** Synchronous variant of [getIndex] for non-suspend callers (C-08). */
    fun getIndexSync(): MetadataIndex = synchronized(indexLock) { loadIndex() }

    /**
     * C-05: drop the in-memory index so the next access re-reads
     * `metadata.yaml` from disk. Backup restore replaces the whole
     * `overrides/` directory; without this (or the stamp check in
     * [loadIndex]) the next mutation would write the pre-restore cache
     * back over the restored bindings. Also clears the corrupt-file
     * write barrier, which is re-derived from the file actually on disk.
     */
    fun invalidateCache() {
        synchronized(indexLock) {
            cachedIndex = null
            cachedStamp = null
            indexLoadFailed = false
        }
    }
    /**
     * Synchronous read of the cached index without loading or checking
     * for external changes. Returns `null` if not loaded yet; prefer
     * [getIndexSync] unless a possibly stale snapshot is acceptable.
     */
    fun getCachedIndex(): MetadataIndex? = cachedIndex
    // ── Atomic config mutations ──────────────────────────────────────────
    /**
     * Atomically loads the index, transforms the `configs` map, and saves.
     * Returns the updated index, or the original if [transform] produced no change.
     */
    suspend fun updateConfigs(transform: (Map<String, OverrideMetadata>) -> Map<String, OverrideMetadata>): MetadataIndex = synchronized(indexLock) {
        val index = loadIndex()
        checkWritable()
        val updatedConfigs = transform(index.configs)
        if (updatedConfigs === index.configs) return@synchronized index
        val updated = index.copy(configs = updatedConfigs)
        saveIndex(updated)
        updated
    }
    /**
     * Atomically removes a config entry **and** strips that override ID from
     * every profile binding chain — all in a single write.
     */
    suspend fun removeConfigWithBindings(configId: String): MetadataIndex = synchronized(indexLock) {
        val index = loadIndex()
        checkWritable()
        val updated = index.remove(configId).removeOverrideFromProfileChains(configId)
        if (updated == index) return@synchronized index
        saveIndex(updated)
        updated
    }
    /**
     * Non-suspending variant of [updateConfigs] for use in non-suspend
     * contexts. C-04: takes a transform applied to the latest index under
     * the same lock as the suspend writers — the previous form accepted a
     * caller-built whole-index snapshot and saved it lock-free, so it
     * could interleave with / silently roll back a concurrent update
     * (including profile chains it never meant to touch).
     */
    fun updateConfigsSync(
        transform: (Map<String, OverrideMetadata>) -> Map<String, OverrideMetadata>,
    ): MetadataIndex = synchronized(indexLock) {
        val index = loadIndex()
        checkWritable()
        val updatedConfigs = transform(index.configs)
        if (updatedConfigs === index.configs) return@synchronized index
        val updated = index.copy(configs = updatedConfigs)
        saveIndex(updated)
        updated
    }
    // ── Atomic profile-chain mutations ───────────────────────────────────
    /**
     * Atomically loads the index, transforms the `profileChains` map, and saves.
     */
    suspend fun updateProfileChains(transform: (Map<String, ProfileBinding>) -> Map<String, ProfileBinding>): MetadataIndex = synchronized(indexLock) {
        val index = loadIndex()
        checkWritable()
        val updatedChains = transform(index.profileChains)
        if (updatedChains === index.profileChains) return@synchronized index
        val updated = index.copy(profileChains = updatedChains)
        saveIndex(updated)
        updated
    }
    /**
     * Atomically removes [overrideId] from every profile binding chain.
     */
    suspend fun removeOverrideFromAllBindings(overrideId: String): MetadataIndex = updateProfileChains { chains ->
        chains.mapValues { (_, binding) -> binding.removeOverride(overrideId) }
    }
    // ── File resolution helpers ──────────────────────────────────────────
    fun getConfigsDirectory(): File = configsDir
    /**
     * Finds the on-disk file for [overrideId], checking the expected extension
     * first then falling back to all known extensions.
     */
    fun findConfigFile(overrideId: String, contentType: OverrideContentType? = null): File? {
        // 路径穿越防线：id 未过 isSafeId 绝不拼路径（导入/恢复的坏 id
        // 如 ../../x 曾可指到 configs 目录外）。
        if (!OverrideMetadata.isSafeId(overrideId)) {
            Timber.w("Refusing to resolve override file for unsafe id")
            return null
        }
        if (contentType != null) {
            val expected = configsDir.resolve("$overrideId.${contentType.extension}")
            if (expected.exists()) return expected
        }
        return CONFIG_EXTENSIONS.asSequence().map { ext -> configsDir.resolve("$overrideId.$ext") }.firstOrNull(File::exists)
    }
    /**
     * Returns `true` if the config metadata exists in the index **and** its
     * backing file is present on disk, or if the file can be recovered.
     */
    suspend fun canRecoverConfig(configId: String): Boolean {
        if (!OverrideMetadata.isSafeId(configId)) return false
        val index = getIndex()
        val metadata = index.getById(configId)
        if (metadata != null) return findConfigFile(configId, metadata.contentType) != null
        // Check if any file with that ID exists (recovery scenario)
        return CONFIG_EXTENSIONS.any { ext -> configsDir.resolve("$configId.$ext").exists() }
    }
    // ── Internal ─────────────────────────────────────────────────────────
    /** Caller must hold [indexLock]. */
    private fun loadIndex(): MetadataIndex {
        cachedIndex?.let { cached ->
            if (cachedStamp == currentStamp()) return cached
            // C-05: metadata.yaml changed under us (backup restore /
            // external repair of a corrupt file). Drop the stale cache
            // and the corrupt-file barrier; both are re-derived below
            // from the file now on disk.
            Timber.i("Override metadata index changed on disk; reloading")
            cachedIndex = null
            cachedStamp = null
            indexLoadFailed = false
        }
        val raw = readFromDisk()
        val recovered = recoverConfigsIfNeeded(raw)
        val sanitized = sanitize(recovered)
        val normalized = sanitized.normalizeUserSortOrders()
        // ED-13: after a decode failure the recovered snapshot is read-only;
        // persisting the normalization would overwrite the corrupt original
        // (and its profile chains) with the empty/recovered view.
        if (normalized != raw && !indexLoadFailed) { saveIndex(normalized) } else { cachedIndex = normalized; cachedStamp = currentStamp() }
        return normalized
    }
    private fun readFromDisk(): MetadataIndex {
        if (!metadataFile.exists()) return MetadataIndex()
        return runCatching { YamlCodec.decode(MetadataIndex.serializer(), metadataFile.readText()) }.getOrElse { error ->
            // ED-13: never degrade a corrupt index to a silent empty map that
            // later writes then make permanent. Preserve the original bytes
            // for manual recovery and flag the failure so mutations refuse.
            indexLoadFailed = true
            val backup = File(overridesDir, "metadata.yaml.corrupt.bak")
            val backedUp = runCatching { metadataFile.copyTo(backup, overwrite = true) }.isSuccess
            Timber.e(
                error,
                "Failed to decode override metadata index; original %s, writes refused until it is repaired",
                if (backedUp) "backed up to ${backup.name}" else "could not be backed up",
            )
            MetadataIndex()
        }
    }
    /** ED-13 write barrier: see [indexLoadFailed]. Caller must have loaded the index first. */
    private fun checkWritable() {
        check(!indexLoadFailed) {
            "metadata.yaml 损坏（原文件已备份为 metadata.yaml.corrupt.bak），拒绝写入以免覆盖配置绑定链"
        }
    }
    private fun saveIndex(index: MetadataIndex) {
        overridesDir.mkdirs()
        // ED-14: temp file + rename, so a kill/power loss mid-write cannot
        // truncate the index that every binding depends on.
        metadataFile.writeTextAtomically(YamlCodec.encode(MetadataIndex.serializer(), index))
        cachedIndex = index
        cachedStamp = currentStamp()
    }
    /**
     * If the index has no configs but config files exist on disk, recover
     * metadata entries from the files.
     */
    private fun recoverConfigsIfNeeded(index: MetadataIndex): MetadataIndex {
        if (index.configs.isNotEmpty()) return index
        if (!configsDir.exists()) return index
        val recovered = configsDir.listFiles()?.asSequence()?.filter(File::isFile)?.mapNotNull { file ->
            val ext = file.extension.lowercase()
            val contentType = OverrideContentType.fromExtension(ext) ?: return@mapNotNull null
            val id = file.nameWithoutExtension.takeIf(String::isNotBlank) ?: return@mapNotNull null
            // ED-04: built-in templates are materialized into this same
            // directory; recovering them as user configs would let the
            // asset sync overwrite the "user" copy. Runtime/legacy ids are
            // likewise not user configs.
            if (OverrideInternalConstants.isBuiltInOverrideId(id) ||
                id.startsWith(OverrideConfigStore.INTERNAL_RUNTIME_PREFIX) ||
                isLegacyPresetId(id)
            ) return@mapNotNull null
            val ts = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
            id to OverrideMetadata(
                id = id, name = id, description = null,
                contentType = contentType, createdAt = ts, updatedAt = ts, sortOrder = 0L,
            )
        }?.toMap()?: emptyMap()
        if (recovered.isEmpty()) return index
        Timber.i("Recovered override metadata index from config files: %d entries", recovered.size)
        return index.copy(configs = recovered)
    }
    /**
     * Strips legacy `preset-*` entries from both configs and profile chains.
     */
    private fun sanitize(index: MetadataIndex): MetadataIndex {
        val configs = index.configs.filterValues { !isLegacyPresetId(it.id) }
        val chains = index.profileChains.mapValues { (_, binding) -> binding.copy(overrideIds = binding.overrideIds.filterNot(::isLegacyPresetId)) }
        return if (configs === index.configs && chains === index.profileChains) index
        else index.copy(configs = configs, profileChains = chains)
    }
    private fun isLegacyPresetId(id: String): Boolean = id.startsWith(OverrideMetadata.LEGACY_SYSTEM_PREFIX)
    companion object { private val CONFIG_EXTENSIONS = setOf("yaml", "yml", "js") }
}

/**
 * ED-14: write via a temp file in the same directory + rename, so readers
 * only ever see the old or the new content, never a truncated file after a
 * kill/power loss mid-write. The temp suffix is not a known config
 * extension, so metadata recovery never picks a leftover temp up as a
 * config. Throws on failure and removes the temp file; the previous target
 * content is left untouched.
 */
internal fun File.writeBytesAtomically(bytes: ByteArray) {
    val dir = parentFile ?: File(".")
    dir.mkdirs()
    val tmp = File(dir, "$name.tmp-${System.nanoTime()}")
    try {
        java.io.FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        if (!tmp.renameTo(this)) {
            throw java.io.IOException("Failed to rename $tmp to $this")
        }
    } catch (error: Exception) {
        tmp.delete()
        throw error
    }
}

internal fun File.writeTextAtomically(text: String) =
    writeBytesAtomically(text.toByteArray(Charsets.UTF_8))
