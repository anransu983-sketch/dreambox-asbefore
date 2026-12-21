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

package com.suanran.dreambox.runtime.service

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.suanran.dreambox.core.Global
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.enumByNameOrNull
import com.suanran.dreambox.runtime.api.contract.LocalRuntimePhase
import com.suanran.dreambox.runtime.api.contract.LocalRuntimeStatusContract
import com.suanran.dreambox.runtime.api.contract.RegisteredContracts
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.contract.RuntimeServiceContractRegistry
import com.suanran.dreambox.runtime.api.contract.RuntimeTargetMode
import com.suanran.dreambox.runtime.api.contract.toLocalRuntimePhase
import com.suanran.dreambox.runtime.api.contract.toRunMode
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.service.android.RootTunService
import com.suanran.dreambox.runtime.service.android.TunService
import com.suanran.dreambox.runtime.service.root.RootAccessSupport
import com.suanran.dreambox.runtime.service.root.RootPackageShell
import com.suanran.dreambox.runtime.service.root.RootTunBinding
import com.suanran.dreambox.runtime.service.root.RootTunBindingContractAdapter
import com.suanran.dreambox.runtime.service.root.RootTunRuntimeRecovery
import com.suanran.dreambox.runtime.service.root.RootTunStateStoreFactory
import com.suanran.dreambox.runtime.service.session.LocalRuntimeSessionHelpersImpl
import com.suanran.dreambox.runtime.service.session.RuntimeServiceLauncher
import com.tencent.mmkv.MMKV

