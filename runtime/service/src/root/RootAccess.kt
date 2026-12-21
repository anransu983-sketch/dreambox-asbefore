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
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.runtime.api.root.RootAccessStatus
import com.suanran.dreambox.runtime.api.root.RootAccessSupportContract
import com.suanran.dreambox.runtime.api.root.RootPackageQueryContract
import com.topjohnwu.superuser.Shell
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object RootPackageShell : RootPackageQueryContract {
    /**
     * D-32：per-entry 时间戳。旧实现整表一个 cachedAt，部分查询合并后把
     * 整体 TTL 刷新，频繁查询可使陈旧 UID 映射无限续命；UID 复用后隔离/
     * 捕获规则打到错误应用。现每条映射独立过期，部分查询只刷新被查条目，
     * 全量查询才整体替换（并清掉已卸载包的旧条目）。
     */
    private data class UidEntry(val uid: Int, val cachedAt: Long) {
        fun isFresh(now: Long): Boolean = now - cachedAt <= CACHE_TTL_MS
    }

    private data class CacheEntry<T>(
        val value: T,
        val cachedAt: Long,
    ) {
        fun isFresh(now: Long): Boolean = now - cachedAt <= CACHE_TTL_MS
    }

    private val packageUidRegex = Regex("""^package:([^\s]+).*(?:uid|userId):(\d+)\b""")
    private val packageNameRegex = Regex("""^package:([^\s]+)""")

    private val cacheLock = Any()

    // Guarded by cacheLock.
    private var packageUidCache: Map<String, UidEntry> = emptyMap()

    @Volatile private var packageNameCache: CacheEntry<Set<String>>? = null

    /**
     * D-04：本文件内 shell 超时（仿 RootPrivilegedActions.runShellWithTimeout）。
     * getShell 可能等 Magisk 授权弹窗、pm/cmd 可能挂起；超时=失败+日志，
     * 不无限阻塞调用方（bind 的 requireRootTunAccess、包解析等）。
     */
    private fun <T> runShellWithTimeout(label: String, timeoutMs: Long, block: () -> T): T? {
        val task = FutureTask(Callable { block() })
        Thread(task, "root-access-$label").apply {
            isDaemon = true
            start()
        }
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            task.cancel(true)
            android.util.Log.w("RootAccess", "shell timeout label=$label after ${timeoutMs}ms")
            null
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            android.util.Log.w("RootAccess", "shell interrupted label=$label")
            null
        } catch (error: ExecutionException) {
            android.util.Log.w("RootAccess", "shell failed label=$label: ${error.cause}")
            null
        }
    }

    override fun hasRootAccess(): Boolean =
        runShellWithTimeout("get-shell", SHELL_GET_TIMEOUT_MS) { Shell.getShell().isRoot }
            ?: false

    fun queryPackageUidMap(packages: Set<String>? = null): Map<String, Int>? {
        if (!hasRootAccess()) return null

        val now = System.currentTimeMillis()
        val normalizedPackages =
            packages
                ?.asSequence()
                ?.map(String::trim)
                ?.filter(String::isNotEmpty)
                ?.toSortedSet()
                ?.takeIf { it.isNotEmpty() }

        synchronized(cacheLock) {
            if (normalizedPackages == null) {
                // 全量缓存只在每条都新鲜时才整体返回；任一条过期即重新全量查，
                // 避免陈旧条目借整体 TTL 续命。
                val cached = packageUidCache
                if (cached.isNotEmpty() && cached.values.all { it.isFresh(now) }) {
                    return cached.mapValues { it.value.uid }
                }
            } else {
                val cached = packageUidCache
                if (
                    normalizedPackages.all { pkg ->
                        cached[pkg]?.isFresh(now) == true
                    }
                ) {
                    return normalizedPackages.associateWith { cached.getValue(it).uid }
                }
            }
        }

        val stdout = mutableListOf<String>()
        val result =
            runShellWithTimeout("query-uid-map", SHELL_EXEC_TIMEOUT_MS) {
                Shell.cmd(buildUidQueryCommand(normalizedPackages)).to(stdout).exec()
            }

        if (result?.isSuccess != true) return null

        val resolved =
            stdout
                .asSequence()
                .mapNotNull { line ->
                    val match = packageUidRegex.find(line.trim()) ?: return@mapNotNull null
                    val packageName = match.groupValues[1]
                    val uid = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                    packageName to uid
                }
                .filter { (packageName, _) ->
                    normalizedPackages == null || packageName in normalizedPackages
                }
                .toMap()
                .ifEmpty { null }

        resolved?.let { value ->
            val fetchedAt = System.currentTimeMillis()
            synchronized(cacheLock) {
                if (normalizedPackages == null) {
                    // 全量结果整体替换：已卸载/换 UID 的旧条目一并失效。
                    packageUidCache = value.mapValues { (_, uid) -> UidEntry(uid, fetchedAt) }
                    packageNameCache = CacheEntry(value = value.keys, cachedAt = fetchedAt)
                } else {
                    // D-32：部分查询只刷新被查条目的时间戳，其余条目保持原
                    // cachedAt 独立过期，不再整体续命。
                    val merged = packageUidCache.toMutableMap()
                    value.forEach { (pkg, uid) -> merged[pkg] = UidEntry(uid, fetchedAt) }
                    // 被查但查不到的包（已卸载）删除旧映射，防 UID 复用误打。
                    (normalizedPackages - value.keys).forEach { merged.remove(it) }
                    packageUidCache = merged
                }
            }
        }

        return resolved
    }

    override fun queryInstalledPackageNames(): Set<String>? {
        if (!hasRootAccess()) return null

        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = packageUidCache
            if (cached.isNotEmpty() && cached.values.all { it.isFresh(now) }) {
                return cached.keys
            }
        }

        packageNameCache
            ?.takeIf { it.isFresh(now) }
            ?.value
            ?.takeIf { it.isNotEmpty() }
            ?.let {
                return it
            }

        val stdout = mutableListOf<String>()
        val result =
            runShellWithTimeout("query-package-names", SHELL_EXEC_TIMEOUT_MS) {
                Shell.cmd("cmd package list packages || pm list packages").to(stdout).exec()
            }

        if (result?.isSuccess != true) return null

        return stdout
            .asSequence()
            .mapNotNull { line -> packageNameRegex.find(line.trim())?.groupValues?.getOrNull(1) }
            .toSet()
            .ifEmpty { null }
            ?.also { packageNameCache = CacheEntry(it, System.currentTimeMillis()) }
    }

    fun invalidateCaches() {
        synchronized(cacheLock) {
            packageUidCache = emptyMap()
        }
        packageNameCache = null
    }

    private fun buildUidQueryCommand(packages: Set<String>?): String {
        if (packages.isNullOrEmpty()) {
            return "cmd package list packages -U || pm list packages -U"
        }

        if (packages.size == 1) {
            val filter = escapeShellArg(packages.first())
            return "cmd package list packages -U $filter || pm list packages -U $filter"
        }

        val filters = packages.joinToString(" ") { escapeShellArg(it) }
        return "for pkg in $filters; do cmd package list packages -U \"\$pkg\" || pm list packages -U \"\$pkg\"; done"
    }

    private fun escapeShellArg(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    // D-04：getShell 等授权弹窗给足时间但有界；pm/cmd 查询正常应秒级返回。
    private const val SHELL_GET_TIMEOUT_MS = 10_000L
    private const val SHELL_EXEC_TIMEOUT_MS = 15_000L
}

object RootAccessSupport : RootAccessSupportContract {
    override fun evaluate(@Suppress("UNUSED_PARAMETER") context: Context): RootAccessStatus {
        val rootAccessGranted = RootPackageShell.hasRootAccess()
        return RootAccessStatus(
            rootAccessGranted = rootAccessGranted,
            blockedMessage = FlyTxt.NetworkSettings.Error.RootRequired,
        )
    }

    override suspend fun evaluateAsync(context: Context): RootAccessStatus =
        withContext(Dispatchers.IO) { evaluate(context) }

    override suspend fun requireRootTunAccess(context: Context): RootAccessStatus =
        evaluateAsync(context).also { status ->
            check(status.canStartRootTun) { status.rootTunBlockedMessage() }
        }
}
