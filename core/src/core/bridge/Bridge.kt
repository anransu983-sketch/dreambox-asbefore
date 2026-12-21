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

package com.suanran.dreambox.core.bridge

import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.annotation.Keep
import com.suanran.dreambox.core.BuildConfigHolder
import com.suanran.dreambox.core.Global
import com.suanran.dreambox.core.kernel.KernelManager
import com.suanran.dreambox.core.util.NativeLibraryLoader
import com.suanran.dreambox.core.util.path.runtimeHomeDir
import kotlinx.coroutines.CompletableDeferred
import java.io.File
import timber.log.Timber

@Keep
object Bridge {
    /**
     * C-02：原生初始化不再放在 object init 里。旧实现同步加载 .so/读包信息/nativeInit，
     * 任一步失败（Global 未 init、.so 加载瞬时失败等）都抛 ExceptionInInitializerError，
     * 此后本进程再触碰 Bridge 恒 NoClassDefFoundError，补调 Global.init() 也救不回，
     * 只能杀进程。改为显式惰性初始化：失败记录原因并可重试，类本身永不毒化；
     * 调用方经 [preload]/[ensureInitialized] 拿到成败、经 [initError] 拿到原因，
     * 或用 [requireReady] 在调 native 前得到带 cause 的明确异常。
     */
    @Volatile
    private var ready = false

    @Volatile
    private var lastInitError: Throwable? = null

    private val initLock = Any()

    /** codePath fd 只 detach 一次，重试初始化不重复泄漏 fd（仅在 initLock 内访问）。 */
    private var codePathFdDetached = false

    val isReady: Boolean
        get() = ready

    /** 最近一次初始化失败的原因；成功后为 null。 */
    fun initError(): Throwable? = lastInitError

    /**
     * Triggers native library loading and JNI initialization on the calling thread.
     * Call this from a background thread during app startup so the main thread is never blocked.
     * Returns false (instead of throwing) when initialization failed; see [initError].
     * A later call retries, so a transient failure does not poison the process.
     */
    fun preload(): Boolean = ensureInitialized()

    /** 初始化（已就绪直接返回 true）；失败捕获一切 Throwable 记录原因并返回 false，可重试。 */
    fun ensureInitialized(): Boolean {
        if (ready) return true
        synchronized(initLock) {
            if (ready) return true
            return try {
                initializeNative()
                ready = true
                lastInitError = null
                true
            } catch (error: Throwable) {
                // UnsatisfiedLinkError（.so 缺失/架构不符）、IllegalStateException
                // （Global 未 init）、NameNotFoundException、IOException 等一律降级为
                // 明确错误状态，绝不让 object 初始化失败毒化整个进程。
                lastInitError = error
                Timber.e(error, "Bridge native initialization failed; will retry on next call")
                false
            }
        }
    }

    /**
     * 调 native 方法前的门：确保已初始化并返回 this 以便链式调用
     * （`Bridge.requireReady().nativeX(...)`）。失败抛带原始 cause 的
     * IllegalStateException，调用方能拿到确切原因而非 NoClassDefFoundError。
     */
    fun requireReady(): Bridge {
        if (!ensureInitialized()) {
            throw IllegalStateException(
                "Bridge native library failed to initialize: ${lastInitError?.message}",
                lastInitError,
            )
        }
        return this
    }

    external fun nativeCompile(requestJson: String): String

    /** Blocking panel/generic module script run; call off the main thread. */
    external fun nativeRunPanelScript(requestJson: String): String

    /** Convert Egern YAML / Surge .sgmodule / Loon .plugin text to module JSON, or {"error":...}. */
    external fun nativeImportModule(text: String, sourceUrl: String): String

    /** Generate the module MITM CA; returns {"certPem":...,"keyPem":...} or {"error":...}. */
    external fun nativeMitmGenerateCa(): String

    /** Start/restart the MITM intercept proxy from a JSON config; returns status JSON. */
    external fun nativeMitmStart(configJson: String): String

    external fun nativeMitmStop()

    external fun nativeMitmStatus(): String

    /** Aggregate Home dashboard state (speed ring buffer, traffic share, latency filter, shortcuts) in Rust. */
    external fun nativeDashboardAggregate(requestJson: String): String

    /** Push one real download/upload bps sample into the Rust speed ring buffer and return buffer JSON. */
    external fun nativeDashboardPushSpeed(downloadBps: Long, uploadBps: Long): String

    /** Clear the Rust speed ring buffer when disconnected. */
    external fun nativeDashboardResetSpeed()


    external fun nativeCompileAndLoadConfigSummary(
        completable: CompletableDeferred<Unit>,
        requestJson: String,
    ): String

    external fun nativeCompileAndInspectGroups(
        requestJson: String,
        profileDir: String,
        excludeNotSelectable: Boolean,
    ): String?

    external fun nativeCompileAndInspectTunRouteExcludeAddress(requestJson: String): String?

    external fun nativeReset()

    external fun nativeForceGc()

    external fun nativeQueryTunnelState(): String

    external fun nativeQueryTrafficNow(): Long

    external fun nativeQueryTrafficTotal(): Long

    external fun nativeQueryConnections(): String

    external fun nativeQueryConnectionsOverview(): String

    external fun nativeQueryConnectionGeneration(): Long

    external fun nativeQueryProxyGroupVersion(): Long

    external fun nativeQueryRules(): String

    external fun nativeSetRuleDisabled(index: Int, disabled: Boolean): Boolean

