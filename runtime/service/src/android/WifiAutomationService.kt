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

package com.suanran.dreambox.runtime.service.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.telephony.SubscriptionManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.model.WifiAutomationAction
import com.suanran.dreambox.core.model.WifiAutomationFallbackAction
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.contract.ProxyControlContract
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
import com.suanran.dreambox.runtime.api.wifi.WifiSsidObservation
import com.suanran.dreambox.runtime.service.R
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.session.RuntimeServiceLauncher
import com.suanran.dreambox.runtime.service.records.SelectionDao
import com.suanran.dreambox.runtime.service.sim.SimDataObserver
import com.suanran.dreambox.runtime.service.wifi.WifiSsidObserver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

/**
 * User-started foreground service that keeps SSID monitoring alive when the VPN is stopped.
 * It intentionally has no boot receiver: background-location permission is not part of v1.
 */
class WifiAutomationService : Service(), KoinComponent {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val settings: NetworkSettingsReader by inject()
    private val proxyControl: ProxyControlContract by inject()
    private val profileRepository: ProfileRepositoryContract by inject()
    private var observer: WifiSsidObserver? = null
    private var simObserver: SimDataObserver? = null
    private var lastWifiObservation: WifiSsidObservation = WifiSsidObservation.NoWifi
    private var applyJob: Job? = null
    private var simApplyJob: Job? = null
    private val runtimeEventsReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intents.actionClashStarted(packageName)) {
                    observer?.refresh()
                    simObserver?.refresh()
                }
            }
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        ContextCompat.registerReceiver(
            this,
            runtimeEventsReceiver,
            IntentFilter(Intents.actionClashStarted(packageName)),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val wifiEnabled = settings.wifiAutomationEnabled.value
        val simEnabled = settings.simAutomationEnabled.value
        if ((!wifiEnabled && !simEnabled) || settings.runMode.value != RunMode.VpnService) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (wifiEnabled) {
            if (observer == null) {
                observer = WifiSsidObserver(this, ::onSsidObservation).also(WifiSsidObserver::start)
            } else {
                observer?.refresh()
            }
        }
        if (simEnabled) {
            if (simObserver == null) {
                simObserver = SimDataObserver(this, ::onSimChanged).also(SimDataObserver::start)
            } else {
                simObserver?.refresh()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        applyJob?.cancel()
        simApplyJob?.cancel()
        observer?.stop()
        observer = null
        simObserver?.stop()
        simObserver = null
        runCatching { unregisterReceiver(runtimeEventsReceiver) }
        serviceScope.cancel()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun onSsidObservation(observation: WifiSsidObservation) {
        lastWifiObservation = observation
        applyJob?.cancel()
        applyJob =
            serviceScope.launch {
                delay(RULE_STABILIZATION_MILLIS)
                applyRule(observation)
            }
    }

    private fun onSimChanged(subscriptionId: Int) {
        simApplyJob?.cancel()
        simApplyJob =
            serviceScope.launch {
                delay(RULE_STABILIZATION_MILLIS)
                applySimRule(subscriptionId)
            }
    }

    /**
     * 双卡自动切（1.220）：蜂窝数据下按数据卡切配置并按卡恢复手动选择。
     * 连着 Wi-Fi 时 Wi-Fi 规则优先，本规则不动作；切卡不关代理。
     */
    private suspend fun applySimRule(subscriptionId: Int) {
        if (!settings.simAutomationEnabled.value || settings.runMode.value != RunMode.VpnService) return
        if (proxyControl.isRemoteControllerActive()) return
        if (subscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return
        if (lastWifiObservation !is WifiSsidObservation.NoWifi) return
        val rule =
            settings.simAutomationRules.value.firstOrNull { it.subscriptionId == subscriptionId }
                ?: return
        switchProfileIfNeeded(rule.profileUuid)
        startVpnIfPossible()
        restoreSimSelections(subscriptionId)
    }

    /** 按卡恢复手动选择：节点不在当前配置时 patch 返回 false，记忆保留不删。 */
    private suspend fun restoreSimSelections(subscriptionId: Int) {
        val profileUuid = profileRepository.queryActiveProfile()?.uuid ?: return
        val selections = SelectionDao.querySimSelections(profileUuid, subscriptionId)
        if (selections.isEmpty()) return
        for (attemptDelay in longArrayOf(1_500L, 4_000L)) {
            delay(attemptDelay)
            if (!StatusProvider.isRuntimeActive(RunMode.VpnService)) continue
            var allPatched = true
            for ((group, node) in selections) {
                val patched =
                    runCatching {
                            kotlinx.coroutines.withContext(Dispatchers.IO) {
                                Clash.patchSelector(group, node)
                            }
                        }
                        .getOrDefault(false)
                if (!patched) allPatched = false
            }
            Timber.i(
                "SIM automation restore: subId=$subscriptionId selections=$selections ok=$allPatched"
            )
            if (allPatched) return
        }
    }

    private suspend fun applyRule(observation: WifiSsidObservation) {
        if (!settings.wifiAutomationEnabled.value || settings.runMode.value != RunMode.VpnService) return
        if (proxyControl.isRemoteControllerActive()) return

        when (observation) {
            is WifiSsidObservation.Connected -> {
                val rule =
                    settings.wifiAutomationRules.value.firstOrNull { it.ssid == observation.ssid }
                if (rule == null) {
                    applyFallbackAction(
                        settings.wifiAutomationOtherWifiAction.value,
                        settings.wifiAutomationOtherWifiProfileUuid.value.ifBlank { null },
                    )
                } else {
                    applySsidAction(rule.action, rule.profileUuid)
                }
            }

            WifiSsidObservation.NoWifi ->
                applyFallbackAction(
                    settings.wifiAutomationNoWifiAction.value,
                    settings.wifiAutomationNoWifiProfileUuid.value.ifBlank { null },
                )
            WifiSsidObservation.Unavailable -> Unit
        }
    }

    private suspend fun applySsidAction(action: WifiAutomationAction, profileUuid: String?) {
        when (action) {
            WifiAutomationAction.Start -> {
                switchProfileIfNeeded(profileUuid)
                startVpnIfPossible()
            }

            WifiAutomationAction.Stop -> stopVpn()
        }
    }

    private suspend fun switchProfileIfNeeded(profileUuid: String?) {
        if (profileUuid == null) return
        val uuid = runCatching { UUID.fromString(profileUuid) }.getOrNull() ?: return
        val profile = profileRepository.queryProfileByUUID(uuid) ?: return
        if (!profile.active) {
            profileRepository.setActiveProfile(uuid)
        }
    }

    private suspend fun applyFallbackAction(action: WifiAutomationFallbackAction, profileUuid: String?) {
        when (action) {
            WifiAutomationFallbackAction.Keep -> Unit
            WifiAutomationFallbackAction.Start -> {
                switchProfileIfNeeded(profileUuid)
                startVpnIfPossible()
            }

            WifiAutomationFallbackAction.Stop -> stopVpn()
        }
    }

    private fun startVpnIfPossible() {
        if (StatusProvider.isRuntimeActive(RunMode.VpnService)) return
        if (VpnService.prepare(this) != null) {
            Timber.i("Wi-Fi automation skipped start: VPN permission missing")
            return
        }
        runCatching {
            RuntimeServiceLauncher.start(
                this,
                RunMode.VpnService,
                RuntimeServiceLauncher.SOURCE_WIFI_AUTOMATION,
            )
        }
            .onFailure { error -> Timber.w(error, "Wi-Fi automation start failed") }
    }

    private fun stopVpn() {
        runCatching { RuntimeServiceLauncher.stop(this, RunMode.VpnService) }
            .onFailure { error -> Timber.w(error, "Wi-Fi automation stop failed") }
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.wifi_automation_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                )
            )
        }
        val notification =
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_logo_service)
                .setContentTitle(getString(R.string.wifi_automation_notification_title))
                .setContentText(getString(R.string.wifi_automation_notification_text))
                .setOngoing(true)
                .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "wifi_automation"
        private const val NOTIFICATION_ID = 1102
        private const val RULE_STABILIZATION_MILLIS = 1_500L

        fun start(context: Context) {
            val appContext = context.applicationContext
            runCatching {
                appContext.startForegroundService(Intent(appContext, WifiAutomationService::class.java))
            }
                .onFailure { error -> Timber.w(error, "Start Wi-Fi automation service failed") }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            appContext.stopService(Intent(appContext, WifiAutomationService::class.java))
        }
    }
}
