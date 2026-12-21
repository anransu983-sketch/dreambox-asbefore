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

package com.suanran.dreambox.runtime.service.config

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import java.net.InetSocketAddress

class SocketOwnerResolver(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val packageManager = context.packageManager

    // D-44: bounded LRU with TTL. The previous unbounded cache grew forever
    // and, worse, never expired: after an app was uninstalled and its UID
    // reused by another app, per-package rules kept matching the old owner.
    private data class CacheEntry(val packageName: String, val resolvedAtMillis: Long)

    private val packageCache =
        object : LinkedHashMap<Int, CacheEntry>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Int, CacheEntry>?,
            ): Boolean = size > MAX_CACHE_ENTRIES
        }

    fun queryOwner(protocol: Int, source: InetSocketAddress, target: InetSocketAddress): String {
        if (Build.VERSION.SDK_INT < 29) {
            return encode(-1, "")
        }

        val uid = resolveUid(protocol, source, target)
        if (uid < 0) {
            return encode(-1, "")
        }

        return encode(uid, resolvePackageName(uid))
    }

    private fun encode(uid: Int, packageName: String): String = "$uid\t$packageName"

    private fun resolveUid(
        protocol: Int,
        source: InetSocketAddress,
        target: InetSocketAddress,
    ): Int =
        runCatching { connectivity?.getConnectionOwnerUid(protocol, source, target) ?: -1 }
            .getOrDefault(-1)

    private fun resolvePackageName(uid: Int): String {
        val now = SystemClock.elapsedRealtime()
        synchronized(packageCache) {
            val cached = packageCache[uid]
            if (cached != null && now - cached.resolvedAtMillis < CACHE_TTL_MILLIS) {
                return cached.packageName
            }
        }

        val packageName =
            runCatching { packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty() }
                .getOrElse { "" }

        synchronized(packageCache) {
            if (packageName.isNotEmpty()) {
                packageCache[uid] = CacheEntry(packageName, now)
            } else {
                // UID no longer maps to a package (uninstalled/reused):
                // drop any stale attribution instead of keeping it.
                packageCache.remove(uid)
            }
        }

        return packageName
    }

    private companion object {
        const val MAX_CACHE_ENTRIES = 512
        const val CACHE_TTL_MILLIS = 5 * 60 * 1_000L
    }
}
