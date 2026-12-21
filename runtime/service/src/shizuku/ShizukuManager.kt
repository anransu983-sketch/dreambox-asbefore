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

package com.suanran.dreambox.runtime.service.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 访问 Shizuku / Sui 特权服务。Sui 在此处无需显式初始化：`rikka.shizuku.ShizukuProvider`（已在应用清单中声明）会在其 `onCreate` 中完成初始化，而该方法在 `Application.onCreate` 之前运行。 */
object ShizukuManager {
    private const val TAG = "FlyCatShizuku"
    private const val XMSF_PACKAGE = "com.xiaomi.xmsf"
    private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val PERMISSION_REQUEST_CODE = 1001
    private const val STANDBY_BUCKET_ACTIVE = 10
    private const val STANDBY_BUCKET_RESTRICTED = 45
    private const val USER_SERVICE_VERSION = 1
    private const val BIND_TIMEOUT_SECONDS = 3L
    /** 绑定失败后的冷却时长，期间直接走 binder 兜底，避免每轮更新都重试绑定。 */
    private const val BIND_RETRY_COOLDOWN_MS = 30_000L
    /** isAvailable 结果的短 TTL：避免每次岛屿更新都查询 binder 与权限。 */
    private const val AVAILABLE_REFRESH_MS = 10_000L
    /** 打包构建会将此类保留在 APK 的加载器 DEX 中（见 :pack），因为打包后的负载位于 /data/user/0/<pkg> 下，Shizuku 所运行的 shell 用户无法读取。 */
    private const val LOADER_USER_SERVICE_CLASS = "dev.flycat.loader.ShizukuUserService"
    private val userServiceClass: String by lazy {
        runCatching { Class.forName(LOADER_USER_SERVICE_CLASS) }.fold(
            onSuccess = { LOADER_USER_SERVICE_CLASS },
            onFailure = { PrivilegedServiceImpl::class.java.name },
        )
    }
    // 由服务连接回调写入，从流量更新器的线程读取。
    @Volatile private var privilegedService: IPrivilegedService? = null
    @Volatile private var serviceConnected = false
    @Volatile private var bindLatch = CountDownLatch(1)
    @Volatile private var nextBindAttemptAt = 0L
    @Volatile private var userServiceArgs: Shizuku.UserServiceArgs? = null
    // D-08：缓存字段跨线程读写，必须 volatile（旧代码非 volatile 可见性无保证）。
    @Volatile private var lastAvailableCheckAt = 0L
    @Volatile private var lastAvailable = false

    /**
     * D-08：bindLatch 并发替换竞态防护——绑定尝试全程持 bindMutex，同一时刻
     * 只有一个 latch 在等，回调 countDown 的必是当前等待者。
     */
    private val bindMutex = Mutex()

