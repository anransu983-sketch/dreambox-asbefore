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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

class RootTunRootService : ContextWrapper(null) {
    companion object {
        const val PROTOCOL_VERSION = 2
        private const val CLIENT_DEATH_GRACE_MS = 15_000L
        private const val BINDER_CALL_TIMEOUT_MS = 5_000L
        private const val LIFECYCLE_TIMEOUT_MS = 60_000L
        private const val MAX_CONCURRENT_BINDER_CALLS = 4

        @Volatile var expectedClientUid: Int = -1
    }
    private lateinit var runtime: SessionRuntime

    @Volatile private var lastRunMode: RunMode = RunMode.Tun
    private lateinit var stateStore: RootTunStateStore
    private lateinit var startupLogStore: RuntimeStartupLogStore
    private lateinit var runtimeSpecFactory: SessionRuntimeSpecFactory
    private lateinit var runtimeHost: RootTunRuntimeHost

    private val binderSemaphore = Semaphore(MAX_CONCURRENT_BINDER_CALLS)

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

            override fun startRootTun(requestJson: String): String {
                val request = decodeRequest(requestJson)
                startupLogStore.append(
                    "ROOT_TUN root-service: binder branch=start source=${request.source} mode=${request.mode}"
                )
                val spec = createSpec("start", request.mode)
                lastRunMode = request.mode
                startupLogStore.append(
                    "ROOT_TUN root-service: binder branch=start transport=${spec.transportFingerprint}"
                )
                // 已在以同一传输指纹运行：重复 start（自动重启与界面启动撞车）直接成功，不整轮重启。
                val snapshot = runtimeHost.statePublisher.snapshot()
                if (
                    snapshot.state == RuntimePhase.Running &&
                        snapshot.runtimeReady &&
                        snapshot.transportFingerprint == spec.transportFingerprint
                ) {
                    startupLogStore.append(
                        "ROOT_TUN root-service: start already running same transport, skip"
                    )
                    return encodeResult(RuntimeOperationResult(success = true))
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
                val startResult = binderTimed(LIFECYCLE_TIMEOUT_MS) { runtime.start(spec) }
                if (startResult?.success == true && spec.runMode == RunMode.Ebpf) {
                    startupLogStore.append("ROOT_TUN root-service: eBPF mode — native listener is part of mihomo process")
                }
                if (startResult?.success == false && spec.runMode == RunMode.Ebpf) {
                    startupLogStore.append("ROOT_TUN root-service: eBPF start failed — ${startResult.error}")
                    val hint = "Consider switching to Root TUN mode if eBPF is not supported on this kernel."
                    val enhanced = startResult.error?.let { "$it\n$hint" } ?: hint
                    return encodeResult(startResult.copy(error = enhanced))
                }
                return startResult?.let { encodeResult(it) } ?: encodeTimeoutResult()
            }

            override fun restartRootTun(requestJson: String): String {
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
                val restartResult = binderTimed(LIFECYCLE_TIMEOUT_MS) { runtime.restart(spec) }
                if (restartResult?.success == true && spec.runMode == RunMode.Ebpf) {
                    startupLogStore.append("ROOT_TUN root-service: eBPF mode — native listener active")
                }
                return restartResult?.let { encodeResult(it) } ?: encodeTimeoutResult()
            }

            override fun reloadActiveProfile(requestJson: String): String {
                val request = decodeRequest(requestJson)
                startupLogStore.append(
                    "ROOT_TUN root-service: binder branch=reload source=${request.source} mode=${request.mode}"
                )
                val spec = createSpec("reload", lastRunMode)
                val currentTransport = runtimeHost.statePublisher.snapshot().transportFingerprint
                return if (
                    currentTransport != null && currentTransport != spec.transportFingerprint
                ) {
                    startupLogStore.append(
                        "ROOT_TUN root-service: binder branch=reload action=restart currentTransport=$currentTransport nextTransport=${spec.transportFingerprint}"
                    )
                    val restartResult = binderTimed(LIFECYCLE_TIMEOUT_MS) { runtime.restart(spec) }
                    encodeResult(restartResult ?: return encodeTimeoutResult())
                } else {
                    startupLogStore.append(
                        "ROOT_TUN root-service: binder branch=reload action=reload currentTransport=$currentTransport nextTransport=${spec.transportFingerprint}"
                    )
                    encodeResult(binderTimed(LIFECYCLE_TIMEOUT_MS) { runtime.reload(spec) } ?: return encodeTimeoutResult())
                }
            }

            override fun stopRootTun(): String {
                val result = binderTimed(LIFECYCLE_TIMEOUT_MS) { runtime.stop() } ?: return encodeTimeoutResult()
                if (result.success) {
                    scheduleShutdown()
                }
                return encodeResult(result)
            }

            override fun queryStatus(): String =
                RootTunJson.Default.encodeToString(
                    RootTunStatus.serializer(),
                    runtimeHost.statePublisher.snapshot(),
                )

            override fun queryTunnelStateJson(): String =
                RootTunJson.Default.encodeToString(
                    com.suanran.dreambox.core.model.tunnel.TunnelState.serializer(),
                    runtime.queryTunnelState(),
                )

            override fun queryTrafficNow(): Long = runtime.queryTrafficNow()

            override fun queryTrafficTotal(): Long = runtime.queryTrafficTotal()

            override fun queryConnectionsJson(): String =
                RootTunJson.Default.encodeToString(
                    com.suanran.dreambox.core.model.ConnectionSnapshot.serializer(),
                    runtime.queryConnections(),
                )

            override fun queryConnectionsOverviewJson(): String =
                RootTunJson.Default.encodeToString(
                    com.suanran.dreambox.core.model.ConnectionOverviewSnapshot.serializer(),
                    runtime.queryConnectionsOverview(),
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
                RootTunJson.Default.encodeToString(
                    com.suanran.dreambox.core.model.proxy.ProxyGroup.serializer(),
                    runtime.queryProxyGroup(
                        name,
                        com.suanran.dreambox.core.model.proxy.ProxySort.valueOf(sort),
                    ),
                )

            override fun queryProvidersJson(): String =
                RootTunJson.Default.encodeToString(
                    ListSerializer(com.suanran.dreambox.core.model.Provider.serializer()),
                    runtime.queryProviders(),
                )

            override fun patchSelector(group: String, name: String): Boolean =
                runtime.patchSelector(group, name)

            override fun patchForceSelector(group: String, name: String): Boolean = runtime.patchForceSelector(group, name)

            override fun closeConnection(id: String): Boolean = runtime.closeConnection(id)

            override fun closeAllConnections() = runtime.closeAllConnections()

            override fun healthCheck(group: String): String? = binderTimed { runtime.healthCheck(group) }

            override fun healthCheckProxy(group: String, proxyName: String): String = binderTimed { runtime.healthCheckProxy(group, proxyName) } ?: "{\"delay\":-1}"

            override fun updateProvider(type: String, name: String): String? = binderTimed { runtime.updateProvider(type, name) }

            override fun requestStop() {
                runtime.requestStop()
                binderTimed(LIFECYCLE_TIMEOUT_MS) { runtime.stop() }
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
                startupLogStore.append(text)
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
            binderTimed(LIFECYCLE_TIMEOUT_MS) { runtime.destroy() }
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

    /**
     * Wraps a suspend call with [BINDER_CALL_TIMEOUT_MS] timeout and limits concurrent binder calls to [MAX_CONCURRENT_BINDER_CALLS] to prevent binder thread pool exhaustion.
     */
    private fun <T> binderTimed(
        timeoutMs: Long = BINDER_CALL_TIMEOUT_MS,
        block: suspend () -> T,
    ): T? = runBlocking {
        withTimeoutOrNull(timeoutMs) {
            binderSemaphore.withPermit { block() }
        }
    }
}
