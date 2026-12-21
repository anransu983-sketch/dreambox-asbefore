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

package com.suanran.dreambox.feature.home.domain

import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
import com.suanran.dreambox.runtime.api.contract.ProxyControlContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.util.UUID

/**
 * Encapsulates profile query, switch, and reload business logic
 * extracted from HomeViewModel.
 */
class ProfileManagementUseCase(
    private val profilesRepository: ProfileRepositoryContract,
    private val proxyFacade: ProxyControlContract,
) {
    /** Query all profiles and the currently active profile. */
    suspend fun queryProfiles(): ProfileSnapshot = try {
        val all = profilesRepository.queryAllProfiles()
        val active = profilesRepository.queryActiveProfile()
        ProfileSnapshot(profiles = all, recommendedProfile = active, loaded = true)
    } catch (error: Exception) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        Timber.e(error, "Failed to query profiles")
        // HOME-60：读取失败带 error 返回，不再伪装成「已加载且无配置」。
        ProfileSnapshot(loaded = true, error = error.message ?: "未知错误")
    }

    /** Switch the active profile; if proxy is running, restart with the new profile. */
    suspend fun switchActiveProfile(
        profileId: String,
        isRunning: Boolean,
        runMode: RunMode,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        var previousUuid: UUID? = null
        var activeChanged = false
        try {
            val uuid = UUID.fromString(profileId)
            if (proxyFacade.currentProfile.value?.uuid == uuid) return
            previousUuid = withContext(Dispatchers.IO) {
                profilesRepository.queryActiveProfile()?.uuid
            }
            withContext(Dispatchers.IO) { profilesRepository.setActiveProfile(uuid) }
            activeChanged = true
            if (isRunning) {
                withContext(Dispatchers.IO) {
                    AutoStartSessionGate.clearManualPaused()
                    proxyFacade.startProxy(runMode)
                }
            }
            // HOME-61：重启成功后才报成功；先报成功再重启失败会让界面
            // 宣称已切换、流量却仍走旧配置。
            onSuccess()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            Timber.e(error, "Failed to switch active profile")
            // HOME-61：已改活动配置但重启失败时回滚到原配置，
            // 使持久化状态与仍在运行的旧配置一致。
            val prevUuid = previousUuid
            val rollbackNote = if (activeChanged && prevUuid != null) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        profilesRepository.setActiveProfile(prevUuid)
                    }
                }.fold(
                    onSuccess = { "，已回滚到原配置" },
                    onFailure = { rollbackError ->
                        if (rollbackError is kotlinx.coroutines.CancellationException) {
                            throw rollbackError
                        }
                        Timber.e(rollbackError, "Failed to roll back active profile")
                        "，且回滚原配置失败，请手动切回"
                    },
                )
            } else if (activeChanged) {
                "，活动配置已变更但未生效，请重试连接"
            } else {
                ""
            }
            onError((error.message ?: "Unknown error") + rollbackNote)
        }
    }

    /** Reload the current profile; if proxy is running, restart. */
    suspend fun reloadProfile(
        isRunning: Boolean,
        runMode: RunMode,
        onSuccess: () -> Unit = {},
        onError: (String) -> Unit = {},
    ) {
        try {
            if (!isRunning) {
                // HOME-61：未运行时什么都没重载，不报成功假装已生效。
                onError("代理未运行，未重载；下次连接时将使用当前配置")
                return
            }
            withContext(Dispatchers.IO) { proxyFacade.startProxy(runMode) }
            onSuccess()
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            Timber.e(error, "Failed to reload profile")
            onError(error.message ?: "Unknown error")
        }
    }

    data class ProfileSnapshot(
        val profiles: List<Profile> = emptyList(),
        val recommendedProfile: Profile? = null,
        val loaded: Boolean = false,
        /** HOME-60：非空表示读取失败，profiles 为空不代表没有配置。 */
        val error: String? = null,
    )
}
