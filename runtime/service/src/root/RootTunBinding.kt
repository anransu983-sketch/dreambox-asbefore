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

        @Volatile private var deliveredBinder: IRootTunService? = null

        /** Called by [RootTunBinderProvider] when the root process pushes its binder. */
        fun onBinderDelivered(service: IRootTunService) {
            deliveredBinder = service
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
                afterBind = { service ->
                    runCatching { service.registerStateObserver(statusObserver) }
                }
                beforeUnbind = { service ->
                    runCatching { service.unregisterStateObserver(statusObserver) }
                }
            }
    }

    private val mutex = Mutex()
    private val connectionStateLock = Any()

    @Volatile private var binder: IRootTunService? = null

    @Volatile private var deathRecipient: IBinder.DeathRecipient? = null

    @Volatile private var clientToken: android.os.Binder? = null

    /**
     * Invoked once per freshly-established binder. Lets the owner (re)register
     * cross-process callbacks such as `IRootTunStateObserver` on every (re)bind.
     */
    @Volatile var afterBind: ((IRootTunService) -> Unit)? = null

    /** Invoked with the current binder right before [disconnect] tears it down. */
    @Volatile var beforeUnbind: ((IRootTunService) -> Unit)? = null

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

    suspend fun bind(context: Context): IRootTunService {
        val appContext = context.appContextOrSelf
        cachedBinder(appContext)?.let {
            return it
        }

        return mutex.withLock {
            cachedBinder(appContext)?.let {
                return it
            }

            try {
                bindOnce(appContext)
            } catch (timeout: TimeoutCancellationException) {
                cachedBinder(appContext)?.let {
                    return it
                }
                logBind(appContext, "bind timeout, resetting shell and retrying")
                runCatching { Shell.getShell().close() }
                bindOnce(appContext)
            }
        }
    }

    private fun logBind(context: Context, line: String) {
        runCatching {
            RuntimeStartupLogStore(context, RuntimeStartupLogStore.Scope.ROOT_TUN)
                .append("ROOT_TUN bind: $line")
        }
    }

    private suspend fun bindOnce(appContext: Context): IRootTunService =
        withTimeout(BIND_TIMEOUT_MS) {
            val startedAt = System.currentTimeMillis()
            logBind(appContext, "begin")
            RootAccessSupport.requireRootTunAccess(appContext)
            logBind(appContext, "root check ok cost=${System.currentTimeMillis() - startedAt}ms")
            awaitBinding(appContext)
        }

    private suspend fun awaitBinding(appContext: Context): IRootTunService {
        var relaunchedForVersion = false
        var relaunchedForStale = false
        var lastLaunchAt = 0L
        val startedAt = System.currentTimeMillis()
        while (true) {
            val candidate = deliveredBinder ?: lookupBinder(appContext)
            if (candidate != null) {
                if (isCompatible(candidate)) {
                    return adoptBinder(appContext, candidate)
                }
                if (!relaunchedForVersion) {
                    relaunchedForVersion = true
                    logBind(appContext, "incompatible root process, killing and relaunching")
                    deliveredBinder = null
                    killRootProcess()
                    launchRootProcess(appContext)
                    lastLaunchAt = System.currentTimeMillis()
                }
            } else if (
                !isRootProcessRunning(appContext) &&
                    System.currentTimeMillis() - lastLaunchAt >= LAUNCH_COOLDOWN_MS
            ) {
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
                launchRootProcess(appContext)
                lastLaunchAt = System.currentTimeMillis()
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    private fun isCompatible(remote: IRootTunService): Boolean =
        runCatching { remote.protocolVersion == RootTunRootService.PROTOCOL_VERSION }
            .getOrDefault(false)

    private fun isRootProcessRunning(appContext: Context): Boolean {
        val pid =
            runCatching { File(appContext.filesDir, "root_tun.pid").readText().trim().toInt() }
                .getOrNull() ?: return false
        val cmdline =
            runCatching { File("/proc/$pid/cmdline").readText() }.getOrNull() ?: return false
        return cmdline.contains("RootTunMain")
    }

    private fun killRootProcess() {
        runCatching { Shell.cmd("pkill -f 'RootTunMai[n]'; true").exec() }
    }

    private fun lookupBinder(appContext: Context): IRootTunService? {
        val raw =
            runCatching {
                val serviceManager = Class.forName("android.os.ServiceManager")
                serviceManager
                    .getMethod("getService", String::class.java)
                    .invoke(null, RootTunMain.serviceName(Process.myUid())) as? IBinder
            }.onFailure { logBind(appContext, "getService failed ${it.javaClass.simpleName}") }
                .getOrNull() ?: return null
        if (!raw.pingBinder()) return null
        return IRootTunService.Stub.asInterface(raw)
    }

    private fun adoptBinder(appContext: Context, remote: IRootTunService): IRootTunService {
        val recipient =
            IBinder.DeathRecipient {
                logBind(appContext, "binder died")
                invalidateConnection(appContext, "RootTun binder died")
            }
        runCatching { remote.asBinder().linkToDeath(recipient, 0) }
        val token = android.os.Binder()
        clientToken = token
        runCatching { remote.registerClient(token) }
        synchronized(connectionStateLock) {
            binder = remote
            deathRecipient = recipient
        }
        logBind(appContext, "onServiceConnected")
        runCatching { afterBind?.invoke(remote) }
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
        val command =
            "(setsid env CLASSPATH=$classpath /system/bin/app_process64 " +
                "-Djava.library.path=$libraryPath /system/bin " +
                "com.suanran.dreambox.runtime.service.root.RootTunMain " +
                "${Process.myUid()} </dev/null >${stderrFile.absolutePath} 2>&1)&"
        logBind(appContext, "launch root process dex=${dexFiles.size}")
        val result = Shell.cmd(command).exec()
        check(result.isSuccess) { "root process launch failed: ${result.err}" }
        logBind(appContext, "root process launch posted")
    }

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

    suspend fun disconnect() {
        mutex.withLock {
            val current = binder ?: return

            runCatching { beforeUnbind?.invoke(current) }
            clearBinder(current)
            withContext(Dispatchers.IO) {
                runCatching { current.requestStop() }
                val deadline = System.currentTimeMillis() + 3_000L
                while (System.currentTimeMillis() < deadline && current.asBinder().pingBinder()) {
                    Thread.sleep(100L)
                }
                if (current.asBinder().pingBinder()) {
                    killRootProcess()
                }
            }
        }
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

    override suspend fun bind(context: Context): Any = delegate.bind(context)

    override fun cachedBinder(context: Context): Any? = delegate.cachedBinder(context)

    override fun createIntent(context: Context): Intent = delegate.createIntent(context)

    override suspend fun disconnect() = delegate.disconnect()

    override fun afterBind(callback: ((Any) -> Unit)?) {
        delegate.afterBind = callback?.let { cb -> { service: IRootTunService -> cb(service) } }
    }

    override fun beforeUnbind(callback: ((Any) -> Unit)?) {
        delegate.beforeUnbind = callback?.let { cb -> { service: IRootTunService -> cb(service) } }
    }
}
