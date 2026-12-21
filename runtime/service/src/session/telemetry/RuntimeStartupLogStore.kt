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

package com.suanran.dreambox.runtime.service.session.telemetry

import android.content.Context
import android.util.Log
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.model.tunnel.RunMode
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

class RuntimeStartupLogStore(
    context: Context,
    private val scope: Scope,
) {
    enum class Scope(
        val fileName: String,
        val tag: String,
    ) {
        LOCAL_TUN("local_tun_startup.log", "LOCAL_TUN"),
        LOCAL_HTTP("local_http_startup.log", "LOCAL_HTTP"),
        ROOT_TUN("root_tun_startup.log", "ROOT_TUN"),
    }

    private val appContext = context.appContextOrSelf
    private val file = File(appContext.filesDir, scope.fileName)

    fun path(): String = file.absolutePath

    fun clear() {
        synchronized(lock) {
            runCatching { file.delete() }
                .onFailure { Log.w(TAG, "clear startup log failed: ${file.name}", it) }
        }
    }

    fun append(line: String) {
        if (line.isBlank()) return
        synchronized(lock) {
            runCatching {
                    file.parentFile?.mkdirs()
                    // A-47: bounded growth. Rotate by keeping the tail once over the cap
                    // (root mode may append across many reloads without a clear), and cap a
                    // single line so one huge message cannot blow the file up by itself.
                    if (file.exists() && file.length() > MAX_FILE_BYTES) {
                        val tail = readTailLocked(MAX_FILE_BYTES / 2)
                        file.writeText(tail, StandardCharsets.UTF_8)
                    }
                    val bounded =
                        if (line.length > MAX_LINE_CHARS) {
                            line.take(MAX_LINE_CHARS) + "…[truncated]"
                        } else {
                            line
                        }
                    file.appendText("${bounded.trimEnd()}\n", StandardCharsets.UTF_8)
                }
                .onFailure { Log.w(TAG, "append startup log failed: ${file.name}", it) }
        }
    }

    fun snapshot(): String =
        synchronized(lock) {
            runCatching { readTailLocked(MAX_SNAPSHOT_BYTES) }
                .onFailure { Log.w(TAG, "read startup log failed: ${file.name}", it) }
                .getOrDefault("")
        }

    /** Reads at most [maxBytes] from the end of the file; never loads it whole (A-47). */
    private fun readTailLocked(maxBytes: Long): String {
        if (!file.exists()) return ""
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            val start = maxOf(0L, length - maxBytes)
            raf.seek(start)
            val buffer = ByteArray((length - start).toInt())
            raf.readFully(buffer)
            var text = String(buffer, StandardCharsets.UTF_8)
            if (start > 0L) {
                // Drop the partial first line (and any split UTF-8 sequence within it).
                val firstNewline = text.indexOf('\n')
                text = if (firstNewline >= 0) text.substring(firstNewline + 1) else ""
            }
            return text
        }
    }

    companion object {
        private const val TAG = "RuntimeStartupLogStore"
        private const val MAX_FILE_BYTES = 256L * 1024L
        private const val MAX_SNAPSHOT_BYTES = 256L * 1024L
        private const val MAX_LINE_CHARS = 2_000
        private val lock = Any()

        fun scopeForMode(mode: RunMode): Scope =
            when (mode) {
                RunMode.VpnService -> Scope.LOCAL_TUN
                RunMode.Tun -> Scope.ROOT_TUN
                RunMode.Ebpf -> Scope.ROOT_TUN // eBPF shares root daemon scope
            }
    }
}