    /**
     * D-08：正在使用用户服务的调用计数。unbindUserService 在计数非零时延后，
     * 不打断隔离守护正在用的用户服务；计数归零时自动执行延后的 unbind。
     */
    private val userServiceUseLock = Any()
    private var userServiceUsers = 0
    private var pendingUnbind = false
    private val bypassMutex = Mutex()
    /** 持有 bypass 的活跃会话数。防火墙仅在 0↔1 翻转，避免每帧改写系统状态。 */
    private var bypassHolders = 0
    /** 计数代表一条尚未恢复的防火墙规则，而非活跃会话。 */
    private var restorePending = false
    private val serviceConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(
            name: ComponentName?,
            binder: IBinder?,
        ) {
            if (binder != null && binder.pingBinder()) {
                privilegedService = IPrivilegedService.Stub.asInterface(binder)
                serviceConnected = true
                bindLatch.countDown()
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            resetBinding()
        }
        override fun onBindingDied(name: ComponentName?) {
            resetBinding()
        }
        override fun onNullBinding(name: ComponentName?) {
            resetBinding()
        }
    }
    /** 放弃缓存的 binder 并释放等待中的调用者，而不是让其超时。 */
    private fun resetBinding() {
        privilegedService = null
        serviceConnected = false
        bindLatch.countDown()
    }
    /** 结果短 TTL 缓存（见 [AVAILABLE_REFRESH_MS]）；设置页的实时状态查询走 [hasPermission] 不缓存。 */
    fun isAvailable(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastAvailableCheckAt < AVAILABLE_REFRESH_MS) {
            return lastAvailable
        }
        lastAvailableCheckAt = now
        lastAvailable = runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return lastAvailable
    }
    fun isRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    fun hasPermission(): Boolean = runCatching {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)
    fun requestPermission(callback: (Boolean) -> Unit) {
        val running = isRunning()
        val granted = running && hasPermission()
        Log.i(TAG, "requestPermission: running=$running granted=$granted")
        if (!running) {
            callback(false)
            return
        }
        if (granted) {
            callback(true)
            return
        }
        val listener = object : Shizuku.OnRequestPermissionResultListener {
            override fun onRequestPermissionResult(
                requestCode: Int,
                grantResult: Int,
            ) {
                Shizuku.removeRequestPermissionResultListener(this)
                Log.i(TAG, "permission result: code=$requestCode grant=$grantResult")
                callback(grantResult == PackageManager.PERMISSION_GRANTED)
            }
        }
        Shizuku.addRequestPermissionResultListener(listener)
        runCatching { Shizuku.requestPermission(PERMISSION_REQUEST_CODE) }.onSuccess { Log.i(TAG, "requestPermission: request sent, awaiting result") }.onFailure { error ->
            Log.w(TAG, "Shizuku permission request failed", error)
            Shizuku.removeRequestPermissionResultListener(listener)
            callback(false)
        }
    }
    fun openShizuku(context: Context): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)?: return@runCatching false
        context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)
    /** 取得一份 XMSF bypass 持有。HyperOS 只在网络持续被阻断时保留非官方超级岛，故防火墙在首个持有者到达时阻断、最后一个持有者离开时恢复。返回 false 表示防火墙未能改动，稍后调用会重试。 */
    suspend fun acquireXmsfBypass(context: Context): Boolean = bypassMutex.withLock {
        if (restorePending) {
            restorePending = false
            return@withLock true
        }
        if (bypassHolders > 0) {
            bypassHolders += 1
            return@withLock true
        }
        if (!isAvailable()) {
            Log.i(TAG, "island bypass skipped: available=false")
            return@withLock false
        }
        if (!setXmsfNetworkingBlocked(context, blocked = true)) return@withLock false
        bypassHolders = 1
        true
    }
    /** 释放一份持有。若本持有仍是最后一份且防火墙恢复失败，计数保持为一以便下次释放重试。 */
    suspend fun releaseXmsfBypass(context: Context): Boolean = bypassMutex.withLock {
        when {
            bypassHolders > 1 -> {
                bypassHolders -= 1
                true
            }
            bypassHolders == 1 && setXmsfNetworkingBlocked(context, blocked = false) -> {
                bypassHolders = 0
                restorePending = false
                true
            }
            bypassHolders == 1 -> {
                restorePending = true
                false
            }
            else -> true
        }
    }
    private suspend fun setXmsfNetworkingBlocked(context: Context, blocked: Boolean): Boolean =
        setPackageNetworkingBlocked(context, XMSF_PACKAGE, blocked)

    /**
     * 系统级断网（应用隔离强隔离）：经 Shizuku 给 [packageName] 下 OEM_DENY 防火墙规则。
     * 规则在 netd 里，梦盒进程被杀也还在，直到恢复或重启；链机型相关，失败只返回 false，
     * 调用方仍有 VPN 守护兜底。
     */
    suspend fun setPackageNetworkingBlocked(
        context: Context,
        packageName: String,
        blocked: Boolean,
    ): Boolean {
        val uid = runCatching { context.packageManager.getPackageUid(packageName, 0) }
                .onFailure { error -> Log.w(TAG, "$packageName is not installed", error) }
                .getOrNull()
                ?: return false
        return setUidNetworkingBlocked(context, uid, blocked)
    }

    suspend fun setUidNetworkingBlocked(
        context: Context,
        uid: Int,
        blocked: Boolean,
    ): Boolean {
        if (!isAvailable()) return false
        acquireUserServiceUse()
        try {
            val viaUserService =
                getPrivilegedService(context)?.let { service ->
                    runCatching { service.setPackageNetworkingEnabled(uid, !blocked) }
                        .onSuccess { ok -> Log.i(TAG, "uid $uid networking ${if (blocked) "blocked" else "restored"} via user service: $ok") }
                        .onFailure { error -> Log.w(TAG, "User service call failed", error) }
                        .getOrDefault(false)
                }
            if (viaUserService == true) return true
            // D-08：用户服务返回 false/抛错/绑不上时一律回落 binder 直连（旧代码
            // 只在 bind 不到时回落，假失败会让隔离全断层无故失效）。回落与用户
            // 服务下的是同一状态，迟到执行不改变最终结果方向。
            if (viaUserService == false) {
                Log.w(TAG, "User service reported failure for uid $uid, falling back to binder")
            }
            val connectivity = SystemServiceHelper.getSystemService("connectivity") ?: return false
            return OemDenyFirewall.setPackageDenied(
                connectivity = ShizukuBinderWrapper(connectivity),
                uid = uid,
                denied = blocked,
            ).also { ok -> Log.i(TAG, "uid $uid networking ${if (blocked) "blocked" else "restored"} via binder fallback: $ok") }
        } finally {
            releaseUserServiceUse()
        }
    }

    /** 待机压制（黑阈式）：把应用待机等级压到受限或恢复活跃，减少后台唤醒。 */
    suspend fun setPackageStandbyRestricted(
        packageName: String,
        userId: Int,
        restricted: Boolean,
    ): Boolean {
        if (!isAvailable()) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                    val usageStats = SystemServiceHelper.getSystemService("usagestats")
                        ?: error("usagestats service binder is not available")
                    val manager = Class.forName("android.app.usage.IUsageStatsManager\$Stub")
                        .getMethod("asInterface", IBinder::class.java)
                        .invoke(null, ShizukuBinderWrapper(usageStats))
                        ?: error("usage stats manager is not available")
                    val bucket = if (restricted) STANDBY_BUCKET_RESTRICTED else STANDBY_BUCKET_ACTIVE
                    manager.javaClass
                        .getMethod(
                            "setAppStandbyBucket",
                            String::class.java,
                            Int::class.javaPrimitiveType,
                            Int::class.javaPrimitiveType,
                        )
                        .invoke(manager, packageName, bucket, userId)
                    true
                }
                .onFailure { error -> Log.w(TAG, "setAppStandbyBucket failed for $packageName", error) }
                .getOrDefault(false)
        }
    }

    /** 强停 [packageName]（应用隔离触发强停）：经 Shizuku binder 调 ActivityManager.forceStopPackage。 */
    suspend fun forceStopPackage(
        context: Context,
        packageName: String,
        userId: Int = android.os.Process.myUid() / 100000,
    ): Boolean {
        if (!isAvailable()) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                    val activity = SystemServiceHelper.getSystemService("activity")
                        ?: error("activity service binder is not available")
                    val manager = Class.forName("android.app.IActivityManager\$Stub")
                        .getMethod("asInterface", IBinder::class.java)
                        .invoke(null, ShizukuBinderWrapper(activity))
                        ?: error("activity manager is not available")
                    manager.javaClass
                        .getMethod(
                            "forceStopPackage",
                            String::class.java,
                            Int::class.javaPrimitiveType,
                        )
                        .invoke(manager, packageName, userId)
                    true
                }
                .onFailure { error -> Log.w(TAG, "forceStopPackage failed for $packageName", error) }
                .getOrDefault(false)
        }
    }
    private suspend fun getPrivilegedService(context: Context): IPrivilegedService? {
        privilegedService?.takeIf { serviceConnected }?.let { return it }
        // 冷却期内直接走 binder 兜底，避免每轮更新都 fork user service 并阻塞等待。
        if (SystemClock.elapsedRealtime() < nextBindAttemptAt) {
            return null
        }
        // D-08：串行化绑定尝试，bindLatch 不再被并发调用互相替换。
        return bindMutex.withLock {
            privilegedService?.takeIf { serviceConnected }?.let { return@withLock it }
            if (SystemClock.elapsedRealtime() < nextBindAttemptAt) {
                return@withLock null
            }
            withContext(Dispatchers.IO) {
            runCatching {
                val latch = CountDownLatch(1)
                bindLatch = latch
                val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, userServiceClass)).daemon(false).processNameSuffix("privileged").debuggable(false).version(USER_SERVICE_VERSION)
                userServiceArgs = args
                Shizuku.bindUserService(args, serviceConnection)
                if (latch.await(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    nextBindAttemptAt = 0L
                    privilegedService
                } else {
                    Log.w(TAG, "Timed out binding the Shizuku user service")
                    nextBindAttemptAt = SystemClock.elapsedRealtime() + BIND_RETRY_COOLDOWN_MS
                    null
                }
            }
            .onFailure { error ->
                Log.w(TAG, "Unable to bind the Shizuku user service", error)
                nextBindAttemptAt = SystemClock.elapsedRealtime() + BIND_RETRY_COOLDOWN_MS
            }
            .getOrNull()
            }
        }
    }
    private fun acquireUserServiceUse() {
        synchronized(userServiceUseLock) { userServiceUsers++ }
    }

    private fun releaseUserServiceUse() {
        val shouldUnbind =
            synchronized(userServiceUseLock) {
                userServiceUsers = (userServiceUsers - 1).coerceAtLeast(0)
                if (userServiceUsers == 0 && pendingUnbind) {
                    pendingUnbind = false
                    true
                } else {
                    false
                }
            }
        if (shouldUnbind) unbindUserService()
    }

    /**
     * 服务停止时释放常驻的 user service 进程。D-08：仍有调用在用（隔离守护
     * 下发中）时延后到计数归零，绝不中途打断；下次使用会自动重新绑定。
     */
    fun unbindUserService() {
        synchronized(userServiceUseLock) {
            if (userServiceUsers > 0) {
                pendingUnbind = true
                Log.i(TAG, "Deferring user service unbind: $userServiceUsers call(s) in flight")
                return
            }
        }
        val args = userServiceArgs ?: return
        userServiceArgs = null
        runCatching { Shizuku.unbindUserService(args, serviceConnection, true) }
            .onFailure { error -> Log.w(TAG, "Unable to unbind the Shizuku user service", error) }
        resetBinding()
    }
}
