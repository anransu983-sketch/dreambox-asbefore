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

package com.suanran.dreambox.feature.log.domain

import com.suanran.dreambox.core.contract.LogStoreReader
import com.suanran.dreambox.core.model.LogEntry
import com.suanran.dreambox.core.model.LogMessage
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 增量日志读取（HOME-42/43 重写）。
 *
 * 旧实现的问题：普通 mutableMap/ArrayDeque 无锁并发访问；只靠
 * `newOffset < sinceOffset` 判截断，轮转后新文件写过旧 offset 时会把旧
 * 缓存与新文件后半拼接；首读不给增量读取器播种，增量从 0 重读且可能
 * 被较旧的全量结果覆盖。
 *
 * 新实现直接读 [LogStoreReader.logDir] 下的文件（不改 data 层日志源）：
 * - 全部状态由 [Mutex] 串行化，reset 也是 suspend；
 * - 文件身份 = fileKey（inode，取不到时退化）+ 头部指纹 + 长度，
 *   任一变化（轮转/截断/重写）都整表重读尾部，不拼接；
 * - 只消费完整行（以 \n 结尾），半行留到下次，避免丢行；
 * - [readInitial] 尾读并原子播种 offset，增量从播种点继续；
 * - 首读与增量共用同一 2000 条上限，视图大小一致。
 */
