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

package com.suanran.dreambox.runtime.client

import android.content.Context
import android.content.Intent
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.util.CloudNotifyStore
import com.suanran.dreambox.core.util.ConfigVersionStore
import com.suanran.dreambox.core.util.ToolboxEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import com.suanran.dreambox.core.util.RepositoryUtils.safeApiCall
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
import com.suanran.dreambox.runtime.api.remote.IFetchObserver
import com.suanran.dreambox.runtime.api.remote.IProfileManager
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.client.remote.ServiceClient
import com.suanran.dreambox.runtime.client.root.RootTunReloadScheduler
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Repository for managing Profile CRUD operations.
 *
 * Communicates with ServiceClient (IPC to VPN service) to perform profile operations. All methods
 * return Result<T> for consistent error handling.
 */
class ProfilesRepository(private val context: Context) : ProfileRepositoryContract {
    private val appContext = context.appContextOrSelf
    // 工具箱云通知 fire-and-forget 用：订阅更新失败/将到期时推送，不阻塞调用方。
    private val notifyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun createProfile(
        type: Profile.Type,
        name: String,
        source: String,
        ageSecretKey: String,
        interval: Long,
    ): UUID =
        safeApiCall(TAG, "createProfile") {
                Timber.d("Creating profile: type=$type, name=$name")
                profileService().create(type, name, source, ageSecretKey, interval)
            }
            .getOrThrow()
            .also { uuid ->
                // 工具箱配置版本：新建即留一个快照。
                runCatching {
                    ConfigVersionStore.snapshot(appContext.filesDir, uuid.toString(), name)
                }
            }

    override suspend fun cloneProfile(uuid: UUID): UUID =
        safeApiCall(TAG, "cloneProfile") {
                Timber.d("Cloning profile: uuid=$uuid")
                profileService().clone(uuid)
            }
            .getOrThrow()

    override suspend fun deleteProfile(uuid: UUID) {
        safeApiCall(TAG, "deleteProfile") {
                Timber.d("Deleting profile: uuid=$uuid")
                profileService().delete(uuid)
            }
            .getOrThrow()
    }

    override suspend fun queryAllProfiles(): List<Profile> =
        withContext(Dispatchers.IO) {
            safeApiCall(TAG, "queryAllProfiles") {
                    profileService().queryAll()
                }
                .getOrThrow()
        }

    override suspend fun queryActiveProfile(): Profile? =
        withContext(Dispatchers.IO) {
            safeApiCall(TAG, "queryActiveProfile") {
                    profileService().queryActive()
                }
                .getOrThrow()
        }

    override suspend fun queryProfileByUUID(uuid: UUID): Profile? =
        withContext(Dispatchers.IO) {
            safeApiCall(TAG, "queryProfileByUUID") {
                    profileService().queryByUUID(uuid)
                }
                .getOrThrow()
        }

    override suspend fun setActiveProfile(uuid: UUID) {
        withContext(Dispatchers.IO) {
            safeApiCall(TAG, "setActiveProfile") {
                    val startedAt = System.currentTimeMillis()
                    Timber.d("Setting active profile: uuid=$uuid")
                    val profileManager = profileService()

                    val profile =
                        profileManager.queryByUUID(uuid)
                            ?: throw IllegalArgumentException("Profile not found: $uuid")

                    profileManager.setActive(profile)

                    notifyRuntimeOverrideChanged()

                    if (isRootTunActive()) {
                        RootTunReloadScheduler.schedule(
                            appContext,
                            RootTunReloadScheduler.Reason.PROFILE_CHANGED,
                        )
                    }

                    Timber.d(
                        "Active profile applied: uuid=$uuid cost=${System.currentTimeMillis() - startedAt}ms"
                    )
                }
                .getOrThrow()
        }
    }

    override suspend fun clearActiveProfile(profile: Profile) {
        withContext(Dispatchers.IO) {
            safeApiCall(TAG, "clearActiveProfile") {
                Timber.d("Clearing active profile: uuid=${profile.uuid}")
                profileService().clearActive(profile)
                notifyRuntimeOverrideChanged()
            }
            .getOrThrow()
        }
    }

