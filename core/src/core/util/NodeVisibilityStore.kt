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

package com.suanran.dreambox.core.util

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * Per-profile node visibility, stored as `node-visibility.json` inside the profile directory.
 *
 * Two tiers, by design:
 * - [hidden]: nodes the user hid from the proxy page. They are filtered out of the compiled
 *   config (so Auto/url-test never probes or selects them) but stay listed in the app's
 *   "hidden nodes" sheet, where they can be restored.
 * - [deleted]: nodes the user deleted. They are filtered out the same way, but there is no
 *   in-app restore entry for them: they only come back when the profile is re-created
 *   (re-imported / re-configured), which starts from a fresh profile directory.
 *
 * The file lives next to `config.yaml`, so subscription updates keep it (the update flow
 * copies the whole profile directory into staging before replacing the config) and deleting
 * the profile removes it with everything else.
 *
 * C-15：文件损坏时 [load] 返回的空表不可信——隐藏/已删节点会全部复活进编译
 * 配置并可能被 Auto 选中。损坏必须可观测且不可被下一次保存抹掉：原文件
 * 留底备份、[hasCorruptPayload] 为 true、[save] 拒绝覆盖。编译侧
 * （NodeFilterOverride）应先查 [hasCorruptPayload] 并 fail-closed，
 * 而不是把损坏的空表当「没有隐藏节点」。
 */
data class NodeVisibility(
    val hidden: Set<String> = emptySet(),
    val deleted: Set<String> = emptySet(),
) {
    /** Every node name that must not reach the compiled config or the node list. */
    val excluded: Set<String>
        get() = hidden + deleted
}

object NodeVisibilityStore {
    const val FILE_NAME = "node-visibility.json"

    /** 损坏原文件的备份名：损坏时先把原内容原样留底，绝不直接覆盖。 */
    const val CORRUPT_BACKUP_FILE_NAME = "node-visibility.json.corrupt.bak"

    private const val LOCK_FILE_NAME = "$FILE_NAME.lock"

