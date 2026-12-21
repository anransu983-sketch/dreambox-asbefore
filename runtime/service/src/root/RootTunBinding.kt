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

import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.Process
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.runtime.api.root.RootTunBindingContract
import com.suanran.dreambox.runtime.api.root.RootTunStatus
import com.suanran.dreambox.runtime.api.root.RootTunStatusFlow
import com.suanran.dreambox.runtime.api.root.rootTunDecode
import com.suanran.dreambox.runtime.service.session.telemetry.RuntimeStartupLogStore
import com.suanran.dreambox.service.root.IRootTunService
import com.suanran.dreambox.service.root.IRootTunStateObserver
import com.topjohnwu.superuser.Shell
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Binding machinery for the RootTun root process.
 *
 * The root process is launched directly via app_process with the payload dex on
 * CLASSPATH (see [RootTunMain]) and publishes its binder through ServiceManager.
 * libsu's RootService cannot load the payload service class under the loader
 * packaging, so this class owns the launch/poll/death handling itself.
 *
 * Everything except the root process runs in the single main process, so [shared] is
 * the one connection every caller (controller, bridge, foreground service) must use.
 */
class RootTunBinding {
    companion object {
        private const val BIND_TIMEOUT_MS = 15_000L
        private const val POLL_INTERVAL_MS = 100L
        private const val LAUNCH_COOLDOWN_MS = 3_000L
        private const val STALE_PROCESS_GRACE_MS = 4_000L

        // D-21：bind 轮询内的阻塞段（ServiceManager 查询、binder 兼容性/注册调用）
        // 单独限时。withTimeout 只在挂起点生效，阻塞段不分段限时就能无限突破
        // BIND_TIMEOUT 并长期占住 mutex，后续 remoteCall 全排队。
        private const val BLOCKING_CALL_TIMEOUT_MS = 3_000L
        private const val MAX_ADOPT_FAILURES = 3

        @Volatile private var deliveredBinder: IRootTunService? = null

        /** Called by [RootTunBinderProvider] when the root process pushes its binder. */
        fun onBinderDelivered(service: IRootTunService) {
            deliveredBinder = service
        }

        /**
         * D-21：清除已失效的 delivered binder。旧实现永不清除，stale delivered
         * 会遮蔽 ServiceManager 里的新 binder 并触发误杀重拉。传 [expected] 时
         * 只清同一 binder，避免误删刚推送的新 binder。
         */
        fun clearDeliveredBinder(expected: IRootTunService? = null) {
            val current = deliveredBinder ?: return
            if (expected == null || current.asBinder() === expected.asBinder()) {
                deliveredBinder = null
            }
        }

        // Declared before `shared`: companion properties initialize top to bottom.
        private val statusObserver =
            object : IRootTunStateObserver.Stub() {
                override fun onStatusChanged(statusJson: String) {
                    runCatching {
                        RootTunStatusFlow.update(rootTunDecode<RootTunStatus>(statusJson))
                    }
                }
            }

        /**
         * The process-wide connection. Status-push observation re-arms on every (re)bind no
         * matter which caller triggered it, replacing the old per-owner duplicate bindings.
         */
        val shared =
            RootTunBinding().apply {
                // D-18：内部钩子与公开 afterBind/beforeUnbind 分槽。统一到 shared 后
                // client 侧 ensureObserverHooks 会写公开槽，若共用一槽会顶掉这里的
                // statusObserver 注册；分槽后两者都执行。
                internalAfterBind = { service ->
                    runCatching { service.registerStateObserver(statusObserver) }
                }
                internalBeforeUnbind = { service ->
                    runCatching { service.unregisterStateObserver(statusObserver) }
                }
            }
    }

    private val mutex = Mutex()
    private val connectionStateLock = Any()

    @Volatile private var binder: IRootTunService? = null

    @Volatile private var deathRecipient: IBinder.DeathRecipient? = null

    @Volatile private var clientToken: android.os.Binder? = null

