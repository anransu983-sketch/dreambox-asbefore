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

package com.suanran.dreambox.core.util.network

import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

object NetworkUtils {
    /**
     * True when [port] cannot be bound because something already listens on
     * it. Invalid ports throw [IllegalArgumentException] and other bind
     * failures (e.g. permission) propagate as IOException instead of being
     * misreported as "in use". The result is advisory only: the probe socket
     * is closed immediately, so the port can be taken (or freed) right after.
     */
    fun isPortInUse(port: Int): Boolean {
        require(port in 1..65535) { "Invalid port: $port" }
        return try {
            ServerSocket(port).use { false }
        } catch (_: BindException) {
            true
        }
    }

    /**
     * Waits until a TCP connection to [host]:[port] succeeds or [timeoutMs]
     * elapses. Note the probe is a real connection: a service that accepts
     * only once will consume it. [host] is resolved once up front; a slow DNS
     * lookup can still overrun the deadline, but per-probe connect time and
     * sleeps are clamped to the remaining budget.
     */
    suspend fun waitForPortReady(host: String, port: Int, timeoutMs: Long = 5000, probeIntervalMs: Long = 120): Boolean = withContext(Dispatchers.IO) {
        require(port in 1..65535) { "Invalid port: $port" }
        require(host.isNotBlank()) { "Host must not be blank" }
        if (timeoutMs <= 0L) return@withContext false
        val address = runCatching { InetAddress.getByName(host) }.getOrNull()
            ?: return@withContext false
        val interval = probeIntervalMs.coerceAtLeast(10L)
        val start = SystemClock.elapsedRealtime()
        var remaining = timeoutMs
        while (remaining > 0L) {
            val connected = runCatching {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(address, port),
                        remaining.coerceAtMost(300L).toInt(),
                    )
                    true
                }
            }.getOrElse { false }
            if (connected) return@withContext true
            remaining = timeoutMs - (SystemClock.elapsedRealtime() - start)
            if (remaining > 0L) {
                delay(interval.coerceAtMost(remaining))
                remaining = timeoutMs - (SystemClock.elapsedRealtime() - start)
            }
        }
        false
    }
}