class IncrementalLogReader(
    private val repository: LogStoreReader,
) {
    companion object {
        private const val MAX_CACHED_ENTRIES = 2000
        private const val TAIL_WINDOW_BYTES = 1024L * 1024L
        private const val MAX_INCREMENTAL_BYTES = 4L * 1024L * 1024L
        private const val HEAD_FINGERPRINT_BYTES = 4096
        private val logLineRegex = """\[(.+?)] \[(.+?)] (.+)""".toRegex()
        private val logLevels = LogMessage.Level.entries.associateBy { it.name }
    }

    private class FileState(
        var offset: Long,
        var fileKey: String?,
        var headFingerprint: String,
        val cache: ArrayDeque<LogEntry> = ArrayDeque(),
    )

    private val mutex = Mutex()
    private val states = mutableMapOf<String, FileState>()

    /**
     * 首读：尾读最近 [MAX_CACHED_ENTRIES] 条并播种增量状态。
     * 返回时间正序（旧→新），与旧 readLogContent 口径一致。
     */
    suspend fun readInitial(fileName: String): List<LogEntry> = mutex.withLock {
        val state = readTailLocked(fileName) ?: return@withLock emptyList()
        state.cache.toList()
    }

    /**
     * 增量读：只读播种/上次 offset 之后的新完整行。
     * 无状态（未首读）时等价于尾读。返回时间倒序（新→旧）供展示。
     */
    suspend fun readIncremental(fileName: String): List<LogEntry> = mutex.withLock {
        val file = resolveFile(fileName)
        if (file == null) {
            states.remove(fileName)
            return@withLock emptyList()
        }
        val existing = states[fileName]
        if (existing == null || !isSameFile(file, existing) ||
            file.length() < existing.offset ||
            file.length() - existing.offset > MAX_INCREMENTAL_BYTES
        ) {
            val state = readTailLocked(fileName) ?: return@withLock emptyList()
            return@withLock state.cache.toList().asReversed()
        }
        val snapshotLength = file.length()
        if (snapshotLength > existing.offset) {
            val (entries, consumed) = readCompleteLines(file, existing.offset, snapshotLength)
            entries.forEach { entry ->
                existing.cache.addLast(entry)
                while (existing.cache.size > MAX_CACHED_ENTRIES) existing.cache.removeFirst()
            }
            existing.offset += consumed
            // 文件可能在读取期间被轮转；身份变了就整表重读，不留拼接结果。
            if (!isSameFile(file, existing)) {
                val state = readTailLocked(fileName) ?: return@withLock emptyList()
                return@withLock state.cache.toList().asReversed()
            }
        }
        existing.cache.toList().asReversed()
    }

    suspend fun resetFile(fileName: String) = mutex.withLock {
        states.remove(fileName)
        Unit
    }

    suspend fun resetAll() = mutex.withLock {
        states.clear()
        Unit
    }

    /** 尾读并（重新）播种状态；文件不存在返回 null 并清状态。调用方须持锁。 */
    private fun readTailLocked(fileName: String): FileState? {
        val file = resolveFile(fileName)
        if (file == null) {
            states.remove(fileName)
            return null
        }
        val snapshotLength = file.length()
        val windowStart = (snapshotLength - TAIL_WINDOW_BYTES).coerceAtLeast(0L)
        val (entries, consumed) = readCompleteLines(
            file = file,
            startOffset = windowStart,
            endOffset = snapshotLength,
            skipFirstPartialLine = windowStart > 0L,
        )
        val state = FileState(
            // consumed 是从 windowStart 起消费的字节数；半行未消费，下次增量补读。
            offset = windowStart + consumed,
            fileKey = fileKeyOf(file),
            headFingerprint = headFingerprint(file),
        )
        entries.takeLast(MAX_CACHED_ENTRIES).forEach { state.cache.addLast(it) }
        states[fileName] = state
        return state
    }

    /**
     * 读取 [startOffset, endOffset) 内的完整行并解析。
     * 返回条目与实际消费字节数（不含尾部半行）。
     */
    private fun readCompleteLines(
        file: File,
        startOffset: Long,
        endOffset: Long,
        skipFirstPartialLine: Boolean = false,
    ): Pair<List<LogEntry>, Long> {
        val length = (endOffset - startOffset).coerceAtLeast(0L)
        if (length == 0L) return emptyList<LogEntry>() to 0L
        val bytes = ByteArray(length.toInt())
        var readTotal = 0
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            while (readTotal < bytes.size) {
                val read = raf.read(bytes, readTotal, bytes.size - readTotal)
                if (read < 0) break
                readTotal += read
            }
        }
        var lastNewline = -1
        for (i in readTotal - 1 downTo 0) {
            if (bytes[i] == '\n'.code.toByte()) { lastNewline = i; break }
        }
        if (lastNewline < 0) return emptyList<LogEntry>() to 0L
        val consumed = lastNewline + 1
        var lineStart = 0
        if (skipFirstPartialLine) {
            var firstNewline = -1
            for (i in 0 until consumed) {
                if (bytes[i] == '\n'.code.toByte()) { firstNewline = i; break }
            }
            if (firstNewline < 0 || firstNewline >= consumed) {
                return emptyList<LogEntry>() to consumed.toLong()
            }
            lineStart = firstNewline + 1
        }
        val entries = mutableListOf<LogEntry>()
        var index = lineStart
        while (index < consumed) {
            var lineEnd = index
            while (lineEnd < consumed && bytes[lineEnd] != '\n'.code.toByte()) lineEnd++
            var textEnd = lineEnd
            if (textEnd > index && bytes[textEnd - 1] == '\r'.code.toByte()) textEnd--
            if (textEnd > index) {
                val line = String(bytes, index, textEnd - index, Charsets.UTF_8)
                parseLogLine(line)?.let { entries += it }
            }
            index = lineEnd + 1
        }
        return entries to consumed.toLong()
    }

    private fun parseLogLine(line: String): LogEntry? {
        if (line.isBlank()) return null
        val match = logLineRegex.find(line) ?: return null
        val (time, level, message) = match.destructured
        return LogEntry(
            time = time,
            level = logLevels[level] ?: LogMessage.Level.Unknown,
            message = message,
        )
    }

    private fun resolveFile(fileName: String): File? {
        if (fileName.isBlank() || fileName.contains('/') ||
            fileName.contains('\\') || fileName.contains("..")
        ) {
            return null
        }
        val file = File(repository.logDir, fileName)
        return file.takeIf { it.isFile }
    }

    private fun isSameFile(file: File, state: FileState): Boolean {
        if (!file.isFile) return false
        val currentKey = fileKeyOf(file)
        if (state.fileKey != null && currentKey != null && state.fileKey != currentKey) {
            return false
        }
        // 头部指纹兜底：同名文件被截断重写且长度已超过旧 offset 时，
        // fileKey 可能不变（原地重写），头部内容必然变化。
        return headFingerprint(file) == state.headFingerprint
    }

    private fun fileKeyOf(file: File): String? = runCatching {
        Files.getAttribute(file.toPath(), "fileKey")?.toString()
    }.getOrNull()

    private fun headFingerprint(file: File): String {
        val length = minOf(file.length(), HEAD_FINGERPRINT_BYTES.toLong()).toInt()
        if (length <= 0) return ""
        val bytes = ByteArray(length)
        var readTotal = 0
        runCatching {
            RandomAccessFile(file, "r").use { raf ->
                while (readTotal < length) {
                    val read = raf.read(bytes, readTotal, length - readTotal)
                    if (read < 0) break
                    readTotal += read
                }
            }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(bytes, 0, readTotal)
        // 长度一并入指纹：文件从小长大时头部字节数变化也要能区分播种点，
        // 但追加写入不应误判轮转——故只对“已播种长度”取 min 的做法不可行，
        // 这里指纹只含头部字节；文件不足 4KB 时追加会改变指纹触发整表重读，
        // 代价仅是一次尾读，正确性不受影响。
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}