    /** D-19：最近一次调用的 filesDir，供无 Context 的 disconnect 查 pid 文件。 */
    @Volatile private var lastKnownFilesDir: File? = null

    /**
     * D-20：停止代次。[disconnect] 先递增代次再抢 mutex；bind 入口捕获代次，
     * 轮询/排队期间代次变化即放弃 bind，避免已排队或轮询中的 bind 在 stop
     * 之后把刚停掉的 root 进程重新拉起。stop 完成之后的新 bind 捕获的是
     * 新代次，不受影响（不是粘性停止标志，不挡合法重启）。
     */
    private val stopGeneration = AtomicLong(0L)

    /**
     * Invoked once per freshly-established binder. Lets the owner (re)register
     * cross-process callbacks such as `IRootTunStateObserver` on every (re)bind.
     */
    @Volatile var afterBind: ((IRootTunService) -> Unit)? = null

    /** Invoked with the current binder right before [disconnect] tears it down. */
    @Volatile var beforeUnbind: ((IRootTunService) -> Unit)? = null

    /** D-18：shared 自带的状态推送钩子，与公开槽分开，避免被 client 侧覆盖。 */
    @Volatile var internalAfterBind: ((IRootTunService) -> Unit)? = null

    @Volatile var internalBeforeUnbind: ((IRootTunService) -> Unit)? = null

    /** The currently cached binder without forcing a (re)bind; best-effort, may be stale. */
    val currentBinder: IRootTunService?
        get() = binder

    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> remoteCall(
        context: Context,
        onBinderFailure: (() -> T)? = null,
        block: (IRootTunService) -> T,
    ): T {
        val appContext = context.appContextOrSelf
        lastKnownFilesDir = appContext.filesDir
        return withContext(Dispatchers.IO) {
            try {
                block(bind(appContext))
            } catch (error: Throwable) {
                // fault barrier: root binder call may fail for any reason; invalidate the dead
                // connection and either fall back or rethrow untouched.
                if (RootTunRuntimeRecovery.isBinderConnectionFailure(error)) {
                    invalidateConnection(
                        appContext,
                        RootTunRuntimeRecovery.binderFailureReason(error),
                    )
                    onBinderFailure?.let {
                        return@withContext it()
                    }
                }
                throw error
            }
        }
    }

    /**
     * D-20：query-if-running。只用已存在的 root 进程（缓存/delivered/
     * ServiceManager 里现成的 binder），绝不 launch。无进程时返回 [fallback]
     *（未运行/空），而不是经 bind 把已停的 root 进程拉起成空转孤儿。
     * binder 连接失败同样走 fallback 并失效连接；adopt 失败等其它错误上抛，
     * 让调用方按“不可达”处理，不误报已停止。
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun <T> queryCall(
        context: Context,
        fallback: () -> T,
        block: (IRootTunService) -> T,
    ): T {
        val appContext = context.appContextOrSelf
        lastKnownFilesDir = appContext.filesDir
        return withContext(Dispatchers.IO) {
            val service = existingBinder(appContext) ?: return@withContext fallback()
            try {
                block(service)
            } catch (error: Throwable) {
                if (RootTunRuntimeRecovery.isBinderConnectionFailure(error)) {
                    invalidateConnection(
                        appContext,
                        RootTunRuntimeRecovery.binderFailureReason(error),
                    )
                    return@withContext fallback()
                }
                throw error
            }
        }
    }

    /**
     * 现成 binder：缓存优先，其次 delivered/ServiceManager 中已发布的 binder
     * （兼容才 adopt）。不 launch、不 kill：不兼容进程只清 delivered 并返回
     * null，留给下一次显式 bind 处理，query 不做破坏性动作。
     */
    private suspend fun existingBinder(appContext: Context): IRootTunService? =
        mutex.withLock {
            cachedBinder(appContext)?.let {
                return it
            }
            val candidate = deliveredBinder ?: lookupBinder(appContext) ?: return null
            when (isCompatibleOrNull(candidate)) {
                true -> adoptBinder(appContext, candidate)
                false -> {
                    logBind(appContext, "query: incompatible root process, not adopting")
                    clearDeliveredBinder(candidate)
                    null
                }
                null -> {
                    logBind(appContext, "query: compatibility check timed out")
                    null
                }
            }
        }

