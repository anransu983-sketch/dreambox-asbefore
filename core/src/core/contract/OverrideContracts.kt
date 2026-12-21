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

package com.suanran.dreambox.core.contract

import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.profile.ProfileBinding
import kotlinx.coroutines.flow.Flow

/**
 * A-28：metadata.yaml 损坏时一键重建的结果。[chainsRecovered] 为 false
 * 表示绑定链没能从损坏文件里抢救出来、已被清空（覆写文件本身还在，
 * 需用户重新绑定），UI 必须把这点明说，不能报「全部恢复」。
 */
data class OverrideMetadataRebuildResult(
    val success: Boolean,
    /** 重建前确实处于损坏状态（false = 没损坏、没动任何文件）。 */
    val wasCorrupt: Boolean,
    val recoveredConfigCount: Int = 0,
    val recoveredProfileChainCount: Int = 0,
    val chainsRecovered: Boolean = false,
    /** 损坏原文件的备份文件名（重建成功时必有）。 */
    val backupFileName: String? = null,
    val message: String,
)

/** Read/write contract for override config management. Implemented by [data] module. */
interface OverrideConfigRepository {
    /** A-28：metadata.yaml 是否损坏（写入被拒、绑定可能不生效）。 */
    suspend fun isOverrideMetadataCorrupt(): Boolean = false

    /**
     * A-28：一键重建损坏的 metadata 索引。实现须先备份损坏原文件，
     * 再从覆写文件重建 configs、尽量从损坏文件抢救 profileChains；
     * 抢救不了的绑定链在结果里明说。未损坏时不动任何文件。
     */
    suspend fun rebuildOverrideMetadataIndex(): OverrideMetadataRebuildResult =
        OverrideMetadataRebuildResult(
            success = false,
            wasCorrupt = false,
            message = "当前实现不支持重建覆写元数据索引",
        )
    suspend fun getUserConfigs(): List<OverrideConfig>
    fun getUserConfigsFlow(): Flow<List<OverrideConfig>>
    suspend fun getById(id: String): OverrideConfig?
    fun getConfigContent(id: String): String?
    suspend fun saveConfigContent(id: String, content: String): Boolean
    suspend fun save(config: OverrideConfig)
    suspend fun delete(id: String): Boolean
    suspend fun duplicate(id: String): OverrideConfig?
    suspend fun reorderUserConfigs(orderedIds: List<String>)
    suspend fun loadCustomRoutingContent(): String?
    suspend fun saveCustomRoutingContent(content: String)
    /** Bundled templates, always listed above user imports. Materializes assets on first read. */
    suspend fun getBuiltInConfigs(): List<OverrideConfig>
}

/** Contract for applying overrides to the active profile. */
interface OverrideApplier {
    suspend fun reapplyActiveProfileOverride(): Boolean
    suspend fun reapplyActiveProfileIfUsingOverride(overrideId: String): Boolean
    suspend fun isActiveProfileUsingOverride(overrideId: String): Boolean
}

/** Read-only contract for profile-override bindings. */
interface ProfileBindingReader {
    fun getAllBindingsFlow(): Flow<List<ProfileBinding>>
    suspend fun getBinding(profileId: String): ProfileBinding?
    suspend fun setBinding(binding: ProfileBinding)
    suspend fun isOverrideInUse(overrideId: String): Boolean
    suspend fun getOverrideUsageCount(overrideId: String): Int
}

/** Contract for applying override configs to a specific profile. */
interface OverrideApplyExecutor {
    suspend fun applyOverride(profileId: String): Boolean
}

/**
 * Ensures default custom routing content exists, healing metadata if needed.
 * Implemented by feature modules that own the preset template data.
 */
interface CustomRoutingInitializer {
    suspend fun ensureDefaultContent(): String
}
