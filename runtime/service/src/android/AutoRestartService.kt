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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.suanran.dreambox.core.contract.ServiceBootstrapHolder
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.core.util.coroutine.StartupTaskCoordinator
import com.suanran.dreambox.runtime.api.contract.AutoStartUpdatePolicy
import com.suanran.dreambox.runtime.api.contract.ProxyServiceContracts
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.service.R
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.profile.ProfileManager
import com.suanran.dreambox.runtime.service.root.EbpfBridgeMigration
import com.suanran.dreambox.runtime.service.root.RootTunServiceBridge
import com.suanran.dreambox.runtime.service.session.RuntimeServiceLauncher
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import com.suanran.dreambox.runtime.service.util.RuntimeActivationAwaiter
import com.suanran.dreambox.runtime.service.util.RuntimeActivationResult
import com.suanran.dreambox.runtime.service.util.RuntimeActivationState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

class AutoRestartService : Service() {
    companion object {
        private const val TAG = "AutoRestartService"
        private const val NOTIFICATION_ID = 1101
        private const val CHANNEL_ID = "auto_restart_channel"
        const val EXTRA_REASON = "auto_restart_reason"
        const val REASON_BOOT_COMPLETED = "boot_completed"
        const val REASON_PACKAGE_REPLACED = "package_replaced"
        const val REASON_RUNTIME_RECOVERY = "runtime_recovery"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val bootstrap get() = ServiceBootstrapHolder.reader
    // 保留 delegate 本体，onDestroy 不强制创建从未用过的 ProfileManager。
    private val profileManagerDelegate = lazy { ProfileManager(applicationContext) }
    private val profileManager by profileManagerDelegate
    private val foregroundStarted = AtomicBoolean(false)
    private val foregroundLock = Any()
    private val activationAwaiter = RuntimeActivationAwaiter()

    /**
     * D-38 新旧 job 并发防护：代次 + 串行双保险。
     * 新 onStartCommand 递增代次并 cancel 旧 job，但旧 job 内的
     * NonCancellable 订阅更新、binder 阻塞调用不可取消——[autoStartMutex]
     * 保证 checkAndAutoStart 全程串行，新 job 等旧 job 真正退出后才
     * 启动，绝不双启动；代次检查点让旧 job 在不可取消段结束后立即
     * 放弃（不再启动/清理新 job 的运行时），旧 job finally 也不清
     * 新 job 的 auto-start 标记、不拆其前台态。
     */
    private val autoStartGeneration = AtomicLong(0L)
    private val autoStartMutex = Mutex()
    private var autoStartJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!ensureForegroundStarted()) {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ensureForegroundStarted()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        bootstrap.markAutoStartStarted()

        val generation = autoStartGeneration.incrementAndGet()
        autoStartJob?.cancel()
        autoStartJob = serviceScope.launch {
            val reason = intent?.getStringExtra(EXTRA_REASON).orEmpty().ifBlank { "unknown" }
            try {
                // 串行：旧 job 的不可取消段未结束时新 job 在此等待
                // （等待本身可取消，被更新的触发取代时直接放弃）。
                autoStartMutex.withLock {
                    checkAndAutoStart(reason, generation)
                }
            } catch (error: CancellationException) {
                // 被更新的触发取代属正常合并，不记失败、不做清理：
                // 运行时所有权已移交新 job。
                throw error
            } catch (error: Exception) {
                Timber.tag(TAG).e(error, "Auto start failed: ${error.message}")
            } finally {
                // D-38：仅最新代次才清标记/拆前台态。旧 job finally
                // 清掉新 job 标记会让 RuntimeRecoveryWorker 误判无
                // auto-start 在飞而重复拉起。stopSelf(startId) 由系统
                // 按 startId 守卫，旧 startId 不会误停新请求。
                if (generation == autoStartGeneration.get()) {
                    bootstrap.clearAutoStart()
                    ServiceCompat.stopForeground(
                        this@AutoRestartService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                }
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    /**
     * D-38：锁内完成 startForeground 才返回。第二调用者（onCreate 与
     * onStartCommand 竞争等）阻塞等第一次真完成并看到其结果，旧实现
     * CAS 失败直接返回 true，调用方以为前台已起、实际可能尚未起或
     * 已失败，FGS 时限内未 startForeground 会被系统杀。
     */
    private fun ensureForegroundStarted(): Boolean =
        synchronized(foregroundLock) {
            if (foregroundStarted.get()) return true
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                foregroundStarted.set(true)
                return true
            }
            createNotificationChannel()
            val notification = createNotification()
            val started =
                runCatching {
                        val foregroundFlags =
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                            } else {
                                0
                            }
                        startForeground(NOTIFICATION_ID, notification, foregroundFlags)
                    }
                    .recoverCatching {
                        // Some vendors reject special-use type at runtime; fallback to the default call.
                        startForeground(NOTIFICATION_ID, notification)
                    }
                    .onFailure { error ->
                        Timber.tag(TAG).e(error, "Failed to start foreground for auto-restart service")
                    }
                    .isSuccess
            // 仅真成功才置位；失败保持 false，后续调用者可重试。
            foregroundStarted.set(started)
            started
        }

    /** D-38 代次检查点：已被更新触发取代时放弃，不启动/不清理新运行时。 */
    private fun ensureCurrentGeneration(generation: Long) {
        if (generation != autoStartGeneration.get()) {
            throw CancellationException("Auto start superseded by newer trigger")
        }
    }

    private suspend fun checkAndAutoStart(reason: String, generation: Long) {
        if (!bootstrap.automaticRestart) {
            // 代理不自启时隔离守护仍要就位：绑定应用在开机后也保持断网。
            IsolationGuardService.refresh(this)
            return
        }
        if (bootstrap.isRemoteControllerActive()) {
            Timber.tag(TAG).i("Skip auto start: remote controller mode active")
            return
        }
        if (AutoStartSessionGate.shouldSkipAutoStart()) {
            Timber.tag(TAG).i("Skip auto start: manual pause gate is active in current session")
            IsolationGuardService.refresh(this)
            return
        }

        // 在APK替换后清理遗留的eBPF桥接状态
        if (reason == REASON_PACKAGE_REPLACED) {
            runCatching { EbpfBridgeMigration.clearLegacyBridgeState() }
        }

        StartupTaskCoordinator.awaitWarmup()
        ensureCurrentGeneration(generation)
        val skipUpdateOnPostUpdateColdStart = bootstrap.consumePostUpdateColdStartPending()

        val activeProfile = profileManager.queryActive()
        if (activeProfile == null) {
            Timber.tag(TAG).w("No active profile for auto start")
            IsolationGuardService.refresh(this)
            return
        }

        // 订阅更新内部 NonCancellable：被取代时更新可完成，但其后
        // 必须放弃启动，交给新 job（串行锁保证不并发双启动）。
        tryUpdateActiveProfileOnStart(
            activeProfile = activeProfile,
            reason = reason,
            skipForPostUpdateColdStart = skipUpdateOnPostUpdateColdStart,
        )
        ensureCurrentGeneration(generation)

        val startupSource =
            when (reason) {
                REASON_BOOT_COMPLETED -> ProxyServiceContracts.SOURCE_AUTO_RESTART_BOOT
                REASON_PACKAGE_REPLACED -> ProxyServiceContracts.SOURCE_AUTO_RESTART_REPLACED
                else -> ProxyServiceContracts.SOURCE_AUTO_RESTART
            }
        when (bootstrap.runMode) {
            RunMode.VpnService -> {
                if (VpnService.prepare(this) != null) {
                    Timber.tag(TAG).i("Skip auto start: VPN permission is missing for Tun mode")
                    // D-09：代理起不来，守护必须接管。VPN 权限缺失时
                    // 守护 TUN 建立会失败并走特权全断兜底（D-02），
                    // 仍须 refresh 触发该兜底，不能直接 return 留直连。
                    IsolationGuardService.refresh(this)
                    return
                }
                RuntimeServiceLauncher.start(this, RunMode.VpnService, startupSource)
            }
            RunMode.Tun, RunMode.Ebpf -> {
                val result = RootTunServiceBridge.start(this, bootstrap.runMode)
                if (!result.success) {
                    // 启动明确失败、代理未运行：守护接管后再如实报错。
                    IsolationGuardService.refresh(this)
                    error(result.error ?: "RootTun/eBPF auto start failed")
                }
            }
        }

        // binder 阻塞的启动调用不可取消：返回后先验代次，被取代则
        // 不再 await/cleanup，新 job 会幂等重走启动与激活等待。
        ensureCurrentGeneration(generation)
        val activationResult =
            runCatching { awaitRuntimeActivation(bootstrap.runMode) }
                .getOrElse { error ->
                    // 取消（被新触发取代）不 cleanup：运行时所有权在新 job，
                    // 旧 job 停掉它会与新 job 启动竞态。
                    if (error is CancellationException) throw error
                    cleanupIncompleteRuntime(bootstrap.runMode, generation)
                    throw error
                }
        val logScope = RuntimeStartupLogStore.scopeForMode(bootstrap.runMode)
        val startupLogStore = RuntimeStartupLogStore(this, logScope)
        when (activationResult) {
            is RuntimeActivationResult.Running -> {
                startupLogStore.append("${logScope.tag} auto-start: running reason=$reason")
                Timber.tag(TAG)
                    .i(
                        "Auto start active: reason=$reason profile=${activeProfile.name}, " +
                            "mode=${bootstrap.runMode}"
                    )
            }
            is RuntimeActivationResult.Failed -> {
                ensureCurrentGeneration(generation)
                cleanupIncompleteRuntime(bootstrap.runMode, generation)
                val message = activationResult.error ?: "runtime entered Failed"
                startupLogStore.append(
                    "${logScope.tag} auto-start: failed reason=$reason error=$message"
                )
                error(message)
            }
            is RuntimeActivationResult.TimedOut -> {
                val timeoutMessage =
                    "runtime activation timed out in ${activationResult.lastState.phase}" +
                        activationResult.lastState.error?.let { ": $it" }.orEmpty()
                startupLogStore.append(
                    "${logScope.tag} auto-start: timeout reason=$reason " +
                        "phase=${activationResult.lastState.phase} " +
                        "error=${activationResult.lastState.error}"
                )

                // Vpn startup may outlive the activation await window. Do not force-stop the
                // runtime on timeout; otherwise we can cancel a still-progressing session and
                // surface a misleading perpetual "connecting" loop.
                if (bootstrap.runMode == RunMode.VpnService) {
                    // Vpn 可能仍在启动：不 cleanup、也不 refresh 守护
                    // （守护 VPN 建立会回收正在启动的主 VPN）。
                    Timber.tag(TAG).w("Auto start timeout ignored for Vpn: $timeoutMessage")
                    return
                }

                ensureCurrentGeneration(generation)
                cleanupIncompleteRuntime(bootstrap.runMode, generation)
                error(timeoutMessage)
            }
        }
    }

    private suspend fun awaitRuntimeActivation(mode: RunMode): RuntimeActivationResult =
        activationAwaiter.await(mode) {
            when (mode) {
                RunMode.Tun, RunMode.Ebpf ->
                    RootTunServiceBridge.queryStatus(this)
                        .also(RootTunStatusFlow::update)
                        .let { status ->
                            RuntimeActivationState(
                                phase = status.state,
                                error = status.lastError,
                            )
                        }
                RunMode.VpnService ->
                    RuntimeActivationState(
                        phase = StatusProvider.queryRuntimePhase(mode),
                    )
            }
        }

    private suspend fun cleanupIncompleteRuntime(mode: RunMode, generation: Long) {
        // D-38：旧代次不得清理新 job 的运行时。
        ensureCurrentGeneration(generation)
        when (mode) {
            RunMode.Tun, RunMode.Ebpf -> {
                runCatching { RootTunServiceBridge.stop(this) }
                RootTunService.stop(this)
                StatusProvider.markRuntimeIdle(mode)
                // D-09/D-38：停 root 后拉守护接管（RootTunService.stop
                // 只是 stopService，不走 ACTION_STOP 的 refresh）。
                // activation 失败/超时 cleanup 同走此路。
                IsolationGuardService.refresh(this)
            }
            RunMode.VpnService -> {
                val source = StatusProvider.queryRuntimeRequestSource()
                val autoSources =
                    setOf(
                        ProxyServiceContracts.SOURCE_AUTO_RESTART,
                        ProxyServiceContracts.SOURCE_AUTO_RESTART_BOOT,
                        ProxyServiceContracts.SOURCE_AUTO_RESTART_REPLACED,
                    )
                if (source !in autoSources) {
                    Timber.tag(TAG)
                        .i(
                            "Skip cleanupIncompleteRuntime for Vpn: request source already switched to $source"
                        )
                    return
                }
                RuntimeServiceLauncher.stop(this, mode)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun tryUpdateActiveProfileOnStart(
        activeProfile: Profile,
        reason: String,
        skipForPostUpdateColdStart: Boolean,
    ) {
        when (
            AutoStartUpdatePolicy.decide(
                autoUpdateEnabled = bootstrap.autoUpdateCurrentProfileOnStart,
                activeProfile = activeProfile,
                skipForPostUpdateColdStart = skipForPostUpdateColdStart,
                startupReason = reason,
                coldStartReasons = setOf(REASON_BOOT_COMPLETED, REASON_PACKAGE_REPLACED),
            )
        ) {
            AutoStartUpdatePolicy.Decision.Proceed -> Unit
            AutoStartUpdatePolicy.Decision.AutoUpdateDisabled -> return
            AutoStartUpdatePolicy.Decision.SkipPostUpdateColdStart -> {
                Timber.tag(TAG).d("Skip auto update: post-update cold-start marker consumed")
                return
            }
            AutoStartUpdatePolicy.Decision.SkipColdStartReason -> {
                Timber.tag(TAG).d("Skip auto update on cold-start reason=$reason")
                return
            }
            AutoStartUpdatePolicy.Decision.UnsupportedProfileType -> {
                Timber.tag(TAG)
                    .d("Skip boot update: unsupported profile type=${activeProfile.type}")
                return
            }
            AutoStartUpdatePolicy.Decision.NoActiveProfile -> return
        }

        try {
            profileManager.update(activeProfile.uuid, null)
            Timber.tag(TAG).i("Boot update ok: ${activeProfile.uuid}")
        } catch (error: Exception) {
            // fault barrier: best-effort boot update goes through the core fetch bridge; any
            // failure must not block the auto restart itself.
            Timber.tag(TAG).w(error, "Boot update failed")
        }
    }

    private fun createNotificationChannel() {
        val channel =
            NotificationChannel(
                    CHANNEL_ID,
                    "Auto Restart Service",
                    NotificationManager.IMPORTANCE_LOW,
                )
                .apply {
                    description = "Used to restart proxy service automatically"
                    setShowBadge(false)
                }
        val notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FlyCat")
            .setContentText("Checking auto-start...")
            .setSmallIcon(R.drawable.ic_logo_service)
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        bootstrap.clearAutoStart()
        if (profileManagerDelegate.isInitialized()) {
            profileManager.close()
        }
        serviceScope.cancel()
        super.onDestroy()
    }
}
