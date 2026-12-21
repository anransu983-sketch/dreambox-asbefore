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

package com.suanran.dreambox.runtime.service.root

import android.content.Intent
import android.os.IBinder
import com.suanran.dreambox.core.Global
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.root.RootTunJson
import com.suanran.dreambox.runtime.api.root.RootTunLogChunk
import com.suanran.dreambox.runtime.api.root.RootTunOperationResult
import com.suanran.dreambox.runtime.api.root.RootTunStartRequest
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.session.SessionRuntime
import com.suanran.dreambox.runtime.service.session.spec.RuntimeOperationResult
import com.suanran.dreambox.runtime.service.session.spec.SessionRuntimeSpecFactory
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import com.suanran.dreambox.runtime.service.session.transport.RootTunTransport
import com.suanran.dreambox.service.root.IRootTunService
import com.suanran.dreambox.service.root.IRootTunStateObserver
import com.tencent.mmkv.MMKV
import android.content.ContextWrapper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

class RootTunRootService : ContextWrapper(null) {
    companion object {
        const val PROTOCOL_VERSION = 2
        private const val CLIENT_DEATH_GRACE_MS = 15_000L
        private const val BINDER_CALL_TIMEOUT_MS = 5_000L
        private const val LIFECYCLE_TIMEOUT_MS = 60_000L
        private const val LIFECYCLE_QUEUE_TIMEOUT_MS = 60_000L
        private const val MAX_CONCURRENT_QUERY_CALLS = 4

        @Volatile var expectedClientUid: Int = -1
    }
    private lateinit var runtime: SessionRuntime

    @Volatile private var lastRunMode: RunMode = RunMode.Tun
    private lateinit var stateStore: RootTunStateStore
    private lateinit var startupLogStore: RuntimeStartupLogStore
    private lateinit var runtimeSpecFactory: SessionRuntimeSpecFactory
    private lateinit var runtimeHost: RootTunRuntimeHost

    // D-22：生命周期长调用与查询分开限流。旧实现共用 4 许可信号量，4 个并发
    // start/reload/healthCheck 即可饿死全部查询；生命周期串行化（1 许可）也避免
    // start/stop/reload 在 binder 层并发交错（session 内部另有锁兜底）。
    private val lifecycleSemaphore = Semaphore(1)
    private val querySemaphore = Semaphore(MAX_CONCURRENT_QUERY_CALLS)

    // D-22：binder 调用在后台 scope 执行，超时只放弃等待、不取消操作本身。
    // 旧实现 withTimeoutOrNull 直接取消 runtime.start/reload，session 取消语义是
    // rollback 拆线——一次慢启动超时即把正在建立的会话拆掉。后台任务持有信号量
    // 许可直至真正完成，后续同类调用排队（有界）而非并发涌入。
    private val binderScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val binder =
        object : IRootTunService.Stub() {
            override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
                val callingUid = android.os.Binder.getCallingUid()
                if (callingUid != 0 && callingUid != expectedClientUid) return false
                return super.onTransact(code, data, reply, flags)
            }

            override fun getProtocolVersion(): Int = PROTOCOL_VERSION

