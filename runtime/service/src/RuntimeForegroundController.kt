package com.suanran.dreambox.runtime.service

import android.annotation.SuppressLint
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.app.ServiceCompat
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.contract.ServiceBootstrapHolder
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.TrafficPushHub
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeSnapshot
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.service.android.IsolationGuardService
import com.suanran.dreambox.runtime.service.config.CoreRuntimeConfig
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.notification.ServiceNotificationManager
import com.suanran.dreambox.runtime.service.session.RuntimeHost
import com.suanran.dreambox.runtime.service.session.SessionRuntime
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import com.suanran.dreambox.runtime.service.session.transport.RuntimeTransport
import com.suanran.dreambox.runtime.service.shizuku.ShizukuManager
import com.suanran.dreambox.runtime.service.util.Log
import com.suanran.dreambox.runtime.service.util.sendClashStarted
import com.suanran.dreambox.runtime.service.util.sendClashStopped
import com.suanran.dreambox.runtime.service.util.sendProfileLoaded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

internal class RuntimeForegroundController(
    private val service: Service,
    private val scope: CoroutineScope,
    private val mode: RunMode,
    private val logScope: RuntimeStartupLogStore.Scope,
    private val notificationConfig: ServiceNotificationManager.Config,
    private val transportFactory: () -> RuntimeTransport,
    private val specFactory: suspend (Context) -> RuntimeSpec,
    private val logTag: String,
) {
    private val powerController by lazy { ServicePowerController(service) }
    private val notificationManager = ServiceNotificationManager(service, notificationConfig)
    private val startupLogStore = RuntimeStartupLogStore(service, logScope)

    private var notificationJob: Job? = null
    private var reloadJob: Job? = null
    private var reason: String? = null
    @Volatile
    private var stopRequested = false
    @Volatile
    private var destroyed = false

    /**
     * D-12 所有权代次：phase 存储每模式只有一个槽位，快速重启时启动器/
     * 替换实例可能已把槽位写成新的 Starting/Running。本实例在 onCreate
     * 领取代次，之后一切 phase 写入都先核对自己仍是当前所有者；旧实例
     * 的 onDestroy/迟到回调不得抹掉替换实例的状态。
     */
    private var ownerToken = 0L

    /** 本实例 markRuntimeStarting 时持久化的 startedAt，用于识别槽位是否已被替换实例重写。 */
    @Volatile
    private var ownedStartedAt: Long? = null

    private fun claimOwnership() {
        ownerToken = ownerGeneration.incrementAndGet()
        activeOwner.set(ownerToken)
    }

    private fun isCurrentOwner(): Boolean =
        ownerToken != 0L && activeOwner.get() == ownerToken

    /** 仅当本实例仍是 phase 槽位所有者时执行写入；已被替换则静默跳过。 */
    private inline fun markPhaseIfOwner(block: () -> Unit) {
        if (isCurrentOwner()) block()
    }
    /** 置于 onCreate 检测到遥控器接管时。系统仍会向本实例派发 onStartCommand，此实例不得再从那里启动通知更新。 */
    private var remoteStartRejected = false
    private lateinit var runtime: SessionRuntime
    private val isRuntimeInitialized: Boolean
        get() = ::runtime.isInitialized
    private val serviceStore by lazy { ServiceStore() }

    private val runtimeEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val pkg = service.packageName
            when (action) {
                // 仅激活订阅变更才重载：重载会瞬断网络，后台订阅触发的重载还会掐断批量更新中后续订阅的下载。
                Intents.actionProfileChanged(pkg) -> {
                    val changed = intent.getStringExtra(Intents.EXTRA_UUID)
                    if (changed == null || changed == serviceStore.activeProfile?.toString()) {
                        scheduleReload()
                    }
                }
                Intents.actionOverrideChanged(pkg) -> scheduleReload()
                Intents.actionClashRequestStop(pkg) -> {
                    if (stopRequested) return
                    reason = intent.getStringExtra(Intents.EXTRA_STOP_REASON)
                    stopRequested = true
                    reloadJob?.cancel()
                    reloadJob = null
                    // D-12：本实例若已被替换，停止广播是给替换实例的，
                    // 不得把它的 Starting/Running 改写成 Stopping。
                    markPhaseIfOwner { StatusProvider.markRuntimeStopping(mode) }
                    notificationJob?.cancel()
                    notificationJob = null
                    // 立即在主线程移除前台通知。
                    // 下方的IO协程可能在到达 stopForegroundService() 之前因作用域取消 (cancelAndJoinBlocking) 而被取消。
                    stopForegroundService()
                    scope.launch(Dispatchers.IO) {
                        // 先拉隔离守护再停主代理：守护接口建立会替换主 TUN，绑定应用全程被捕获，
                        // 避免主 TUN 先下、守护后起之间出现直连空窗。
                        if (mode == RunMode.VpnService) {
                            IsolationGuardService.refresh(service)
                        }
                        if (isRuntimeInitialized) {
                            // 审计 1.201：此前 runCatching{}.getOrNull() 会把 stop 抛异常的路径静默丢掉，
                            // 只有 Result 失败才处理；现在异常与 Result 失败都记失败并上报。
                            val stopResult = runCatching { runtime.stop(reason) }
                            val thrown = stopResult.exceptionOrNull()
                            if (thrown != null) {
                                val error = thrown.message ?: "$logTag runtime stop failed"
                                this@RuntimeForegroundController.reason = error
                                markPhaseIfOwner {
                                    StatusProvider.markRuntimeFailed(mode)
                                    service.sendClashStopped(error)
                                }
                                Log.e("$logTag runtime stop failed: $error")
                            } else {
                                val result = stopResult.getOrNull()
                                if (result?.success == false) {
                                    val error = result.error ?: "$logTag runtime stop failed"
                                    this@RuntimeForegroundController.reason = error
                                    markPhaseIfOwner {
                                        StatusProvider.markRuntimeFailed(mode)
                                        service.sendClashStopped(error)
                                    }
                                    Log.e("$logTag runtime stop failed: $error")
                                }
                            }
                        }
                        service.stopSelf()
                    }
                }
            }
        }
    }

    fun onCreate() {
        // D-12：在任何 phase 写入前领取所有权代次，旧实例此后的一切
        // phase 写入（onDestroy/迟到回调）都会因代次过期被跳过。
        claimOwnership()
        powerController.start()
        runCatching {
            // startForegroundService 后系统限时要求 startForeground 兑现，任何文件 IO 不得排在它前面。
            notificationManager.createChannel()
            service.startForeground(
                notificationConfig.notificationId,
                notificationManager.createInitialNotification(),
            )
            startupLogStore.append("$logTag service: startForeground done")

            if (ServiceBootstrapHolder.reader.isRemoteControllerActive()) {
                remoteStartRejected = true
                StatusProvider.markRuntimeIdle(mode)
                startupLogStore.append("$logTag service: skipped, remote controller active")
                service.stopSelf()
                return@runCatching
            }

            StatusProvider.clearLegacyStateFiles()
            StatusProvider.markRuntimeStarting(mode)
            ownedStartedAt = StatusProvider.queryRuntimeStartedAt(mode)
            CoreRuntimeConfig.applyCustomUserAgentIfPresent(service)

            runtime = SessionRuntime(
                screenOn = powerController.screenOn,
                powerController = powerController,
                host = object : RuntimeHost {
                    override val context: Context = service
                    override val mode: RunMode = this@RuntimeForegroundController.mode

                    override fun onStarting(spec: RuntimeSpec) = Unit

                    override fun onStarted(spec: RuntimeSpec) {
                        // D-12：旧会话迟到的 Started 不得覆盖替换实例的 phase。
                        markPhaseIfOwner {
                            StatusProvider.markRuntimeRunning(this@RuntimeForegroundController.mode)
                            service.sendClashStarted()
                        }
                    }

                    override fun onStopped(reason: String?) {
                        this@RuntimeForegroundController.reason = reason
                        markPhaseIfOwner {
                            StatusProvider.markRuntimeIdle(this@RuntimeForegroundController.mode)
                            service.sendClashStopped(reason)
                        }
                    }

                    override fun onProfileLoaded(profileUuid: String) {
                        service.sendProfileLoaded(UUID.fromString(profileUuid))
                    }

                    override fun onSnapshotChanged(snapshot: RuntimeSnapshot) = Unit
                    override fun onLogReady(ready: Boolean) = Unit
                    override fun onLogItem(log: LogMessage) = Unit

                    override fun reportFailure(error: String) {
                        reason = error
                        startupLogStore.append("$logTag failed=$error")
                        markPhaseIfOwner {
                            StatusProvider.markRuntimeFailed(this@RuntimeForegroundController.mode)
                            service.sendClashStopped(error)
                        }
                        Log.e("$logTag runtime failed: $error")
                        service.stopSelf()
                    }
                },
                transport = transportFactory(),
                scope = scope,
            )

            registerRuntimeReceiver()
            startupLogStore.append("$logTag service: receiver registered")
            scope.launch(Dispatchers.IO) {
                runCatching {
                    startupLogStore.append("$logTag spec: create begin")
                    val spec = specFactory(service.appContextOrSelf)
                    startupLogStore.append("$logTag spec: create done profile=${spec.profileUuid} overrides=${spec.overrideSpecs.size}")
                    val result = runtime.start(spec)
                    check(result.success) { result.error ?: "$logTag runtime start failed" }
                }.onFailure { error ->
                    // 作用域取消（服务销毁）不是启动失败，不得把 phase 打成
                    // Failed 覆盖替换实例的 Starting（D-12 同类）。
                    if (error !is CancellationException) {
                        reason = error.message ?: "$logTag runtime start failed"
                        startupLogStore.append("$logTag failed=$reason")
                        markPhaseIfOwner { StatusProvider.markRuntimeFailed(mode) }
                        service.stopSelf()
                    }
                }
            }
        }.onFailure { error ->
            reason = error.message ?: "$logTag runtime start failed"
            startupLogStore.append("$logTag failed=$reason")
            markPhaseIfOwner { StatusProvider.markRuntimeFailed(mode) }
            service.stopSelf()
        }
    }

    fun onStartCommand() {
        if (remoteStartRejected) {
            service.stopSelf()
            return
        }
        // D-13：onCreate 在 runtime 初始化前抛错（如 startForeground 失败）
        // 时系统仍会派发 onStartCommand；此前直接访问 runtime.telemetry*
        // 会 UninitializedPropertyAccessException 崩溃。未初始化/已销毁的
        // 实例只停自己，不启动通知更新、不写 phase。
        if (!isRuntimeInitialized || destroyed) {
            Log.w("$logTag onStartCommand ignored: runtime not initialized")
            service.stopSelf()
            return
        }
        if (notificationJob?.isActive != true) {
            notificationJob = notificationManager.startTrafficUpdate(
                scope = scope,
                trafficNow = runtime.telemetryTrafficNow,
                trafficTotal = runtime.telemetryTrafficTotal,
                screenOn = powerController.screenOn,
            )
        }
        // 启动器在每个启动请求前无条件标记"启动中"；对于针对已运行会话的可重入命令，这是唯一能将持久化阶段翻转回去的位置，否则它将卡在"启动中"状态。
        if (runtime.snapshot().running) {
            markPhaseIfOwner { StatusProvider.markRuntimeRunning(mode) }
        }
    }

    fun onDestroy() {
        destroyed = true
        runCatching { service.unregisterReceiver(runtimeEventsReceiver) }
        reloadJob?.cancel()
        reloadJob = null
        notificationJob?.cancel()
        notificationJob = null
        notificationManager.release()
        notificationManager.resetSpeedSmoothing()
        ShizukuManager.unbindUserService()
        stopForegroundService()
        // 同步重置流量数据以在重新启动服务前清除陈旧值。由于下方异步的 runtime.destroy() 可能在替代会话抢先获取核心所有权时被跳过，因此我们不能仅依赖 teardownCore() 方法。
        TrafficPushHub.reset()
        if (isRuntimeInitialized) {
            runtime.requestStop(reason)
            // 始终调用 destroy() 以保证核心清理（通过 teardownCore 执行 Clash.reset）。
            // 当 stopRequested 为 true 时，广播处理程序已经启动了一个 IO 协程来执行 runtime.stop()，但作用域取消（TunService 中的 cancelAndJoinBlocking）可能会在 teardownCore 完成前中断它。
            // 我们在作用域外的专用线程上运行 destroy，因此它不受作用域取消的影响。
            // destroy() 是幂等的——内部锁对并发调用进行串行化处理。
            // D-14：此前 withTimeoutOrNull(3000) 超时即取消 destroy，可能在
            // teardown 中段中断（核心未 reset、TUN fd 未关）。改为
            // NonCancellable 跑完 teardown，主线程只 join 等待上限；超时
            // 后守护线程继续跑完而不是被打断，仅记录日志。
            val destroyThread = Thread(
                {
                    runBlocking {
                        withContext(NonCancellable) { runtime.destroy() }
                    }
                },
                "runtime-destroy-guard",
            ).apply { isDaemon = true }
            destroyThread.start()
            runCatching { destroyThread.join(DESTROY_JOIN_TIMEOUT_MS) }
            if (destroyThread.isAlive) {
                Log.w(
                    "$logTag runtime destroy still running after " +
                        "${DESTROY_JOIN_TIMEOUT_MS}ms; teardown continues in background",
                )
            }
        }
        // D-12：phase 槽位每模式只有一个。仅当本实例仍是所有者、且槽位
        // startedAt 与本实例启动时一致（未被启动器为替换实例重写
        // Starting）时才清 Idle；否则槽位属于替换实例，绝不抹掉它的
        // Starting/Running。此前无条件 markIdle 正好抹掉替换状态。
        val phase = StatusProvider.queryRuntimePhase(mode)
        val slotStartedAt = StatusProvider.queryRuntimeStartedAt(mode)
        val ownedAt = ownedStartedAt
        val slotIsMine = isCurrentOwner() && if (ownedAt != null) {
            slotStartedAt == null || slotStartedAt == ownedAt
        } else {
            // 本实例从未标记 Starting（如遥控接管被拒）：槽位里的
            // Starting/Running 只能是替换实例的，只清 Stopping/Failed 残留。
            phase == RuntimePhase.Stopping || phase == RuntimePhase.Failed
        }
        if (phase.isNotIdle && slotIsMine) {
            StatusProvider.markRuntimeIdle(mode)
            service.sendClashStopped(reason)
        } else if (phase.isNotIdle) {
            Log.i("$logTag destroy: phase slot owned by replacement instance, leaving $phase")
        }
        startupLogStore.append("$logTag destroy")
        Log.i("$logTag destroyed: ${reason ?: "successfully"}")
        powerController.stop()
    }

    fun onTrimMemory() {
        Clash.forceGc()
    }

    fun onVpnRevoked() {
        if (stopRequested) return
        stopRequested = true
        reason = "VPN connection revoked by system"
        reloadJob?.cancel()
        reloadJob = null
        markPhaseIfOwner { StatusProvider.markRuntimeStopping(mode) }
        notificationJob?.cancel()
        notificationJob = null
        scope.launch(Dispatchers.IO) {
            if (isRuntimeInitialized) {
                // 审计 1.201：VPN 被系统回收时的 stop 失败此前全静默，现记日志。
                runCatching { runtime.stop(reason) }.onFailure {
                    Log.e("$logTag runtime stop failed on revoke: ${it.message}")
                }
            }
            stopForegroundService()
            service.stopSelf()
        }
    }

    private fun stopForegroundService() {
        ServiceCompat.stopForeground(service, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // 双保险：STOP_FOREGROUND_REMOVE 可能无法在所有Android版本上可靠取消ONGOING_EVENT通知。请显式取消。
        runCatching {
            val nm = service.getSystemService(Context.NOTIFICATION_SERVICE)
                as android.app.NotificationManager
            nm.cancel(notificationConfig.notificationId)
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerRuntimeReceiver() {
        val pkg = service.packageName
        val filter = IntentFilter().apply {
            addAction(Intents.actionProfileChanged(pkg))
            addAction(Intents.actionOverrideChanged(pkg))
            addAction(Intents.actionClashRequestStop(pkg))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            service.registerReceiver(runtimeEventsReceiver, filter, Service.RECEIVER_NOT_EXPORTED)
        } else {
            service.registerReceiver(runtimeEventsReceiver, filter)
        }
    }

    private fun scheduleReload() {
        if (stopRequested || destroyed) return
        if (!isRuntimeInitialized) {
            Log.w("$logTag reload ignored: runtime not initialized")
            return
        }
        // D-10：取消旧 reload 后必须等它收尾（session 侧在 NonCancellable
        // 里恢复旧会话或回滚）再构建新 spec。此前新 reload 的 spec 构建
        // 失败只记日志就 return，被取消的旧 reload 又假设“有新 reload
        // 接管”而不恢复，phase 卡 Starting、核心跑半成品配置。
        val previousJob = reloadJob
        previousJob?.cancel()
        reloadJob = scope.launch(Dispatchers.IO) {
            previousJob?.join()
            if (stopRequested || destroyed) return@launch
            startupLogStore.append("$logTag spec: reload create begin")
            val spec = try {
                specFactory(service.appContextOrSelf)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                handleReloadFailure(
                    error.message ?: "$logTag spec refresh failed",
                    stage = "spec refresh",
                )
                return@launch
            }
            startupLogStore.append("$logTag spec: reload create done profile=${spec.profileUuid} overrides=${spec.overrideSpecs.size}")

            val result = try {
                runtime.reload(spec)
            } catch (error: CancellationException) {
                // 取消语义归 session：有后继则交棒，无后继它已恢复/回滚。
                // 这里只传播取消，不写 phase，避免与后继/stop 竞写。
                throw error
            } catch (error: Exception) {
                handleReloadFailure(
                    error.message ?: "$logTag runtime reload failed",
                    stage = "reload",
                )
                return@launch
            }
            if (!result.success) {
                handleReloadFailure(
                    result.error ?: "$logTag runtime reload failed",
                    stage = "reload",
                )
            } else if (!stopRequested && !destroyed && runtime.snapshot().running) {
                markPhaseIfOwner { StatusProvider.markRuntimeRunning(mode) }
            }
        }
    }

    /**
     * D-10：reload 的 spec 构建或 reload 本身失败时，按 session 实际
     * snapshot 恢复持久化 phase，绝不留卡 Starting 或假 Running：
     * - 旧会话仍 Running（spec 失败未动核心，或 session 已恢复旧 spec）：
     *   phase 拉回 Running，服务继续用旧配置，不误报停止；
     * - session 已 Failed/Idle：phase 与之一致；
     * - snapshot 仍卡 Starting/Stopping 且无后继接管（本 job 就是后继
     *   且已失败）：markFailed 并停服务，让 teardown reset 核心，
     *   而不是让半成品配置继续跑且 UI 显示正常。
     * stop/destroy 进行中时 phase 归 stop 路径所有，这里不竞写。
     */
    private suspend fun handleReloadFailure(error: String, stage: String) {
        reason = error
        startupLogStore.append("$logTag failed=$error")
        Log.w("$logTag $stage failed: $error")
        if (stopRequested || destroyed || !isRuntimeInitialized) return
        // snapshot 仍 Starting/Stopping 时可能只是被取消的旧 reload 正在
        // 恢复旧会话、或初始 start 尚未完成；先等它落定再判定是否悬空，
        // 避免误杀正在恢复的会话。等待可被 stop/新 reload 取消。
        var snapshot = runtime.snapshot()
        var waitedMs = 0L
        while (
            !snapshot.running &&
            (snapshot.phase == RuntimePhase.Starting ||
                snapshot.phase == RuntimePhase.Stopping) &&
            waitedMs < RELOAD_SETTLE_TIMEOUT_MS &&
            !stopRequested && !destroyed
        ) {
            delay(RELOAD_SETTLE_POLL_MS)
            waitedMs += RELOAD_SETTLE_POLL_MS
            snapshot = runtime.snapshot()
        }
        if (stopRequested || destroyed) return
        when {
            snapshot.running -> markPhaseIfOwner {
                StatusProvider.markRuntimeRunning(mode)
            }
            snapshot.phase == RuntimePhase.Starting ||
                snapshot.phase == RuntimePhase.Stopping -> {
                markPhaseIfOwner {
                    StatusProvider.markRuntimeFailed(mode)
                    service.sendClashStopped(error)
                }
                service.stopSelf()
            }
            snapshot.phase == RuntimePhase.Failed -> markPhaseIfOwner {
                StatusProvider.markRuntimeFailed(mode)
            }
            else -> markPhaseIfOwner { StatusProvider.markRuntimeIdle(mode) }
        }
    }

    companion object {
        /** D-14：onDestroy 主线程等待 teardown 的上限；超时不打断 teardown。 */
        private const val DESTROY_JOIN_TIMEOUT_MS = 4_000L

        /** D-10：reload 失败后等待 session snapshot 落定的上限与轮询间隔。 */
        private const val RELOAD_SETTLE_TIMEOUT_MS = 30_000L
        private const val RELOAD_SETTLE_POLL_MS = 250L

        /** D-12：跨实例所有权代次。同一进程内新控制器领取后旧实例即过期。 */
        private val ownerGeneration = AtomicLong(0L)
        private val activeOwner = AtomicLong(0L)
    }
}