    @Serializable
    private data class Payload(
        val hidden: List<String> = emptyList(),
        val deleted: List<String> = emptyList(),
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** 进程内锁；跨进程靠 [withFileLock] 的文件锁（UI 与 runtime 两进程同写）。 */
    private val processLock = Any()

    private sealed interface ReadResult {
        data object Missing : ReadResult
        data class Ok(val payload: Payload) : ReadResult
        data class Corrupt(val error: Throwable) : ReadResult
    }

    fun load(profileDir: File): NodeVisibility =
        withStoreLock(profileDir, createDir = false) {
            when (val result = readResultLocked(profileDir)) {
                is ReadResult.Ok ->
                    NodeVisibility(
                        // 节点名原样保留（含首尾空格的合法名），只滤全空白项；
                        // 旧实现不 trim 这里是对的，不要改成 trim。
                        hidden = result.payload.hidden.filter(String::isNotBlank).toSet(),
                        deleted = result.payload.deleted.filter(String::isNotBlank).toSet(),
                    )
                // Missing 是真空；Corrupt 也返回空表保持 API 兼容，但已打
                // 日志+留底备份，调用方必须用 hasCorruptPayload 区分。
                ReadResult.Missing, is ReadResult.Corrupt -> NodeVisibility()
            }
        }

    /** 文件是否存在但已损坏（读不出/解析失败）。true 时 load() 的空表不可信。 */
    fun hasCorruptPayload(profileDir: File): Boolean =
        withStoreLock(profileDir, createDir = false) { readResultLocked(profileDir) is ReadResult.Corrupt }

    /**
     * 保存；原文件损坏时拒绝覆盖并返回 false（绝不把空/半截表写实抹掉
     * 损坏原文件），写入失败同样返回 false。旧签名返回 Unit，改 Boolean
     * 后忽略返回值的旧调用点仍可编译，但 UI 应据此提示保存失败。
     */
    fun save(profileDir: File, visibility: NodeVisibility): Boolean =
        withStoreLock(profileDir, createDir = true) {
            if (readResultLocked(profileDir) is ReadResult.Corrupt) {
                Timber.e(
                    "NodeVisibilityStore: refusing to overwrite corrupt $FILE_NAME",
                )
                return@withStoreLock false
            }
            val payload =
                Payload(
                    hidden = visibility.hidden.sorted(),
                    deleted = visibility.deleted.sorted(),
                )
            writeAtomicallyLocked(
                profileDir,
                FILE_NAME,
                json.encodeToString(Payload.serializer(), payload),
            )
        }

    /**
     * 用户确认放弃损坏文件后的恢复入口（供 UI 在提示后调用）：先备份再删除
     * 原文件，此后 store 回到真空状态可正常写入。文件未损坏时不做任何事
     * 并返回 false。
     */
    fun discardCorruptPayload(profileDir: File): Boolean =
        withStoreLock(profileDir, createDir = false) {
            if (readResultLocked(profileDir) !is ReadResult.Corrupt) {
                return@withStoreLock false
            }
            backupCorruptFileLocked(profileDir)
            val deleted =
                runCatching { profileDir.resolve(FILE_NAME).delete() }
                    .getOrDefault(false)
            if (deleted) {
                Timber.w("NodeVisibilityStore: corrupt payload discarded after backup")
            }
            deleted
        }

    private fun readResultLocked(profileDir: File): ReadResult {
        val file = profileDir.resolve(FILE_NAME)
        if (!file.isFile) return ReadResult.Missing
        return runCatching {
                ReadResult.Ok(
                    json.decodeFromString(Payload.serializer(), file.readText()),
                )
            }
            .getOrElse { error ->
                Timber.e(
                    error,
                    "NodeVisibilityStore: $FILE_NAME unreadable/corrupt; " +
                        "hidden/deleted nodes must not silently resurrect",
                )
                backupCorruptFileLocked(profileDir)
                ReadResult.Corrupt(error)
            }
    }

    /** 把损坏原文件原样备份一份（内容未变不重复写）；失败只记日志，不动原文件。 */
    private fun backupCorruptFileLocked(profileDir: File) {
        runCatching {
            val source = profileDir.resolve(FILE_NAME)
            if (!source.isFile) return
            val backup = profileDir.resolve(CORRUPT_BACKUP_FILE_NAME)
            val bytes = source.readBytes()
            if (backup.isFile && backup.readBytes().contentEquals(bytes)) return
            writeAtomicallyLocked(profileDir, CORRUPT_BACKUP_FILE_NAME, bytes)
            Timber.e(
                "NodeVisibilityStore: corrupt payload backed up to ${backup.name}",
            )
        }.onFailure { error ->
            Timber.e(error, "NodeVisibilityStore: failed to back up corrupt payload")
        }
    }

    /**
     * C-14 原子写：唯一 tmp 名（旧固定 `<file>.tmp` 在 UI/runtime 两进程
     * 同写时互相覆盖/rename 抢跑）+ 写后 fsync + 原子 rename。rename
     * 失败不再回退 `target.writeText`（先截断再写，崩溃即损坏），而是
     * 报错返回 false、原文件保持完好。
     */
    private fun writeAtomicallyLocked(dir: File, fileName: String, text: String): Boolean =
        writeAtomicallyLocked(dir, fileName, text.toByteArray(Charsets.UTF_8))

    private fun writeAtomicallyLocked(dir: File, fileName: String, bytes: ByteArray): Boolean {
        var tmp: File? = null
        return try {
            dir.mkdirs()
            val created = File.createTempFile("$fileName.", ".tmp", dir)
            tmp = created
            FileOutputStream(created).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            val target = dir.resolve(fileName)
            try {
                Files.move(
                    created.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(
                    created.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            syncDirectoryQuietly(dir)
            true
        } catch (e: Exception) {
            Timber.e(e, "NodeVisibilityStore: failed to write $fileName atomically")
            false
        } finally {
            tmp?.let { if (it.exists()) it.delete() }
        }
    }

    private fun syncDirectoryQuietly(dir: File) {
        // rename 后 fsync 目录，断电时目录项才落盘；部分文件系统不支持，忽略。
        runCatching {
            java.nio.channels.FileChannel.open(
                dir.toPath(),
                java.nio.file.StandardOpenOption.READ,
            ).use { it.force(true) }
        }
    }

    /**
     * 进程内 synchronized + 跨进程文件锁。文件锁拿不到（超时/不支持）时
     * 记日志后继续：原子 rename 仍保证不写坏文件，只是退化为
     * last-writer-wins，好过整表不可用。锁文件与数据文件同目录，
     * profile 删除时一并消失。
     */
    private fun <T> withStoreLock(dir: File, createDir: Boolean, block: () -> T): T =
        synchronized(processLock) {
            var lockFile: RandomAccessFile? = null
            var fileLock: FileLock? = null
            try {
                runCatching {
                    // 只读路径不创建目录：load 一个已删 profile 不应把它复活成空目录。
                    if (createDir) dir.mkdirs()
                    if (!dir.isDirectory) return@runCatching
                    val raf = RandomAccessFile(dir.resolve(LOCK_FILE_NAME), "rw")
                    lockFile = raf
                    fileLock = acquireFileLock(raf)
                }.onFailure { error ->
                    Timber.w(
                        error,
                        "NodeVisibilityStore: file lock unavailable, " +
                            "falling back to in-process lock only",
                    )
                }
                block()
            } finally {
                runCatching { fileLock?.release() }
                runCatching { lockFile?.close() }
            }
        }

    private fun acquireFileLock(raf: RandomAccessFile): FileLock? {
        val deadline = System.currentTimeMillis() + LOCK_TIMEOUT_MS
        while (true) {
            try {
                raf.channel.tryLock()?.let { return it }
            } catch (e: OverlappingFileLockException) {
                // 同进程另一 channel 已持有（不应发生，processLock 已串行化）。
                return null
            }
            if (System.currentTimeMillis() >= deadline) {
                Timber.w(
                    "NodeVisibilityStore: file lock timeout after ${LOCK_TIMEOUT_MS}ms, " +
                        "proceeding without cross-process lock",
                )
                return null
            }
            Thread.sleep(LOCK_RETRY_MS)
        }
    }

    private const val LOCK_TIMEOUT_MS = 3_000L
    private const val LOCK_RETRY_MS = 50L
}
