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

package com.suanran.dreambox.core.model.override

import java.util.UUID
import kotlinx.serialization.Serializable
import com.suanran.dreambox.core.model.profile.ProfileBinding
import com.suanran.dreambox.locale.FlyTxt

@Serializable
data class OverrideMetadata(
    val id: String = "",
    val name: String = "",
    val description: String? = null,
    val contentType: OverrideContentType = OverrideContentType.Yaml,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val sortOrder: Long = 0L,
) {
    companion object {
        const val ID_PREFIX = "cfg-"
        const val LEGACY_SYSTEM_PREFIX = "preset-"

        /**
         * Random UUID id: millisecond + 4-digit suffix collided under batch
         * create/duplicate and silently overwrote the existing override.
         */
        fun generateId(): String = "$ID_PREFIX${UUID.randomUUID()}"

        private val SAFE_ID = Regex("[A-Za-z0-9_][A-Za-z0-9._-]*")

        /**
         * True when [id] is safe to embed in a file name (`"$id.yaml"`).
         * Covers every id the app itself mints (`cfg-…`, `builtin-…`,
         * `preset-…`, `__custom_routing__`, `__runtime__-…`). Imported ids
         * containing path separators, `..`, blanks or other characters are
         * rejected here; callers resolving files from an id must check this
         * first instead of concatenating the raw id into a path.
         */
        fun isSafeId(id: String): Boolean =
            id.length in 1..128 && SAFE_ID.matches(id) && ".." !in id && !id.endsWith('.')

        fun create(
            name: String,
            description: String? = null,
            contentType: OverrideContentType = OverrideContentType.Yaml,
        ): OverrideMetadata {
            val now = System.currentTimeMillis()
            return OverrideMetadata(
                id = generateId(),
                name = name,
                description = description,
                contentType = contentType,
                createdAt = now,
                updatedAt = now,
            )
        }
    }

    fun update(
        name: String = this.name,
        description: String? = this.description,
        contentType: OverrideContentType = this.contentType,
    ): OverrideMetadata =
        copy(
            name = name,
            description = description,
            contentType = contentType,
            updatedAt = System.currentTimeMillis(),
            sortOrder = sortOrder,
        )

    fun duplicateAsUser(): OverrideMetadata {
        val now = System.currentTimeMillis()
        return OverrideMetadata(
            id = generateId(),
            name = FlyTxt.Override.BuiltIn.CopyName.format(name),
            description = description,
            contentType = contentType,
            createdAt = now,
            updatedAt = now,
            sortOrder = 0L,
        )
    }
}

@Serializable
data class MetadataIndex(
    val configs: Map<String, OverrideMetadata> = emptyMap(),
    val profileChains: Map<String, ProfileBinding> = emptyMap(),
) {
    fun getById(id: String): OverrideMetadata? =
        configs[id]?.let { if (it.id == id) it else it.copy(id = id) }

    fun upsert(metadata: OverrideMetadata): MetadataIndex {
        require(OverrideMetadata.isSafeId(metadata.id)) { "Invalid override id" }
        return copy(configs = configs + (metadata.id to metadata))
    }

    fun remove(id: String): MetadataIndex = copy(configs = configs - id)

    fun removeOverrideFromProfileChains(overrideId: String): MetadataIndex =
        copy(
            profileChains =
                profileChains.mapValues { (_, binding) -> binding.removeOverride(overrideId) }
        )

    fun sanitizeProfileChains(predicate: (String) -> Boolean): MetadataIndex =
        copy(
            profileChains =
                profileChains.mapValues { (_, binding) ->
                    binding.copy(overrideIds = binding.overrideIds.filter(predicate))
                }
        )

    fun sortedUserMetadata(): List<OverrideMetadata> =
        configs.values.sortedWith(
            compareBy<OverrideMetadata> { if (it.sortOrder > 0L) 0 else 1 }
                .thenBy { if (it.sortOrder > 0L) it.sortOrder else Long.MAX_VALUE }
                .thenByDescending(OverrideMetadata::updatedAt)
                .thenBy(OverrideMetadata::createdAt)
        )

    fun nextUserSortOrder(): Long {
        val max = configs.values.maxOfOrNull(OverrideMetadata::sortOrder) ?: return 1L
        // Saturate instead of overflowing to a negative order; the next
        // normalizeUserSortOrders() renumbers everything back to 1..n.
        if (max == Long.MAX_VALUE) return Long.MAX_VALUE
        return (max + 1L).coerceAtLeast(1L)
    }

    fun normalizeUserSortOrders(): MetadataIndex {
        // Rebuild keyed by the existing map keys: writing back under
        // metadata.id duplicated an entry whenever key and id disagreed
        // (imported/corrupt index). The key is what profile bindings and
        // getById reference, so the stored id is aligned to it. Entries are
        // never dropped here, even with legacy/unsafe ids — rejecting those
        // is the file-resolution layer's job, not the loader's.
        val sortedEntries = configs.entries.sortedWith(
            compareBy<Map.Entry<String, OverrideMetadata>> {
                if (it.value.sortOrder > 0L) 0 else 1
            }
                .thenBy { if (it.value.sortOrder > 0L) it.value.sortOrder else Long.MAX_VALUE }
                .thenByDescending { it.value.updatedAt }
                .thenBy { it.value.createdAt }
        )
        var hasChanges = false
        val updatedConfigs = LinkedHashMap<String, OverrideMetadata>(configs.size)
        sortedEntries.forEachIndexed { index, (key, metadata) ->
            val normalizedOrder = index.toLong() + 1L
            val normalized = metadata.copy(id = key, sortOrder = normalizedOrder)
            if (normalized != metadata) hasChanges = true
            updatedConfigs[key] = normalized
        }
        return if (hasChanges) copy(configs = updatedConfigs) else this
    }

    fun getProfileChain(profileId: String): ProfileBinding? = profileChains[profileId]

    fun upsertProfileChain(binding: ProfileBinding): MetadataIndex =
        copy(profileChains = profileChains + (binding.profileId to binding))

    fun removeProfileChain(profileId: String): MetadataIndex =
        copy(profileChains = profileChains - profileId)
}