    suspend fun bind(context: Context): IRootTunService {
        val appContext = context.appContextOrSelf
        lastKnownFilesDir = appContext.filesDir
        // D-20：入口捕获停止代次。排队等 mutex 期间若发生 disconnect，
        // 本次 bind 已被 stop 取代，不得再 launch root 进程。
        val generation = stopGeneration.get()
        cachedBinder(appContext)?.let {
            checkStopGeneration(generation)
            return it
        }

        return mutex.withLock {
            checkStopGeneration(generation)
            cachedBinder(appContext)?.let {
                return it
            }

            try {
                bindOnce(appContext, generation)
            } catch (timeout: TimeoutCancellationException) {
                checkStopGeneration(generation)
                cachedBinder(appContext)?.let {
                    return it
                }
                logBind(appContext, "bind timeout, resetting shell and retrying")
                // D-04：getShell 可能等授权弹窗，超时放弃不堵 bind 重试。
                RootPrivilegedActions.runShellWithTimeout("root-tun-close-shell", 5_000L) {
                    Shell.getShell().close()
                }
                bindOnce(appContext, generation)
            }
        }
    }

    private fun checkStopGeneration(generation: Long) {
        if (stopGeneration.get() != generation) {
            throw CancellationException("RootTun bind superseded by stop")
        }
    }

    private fun logBind(context: Context, line: String) {
        runCatching {
            RuntimeStartupLogStore(context, RuntimeStartupLogStore.Scope.ROOT_TUN)
                .append("ROOT_TUN bind: $line")
        }
    }

    private suspend fun bindOnce(appContext: Context, generation: Long): IRootTunService =
        withTimeout(BIND_TIMEOUT_MS) {
            val startedAt = System.currentTimeMillis()
            logBind(appContext, "begin")
            // D-21：requireRootTunAccess 内部 getShell 已在 RootAccess 分段限时
            // （D-04），此处挂起可被 withTimeout 取消；其余阻塞段在
            // awaitBinding/adoptBinder 内逐段限时，超时不再被无限突破。
            RootAccessSupport.requireRootTunAccess(appContext)
            checkStopGeneration(generation)
            logBind(appContext, "root check ok cost=${System.currentTimeMillis() - startedAt}ms")
            awaitBinding(appContext, generation)
        }

