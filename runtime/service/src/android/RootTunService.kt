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
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.contract.ServiceBootstrapHolder
import com.suanran.dreambox.core.model.profile.Imported
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.PollingTimers
import com.suanran.dreambox.core.util.PollingTimerSpecs
import com.suanran.dreambox.core.util.throttleWhenScreenOff
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.root.RootTunForegroundServiceContract
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.service.BaseService
import com.suanran.dreambox.runtime.service.R
import com.suanran.dreambox.runtime.service.ServicePowerController
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.notification.NotificationPresentation
import com.suanran.dreambox.runtime.service.notification.NotificationPresentationFactory
import com.suanran.dreambox.runtime.service.records.ImportedDao
import com.suanran.dreambox.runtime.service.root.RootTunServiceBridge
import com.suanran.dreambox.runtime.service.util.sendClashStarted
import com.suanran.dreambox.runtime.service.util.sendClashStopped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class RootTunService : BaseService() {
    private val notificationManager by lazy { NotificationManagerCompat.from(this) }
    private val powerController by lazy { ServicePowerController(this) }
    private var notificationJob: Job? = null

    /**
     * D-20：服务代次。ACTION_STOP 与每次 ACTION_START 都递增；通知轮询
     * 捕获启动时的代次，代次变化即退出 collect，避免 stop 后轮询 tick
     * 继续 query/发通知、与 stop 竞态复活前台服务。
     */
    @Volatile private var serviceGeneration = 0L

    /**
     * 越界子项(1)/D-23 残余：RootTunStatus 无 mode 字段，服务持有当前
     * root 模式供 syncStatus 写 phase 镜像。来源优先级见
     * [resolveRootMode]；默认 Tun 与旧行为一致。
     */
    @Volatile private var currentRootMode: RunMode = RunMode.Tun
    // 缓存终端节点，避免每次轮询都多走一次 root 桥接查询。
    private var currentNode: String? = null
    private var currentNodeUpdatedAt = 0L
    private var cachedProfile: Imported? = null
    private var cachedProfileUuid: java.util.UUID? = null
    private var cachedProfileAt = 0L

    override fun onCreate() {
        super.onCreate()
        powerController.start()
        createChannel()
    }

    /** 置于 onCreate 检测到遥控器接管时；系统仍会派发 onStartCommand，本实例不得启动通知更新。 */
    private var remoteStartRejected = false

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (remoteStartRejected && ServiceBootstrapHolder.reader.isRemoteControllerActive()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        remoteStartRejected = false
        when (intent?.action) {
            ACTION_STOP -> {
                // D-20：先递增代次并取消通知轮询，再停 root；旧实现只 launch
                // 停、不 stopSelf，轮询 tick 还会 queryStatus（曾经 bind 拉起
                // 刚停的 root 进程）并继续发前台通知。stop 完成后 stopSelf，
                // 不让前台服务空转。
                serviceGeneration++
                notificationJob?.cancel()
                notificationJob = null
                launch {
                    val result =
                        runCatching { RootTunServiceBridge.stop(appContextOrSelf) }
                    if (result.getOrNull()?.success != true) {
                        android.util.Log.w(
                            "RootTunService",
                            "ACTION_STOP stop not confirmed: " +
                                (result.getOrNull()?.error
                                    ?: result.exceptionOrNull()?.message),
                        )
                    }
                    // Root TUN 停后拉隔离守护，绑定应用不落回直连。
                    IsolationGuardService.refresh(appContextOrSelf)
                    stopSelf()
                }
                return START_NOT_STICKY
            }

            ACTION_START,
            null -> {
                val cachedStatus = RootTunStatusFlow.current(appContextOrSelf)
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(
                        NotificationPresentationFactory.createStatus(
                            profileName =
                                cachedStatus.profileName
                                    ?: FlyTxt.Service.Notification.UnknownProfile,
                            status = describeStatus(cachedStatus),
                        )
                    ),
                )
                // "根进程不再写入 service_cache 阶段镜像（单写入者规则）；在此处为其播种，以便该阶段在首次轮询到来前即可可见。"
                syncStatus(cachedStatus)
                if (ServiceBootstrapHolder.reader.isRemoteControllerActive()) {
                    remoteStartRejected = true
                    StatusProvider.markRuntimeIdle(RunMode.Tun)
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!cachedStatus.state.isActiveOrStopping && !cachedStatus.state.isRecovering) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (notificationJob?.isActive != true) {
                    // D-20：新轮询捕获新代次；ACTION_STOP 递增代次后旧轮询退出。
                    val generation = ++serviceGeneration
                    notificationJob =
                        launch(Dispatchers.Default) {
                            var startedBroadcastSent = false
                            var unreachableCount = 0
                            var lastStatus = cachedStatus

                            PollingTimers.ticks(PollingTimerSpecs.RootTunStatusNotification)
                                .throttleWhenScreenOff(powerController.screenOn)
                                .collect {
                                    if (generation != serviceGeneration) return@collect
                                    if (!powerController.screenOn.value) return@collect
                                    val snapshotResult = runCatching {
                                        RootTunServiceBridge.queryStatus(appContextOrSelf)
                                    }
                                    // D-20：query 期间收到 ACTION_STOP 时丢弃本轮
                                    // 结果，不 syncStatus/发通知覆盖停止状态。
                                    if (generation != serviceGeneration) return@collect
                                    val snapshot = snapshotResult.getOrNull()
                                    if (snapshot == null) {
                                        unreachableCount++
                                        val error = snapshotResult.exceptionOrNull()
                                        val fallbackStatus =
                                            RootTunStatusFlow.current(appContextOrSelf).takeIf {
                                                it.state != RuntimePhase.Idle ||
                                                    !it.profileName.isNullOrBlank() ||
                                                    !it.lastError.isNullOrBlank()
                                            } ?: lastStatus
                                        val title =
                                            fallbackStatus.profileName
                                                ?: FlyTxt.Service.Notification.UnknownProfile
                                        val content =
                                            if (unreachableCount >= 3) {
                                                describeStatus(
                                                    fallbackStatus.copy(
                                                        lastError =
                                                            fallbackStatus.lastError
                                                                ?: error?.message
                                                                ?: "State unavailable"
                                                    )
                                                )
                                            } else {
                                                error?.message ?: "Waiting for reconnect"
                                            }
                                        notificationManager.notify(
                                            NOTIFICATION_ID,
                                            buildNotification(
                                                NotificationPresentationFactory.createStatus(
                                                    profileName = title,
                                                    status = content,
                                                )
                                            ),
                                        )
                                        if (
                                            !fallbackStatus.state.isActiveOrStopping &&
                                                !fallbackStatus.state.isRecovering
                                        ) {
                                            stopSelf()
                                            return@collect
                                        }
                                        return@collect
                                    }

                                    unreachableCount = 0
                                    lastStatus = snapshot
                                    syncStatus(snapshot)

                                    if (
                                        snapshot.state == RuntimePhase.Running &&
                                            !startedBroadcastSent
                                    ) {
                                        sendClashStarted()
                                        startedBroadcastSent = true
                                    }

                                    if (
                                        snapshot.state == RuntimePhase.Idle ||
                                            snapshot.state == RuntimePhase.Failed
                                    ) {
                                        notificationManager.notify(
                                            NOTIFICATION_ID,
                                            buildNotification(
                                                NotificationPresentationFactory.createStatus(
                                                    profileName =
                                                        snapshot.profileName
                                                            ?: FlyTxt.Service.Notification
                                                                .UnknownProfile,
                                                    status = describeStatus(snapshot),
                                                )
                                            ),
                                        )
                                        stopSelf()
                                        return@collect
                                    }

                                    val profileName =
                                        snapshot.profileName
                                            ?: FlyTxt.Service.Notification.UnknownProfile
                                    val presentation =
                                        if (snapshot.state == RuntimePhase.Running) {
                                            buildTrafficPresentation(profileName)
                                        } else {
                                            NotificationPresentationFactory.createStatus(
                                                profileName = profileName,
                                                status = describeStatus(snapshot),
                                            )
                                        }
                                    notificationManager.notify(
                                        NOTIFICATION_ID,
                                        buildNotification(presentation),
                                    )
                                }
                        }
                }

                return START_STICKY
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        serviceGeneration++
        notificationJob?.cancel()
        notificationJob = null
        powerController.stop()

        val snapshot = RootTunStatusFlow.current(appContextOrSelf)
        if (!snapshot.state.isActiveOrStopping) {
            StatusProvider.markRuntimeIdle(RunMode.Tun)
            sendClashStopped(snapshot.lastError)
        }

        super.onDestroy()
    }

    private suspend fun buildTrafficPresentation(profileName: String): NotificationPresentation {
        val now =
            runCatching { RootTunServiceBridge.queryTrafficNow(appContextOrSelf) }.getOrDefault(0L)
        val total =
            runCatching { RootTunServiceBridge.queryTrafficTotal(appContextOrSelf) }.getOrDefault(0L)
        return NotificationPresentationFactory.createRunning(
            profileName = profileName,
            profile = resolveProfile(),
            currentNode = resolveNodeName(),
            trafficNow = now,
            trafficTotal = total,
        )
    }

    private fun resolveProfile(): Imported? {
        val active = ServiceStore().activeProfile ?: return null
        val now = SystemClock.elapsedRealtime()
        if (active == cachedProfileUuid && now - cachedProfileAt < PROFILE_REFRESH_MS) {
            return cachedProfile
        }
        cachedProfileUuid = active
        cachedProfileAt = now
        // 读取订阅会反序列化整个存储列表，故按 uuid + TTL 缓存。
        cachedProfile = ImportedDao.queryByUUID(active)
        return cachedProfile
    }

    private suspend fun resolveNodeName(): String? {
        val now = SystemClock.elapsedRealtime()
        if (now - currentNodeUpdatedAt < NODE_REFRESH_MS) {
            return currentNode
        }
        currentNodeUpdatedAt = now
        runCatching {
            // 单次桥接调用取回全部组再本地解析，避免逐组跨进程往返。
            val groups = RootTunServiceBridge.queryAllProxyGroups(appContextOrSelf)
            currentNode = NotificationPresentationFactory.resolveNodeName(
                queryGroups = { names -> groups.filter { it.name in names } },
                queryGroupNames = { groups.map { it.name } },
            )
        }
        return currentNode
    }

    private fun buildNotification(presentation: NotificationPresentation): Notification {
        val contentIntent =
            PendingIntent.getActivity(
                this,
                0,
                Intent().apply {
                    component = Components.PROXY_SHEET_ACTIVITY
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        val stopIntent =
            PendingIntent.getService(
                this,
                1,
                Intent(this, RootTunService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(presentation.title)
            .setContentText(presentation.content)
            .setSubText(presentation.subText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(presentation.expandedText).setSummaryText(presentation.subText))
            .setSmallIcon(R.drawable.ic_logo_service)
            .setColor(getColor(R.color.color_flycat))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, FlyTxt.Service.Tile.ClickToStopProxy, stopIntent)
            .build()
    }

    private fun createChannel() {
        notificationManager.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        notificationManager.createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(CHANNEL_NAME)
                .build()
        )
    }

    /**
     * 按实际 root 模式写 phase 镜像。旧实现恒写 Tun，Ebpf 会话的
     * phase 槽模式错位（queryRuntimePhase(Ebpf) 恒 Idle、磁贴/清理
     * 按 Tun 误判）。
     */
    private fun syncStatus(status: RootTunStatus) {
        val mode = resolveRootMode(status)
        when (status.state) {
            RuntimePhase.Idle -> StatusProvider.markRuntimeIdle(mode)
            RuntimePhase.Starting -> StatusProvider.markRuntimeStarting(mode)
            RuntimePhase.Running -> StatusProvider.markRuntimeRunning(mode)
            RuntimePhase.Stopping -> StatusProvider.markRuntimeStopping(mode)
            RuntimePhase.Failed -> StatusProvider.markRuntimeFailed(mode)
        }
    }

    /**
     * 实际模式来源（RootTunStatus 无 mode 字段，只能对账推导）：
     * 1. phase 单槽中已活跃的 Tun/Ebpf 模式最可信——运行中用户改
     *    配置模式不影响已运行会话，且本服务首次 sync 后槽即由此维护；
     * 2. 槽空且状态活跃（首次 sync/槽被回收）：取配置模式，Ebpf
     *    内核未激活时启动方（Bridge/Controller）已降级 Tun，此处同
     *    口径降级，避免把实际 Tun 会话写进 Ebpf 槽；
     * 3. Idle/Failed 且槽空：用服务持有的 [currentRootMode] 清自己
     *    写过的槽（markRuntimeIdle 本身清单槽、与模式无关，Failed
     *    槽的模式才有意义）。
     * 残余：服务新实例 + 槽已清 + 配置已切 Vpn 时无从得知实际是
     * Ebpf，只能回退持有值 Tun；根治需 RootTunStatus 增加 mode
     * 字段（runtime/api 与 root 侧发布方，越界未改）。
     */
    private fun resolveRootMode(status: RootTunStatus): RunMode {
        listOf(RunMode.Ebpf, RunMode.Tun)
            .firstOrNull { mode -> StatusProvider.queryRuntimePhase(mode).isNotIdle }
            ?.let { slotMode ->
                currentRootMode = slotMode
                return slotMode
            }
        if (status.state.isActiveOrStopping) {
            val configured =
                runCatching { ServiceBootstrapHolder.reader.runMode }.getOrNull()
            if (configured == RunMode.Tun || configured == RunMode.Ebpf) {
                val effective =
                    if (
                        configured == RunMode.Ebpf &&
                            !com.suanran.dreambox.core.kernel.KernelManager
                                .isEbpfKernelActive(appContextOrSelf)
                    ) {
                        RunMode.Tun
                    } else {
                        configured
                    }
                currentRootMode = effective
                return effective
            }
        }
        return currentRootMode
    }

    private fun describeStatus(status: RootTunStatus): String =
        when (status.state) {
            RuntimePhase.Starting -> "Starting..."
            RuntimePhase.Running -> FlyTxt.Service.Notification.Running
            RuntimePhase.Stopping -> "Stopping..."
            RuntimePhase.Failed -> "Failed: ${status.lastError ?: "unknown error"}"
            RuntimePhase.Idle -> "Stopped"
        }

    companion object : RootTunForegroundServiceContract {
        private const val ACTION_START = "com.suanran.dreambox.ROOT_TUN_SERVICE_START"

        /**
         * 越界子项(2)：公开停止 action 供 ClashManager.requestClashStop
         * 引用，消除其私有重复字符串常量 ROOT_TUN_ACTION_STOP
         * （ClashManager.kt:111，越界文件待改引用本常量）。
         */
        const val ACTION_STOP = "com.suanran.dreambox.ROOT_TUN_SERVICE_STOP"
        private const val NOTIFICATION_ID = 1003
        private const val CHANNEL_ID = "flycat_root_tun_service"
        private const val CHANNEL_NAME = "FlyCat RootTun Service"
        // 解析终端节点走 root 桥接查询，节点仅在用户切换时变化，故缓存放宽。
        private const val NODE_REFRESH_MS = 10_000L
        // 订阅用量信息变化不频繁，缓存避免每次刷新全量反序列化订阅列表。
        private const val PROFILE_REFRESH_MS = 10_000L
        // Pre-rebrand channel id, deleted on channel creation to avoid an orphaned entry.
        private const val LEGACY_CHANNEL_ID = "clash_root_tun_service"

        override fun start(context: Context) {
            val intent = Intent(context, RootTunService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        override fun stop(context: Context) {
            context.stopService(Intent(context, RootTunService::class.java))
        }
    }
}