            override fun registerClient(token: android.os.IBinder) {
                clientToken = token
                runCatching {
                    token.linkToDeath(
                        {
                            if (clientToken === token) {
                                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                                    { if (clientToken === token) scheduleShutdown() },
                                    CLIENT_DEATH_GRACE_MS,
                                )
                            }
                        },
                        0,
                    )
                }
            }

            override fun startRootTun(requestJson: String): String =
                // D-22：decodeRequest/createSpec 异常编码为失败结果，不以异常回客户端
                // （客户端把 RemoteException 当连接失败会触发整套 binder 恢复）。
                runCatching { startRootTunInternal(requestJson) }
                    .getOrElse { encodeFailure("start", it) }

            private fun startRootTunInternal(requestJson: String): String {
                val request = decodeRequest(requestJson)
                startupLogStore.append(
                    "ROOT_TUN root-service: binder branch=start source=${request.source} mode=${request.mode}"
                )
                val spec = createSpec("start", request.mode)
                val previousMode = lastRunMode
                lastRunMode = request.mode
                startupLogStore.append(
                    "ROOT_TUN root-service: binder branch=start transport=${spec.transportFingerprint}"
                )
                // D-22：已在运行且传输/模式/profile/override/staticPlan 指纹全同才跳过。
                // 旧实现只比 transportFingerprint，换订阅/改覆写后重复 start 被误跳过、
                // 新配置永不生效；同传输但配置指纹变化走 reload（不断线整轮重启），
                // 传输或模式变化走 start（session 内部 stop+start）。
                val snapshot = runtimeHost.statePublisher.snapshot()
                if (
                    snapshot.state == RuntimePhase.Running &&
                        snapshot.runtimeReady &&
                        previousMode == request.mode &&
                        snapshot.transportFingerprint == spec.transportFingerprint
                ) {
                    val sameConfig =
                        snapshot.profileUuid == spec.profileUuid &&
                            snapshot.profileFingerprint == spec.profileFingerprint &&
                            snapshot.overrideFingerprint == spec.effectiveFingerprint &&
                            snapshot.staticPlanFingerprint == spec.staticPlanFingerprint
                    if (sameConfig) {
                        startupLogStore.append(
                            "ROOT_TUN root-service: start already running same transport+config, skip"
                        )
                        return encodeResult(RuntimeOperationResult(success = true))
                    }
                    startupLogStore.append(
                        "ROOT_TUN root-service: start same transport, config changed, reload"
                    )
                    val reloadResult = lifecycleTimed { runtime.reload(spec) }
                    if (reloadResult?.success == true) publishSpecFingerprints(spec)
                    return reloadResult?.let { encodeResult(it) } ?: encodeTimeoutResult()
                }
                runtimeHost.statePublisher.update(
                    runtimeHost.statePublisher.snapshot()
                        .copy(
                            state = RuntimePhase.Starting,
                            running = true,
                            profileUuid = spec.profileUuid,
                            profileName = spec.profileName,
                            runtimeReady = false,
                            controllerReady = true,
                            startedAt = System.currentTimeMillis(),
                            staticPlanFingerprint = spec.staticPlanFingerprint,
                            transportFingerprint = spec.transportFingerprint,
                            overrideFingerprint = spec.effectiveFingerprint,
                            profileFingerprint = spec.profileFingerprint,
                            lastError = null,
                        )
                )
                val startResult = lifecycleTimed { runtime.start(spec) }
                if (startResult?.success == true) {
                    publishSpecFingerprints(spec)
                    if (spec.runMode == RunMode.Ebpf) {
                        startupLogStore.append("ROOT_TUN root-service: eBPF mode — native listener is part of mihomo process")
                    }
                }
                if (startResult?.success == false && spec.runMode == RunMode.Ebpf) {
                    startupLogStore.append("ROOT_TUN root-service: eBPF start failed — ${startResult.error}")
                    val hint = "Consider switching to Root TUN mode if eBPF is not supported on this kernel."
                    val enhanced = startResult.error?.let { "$it\n$hint" } ?: hint
                    return encodeResult(startResult.copy(error = enhanced))
                }
                return startResult?.let { encodeResult(it) } ?: encodeTimeoutResult()
            }

            override fun restartRootTun(requestJson: String): String =
                runCatching { restartRootTunInternal(requestJson) }
                    .getOrElse { encodeFailure("restart", it) }

            private fun restartRootTunInternal(requestJson: String): String {
                val request = decodeRequest(requestJson)
                startupLogStore.append(
                    "ROOT_TUN root-service: binder branch=restart source=${request.source} mode=${request.mode}"
                )
                val spec = createSpec("restart", request.mode)
                lastRunMode = request.mode
                runtimeHost.statePublisher.update(
                    runtimeHost.statePublisher.snapshot().copy(
                        state = RuntimePhase.Starting,
                        runtimeReady = false,
                        lastError = null,
                    )
                )
                val restartResult = lifecycleTimed { runtime.restart(spec) }
                if (restartResult?.success == true) {
                    publishSpecFingerprints(spec)
                    if (spec.runMode == RunMode.Ebpf) {
                        startupLogStore.append("ROOT_TUN root-service: eBPF mode — native listener active")
                    }
                }
                return restartResult?.let { encodeResult(it) } ?: encodeTimeoutResult()
            }

            override fun reloadActiveProfile(requestJson: String): String =
                runCatching { reloadActiveProfileInternal(requestJson) }
                    .getOrElse { encodeFailure("reload", it) }

            private fun reloadActiveProfileInternal(requestJson: String): String {
                val request = decodeRequest(requestJson)
                startupLogStore.append(
                    "ROOT_TUN root-service: binder branch=reload source=${request.source} mode=${request.mode}"
                )
                // D-22：尊重 request.mode。旧实现用 lastRunMode 建 spec，模式切换
                // （Tun<->Ebpf）经 reload 永不生效；模式变化或传输指纹变化走 restart。
                val modeChanged = request.mode != lastRunMode
                val spec = createSpec("reload", request.mode)
                lastRunMode = request.mode
                val currentTransport = runtimeHost.statePublisher.snapshot().transportFingerprint
                return if (
                    modeChanged ||
                        (currentTransport != null && currentTransport != spec.transportFingerprint)
                ) {
                    startupLogStore.append(
                        "ROOT_TUN root-service: binder branch=reload action=restart modeChanged=$modeChanged currentTransport=$currentTransport nextTransport=${spec.transportFingerprint}"
                    )
                    val restartResult = lifecycleTimed { runtime.restart(spec) }
                    if (restartResult?.success == true) publishSpecFingerprints(spec)
                    restartResult?.let { encodeResult(it) } ?: encodeTimeoutResult()
                } else {
                    startupLogStore.append(
                        "ROOT_TUN root-service: binder branch=reload action=reload currentTransport=$currentTransport nextTransport=${spec.transportFingerprint}"
                    )
                    val reloadResult = lifecycleTimed { runtime.reload(spec) }
                    if (reloadResult?.success == true) publishSpecFingerprints(spec)
                    reloadResult?.let { encodeResult(it) } ?: encodeTimeoutResult()
                }
            }

            override fun stopRootTun(): String =
                runCatching {
                    val result = lifecycleTimed { runtime.stop() } ?: return encodeTimeoutResult()
                    if (result.success) {
                        scheduleShutdown()
                    }
                    encodeResult(result)
                }.getOrElse { encodeFailure("stop", it) }

            override fun queryStatus(): String =
                // 廉价的 MMKV 快照读，不占查询信号量；异常时如实报 Failed，不假报 Idle/Running。
                runCatching {
                    RootTunJson.Default.encodeToString(
                        RootTunStatus.serializer(),
                        runtimeHost.statePublisher.snapshot(),
                    )
                }.getOrElse {
                    RootTunJson.Default.encodeToString(
                        RootTunStatus.serializer(),
                        RootTunStatus(
                            state = RuntimePhase.Failed,
                            lastError = "queryStatus failed: ${it.message}",
                        ),
                    )
                }

            override fun queryTunnelStateJson(): String =
                binderTimed {
                    RootTunJson.Default.encodeToString(
                        com.suanran.dreambox.core.model.tunnel.TunnelState.serializer(),
                        runtime.queryTunnelState(),
                    )
                } ?: "{}"

            override fun queryTrafficNow(): Long = binderTimed { runtime.queryTrafficNow() } ?: 0L

            override fun queryTrafficTotal(): Long =
                binderTimed { runtime.queryTrafficTotal() } ?: 0L

            override fun queryConnectionsJson(): String =
                binderTimed {
                    RootTunJson.Default.encodeToString(
                        com.suanran.dreambox.core.model.ConnectionSnapshot.serializer(),
                        runtime.queryConnections(),
                    )
                } ?: RootTunJson.Default.encodeToString(
                    com.suanran.dreambox.core.model.ConnectionSnapshot.serializer(),
                    com.suanran.dreambox.core.model.ConnectionSnapshot(),
                )

            override fun queryConnectionsOverviewJson(): String =
                binderTimed {
                    RootTunJson.Default.encodeToString(
                        com.suanran.dreambox.core.model.ConnectionOverviewSnapshot.serializer(),
                        runtime.queryConnectionsOverview(),
                    )
                } ?: RootTunJson.Default.encodeToString(
                    com.suanran.dreambox.core.model.ConnectionOverviewSnapshot.serializer(),
                    com.suanran.dreambox.core.model.ConnectionOverviewSnapshot(),
                )

            override fun queryAllProxyGroupsJson(excludeNotSelectable: Boolean): String =
                binderTimed {
                    RootTunJson.Default.encodeToString(
                        ListSerializer(com.suanran.dreambox.core.model.proxy.ProxyGroup.serializer()),
                        runtime.queryAllProxyGroups(excludeNotSelectable),
                    )
                } ?: "[]"

            override fun queryProxyGroupNamesJson(excludeNotSelectable: Boolean): String =
                binderTimed {
                    RootTunJson.Default.encodeToString(
                        ListSerializer(String.serializer()),
                        runtime.queryProxyGroupNames(excludeNotSelectable),
                    )
                } ?: "[]"

            override fun queryProxyGroupJson(name: String, sort: String): String =
                binderTimed {
                    RootTunJson.Default.encodeToString(
                        com.suanran.dreambox.core.model.proxy.ProxyGroup.serializer(),
                        runtime.queryProxyGroup(
                            name,
                            com.suanran.dreambox.core.model.proxy.ProxySort.valueOf(sort),
                        ),
                    )
                } ?: RootTunJson.Default.encodeToString(
                    com.suanran.dreambox.core.model.proxy.ProxyGroup.serializer(),
                    com.suanran.dreambox.core.model.proxy.ProxyGroup(
                        name = name,
                        type = "",
                        proxies = emptyList(),
                        now = "",
                    ),
                )

            override fun queryProvidersJson(): String =
                binderTimed {
                    RootTunJson.Default.encodeToString(
                        ListSerializer(com.suanran.dreambox.core.model.Provider.serializer()),
                        runtime.queryProviders(),
                    )
                } ?: "[]"

            // D-22：以下动作此前不经 binderTimed、无超时，核心挂死时 binder 线程池耗尽。
            // 超时/异常一律回 false（fail-closed，不假报已切换/已关闭）。
            override fun patchSelector(group: String, name: String): Boolean =
                binderTimed { runtime.patchSelector(group, name) } ?: false

            override fun patchForceSelector(group: String, name: String): Boolean =
                binderTimed { runtime.patchForceSelector(group, name) } ?: false

            override fun closeConnection(id: String): Boolean =
                binderTimed { runtime.closeConnection(id) } ?: false

            override fun closeAllConnections() {
                binderTimed { runtime.closeAllConnections() }
            }

            override fun healthCheck(group: String): String? = binderTimed { runtime.healthCheck(group) }

            override fun healthCheckProxy(group: String, proxyName: String): String = binderTimed { runtime.healthCheckProxy(group, proxyName) } ?: "{\"delay\":-1}"

            override fun updateProvider(type: String, name: String): String? = binderTimed { runtime.updateProvider(type, name) }

            override fun requestStop() {
                runCatching { runtime.requestStop() }
                lifecycleTimed { runtime.stop() }
                scheduleShutdown()
            }

            override fun queryRecentLogsJson(sinceSeq: Long): String = binderTimed {
                val chunk = runtime.queryRecentLogsJson(sinceSeq)
                RootTunJson.Default.encodeToString(
                    RootTunLogChunk.serializer(),
                    RootTunLogChunk(nextSeq = chunk.nextSeq, items = chunk.items),
                )
            } ?: RootTunJson.Default.encodeToString(
                RootTunLogChunk.serializer(),
                RootTunLogChunk(nextSeq = sinceSeq, items = emptyList()),
            )

            override fun appendStartupLog(text: String) {
                runCatching { startupLogStore.append(text) }
            }

            override fun registerStateObserver(observer: IRootTunStateObserver) {
                runtimeHost.statePublisher.register(observer)
            }

            override fun unregisterStateObserver(observer: IRootTunStateObserver) {
                runtimeHost.statePublisher.unregister(observer)
            }
        }

    fun onCreate() {
        // 1.222：先落一行日志再做其它初始化，文件存在即证明根进程走到了服务创建。
        startupLogStore = RuntimeStartupLogStore(this, RuntimeStartupLogStore.Scope.ROOT_TUN)
        startupLogStore.append("ROOT_TUN root-service: onCreate begin")
        // D-25：expectedClientUid 未被入口设置时（如 libsu RootService 路径实例化，
        // 无人写静态字段），从包 context 推导应用 uid，避免默认 -1 时客户端被
        // onTransact 误拒（仅 uid 0 可调）。推导失败保持 -1（fail-closed）。
        if (expectedClientUid < 0) {
            expectedClientUid =
                runCatching { applicationInfo.uid }.getOrNull()?.takeIf { it > 0 }
                    ?: runCatching {
                        packageManager.getApplicationInfo(packageName, 0).uid
                    }.getOrNull()?.takeIf { it > 0 }
                    ?: -1
        }
        Global.init(this)
        MMKV.disableProcessModeChecker()
        MMKV.initialize(this)
        stateStore = RootTunStateStore(this)
        runtimeSpecFactory = SessionRuntimeSpecFactory(this)
        runtimeHost = RootTunRuntimeHost(this, RootTunStatePublisher(stateStore))
        startupLogStore.append("ROOT_TUN root-service: onCreate")
        runtime = SessionRuntime(host = runtimeHost, transport = RootTunTransport())
    }

    @Volatile private var clientToken: android.os.IBinder? = null

    private fun scheduleShutdown() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            runCatching { onDestroy() }
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    fun onBind(intent: Intent): IBinder = binder

    fun onDestroy() {
        EbpfBridgeMigration.clearLegacyBridgeState()
        if (this::runtime.isInitialized) {
            runtime.requestStop("runtime destroyed")
            // 销毁路径排队/执行都缩短：scheduleShutdown 随后 killProcess 兜底，
            // 不能让主 looper 被排队等待长时间占住。
            binderTimed(
                timeoutMs = 10_000L,
                semaphore = lifecycleSemaphore,
                queueTimeoutMs = 5_000L,
            ) { runtime.destroy() }
        }
    }

    private fun decodeRequest(requestJson: String): RootTunStartRequest =
        RootTunJson.Default.decodeFromString(RootTunStartRequest.serializer(), requestJson)

    private fun createSpec(action: String, mode: RunMode = RunMode.Tun): RuntimeSpec {
        startupLogStore.append("ROOT_TUN root-service: spec create begin action=$action mode=$mode")
        val spec = when (mode) {
            RunMode.Tun -> runtimeSpecFactory.createRootTunSpec()
            RunMode.Ebpf -> runtimeSpecFactory.createEbpfSpec()
            else -> error("Root service does not support mode $mode")
        }
        startupLogStore.append(
            "ROOT_TUN root-service: spec create done action=$action mode=$mode profile=${spec.profileUuid} transport=${spec.transportFingerprint}"
        )
        return spec
    }

    private fun encodeResult(result: RuntimeOperationResult): String {
        return RootTunJson.Default.encodeToString(
            RootTunOperationResult.serializer(),
            RootTunOperationResult(success = result.success, error = result.error),
        )
    }

    private fun encodeTimeoutResult(): String = encodeResult(RuntimeOperationResult(success = false, error = "Binder call timed out"))

    private fun encodeFailure(action: String, error: Throwable): String {
        runCatching {
            startupLogStore.append(
                "ROOT_TUN root-service: $action failed ${error.javaClass.simpleName}: ${error.message}"
            )
        }
        return encodeResult(
            RuntimeOperationResult(
                success = false,
                error = "$action failed: ${error.message ?: error.javaClass.simpleName}",
            )
        )
    }

    /**
     * 生命周期操作成功后把 spec 指纹同步进权威状态。reload 不经 host.onStarting，
     * 不补这一步 snapshot 里的 profile/override 指纹会停留在旧配置，后续 start 的
     * 同配置跳过判定（D-22）就会拿旧指纹比对。仅在状态仍活跃时补，不复活已停会话。
     */
    private fun publishSpecFingerprints(spec: RuntimeSpec) {
        runtimeHost.noteSpec(spec)
        val snapshot = runtimeHost.statePublisher.snapshot()
        if (!snapshot.state.isActiveOrStopping) return
        runtimeHost.statePublisher.update(
            snapshot.copy(
                profileUuid = spec.profileUuid,
                profileName = spec.profileName,
                staticPlanFingerprint = spec.staticPlanFingerprint,
                transportFingerprint = spec.transportFingerprint,
                overrideFingerprint = spec.effectiveFingerprint,
                profileFingerprint = spec.profileFingerprint,
            )
        )
    }

    private fun <T> lifecycleTimed(block: suspend () -> T): T? =
        binderTimed(
            timeoutMs = LIFECYCLE_TIMEOUT_MS,
            semaphore = lifecycleSemaphore,
            queueTimeoutMs = LIFECYCLE_QUEUE_TIMEOUT_MS,
            block = block,
        )

    /**
     * D-22：信号量排队与执行分开计时——排队等待不计入执行超时（旧实现
     * withTimeoutOrNull 包住 withPermit，排队即耗尽超时预算）；执行超时只放弃
     * 等待，后台任务继续跑完并持有许可直至完成，不取消 session 操作（避免
     * rollback 拆线），也不假报成功（调用方收到 null 后编码为超时失败）。
     * 阻塞式 JNI 查询同理：binder 线程按时释放，被放弃的线程完成前许可不释放，
     * 形成背压而非无限堆积。异常同样收敛为 null，由调用方编码为失败结果。
     */
    private fun <T> binderTimed(
        timeoutMs: Long = BINDER_CALL_TIMEOUT_MS,
        semaphore: Semaphore = querySemaphore,
        queueTimeoutMs: Long = BINDER_CALL_TIMEOUT_MS,
        block: suspend () -> T,
    ): T? {
        val acquired =
            runBlocking {
                withTimeoutOrNull(queueTimeoutMs) {
                    semaphore.acquire()
                    true
                }
            } ?: return null
        check(acquired)
        val deferred =
            binderScope.async {
                try {
                    block()
                } finally {
                    semaphore.release()
                }
            }
        return try {
            runBlocking { withTimeoutOrNull(timeoutMs) { deferred.await() } }
        } catch (error: Exception) {
            runCatching {
                startupLogStore.append(
                    "ROOT_TUN root-service: binder call failed ${error.javaClass.simpleName}: ${error.message}"
                )
            }
            null
        }
    }
}