    private suspend fun awaitBinding(appContext: Context, generation: Long): IRootTunService {
        var relaunchedForVersion = false
        var relaunchedForStale = false
        var adoptFailures = 0
        var lastLaunchAt = 0L
        val startedAt = System.currentTimeMillis()
        while (true) {
            checkStopGeneration(generation)
            val candidate = deliveredBinder ?: lookupBinder(appContext)
            if (candidate != null) {
                when (isCompatibleOrNull(candidate)) {
                    true -> {
                        try {
                            return adoptBinder(appContext, candidate)
                        } catch (error: IllegalStateException) {
                            // D-21：adopt 失败（linkToDeath/registerClient）不吞：
                            // adoptBinder 已记日志并回滚，这里有限重试，超限如实
                            // 抛错让 bind 失败，而不是无限轮询或假装已连接。
                            adoptFailures++
                            logBind(
                                appContext,
                                "adopt failed ($adoptFailures/$MAX_ADOPT_FAILURES): ${error.message}",
                            )
                            if (adoptFailures >= MAX_ADOPT_FAILURES) throw error
                            delay(POLL_INTERVAL_MS * 5)
                            continue
                        }
                    }
                    false -> {
                        if (!relaunchedForVersion) {
                            relaunchedForVersion = true
                            logBind(
                                appContext,
                                "incompatible root process, killing and relaunching",
                            )
                            clearDeliveredBinder(candidate)
                            killRootProcess()
                            checkStopGeneration(generation)
                            launchRootProcess(appContext)
                            lastLaunchAt = System.currentTimeMillis()
                        } else {
                            // D-21：已杀过一次仍不兼容（新进程仍旧协议/杀不掉），
                            // 不再空转轮询到超时整轮重试；直接失败上报。
                            clearDeliveredBinder(candidate)
                            throw IllegalStateException(
                                "RootTun root process still incompatible after relaunch"
                            )
                        }
                    }
                    null -> {
                        // 兼容性检查超时：状态未知，不误杀、不 adopt，下一轮再看。
                        logBind(appContext, "compatibility check timed out, retrying")
                    }
                }
            } else if (
                !isRootProcessRunning(appContext) &&
                    System.currentTimeMillis() - lastLaunchAt >= LAUNCH_COOLDOWN_MS
            ) {
                checkStopGeneration(generation)
                launchRootProcess(appContext)
                lastLaunchAt = System.currentTimeMillis()
            } else if (
                !relaunchedForStale &&
                    System.currentTimeMillis() - startedAt >= STALE_PROCESS_GRACE_MS
            ) {
                // Root process is alive but never pushed its binder (e.g. app restarted
                // inside the client-death grace window): replace it instead of burning
                // the whole bind timeout.
                relaunchedForStale = true
                logBind(appContext, "root process alive without binder, killing and relaunching")
                killRootProcess()
                checkStopGeneration(generation)
                launchRootProcess(appContext)
                lastLaunchAt = System.currentTimeMillis()
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    /**
     * D-21：binder 调用放守护线程限时执行，超时返回 null（未知）。
     * 超时后底层调用可能仍在跑（binder 调用不可中断），但调用方不再被
     * 无限阻塞、mutex 不被无限占用；线程为 daemon，不挡进程退出。
     */
    private fun <T> runBlockingWithTimeout(label: String, block: () -> T): T? {
        val task = FutureTask(Callable { block() })
        Thread(task, "root-tun-$label").apply {
            isDaemon = true
            start()
        }
        return try {
            task.get(BLOCKING_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            task.cancel(true)
            android.util.Log.w(
                "RootTunBinding",
                "$label timed out after ${BLOCKING_CALL_TIMEOUT_MS}ms",
            )
            null
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            android.util.Log.w("RootTunBinding", "$label interrupted")
            null
        } catch (error: ExecutionException) {
            android.util.Log.w("RootTunBinding", "$label failed: ${error.cause}")
            null
        }
    }

    /** true=兼容，false=不兼容/已死，null=检查超时（未知，不误杀）。 */
    private fun isCompatibleOrNull(remote: IRootTunService): Boolean? {
        if (!remote.asBinder().pingBinder()) return false
        return runBlockingWithTimeout("protocol-version") {
            remote.protocolVersion == RootTunRootService.PROTOCOL_VERSION
        }
    }

    private fun isRootProcessRunning(appContext: Context): Boolean =
        // D-21：文件/proc 读取也分段限时；超时按“未运行”处理会触发 launch，
        // launch 前还有 LAUNCH_COOLDOWN 与代次检查兜底，不会误杀已有进程。
        runBlockingWithTimeout("root-process-running") {
            val pid =
                runCatching { File(appContext.filesDir, "root_tun.pid").readText().trim().toInt() }
                    .getOrNull() ?: return@runBlockingWithTimeout false
            val cmdline =
                runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull()
                    ?: return@runBlockingWithTimeout false
            cmdline.contains("RootTunMain")
        } ?: false

    private fun killRootProcess() {
        // D-04：超时按失败处理并记日志，不无限阻塞 bind/disconnect。
        val result =
            RootPrivilegedActions.execShellWithTimeout("root-tun-pkill", 5_000L) {
                Shell.cmd("pkill -f 'RootTunMai[n]'; true").exec()
            }
        if (result == null) {
            android.util.Log.w("RootTunBinding", "pkill root process timed out or failed")
        }
    }

    private fun lookupBinder(appContext: Context): IRootTunService? {
        // D-21：ServiceManager 反射查询分段限时，超时按无 binder 处理。
        val raw =
            runBlockingWithTimeout("lookup-binder") {
                runCatching {
                    val serviceManager = Class.forName("android.os.ServiceManager")
                    serviceManager
                        .getMethod("getService", String::class.java)
                        .invoke(null, RootTunMain.serviceName(Process.myUid())) as? IBinder
                }.onFailure {
                    logBind(appContext, "getService failed ${it.javaClass.simpleName}")
                }.getOrNull()
            } ?: return null
        if (!raw.pingBinder()) {
            // D-21：ServiceManager 里是死 binder 时清掉可能指向它的 delivered。
            deliveredBinder?.takeIf { it.asBinder() === raw }?.let { clearDeliveredBinder(it) }
            return null
        }
        return IRootTunService.Stub.asInterface(raw)
    }

    private fun adoptBinder(appContext: Context, remote: IRootTunService): IRootTunService {
        val recipient =
            IBinder.DeathRecipient {
                logBind(appContext, "binder died")
                clearDeliveredBinder(remote)
                invalidateConnection(appContext, "RootTun binder died")
            }
        // D-21：linkToDeath/registerClient 失败不再吞。任一失败（或超时）即
        // 回滚（unlink、清 token/delivered、不写 binder 缓存）并抛错，由
        // awaitBinding 有限重试；否则 root 侧客户端死亡检测失效、进程成孤儿
        // 还无人知晓。两步都放限时执行器，binder 挂死不占 mutex。
        val linked =
            runBlockingWithTimeout("link-to-death") {
                remote.asBinder().linkToDeath(recipient, 0)
                true
            } ?: false
        if (!linked) {
            clearDeliveredBinder(remote)
            logBind(appContext, "linkToDeath failed, adopt rolled back")
            throw IllegalStateException("RootTun linkToDeath failed or timed out")
        }
        val token = android.os.Binder()
        val registered =
            runBlockingWithTimeout("register-client") {
                remote.registerClient(token)
                true
            } ?: false
        if (!registered) {
            runCatching { remote.asBinder().unlinkToDeath(recipient, 0) }
            clearDeliveredBinder(remote)
            logBind(appContext, "registerClient failed, adopt rolled back")
            throw IllegalStateException("RootTun registerClient failed or timed out")
        }
        clientToken = token
        synchronized(connectionStateLock) {
            binder = remote
            deathRecipient = recipient
        }
        logBind(appContext, "onServiceConnected")
        // D-18：内部钩子与公开钩子都执行，互不覆盖。
        runCatching { internalAfterBind?.invoke(remote) }
            .onFailure { logBind(appContext, "internalAfterBind failed: ${it.message}") }
        runCatching { afterBind?.invoke(remote) }
            .onFailure { logBind(appContext, "afterBind failed: ${it.message}") }
        return remote
    }

    private fun launchRootProcess(appContext: Context) {
        val dexFiles = payloadDexFiles(appContext)
        check(dexFiles.isNotEmpty()) { "payload dex not found for root process" }
        val classpath = dexFiles.joinToString(":") { it.absolutePath }
        val libraryPath =
            listOfNotNull(
                    appContext.applicationInfo.nativeLibraryDir,
                    payloadNativeDir(appContext)?.absolutePath,
                )
                .joinToString(":")
        val stderrFile = File(appContext.filesDir, "root_tun_stderr.log")
        // D-03：classpath/libraryPath/stderr 路径来自文件系统，含空格或 shell
        // 元字符时裸拼即 root 命令注入；全部单引号转义（仿 RootAccess.escapeShellArg）。
        val command =
            "(setsid env CLASSPATH=${escapeShellArg(classpath)} /system/bin/app_process64 " +
                "-Djava.library.path=${escapeShellArg(libraryPath)} /system/bin " +
                "com.suanran.dreambox.runtime.service.root.RootTunMain " +
                "${Process.myUid()} </dev/null >${escapeShellArg(stderrFile.absolutePath)} 2>&1)&"
        logBind(appContext, "launch root process dex=${dexFiles.size}")
        // D-04：超时按启动失败处理（check 抛错走既有 bind 重试），不无限阻塞。
        val result =
            RootPrivilegedActions.execShellWithTimeout("root-tun-launch", 10_000L) {
                Shell.cmd(command).exec()
            }
        check(result?.isSuccess == true) {
            "root process launch failed or timed out: ${result?.err}"
        }
        logBind(appContext, "root process launch posted")
    }

    /** D-03：单引号转义，与 RootAccess.escapeShellArg 同风格（本文件内实现）。 */
    private fun escapeShellArg(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun payloadDirs(appContext: Context): List<File> {
        val loaderRoot = File(appContext.applicationInfo.dataDir, "code_cache/loader")
        return loaderRoot
            .listFiles { file -> file.isDirectory }
            .orEmpty()
            .sortedWith(
                compareByDescending<File> { File(it, ".complete").exists() }
                    .thenByDescending { it.lastModified() },
            )
    }

    private fun payloadDexFiles(appContext: Context): List<File> {
        for (dir in payloadDirs(appContext)) {
            val dexDir = File(dir, "dex")
            val files =
                dexDir
                    .listFiles { file -> file.isFile && file.name.endsWith(".dex") }
                    ?.sortedWith(compareBy({ it.name.length }, { it.name }))
                    .orEmpty()
            if (files.isNotEmpty()) return files
        }
        return emptyList()
    }

    private fun payloadNativeDir(appContext: Context): File? {
        for (dir in payloadDirs(appContext)) {
            val libDir = File(dir, "lib")
            for (abi in android.os.Build.SUPPORTED_ABIS) {
                val abiDir = File(libDir, abi)
                if (abiDir.isDirectory) return abiDir
            }
        }
        return null
    }

    /**
     * D-19/D-20：断开并确保 root 进程被杀。binder 为 null（stop 时 binder
     * 瞬断已被 invalidateConnection 清掉）时也必须走 killRootProcess，
     * 不能早返回——否则报告已停止而 root TUN 孤儿继续捕获全流量。
     * 返回 root 进程是否已确认不再存活，供 stop 如实上报成功/失败。
     */
    suspend fun disconnect(): Boolean {
        // D-20：先递增停止代次再抢 mutex，排队/轮询中的 bind 立即放弃，
        // 不会在 stop 之后复活 root 进程。
        stopGeneration.incrementAndGet()
        return mutex.withLock {
            val current = binder
            if (current != null) {
                runCatching { internalBeforeUnbind?.invoke(current) }
                runCatching { beforeUnbind?.invoke(current) }
                clearBinder(current)
                clearDeliveredBinder(current)
            } else {
                clearDeliveredBinder()
            }
            withContext(Dispatchers.IO) {
                if (current != null) {
                    // requestStop 是 binder 调用，分段限时防挂死占 mutex。
                    runBlockingWithTimeout("request-stop") {
                        runCatching { current.requestStop() }
                        true
                    }
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (
                        System.currentTimeMillis() < deadline && current.asBinder().pingBinder()
                    ) {
                        Thread.sleep(100L)
                    }
                    if (
                        !current.asBinder().pingBinder() && !isRootProcessRunningByPidFile()
                    ) {
                        return@withContext true
                    }
                }
                // binder 不存在或 requestStop 后仍存活：直接杀进程并确认。
                killRootProcess()
                val deadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < deadline) {
                    val binderAlive = current?.asBinder()?.pingBinder() == true
                    if (!binderAlive && !isRootProcessRunningByPidFile()) {
                        return@withContext true
                    }
                    Thread.sleep(100L)
                }
                val stopped =
                    current?.asBinder()?.pingBinder() != true && !isRootProcessRunningByPidFile()
                if (!stopped) {
                    android.util.Log.w(
                        "RootTunBinding",
                        "disconnect: root process still alive after kill",
                    )
                }
                stopped
            }
        }
    }

    /**
     * D-19：[disconnect] 无 Context 参数，靠最近一次 bind/query/remoteCall
     * 记住的 filesDir 读 pid 文件确认 root 进程已死。未知时返回 false
     * （只靠 binder ping 判断），不假报存活。
     */
    private fun isRootProcessRunningByPidFile(): Boolean {
        val filesDir = lastKnownFilesDir ?: return false
        val pid =
            runCatching { File(filesDir, "root_tun.pid").readText().trim().toInt() }
                .getOrNull() ?: return false
        val cmdline =
            runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull() ?: return false
        return cmdline.contains("RootTunMain")
    }

    fun cachedBinder(context: Context): IRootTunService? {
        val current = binder ?: return null
        if (RootTunRuntimeRecovery.isBinderAlive(current)) {
            return current
        }
        invalidateConnection(context.appContextOrSelf, "RootTun binder cache is dead")
        return null
    }

    fun invalidateConnection(context: Context, reason: String?) {
        val (stale, recipient) =
            synchronized(connectionStateLock) {
                val current = binder
                val currentRecipient = deathRecipient
                binder = null
                deathRecipient = null
                current to currentRecipient
            }
        if (stale != null && recipient != null) {
            runCatching { stale.asBinder().unlinkToDeath(recipient, 0) }
        }
        // D-21：连接失效时同步清 delivered，避免 stale delivered 遮蔽新 binder。
        if (stale != null) {
            clearDeliveredBinder(stale)
        }
        RootTunRuntimeRecovery.handleBinderGone(context, reason)
    }

    private fun clearBinder(expected: IRootTunService) {
        synchronized(connectionStateLock) {
            if (binder !== expected) return
            binder = null
            deathRecipient = null
        }
    }

    fun createIntent(context: Context): Intent = Intent(context, RootTunRootService::class.java)
}

// ── RootTunBindingContractAdapter ───────────────────────────────────────

/**
 * Adapter that wraps [RootTunBinding] to implement [RootTunBindingContract]
 * for use by runtime:client via the contract registry.
 */
class RootTunBindingContractAdapter(
    private val delegate: RootTunBinding,
) : RootTunBindingContract {

    override suspend fun <T> remoteCall(
        context: Context,
        onBinderFailure: (() -> T)?,
        block: (Any) -> T,
    ): T = delegate.remoteCall(context, onBinderFailure) { binder -> block(binder) }

    override suspend fun <T> queryCall(
        context: Context,
        fallback: () -> T,
        block: (Any) -> T,
    ): T = delegate.queryCall(context, fallback) { binder -> block(binder) }

    override suspend fun bind(context: Context): Any = delegate.bind(context)

    override fun cachedBinder(context: Context): Any? = delegate.cachedBinder(context)

    override fun createIntent(context: Context): Intent = delegate.createIntent(context)

    override suspend fun disconnect() {
        // 契约层无返回值；进程是否确认已死由 bridge stop 路径直接读
        // delegate.disconnect() 的返回值如实上报（D-19）。
        delegate.disconnect()
    }

    override fun afterBind(callback: ((Any) -> Unit)?) {
        delegate.afterBind = callback?.let { cb -> { service: IRootTunService -> cb(service) } }
    }

    override fun beforeUnbind(callback: ((Any) -> Unit)?) {
        delegate.beforeUnbind = callback?.let { cb -> { service: IRootTunService -> cb(service) } }
    }
}
