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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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
import com.tencent.mmkv.MMKV
import org.json.JSONObject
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
    // B-47: the scope is closeable via [close] instead of leaking a
    // SupervisorJob per instance forever; launching after close recreates
    // it, so a closed-then-reused repository still notifies.
    private val notifyLock = Any()
    private var notifyJob: Job? = null // guarded by notifyLock
    private var notifyScope: CoroutineScope? = null // guarded by notifyLock

    private fun launchNotify(block: suspend CoroutineScope.() -> Unit) {
        val scope = synchronized(notifyLock) {
            val existing = notifyScope
            if (existing != null && notifyJob?.isActive == true) {
                existing
            } else {
                val job = SupervisorJob()
                notifyJob = job
                CoroutineScope(job + Dispatchers.IO).also { notifyScope = it }
            }
        }
        scope.launch(block = block)
    }

    /** Cancel pending toolbox notifications and release the notify scope. */
    fun close() {
        synchronized(notifyLock) {
            notifyJob?.cancel()
            notifyJob = null
            notifyScope = null
        }
    }

    /** B-48: snapshot failures must leave a trace instead of vanishing. */
    private fun snapshotConfigVersion(uuid: UUID, name: String) {
        runCatching {
            ConfigVersionStore.snapshot(appContext.filesDir, uuid.toString(), name)
        }.onFailure { error ->
            Timber.tag(TAG).w(error, "Config version snapshot failed: uuid=%s", uuid)
        }
    }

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
                snapshotConfigVersion(uuid, name)
            }

    override suspend fun cloneProfile(uuid: UUID): UUID =
        safeApiCall(TAG, "cloneProfile") {
                Timber.d("Cloning profile: uuid=$uuid")
                profileService().clone(uuid)
            }
            .getOrThrow()

    override suspend fun deleteProfile(uuid: UUID) {
        // B-47/D-34: capture whether the deleted profile is the active one
        // before it disappears. The service side stops the runtime/session
        // running it before deleting; here we only notify afterwards (see
        // below for why there is deliberately no root reload).
        var wasActive: Boolean? = null
        safeApiCall(TAG, "deleteProfile") {
                Timber.d("Deleting profile: uuid=$uuid")
                val service = profileService()
                wasActive = runCatching { service.queryByUUID(uuid)?.active }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        Timber.tag(TAG).w(
                            error,
                            "deleteProfile: active check failed, assuming active: uuid=%s",
                            uuid,
                        )
                    }
                    .getOrNull()
                service.delete(uuid)
            }
            .getOrThrow()
        // Unknown (query failed) is treated as active. But do not reload
        // root here (unlike setActive): deleting the active profile stops
        // the runtime/session service-side before removing it (D-34), and
        // there is no active profile left to reload — a reload would fail
        // against the missing config or relaunch the root process just to
        // tear it down. Notify only, so local/remote observers refresh.
        if (wasActive != false) {
            notifyRuntimeOverrideChanged()
        }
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

                    notifyProfileChangedAndReloadRoot()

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
                // B-47: same notify + root reload as setActive; clearing the
                // active profile previously left the root kernel running it.
                notifyProfileChangedAndReloadRoot()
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
                val profile = runCatching { profileService().queryByUUID(uuid) }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        Timber.tag(TAG).w(
                            error,
                            "updateProfile: post-update query failed, skipping snapshot/expiry: uuid=%s",
                            uuid,
                        )
                    }
                    .getOrNull()
                if (profile != null) {
                    snapshotConfigVersion(uuid, profile.name)
                    checkExpiryAndPush(profile)
                }
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            // 工具箱：订阅更新失败记事件 + 云通知（此前事件线里订阅失败是未接线项）。
            ToolboxEvents.record(appContext, "subscription", "订阅更新失败", uuid.toString())
            launchNotify {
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
        // B-48: judge on the remaining duration, not truncated whole days.
        // Previously an already-expired subscription (<24h past) truncated
        // to 0 and pushed the misleading "还剩 0 天".
        val remainingMs = expireMs - System.currentTimeMillis()
        // A-17: same (expire, days-left) signature and 20h window as the
        // auto-update path in ProfileProcessor, sharing its dedupe record,
        // so manual re-updates (or manual after auto) do not re-push the
        // same warning.
        val (signature, message) = when {
            remainingMs > EXPIRY_WARN_WINDOW_MS -> return
            remainingMs > 0L -> {
                // Ceil: 23h left is "还剩 1 天", exactly 3d is "还剩 3 天".
                val daysLeft = (remainingMs + DAY_MS - 1L) / DAY_MS
                "$expireMs:$daysLeft" to "${profile.name} 还剩 $daysLeft 天"
            }
            // Just expired: say so once. Long-expired subscriptions stay
            // silent instead of pushing on every update.
            remainingMs >= -DAY_MS -> "$expireMs:expired" to "${profile.name} 已过期"
            else -> return
        }
        if (wasExpiryPushed(profile.uuid, signature)) return
        launchNotify {
            // send() returns null only when actually delivered; recording
            // an undelivered push (notifications off/unconfigured) would
            // suppress the warning after the user enables them.
            val sendError = CloudNotifyStore.send(
                appContext,
                CloudNotifyStore.Kind.SUBSCRIPTION,
                "订阅将到期",
                message,
            )
            if (sendError == null) {
                recordExpiryPushed(profile.uuid, signature)
            }
        }
    }

    // The dedupe record lives in ProfileStore (runtime:service), which
    // runtime:client cannot depend on; both sides therefore read/write the
    // same MMKV store ("profiles", multi-process) under the same key and
    // "signature|pushedAtMs" value format. Keep in sync with ProfileStore.
    private fun expiryPushStore(): MMKV =
        MMKV.mmkvWithID(EXPIRY_PUSH_STORE_ID, MMKV.MULTI_PROCESS_MODE)

    private fun loadExpiryPushRecords(): JSONObject? {
        val raw = runCatching { expiryPushStore().decodeString(EXPIRY_PUSH_KEY) }
            .getOrNull() ?: return JSONObject()
        return runCatching { JSONObject(raw) }.getOrNull()
    }

    private fun wasExpiryPushed(uuid: UUID, signature: String): Boolean {
        val record = loadExpiryPushRecords()?.optString(uuid.toString(), "")
            ?.takeIf { it.isNotEmpty() } ?: return false
        val parts = record.split("|")
        if (parts.size != 2 || parts[0] != signature) return false
        val pushedAt = parts[1].toLongOrNull() ?: return false
        return System.currentTimeMillis() - pushedAt in 0 until EXPIRY_PUSH_DEDUPE_WINDOW_MS
    }

    private fun recordExpiryPushed(uuid: UUID, signature: String) {
        // A corrupt existing payload is left untouched (ProfileStore backs
        // it up on its side) rather than overwritten from here.
        val records = loadExpiryPushRecords() ?: return
        records.put(uuid.toString(), "$signature|${System.currentTimeMillis()}")
        runCatching { expiryPushStore().encode(EXPIRY_PUSH_KEY, records.toString()) }
            .onFailure {
                Timber.tag(TAG).w(it, "failed to persist expiry push record")
            }
    }

    override suspend fun patchProfile(
        uuid: UUID,
        name: String,
        source: String,
        interval: Long,
        ageSecretKey: String?,
    ) {
        // B-47: capture the pre-patch profile so an active profile whose
        // source/age key changed triggers notify + root reload like
        // setActive. Name/interval-only edits do not reload (no tunnel
        // teardown for a rename).
        var before: Profile? = null
        var beforeQueryFailed = false
        safeApiCall(TAG, "patchProfile") {
                Timber.d("Patching profile: uuid=$uuid")
                val service = profileService()
                before = runCatching { service.queryByUUID(uuid) }
                    .onFailure { error ->
                        if (error is CancellationException) throw error
                        beforeQueryFailed = true
                        Timber.tag(TAG).w(
                            error,
                            "patchProfile: pre-patch query failed: uuid=%s",
                            uuid,
                        )
                    }
                    .getOrNull()
                service.patch(
                    uuid = uuid,
                    name = name,
                    source = source,
                    interval = interval,
                    ageSecretKey = ageSecretKey,
                )
            }
            .getOrThrow()
        val previous = before
        val runtimeRelevantChange = when {
            beforeQueryFailed -> true // unknown: reload rather than run stale source
            previous == null -> false
            !previous.active -> false
            else -> previous.source != source ||
                (ageSecretKey != null && ageSecretKey != previous.ageSecretKey)
        }
        if (runtimeRelevantChange) {
            notifyProfileChangedAndReloadRoot()
        }
        // 工具箱：改配置属性也留快照。
        snapshotConfigVersion(uuid, name)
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

    /**
     * B-47: single notify path for every active-profile mutation
     * (setActive/clear/delete/patch): override-changed broadcast for the
     * local/remote paths plus a root reload when a root session is live.
     * The scheduler itself defers when the root runtime is not active.
     */
    private fun notifyProfileChangedAndReloadRoot() {
        notifyRuntimeOverrideChanged()
        if (isRootTunActive()) {
            RootTunReloadScheduler.schedule(
                appContext,
                RootTunReloadScheduler.Reason.PROFILE_CHANGED,
            )
        }
    }

    companion object {
        private const val TAG = "ProfilesRepository"
        private const val DAY_MS = 86_400_000L
        private const val EXPIRY_WARN_WINDOW_MS = 3L * DAY_MS
        // Must match ProfileStore's MMKV id/key (see wasExpiryPushed).
        private const val EXPIRY_PUSH_STORE_ID = "profiles"
        private const val EXPIRY_PUSH_KEY = "expiry_push_records"
        private const val EXPIRY_PUSH_DEDUPE_WINDOW_MS = 20L * 60 * 60 * 1000
    }
}
