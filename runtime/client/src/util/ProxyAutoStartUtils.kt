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

package com.suanran.dreambox.runtime.client.util

import android.content.Context
import android.net.VpnService
import com.suanran.dreambox.core.contract.AppSettingsReader
import com.suanran.dreambox.core.contract.FeatureStoreReader
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.runtime.api.contract.AutoStartExecutionGate
import com.suanran.dreambox.runtime.api.contract.AutoStartUpdatePolicy
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.client.ProfilesRepository
import com.suanran.dreambox.runtime.client.ProxyFacade
import com.suanran.dreambox.runtime.client.RuntimeContractResolver
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CancellationException
import timber.log.Timber

object ProxyAutoStartUtils {
    private const val TAG = "ProxyAutoStartUtils"

    // Fault barrier: auto start is best-effort across IPC/store/native seams; any failure is
    // logged and skipped (CancellationException is rethrown at each catch site).
    @Suppress("TooGenericExceptionCaught")
    suspend fun checkAndAutoStart(
        context: Context,
        featureStore: FeatureStoreReader,
        proxyFacade: ProxyFacade,
        profilesRepository: ProfilesRepository,
        appSettingsStorage: AppSettingsReader,
        networkSettingsStorage: NetworkSettingsReader,
        serviceCache: MMKV,
    ) {
        RuntimeContractResolver.warmUp(context)
        if (proxyFacade.isRemoteControllerActive()) {
            Timber.tag(TAG).i("Skip auto start: external controller mode active")
            proxyFacade.applyRemoteControllerState()
            return
        }
        if (AutoStartSessionGate.shouldSkipAutoStart()) {
            Timber.tag(TAG).i("Skip auto start: manual pause gate is active in current session")
            return
        }
        // B-50: actually occupy the execution gate (previously this only
        // peeked at isExecuting, so concurrent cold-start entries could all
        // run update + start). Only our own token is released, in finally,
        // and the post-update marker below is consumed only by the holder.
        val gateToken = AutoStartExecutionGate.tryAcquire(serviceCache)
        if (gateToken == null) {
            Timber.tag(TAG).i("Skip auto start: another auto-start sequence is executing")
            return
        }
        try {
            checkAndAutoStartLocked(
                context = context,
                featureStore = featureStore,
                proxyFacade = proxyFacade,
                profilesRepository = profilesRepository,
                appSettingsStorage = appSettingsStorage,
                networkSettingsStorage = networkSettingsStorage,
            )
        } finally {
            AutoStartExecutionGate.release(serviceCache, gateToken)
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun checkAndAutoStartLocked(
        context: Context,
        featureStore: FeatureStoreReader,
        proxyFacade: ProxyFacade,
        profilesRepository: ProfilesRepository,
        appSettingsStorage: AppSettingsReader,
        networkSettingsStorage: NetworkSettingsReader,
    ) {
        val isPostUpdateColdStart = featureStore.consumePostUpdateColdStartPending()

        val activeProfile =
            try {
                profilesRepository.queryActiveProfile()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Timber.tag(TAG).e(error, "Failed to load active profile")
                return
            }

        tryUpdateActiveProfileOnStart(
            appSettingsStorage = appSettingsStorage,
            profilesRepository = profilesRepository,
            activeProfile = activeProfile,
            isPostUpdateColdStart = isPostUpdateColdStart,
        )

        val automaticRestart = appSettingsStorage.automaticRestart.value
        if (!automaticRestart) {
            return
        }

        if (isAnyRuntimeActive(context, proxyFacade)) {
            Timber.tag(TAG).i("Skip auto start: a runtime session is already active")
            return
        }

        if (activeProfile == null) {
            Timber.tag(TAG).w("No active profile for auto start")
            return
        }

        val mode = networkSettingsStorage.runMode.value
        if (mode == RunMode.VpnService && VpnService.prepare(context) != null) {
            Timber.tag(TAG).i("Skip auto start: VPN permission is missing for Tun mode")
            return
        }

        // B-50: re-check immediately before setActive+start. The profile
        // update above can take seconds; a session that came up meanwhile
        // (user start, root session syncing late) must not be hit with
        // setActive (override broadcast + root reload) and a restart.
        if (isAnyRuntimeActive(context, proxyFacade)) {
            Timber.tag(TAG).i("Skip auto start: runtime became active during update")
            return
        }

        try {
            profilesRepository.setActiveProfile(activeProfile.uuid)
            proxyFacade.startProxy(mode)
            Timber.tag(TAG).i("Auto start ok: profile=${activeProfile.uuid}, mode=$mode")
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Timber.tag(TAG).e(error, "Auto start failed: ${error.message}")
        }
    }

    /**
     * B-50: liveness across all owners. The Facade snapshot alone can be
     * stale-idle while a root session is live, so also consult the local
     * service flag and the root status flow (seeded from the durable
     * root-written store and kept fresh by push updates; deliberately not
     * a binder query, which would bind/start the root service just to ask).
     * Starting/Stopping count as active: auto-start must not pile onto a
     * session that is already transitioning.
     */
    private fun isAnyRuntimeActive(context: Context, proxyFacade: ProxyFacade): Boolean {
        val snapshot = proxyFacade.runtimeSnapshot.value
        if (snapshot.phase.isActive) return true
        if (RuntimeContractResolver.localRuntimeStatus.serviceRunning) return true
        return RootTunStatusFlow.current(context).isSessionActive
    }

    // Fault barrier: profile auto update on start is best-effort; failure only logs a warning.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun tryUpdateActiveProfileOnStart(
        appSettingsStorage: AppSettingsReader,
        profilesRepository: ProfilesRepository,
        activeProfile: Profile?,
        isPostUpdateColdStart: Boolean,
    ) {
        when (
            AutoStartUpdatePolicy.decide(
                autoUpdateEnabled = appSettingsStorage.autoUpdateCurrentProfileOnStart.value,
                activeProfile = activeProfile,
                skipForPostUpdateColdStart = isPostUpdateColdStart,
            )
        ) {
            AutoStartUpdatePolicy.Decision.Proceed -> Unit
            AutoStartUpdatePolicy.Decision.AutoUpdateDisabled -> return
            AutoStartUpdatePolicy.Decision.SkipPostUpdateColdStart -> {
                Timber.tag(TAG).d("Skip auto update: post-update cold-start marker consumed")
                return
            }
            AutoStartUpdatePolicy.Decision.NoActiveProfile -> {
                Timber.tag(TAG).d("Skip auto update: no active profile")
                return
            }
            AutoStartUpdatePolicy.Decision.UnsupportedProfileType -> {
                Timber.tag(TAG)
                    .d("Skip auto update: unsupported profile type=${activeProfile?.type}")
                return
            }
            AutoStartUpdatePolicy.Decision.SkipColdStartReason -> return
        }

        val target = activeProfile ?: return
        try {
            profilesRepository.updateProfile(target.uuid)
            Timber.tag(TAG).i("Auto update on start ok: ${target.uuid}")
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            Timber.tag(TAG).w(error, "Auto update on start failed")
        }
    }
}