    override suspend fun reorderProfiles(orderedUuids: List<UUID>) {
        safeApiCall(TAG, "reorderProfiles") {
                Timber.d("Reordering profiles: count=${orderedUuids.size}")
                profileService().reorder(orderedUuids)
            }
            .getOrThrow()
    }

    override suspend fun updateProfile(uuid: UUID, callback: IFetchObserver?) {
        try {
            safeApiCall(TAG, "updateProfile") {
                    Timber.d("Updating profile: uuid=$uuid")
                    profileService().update(uuid, callback)
                    // 1.220：激活配置更新后热重载——VpnService 路径由 ProfileChanged 广播重载，
                    // Root TUN 路径此前只在切配置时重载，更新完要手动重启才生效；补上调度，
                    // 重载后选择恢复按手动记忆贴回（更新不删记忆）。
                    if (isRootTunActive()) {
                        val updated = profileService().queryByUUID(uuid)
                        if (updated?.active == true) {
                            RootTunReloadScheduler.schedule(
                                appContext,
                                RootTunReloadScheduler.Reason.PROFILE_CHANGED,
                            )
                        }
                    }
                }
                .getOrThrow()
            // 工具箱：更新成功留配置版本快照；订阅 3 天内到期则云通知。
            withContext(Dispatchers.IO) {
                val profile = runCatching { profileService().queryByUUID(uuid) }.getOrNull()
                if (profile != null) {
                    runCatching {
                        ConfigVersionStore.snapshot(appContext.filesDir, uuid.toString(), profile.name)
                    }
                    checkExpiryAndPush(profile)
                }
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            // 工具箱：订阅更新失败记事件 + 云通知（此前事件线里订阅失败是未接线项）。
            ToolboxEvents.record(appContext, "subscription", "订阅更新失败", uuid.toString())
            notifyScope.launch {
                CloudNotifyStore.push(
                    appContext,
                    CloudNotifyStore.Kind.SUBSCRIPTION,
                    "订阅更新失败",
                    uuid.toString(),
                )
            }
            throw error
        }
    }

    private fun checkExpiryAndPush(profile: Profile) {
        val raw = profile.expire
        if (raw <= 0L) return
        // expire 可能是秒或毫秒：小于 1e12 按秒算。
        val expireMs = if (raw < 1_000_000_000_000L) raw * 1000L else raw
        val daysLeft = (expireMs - System.currentTimeMillis()) / 86_400_000L
        if (daysLeft in 0..3) {
            notifyScope.launch {
                CloudNotifyStore.push(
                    appContext,
                    CloudNotifyStore.Kind.SUBSCRIPTION,
                    "订阅将到期",
                    "${profile.name} 还剩 $daysLeft 天",
                )
            }
        }
    }

    override suspend fun patchProfile(
        uuid: UUID,
        name: String,
        source: String,
        interval: Long,
        ageSecretKey: String?,
    ) {
        safeApiCall(TAG, "patchProfile") {
                Timber.d("Patching profile: uuid=$uuid")
                profileService()
                    .patch(
                        uuid = uuid,
                        name = name,
                        source = source,
                        interval = interval,
                        ageSecretKey = ageSecretKey,
                    )
            }
            .getOrThrow()
        // 工具箱：改配置属性也留快照。
        runCatching {
            ConfigVersionStore.snapshot(appContext.filesDir, uuid.toString(), name)
        }
    }

    private fun isRootTunActive(): Boolean {
        val status = RootTunStatusFlow.current(appContext)
        return status.state.isActiveOrStopping || status.runtimeReady
    }

    private suspend fun profileService(): IProfileManager {
        ServiceClient.connect(context)
        return ServiceClient.profile()
    }

    private fun notifyRuntimeOverrideChanged() {
        appContext.sendBroadcast(
            Intent(Intents.actionOverrideChanged(appContext.packageName))
                .setPackage(appContext.packageName)
        )
    }

    companion object {
        private const val TAG = "ProfilesRepository"
    }
}
