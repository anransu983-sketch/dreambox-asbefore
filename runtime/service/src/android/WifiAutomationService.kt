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
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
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
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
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
    private var foregroundFailed = false
    // D-40: generation counters + a shared mutex make "switch profile then
    // start/stop" atomic with respect to newer observations. Cancelling the
    // stabilization delay is fine; once the action section starts it runs in
    // NonCancellable under [applyMutex], so a cancel can no longer land
    // between switchProfileIfNeeded and startVpnIfPossible, and a newer
    // observation's action cannot interleave with the older one.
    private val applyGeneration = AtomicLong(0)
    private val simGeneration = AtomicLong(0)
    private val applyMutex = Mutex()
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
        // D-40: location-type FGS can throw (missing background-location
        // permission / FGS start restrictions). Crashing here takes the
        // whole process down; fail closed instead: no automation, stop.
        val foregroundStarted =
            runCatching { startForegroundNotification() }
                .onFailure { error ->
                    Timber.w(error, "Wi-Fi automation startForeground failed; stopping service")
                }
                .isSuccess
        if (!foregroundStarted) {
            foregroundFailed = true
            stopSelf()
            return
        }
        ContextCompat.registerReceiver(
            this,
            runtimeEventsReceiver,
            IntentFilter(Intents.actionClashStarted(packageName)),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (foregroundFailed) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val wifiEnabled = settings.wifiAutomationEnabled.value
        val simEnabled = settings.simAutomationEnabled.value
        if ((!wifiEnabled && !simEnabled) || settings.runMode.value != RunMode.VpnService) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // D-40: turning one automation off while the other keeps the service
        // alive must stop the now-disabled observer and drop its pending
        // action; previously the stale observer kept firing rules.
        if (wifiEnabled) {
            if (observer == null) {
                observer = WifiSsidObserver(this, ::onSsidObservation).also(WifiSsidObserver::start)
            } else {
                observer?.refresh()
            }
        } else {
            applyGeneration.incrementAndGet()
            applyJob?.cancel()
            applyJob = null
            observer?.stop()
            observer = null
            // Keep the last known observation: SIM automation consults it
            // for Wi-Fi priority, and overwriting it here would either
            // unblock SIM rules on Wi-Fi or block them off Wi-Fi.
        }
        if (simEnabled) {
            if (simObserver == null) {
                simObserver = SimDataObserver(this, ::onSimChanged).also(SimDataObserver::start)
            } else {
                simObserver?.refresh()
            }
        } else {
            simGeneration.incrementAndGet()
            simApplyJob?.cancel()
            simApplyJob = null
            simObserver?.stop()
            simObserver = null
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
        val generation = applyGeneration.incrementAndGet()
        applyJob?.cancel()
        applyJob =
            serviceScope.launch {
                delay(RULE_STABILIZATION_MILLIS)
                // D-40: the action section is NonCancellable and serialized;
                // a newer observation supersedes this one only before the
                // section starts (generation check), never halfway through
                // switch+start.
                withContext(NonCancellable) {
                    applyMutex.withLock {
                        if (generation == applyGeneration.get()) {
                            applyRule(observation)
                        }
                    }
                }
            }
    }

    private fun onSimChanged(subscriptionId: Int) {
        val generation = simGeneration.incrementAndGet()
        simApplyJob?.cancel()
        simApplyJob =
            serviceScope.launch {
                delay(RULE_STABILIZATION_MILLIS)
                val shouldRestore =
                    withContext(NonCancellable) {
                        applyMutex.withLock {
                            if (generation == simGeneration.get()) {
                                applySimRule(subscriptionId)
                            } else {
                                false
                            }
                        }
                    }
                // Selection restore polls for runtime readiness and must not
                // hold applyMutex (it would block Wi-Fi rules); it re-checks
                // its generation each round instead.
                if (shouldRestore) {
                    restoreSimSelections(subscriptionId, generation)
                }
            }
    }

    /**
     * 双卡自动切（1.220）：蜂窝数据下按数据卡切配置并按卡恢复手动选择。
     * 连着 Wi-Fi 时 Wi-Fi 规则优先，本规则不动作；切卡不关代理。
     */
    /** Returns true when per-SIM selection restore should follow. */
    private suspend fun applySimRule(subscriptionId: Int): Boolean {
        if (!settings.simAutomationEnabled.value || settings.runMode.value != RunMode.VpnService) return false
        if (proxyControl.isRemoteControllerActive()) return false
        if (subscriptionId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return false
        if (lastWifiObservation !is WifiSsidObservation.NoWifi) return false
        val rule =
            settings.simAutomationRules.value.firstOrNull { it.subscriptionId == subscriptionId }
                ?: return false
        switchProfileIfNeeded(rule.profileUuid)
        startVpnIfPossible()
        return true
    }

    /**
     * 按卡恢复手动选择：节点不在当前配置时 patch 返回 false，记忆保留不删。
     *
     * D-40: first write the per-SIM selections into the global manual-selection
     * memory, so the runtime's own startup restore (which reads exactly that
     * memory) converges on the same nodes instead of racing/overwriting a
     * bare patchSelector. Then poll for runtime readiness with a bounded
     * deadline instead of relying on two fixed delays (1.5s/4s) that could
     * both elapse before the core was up.
     */
    private suspend fun restoreSimSelections(subscriptionId: Int, generation: Long) {
        val profileUuid = profileRepository.queryActiveProfile()?.uuid ?: return
        val selections = SelectionDao.querySimSelections(profileUuid, subscriptionId)
        if (selections.isEmpty()) return
        // Only promote to global memory while this SIM is still the data SIM;
        // upsertManualSelection also mirrors into the current SIM's scope, so
        // writing after another switch would pollute that SIM's memory.
        if (SimDataObserver.currentDataSubscriptionId(this) == subscriptionId) {
            withContext(Dispatchers.IO) {
                selections.forEach { (group, node) ->
                    runCatching { SelectionDao.upsertManualSelection(profileUuid, group, node) }
                        .onFailure { error ->
                            Timber.w(error, "SIM automation manual-memory write failed: $group")
                        }
                }
            }
        }
        val deadlineMillis = System.currentTimeMillis() + SIM_RESTORE_TIMEOUT_MILLIS
        while (System.currentTimeMillis() < deadlineMillis) {
            if (generation != simGeneration.get()) return
            if (!settings.simAutomationEnabled.value) return
            if (lastWifiObservation !is WifiSsidObservation.NoWifi) return
            if (StatusProvider.isRuntimeActive(RunMode.VpnService)) {
                var allPatched = true
                for ((group, node) in selections) {
                    val patched =
                        runCatching {
                                withContext(Dispatchers.IO) { Clash.patchSelector(group, node) }
                            }
                            .getOrDefault(false)
                    if (!patched) allPatched = false
                }
                Timber.i(
                    "SIM automation restore: subId=$subscriptionId selections=$selections ok=$allPatched"
                )
                if (allPatched) return
                // Nodes may still be loading from providers; retry until the
                // deadline rather than giving up after a fixed attempt count.
                delay(SIM_RESTORE_RETRY_MILLIS)
            } else {
                delay(SIM_RESTORE_POLL_MILLIS)
            }
        }
        Timber.w(
            "SIM automation restore timed out: subId=$subscriptionId selections=$selections"
        )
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
                    applySsidAction(rule.action, rule.profileUuid, observation.ssid)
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

    private suspend fun applySsidAction(
        action: WifiAutomationAction,
        profileUuid: String?,
        ssid: String,
    ) {
        when (action) {
            WifiAutomationAction.Start -> {
                switchProfileIfNeeded(profileUuid)
                startVpnIfPossible()
            }

            // D-40: Stop drops the VPN to direct traffic, so an SSID name
            // match alone is not enough — a same-name evil-twin AP must not
            // be able to trigger it. Verify the connected network's identity
            // (BSSID / security type) against a trust-on-first-use pin.
            WifiAutomationAction.Stop -> {
                if (verifyTrustedWifiForStop(ssid)) {
                    stopVpn()
                } else {
                    Timber.w(
                        "Wi-Fi automation Stop skipped: untrusted network identity for SSID rule"
                    )
                }
            }
        }
    }

    /**
     * TOFU identity pin for Stop rules. The rule model stores only an SSID
     * (core/feature own that schema), so the pin lives here: on first sight of
     * a secured network we record its security type and BSSID; later Stop
     * actions require either a pinned BSSID or the same non-open security
     * type (mesh APs / replaced routers keep working, while an open
     * evil-twin with the same SSID — the realistic spoof, since a secured
     * saved network only auto-connects when credentials match — is refused).
     * Open networks never trigger Stop, and unknown identity fails closed.
     */
    @Suppress("DEPRECATION")
    private fun verifyTrustedWifiForStop(ssid: String): Boolean {
        val info = currentWifiInfo(ssid) ?: run {
            Timber.w("Wi-Fi automation Stop skipped: current Wi-Fi identity unavailable")
            return false
        }
        val bssid =
            info.bssid
                ?.lowercase()
                ?.takeUnless { it == REDACTED_BSSID || it == ZERO_BSSID || it.isBlank() }
        val securityType =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { info.currentSecurityType }.getOrDefault(SECURITY_UNKNOWN)
            } else {
                SECURITY_UNKNOWN
            }
        if (securityType == SECURITY_OPEN) {
            Timber.w("Wi-Fi automation Stop skipped: open network cannot trigger Stop")
            return false
        }
        if (bssid == null && securityType == SECURITY_UNKNOWN) {
            Timber.w("Wi-Fi automation Stop skipped: BSSID and security type both unavailable")
            return false
        }
        val pins =
            runCatching { MMKV.mmkvWithID(PIN_STORE_ID, MMKV.MULTI_PROCESS_MODE) }
                .getOrElse { error ->
                    Timber.w(error, "Wi-Fi automation Stop skipped: pin store unavailable")
                    return false
                }
        val stored = pins.decodeString(ssid)
        if (stored == null) {
            pins.encode(ssid, encodePin(securityType, listOfNotNull(bssid)))
            Timber.i("Wi-Fi automation pinned network identity for SSID rule (first sight)")
            return true
        }
        val (pinnedSecurity, pinnedBssids) = decodePin(stored)
        if (bssid != null && bssid in pinnedBssids) return true
        if (securityType > SECURITY_OPEN && securityType == pinnedSecurity) {
            // Same secured network, new AP (mesh/roam/replaced router):
            // extend the pin, bounded.
            if (bssid != null && pinnedBssids.size < MAX_PINNED_BSSIDS) {
                pins.encode(ssid, encodePin(pinnedSecurity, pinnedBssids + bssid))
            }
            return true
        }
        if (pinnedSecurity == SECURITY_UNKNOWN && pinnedBssids.isEmpty()) {
            // Pin was recorded without usable identity; re-pin now that we
            // have some, rather than refusing forever.
            pins.encode(ssid, encodePin(securityType, listOfNotNull(bssid)))
            return true
        }
        Timber.w(
            "Wi-Fi automation Stop skipped: identity mismatch " +
                "(security=$securityType pinnedSecurity=$pinnedSecurity bssidKnown=${bssid != null})"
        )
        return false
    }

    @Suppress("DEPRECATION")
    private fun currentWifiInfo(ssid: String): WifiInfo? {
        val wifiManager = getSystemService(WifiManager::class.java)
        wifiManager?.connectionInfo
            ?.takeIf { WifiSsidObserver.normalizeSsid(it.ssid) == ssid }
            ?.let { return it }
        val connectivity = getSystemService(ConnectivityManager::class.java) ?: return null
        return runCatching {
                connectivity.allNetworks.firstNotNullOfOrNull { network ->
                    val capabilities = connectivity.getNetworkCapabilities(network)
                    if (
                        capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    ) {
                        (capabilities.transportInfo as? WifiInfo)
                            ?.takeIf { WifiSsidObserver.normalizeSsid(it.ssid) == ssid }
                    } else {
                        null
                    }
                }
            }
            .getOrNull()
    }

    private fun encodePin(securityType: Int, bssids: List<String>): String =
        "$securityType|${bssids.joinToString(",")}"

    private fun decodePin(stored: String): Pair<Int, List<String>> {
        val parts = stored.split("|", limit = 2)
        val security = parts.getOrNull(0)?.toIntOrNull() ?: SECURITY_UNKNOWN
        val bssids =
            parts.getOrNull(1)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }
                ?: emptyList()
        return security to bssids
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
        private const val SIM_RESTORE_TIMEOUT_MILLIS = 30_000L
        private const val SIM_RESTORE_POLL_MILLIS = 500L
        private const val SIM_RESTORE_RETRY_MILLIS = 1_000L
        private const val PIN_STORE_ID = "wifi_automation_pins"
        private const val MAX_PINNED_BSSIDS = 16
        private const val REDACTED_BSSID = "02:00:00:00:00:00"
        private const val ZERO_BSSID = "00:00:00:00:00:00"
        // WifiInfo.SECURITY_TYPE_OPEN / SECURITY_TYPE_UNKNOWN values; literals
        // because the constants only exist on API 31+.
        private const val SECURITY_OPEN = 0
        private const val SECURITY_UNKNOWN = -1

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