    external fun nativeCloseConnection(id: String): Boolean

    external fun nativeCloseAllConnections()

    external fun nativeNotifyDnsChanged(dnsList: String)

    external fun nativeNotifyTimeZoneChanged(name: String, offset: Int)

    external fun nativeStartTun(
        fd: Int,
        stack: String,
        gateway: String,
        portal: String,
        dns: String,
        cb: TunInterface,
    )

    external fun nativeStopTun()

    external fun nativeStartRootTun(configYaml: String): String?

    external fun nativeStopRootTun()

    external fun nativeStartHttp(listenAt: String): String?

    external fun nativeStopHttp()

    external fun nativeQueryGroupNames(excludeNotSelectable: Boolean): String

    external fun nativeInspectCompiledGroups(yamlText: String, profileDir: String, excludeNotSelectable: Boolean): String?

    external fun nativeInspectCompiledGroupNames(yamlText: String, excludeNotSelectable: Boolean): String?

    external fun nativeQueryGroup(name: String, sort: String): String?

    external fun nativeQueryGroupsBatch(namesJson: String, sort: String): String?

    external fun nativeHealthCheck(completable: CompletableDeferred<Unit>, name: String)

    external fun nativeHealthCheckProxy(completable: CompletableDeferred<String>, proxyName: String)

    external fun nativeHealthCheckAll()

    external fun nativePatchTunnelMode(mode: String): Boolean

    external fun nativePatchSelector(selector: String, name: String): Boolean

    external fun nativeForcePatchSelector(selector: String, name: String): Boolean

    external fun nativeFetchAndValid(
        completable: FetchCallback,
        path: String,
        url: String,
        force: Boolean,
    )

    external fun nativeQueryProviders(): String

    external fun nativeUpdateProvider(
        completable: CompletableDeferred<Unit>,
        type: String,
        name: String,
    )

    external fun nativeSubscribeLogcat(callback: LogcatInterface)

    external fun nativeUnsubscribeLogcat()

    external fun nativeSubscribeConnectionClose(callback: ConnectionCloseInterface)

    external fun nativeUnsubscribeConnectionClose()

    external fun nativeSubscribeConnectionJoin(callback: ConnectionJoinInterface)

    external fun nativeUnsubscribeConnectionJoin()

    external fun nativeSubscribeTrafficUpdatePacked(callback: TrafficUpdatePackedInterface)

    external fun nativeUnsubscribeTrafficUpdate()

    external fun nativeCoreVersion(): String

    external fun nativeSetCustomUserAgent(userAgent: String)

    external fun nativeSetAgeSecretKey(key: String)

    external fun nativeGenAgeKey(): String?

    external fun nativeAgePublicKey(secretKey: String): String?

    external fun nativeGenX25519KeyPair(): String?

    external fun nativeGenHybridKeyPair(): String?

    external fun nativeVerifySecretKeys(secretKeys: String): Boolean

    external fun nativeToPublicKeys(secretKeys: String): String?

    external fun nativeVerifyPublicKeys(publicKeys: String): Boolean

    external fun nativeConvertMrsToText(filePath: String): String?

    private external fun nativeInit(home: String, versionName: String, sdkVersion: Int, kernelGitVersion: String)

    private fun initializeNative() {
        val ctx = Global.application

        NativeLibraryLoader.loadCoreLibraries(ctx)

        if (!codePathFdDetached) {
            ParcelFileDescriptor.open(File(ctx.packageCodePath), ParcelFileDescriptor.MODE_READ_ONLY)
                .detachFd()
            codePathFdDetached = true
        }

        val home = ctx.runtimeHomeDir.apply { mkdirs() }.absolutePath
        val versionName =
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "unknown"
        val sdkVersion = Build.VERSION.SDK_INT

        // 读取活动内核的版本信息，而非使用编译时常量。
        // 这样 web dashboard（/version）会显示实际加载的内核版本。
        val activeKernelVersion = readActiveKernelVersion(ctx)
        nativeInit(home, versionName, sdkVersion, activeKernelVersion)
        if (activeKernelVersion != BuildConfigHolder.kernelGitVersion) {
            BuildConfigHolder.updateKernelVersion(activeKernelVersion)
        }
    }

    /**
     * 从 KernelManager 元数据读取活动内核的版本字符串。
     * 若为下载内核则返回 "Name-shortCommit" 格式（如 "Meta-ac017c"），若为内置内核则返回编译时常量。
     */
    private fun readActiveKernelVersion(ctx: android.content.Context): String {
        val activeId = KernelManager.activeKernelId(ctx)
        if (activeId == KernelManager.BUNDLED_ALPHA_ID) return BuildConfigHolder.kernelGitVersion
        val name = KernelManager.installedName(ctx, activeId)
        val commit = KernelManager.installedCommit(ctx, activeId)
        return if (name.isNotBlank() && !commit.isNullOrBlank()) {
            "${name}-${commit.take(7)}"
        } else {
            BuildConfigHolder.kernelGitVersion
        }
    }
}

@Keep
interface ConnectionCloseInterface {
    fun received(jsonPayload: String)
}

@Keep
interface ConnectionJoinInterface {
    fun received(jsonPayload: String)
}

@Keep
interface TrafficUpdateInterface {
    fun received(jsonPayload: String)
}

@Keep
interface TrafficUpdatePackedInterface {
    fun received(uploadTotal: Long, downloadTotal: Long, uploadSpeed: Long, downloadSpeed: Long)
}