class StatusProvider : ContentProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? =
        when (method) {
            METHOD_CURRENT_PROFILE -> {
                syncCachedRuntimeState()
                if (serviceRunning) Bundle().apply { putString("name", currentProfile) } else null
            }
            else -> super.call(method, arg, extras)
        }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw IllegalArgumentException("Stub!")

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = throw IllegalArgumentException("Stub!")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw IllegalArgumentException("Stub!")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw IllegalArgumentException("Stub!")

    override fun getType(uri: Uri): String? = throw IllegalArgumentException("Stub!")

    override fun onCreate(): Boolean {
        runCatching {
            val app = context?.applicationContext as? android.app.Application ?: return@runCatching
            Global.init(app)
            // MMKV 必须在使用前初始化，ContentProvider 在 Application.onCreate 之前执行
            MMKV.disableProcessModeChecker()
            MMKV.initialize(app)
            clearTunStarting()
            syncCachedRuntimeState()
            RuntimeServiceContractRegistry.register(
                RegisteredContracts(
                    localRuntimeService = RuntimeServiceLauncher,
                    localRuntimeStatus = Companion,
                    rootAccessSupport = RootAccessSupport,
                    rootTunRuntimeRecovery = RootTunRuntimeRecovery,
                    rootTunForegroundService = RootTunService,
                    rootTunStateStoreFactory = RootTunStateStoreFactory,
                    rootPackageQuery = RootPackageShell,
                    // D-18：必须注册 shared 单例。新建实例会与 RootTunServiceBridge
                    // 用的 shared 形成两套 mutex/binder/deathRecipient：一边 disconnect
                    // 杀 root 进程，另一边缓存 stale binder，registerClient 互相覆盖。
                    rootTunBinding = RootTunBindingContractAdapter(RootTunBinding.shared),
                    localRuntimeSessionHelpers = LocalRuntimeSessionHelpersImpl(app),
                )
            )
            RootTunStatusFlow.ensureSeeded(app)
        }
        return true
    }

    companion object : LocalRuntimeStatusContract {
        const val METHOD_CURRENT_PROFILE = "currentProfile"
        const val ACTION_RUNTIME_PHASE_CHANGED = "com.suanran.dreambox.ACTION_RUNTIME_PHASE_CHANGED"

        private val legacyRuntimeFiles =
            listOf("service_running.lock", "service_autostart.lock", "service_running_mode.txt")
        private const val SERVICE_CACHE_ID = "service_cache"
        private const val KEY_TUN_STARTING = "local_tun_starting"
        private const val KEY_RUNTIME_MODE = "local_runtime_mode"
        private const val KEY_RUNTIME_PHASE = "local_runtime_phase"
        private const val KEY_RUNTIME_STARTED_AT = "local_runtime_started_at"
        private const val KEY_RUNTIME_REQUEST_SOURCE = "local_runtime_request_source"
        private const val STARTING_GRACE_MS = 60_000L

        @Volatile
        override var serviceRunning: Boolean = false
            private set

        @Volatile
        var runningMode: RunMode? = null
            private set

        @Volatile
        var localRuntimePhase: RuntimePhase = RuntimePhase.Idle
            private set

        @Volatile var currentProfile: String? = null

        fun markRuntimeStarting(mode: RunMode) {
            markRuntimePhase(mode, RuntimePhase.Starting)
        }

        fun markRuntimeRunning(mode: RunMode) {
            markRuntimePhase(mode, RuntimePhase.Running)
        }

        fun markRuntimeStopping(mode: RunMode) {
            markRuntimePhase(mode, RuntimePhase.Stopping)
        }

        fun markRuntimeFailed(mode: RunMode) {
            markRuntimePhase(mode, RuntimePhase.Failed)
        }

        fun markRuntimeIdle(mode: RunMode) {
            markRuntimePhase(mode, RuntimePhase.Idle)
        }

        fun isRuntimeActive(mode: RunMode): Boolean = queryRuntimePhase(mode).isNotIdle

        fun queryRuntimePhase(mode: RunMode): RuntimePhase {
            reconcilePersistedRuntimeState()
            val (persistedMode, persistedPhase) = readPersistedRuntimeState()
            updateInMemoryRuntimeState(persistedMode, persistedPhase)
            return if (persistedMode == mode) persistedPhase else RuntimePhase.Idle
        }

        fun queryRuntimeStartedAt(mode: RunMode): Long? {
            reconcilePersistedRuntimeState()
            val (persistedMode, persistedPhase) = readPersistedRuntimeState()
            var startedAt = readPersistedRuntimeStartedAt()
            if (persistedMode == mode && persistedPhase.isNotIdle && startedAt == null) {
                startedAt = System.currentTimeMillis()
                persistRuntimeState(
                    mode = persistedMode,
                    phase = persistedPhase,
                    startedAt = startedAt,
                )
            }
            updateInMemoryRuntimeState(persistedMode, persistedPhase)
            return startedAt.takeIf { persistedMode == mode && persistedPhase.isNotIdle }
        }

        override fun reconcilePersistedRuntimeState() {
            val (persistedMode, persistedPhase) = readPersistedRuntimeState()
            if (persistedMode == null || !persistedPhase.isNotIdle) {
                updateInMemoryRuntimeState(persistedMode, persistedPhase)
                return
            }

            // D-11：Starting 只在宽限期内可信。启动中进程被杀/root 进程死亡时
            // 没人清状态，无条件信任会让 phase 永久卡 Starting、isRuntimeActive
            // 恒真，磁贴与自愈都误判在运行而不再拉起。超宽限即回收为 Idle；
            // Tun/Ebpf 若 root 侧状态已是 Running，则以 root 侧证据为准升级，
            // 而不是误杀一个其实已经起来的会话。
            if (persistedPhase == RuntimePhase.Starting) {
                if (isStartingWithinGrace()) {
                    updateInMemoryRuntimeState(persistedMode, persistedPhase)
                    return
                }
                if (persistedMode == RunMode.Tun || persistedMode == RunMode.Ebpf) {
                    val rootPhase = readRootTunPhase()
                    if (rootPhase == RuntimePhase.Running) {
                        markRuntimePhase(persistedMode, RuntimePhase.Running)
                        return
                    }
                }
                reclaimPersistedRuntimeState(persistedMode)
                return
            }

            // Root-daemon modes (Tun, Ebpf) are not tracked via Android service
            // classes, so the service-alive check below would incorrectly reset
            // them to Idle. D-11：改为与 root 侧权威状态交叉验证——root 侧已
            // Idle/Failed 而本地仍记 Running/Stopping/Failed，说明 root 进程
            // 已死且没清本地 phase，回收；root 侧仍活跃才信任。注意 root 侧
            // 状态本身也是持久化值，root 进程猝死时它同样可能陈旧活跃，此时
            // 无心跳/pid 证据可判（见审计 D-11 残余），只能等 binder 层探活。
            if (persistedMode == RunMode.Tun || persistedMode == RunMode.Ebpf) {
                val rootPhase = readRootTunPhase()
                if (rootPhase == RuntimePhase.Idle || rootPhase == RuntimePhase.Failed) {
                    reclaimPersistedRuntimeState(persistedMode)
                    return
                }
                updateInMemoryRuntimeState(persistedMode, persistedPhase)
                return
            }

            if (isLocalRuntimeServiceAlive(persistedMode)) {
                updateInMemoryRuntimeState(persistedMode, persistedPhase)
                return
            }

            reclaimPersistedRuntimeState(persistedMode)
        }

        /** 回收失效的持久化 phase：清槽位与内存镜像，VpnService 一并清 tun-starting 标记。 */
        private fun reclaimPersistedRuntimeState(mode: RunMode) {
            if (mode == RunMode.VpnService) {
                clearTunStarting()
            }
            persistRuntimeState(mode = null, phase = RuntimePhase.Idle)
            updateInMemoryRuntimeState(mode = null, phase = RuntimePhase.Idle)
            currentProfile = null
        }

        /**
         * root 进程写入的权威状态（root_tun_state），供 Tun/Ebpf 存活交叉验证。
         * 读取失败（Global 未初始化等）返回 null，调用方按“无证据”处理、不回收。
         */
        private fun readRootTunPhase(): RuntimePhase? =
            runCatching {
                RootTunStateStoreFactory.create(Global.application).snapshot().state
            }.getOrNull()
        override fun isRuntimeActive(mode: RuntimeTargetMode): Boolean {
            return isRuntimeActive(mode.toRunMode())
        }
        override fun queryRuntimePhase(mode: RuntimeTargetMode): LocalRuntimePhase {
            return queryRuntimePhase(mode.toRunMode()).toLocalRuntimePhase()
        }
        override fun queryRuntimeStartedAt(mode: RuntimeTargetMode): Long? {
            return queryRuntimeStartedAt(mode.toRunMode())
        }

        fun isLocalRuntimeServiceAlive(mode: RunMode): Boolean {
            if (mode == RunMode.Tun || mode == RunMode.Ebpf) return false
            val (_, phase) = readPersistedRuntimeState()
            return runningMode == mode && phase == RuntimePhase.Running
        }
        override fun isLocalRuntimeServiceAlive(mode: RuntimeTargetMode): Boolean {
            return isLocalRuntimeServiceAlive(mode.toRunMode())
        }

        fun markTunStarting() {
            serviceCache().encode(KEY_TUN_STARTING, true)
        }

        fun clearTunStarting() {
            serviceCache().removeValueForKey(KEY_TUN_STARTING)
        }

        fun markRuntimeRequestSource(source: String) {
            serviceCache().encode(KEY_RUNTIME_REQUEST_SOURCE, source)
        }

        fun queryRuntimeRequestSource(): String? =
            serviceCache().decodeString(KEY_RUNTIME_REQUEST_SOURCE)

        fun isTunStarting(): Boolean =
            serviceCache().decodeBool(KEY_TUN_STARTING, false)

        override fun clearLegacyStateFiles() {
            val filesDir = Global.application.filesDir
            legacyRuntimeFiles.forEach { name -> runCatching { filesDir.resolve(name).delete() } }
        }
        override fun markRuntimeIdle(mode: RuntimeTargetMode) { markRuntimeIdle(mode.toRunMode()) }

        private fun serviceCache(): MMKV =
            MMKV.mmkvWithID(SERVICE_CACHE_ID, MMKV.MULTI_PROCESS_MODE)

        private fun markRuntimePhase(mode: RunMode, phase: RuntimePhase) {
            if (mode == RunMode.VpnService && phase != RuntimePhase.Starting) {
                clearTunStarting()
            }
            val activeMode = mode.takeIf { phase.isNotIdle }
            val startedAt = resolveRuntimeStartedAt(mode = activeMode, phase = phase)
            persistRuntimeState(mode = activeMode, phase = phase, startedAt = startedAt)
            updateInMemoryRuntimeState(mode = activeMode, phase = phase)
            // 发送广播通知磁贴等跨进程消费者
            runCatching {
                val ctx = Global.application
                ctx.sendBroadcast(Intent(ACTION_RUNTIME_PHASE_CHANGED).setPackage(ctx.packageName))
            }
        }

        private fun persistRuntimeState(
            mode: RunMode?,
            phase: RuntimePhase,
            startedAt: Long? = null,
        ) {
            val cache = serviceCache()
            if (phase == RuntimePhase.Idle || mode == null) {
                cache.removeValueForKey(KEY_RUNTIME_MODE)
                cache.removeValueForKey(KEY_RUNTIME_PHASE)
                cache.removeValueForKey(KEY_RUNTIME_STARTED_AT)
                cache.removeValueForKey(KEY_RUNTIME_REQUEST_SOURCE)
                return
            }
            cache.encode(KEY_RUNTIME_MODE, mode.name)
            cache.encode(KEY_RUNTIME_PHASE, phase.name)
            if (startedAt != null) {
                cache.encode(KEY_RUNTIME_STARTED_AT, startedAt)
            } else {
                cache.removeValueForKey(KEY_RUNTIME_STARTED_AT)
            }
        }

        private fun readPersistedRuntimeState(): Pair<RunMode?, RuntimePhase> {
            val cache = serviceCache()
            val phase =
                enumByNameOrNull<RuntimePhase>(cache.decodeString(KEY_RUNTIME_PHASE))
                    ?: RuntimePhase.Idle
            val mode =
                enumByNameOrNull<RunMode>(cache.decodeString(KEY_RUNTIME_MODE))
                    ?.takeIf { phase.isNotIdle }
            return mode to phase
        }

        private fun readPersistedRuntimeStartedAt(): Long? =
            serviceCache().decodeLong(KEY_RUNTIME_STARTED_AT, 0L).takeIf {
                it > 0L
            }

        /**
         * D-11：Starting 是否仍在宽限期内（此前为死代码，现由
         * [reconcilePersistedRuntimeState] 接上）。
         *
         * startedAt 缺失时不直接判死：persistRuntimeState 分多次写 MMKV，
         * 跨进程读者可能先看到 phase=Starting、startedAt 尚未落盘。此时
         * 回填当前时间并信任本轮，之后超宽限仍无人推进就会被回收，不会
         * 永久悬空。startedAt 在未来（时钟回拨）同样按宽限内处理。
         */
        private fun isStartingWithinGrace(): Boolean {
            val startedAt = readPersistedRuntimeStartedAt()
            if (startedAt == null) {
                val (mode, phase) = readPersistedRuntimeState()
                if (mode != null && phase == RuntimePhase.Starting) {
                    persistRuntimeState(
                        mode = mode,
                        phase = phase,
                        startedAt = System.currentTimeMillis(),
                    )
                }
                return true
            }
            return System.currentTimeMillis() - startedAt <= STARTING_GRACE_MS
        }

        private fun resolveRuntimeStartedAt(mode: RunMode?, phase: RuntimePhase): Long? {
            if (!phase.isNotIdle || mode == null) {
                return null
            }
            if (phase == RuntimePhase.Starting) {
                return System.currentTimeMillis()
            }

            val (persistedMode, persistedPhase) = readPersistedRuntimeState()
            val persistedStartedAt = readPersistedRuntimeStartedAt()
            return persistedStartedAt.takeIf { persistedMode == mode && persistedPhase.isNotIdle }
                ?: System.currentTimeMillis()
        }

        private fun updateInMemoryRuntimeState(mode: RunMode?, phase: RuntimePhase) {
            runningMode = mode.takeIf { phase == RuntimePhase.Running }
            localRuntimePhase = phase
            serviceRunning = phase == RuntimePhase.Running
        }

        private fun syncCachedRuntimeState() {
            reconcilePersistedRuntimeState()
            val (mode, phase) = readPersistedRuntimeState()
            updateInMemoryRuntimeState(mode, phase)
        }
    }
}
