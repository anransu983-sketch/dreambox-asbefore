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

package com.suanran.dreambox.runtime.service.session.spec

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * Atomic file replacement for override scripts and other small config files that a concurrent
 * native compile may be reading (audit A-17).
 *
 * The content is written to a unique temp file in the same directory, flushed and fsynced, then
 * renamed over the target. A reader therefore always sees either the complete old file or the
 * complete new file, never a truncated/half-written one (which is what `File.writeText` exposes
 * between truncate and write). Concurrent writers to the same path are serialized per path so
 * renames cannot land out of order within this process.
 *
 * API for override materializers (AppBinding/ChainGroup/TempRule/...):
 * - [AtomicWrite.writeText] / [AtomicWrite.writeBytes]
 * - [File.writeTextAtomically] extension
 *
 * Failures throw [IOException]; the previous target content is left untouched.
 */
object AtomicWrite {
    private const val LOCK_STRIPES = 64
    private val stripes = Array(LOCK_STRIPES) { ReentrantLock() }

    fun writeText(file: File, text: String, charset: Charset = Charsets.UTF_8) {
        writeBytes(file, text.toByteArray(charset))
    }

    fun writeBytes(file: File, bytes: ByteArray) {
        val target = file.absoluteFile
        val parent = target.parentFile ?: throw IOException("Atomic write target has no parent: $target")
        lockFor(target).withLock {
            if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
                throw IOException("Atomic write cannot create directory: $parent")
            }
            val temp = File(parent, ".${target.name}.tmp-${UUID.randomUUID()}")
            try {
                FileOutputStream(temp).use { out ->
                    out.write(bytes)
                    out.flush()
                    out.fd.sync()
                }
                moveOver(temp, target)
                syncDirectoryBestEffort(parent)
            } catch (error: Throwable) {
                temp.delete()
                throw error
            }
        }
    }

    private fun moveOver(temp: File, target: File) {
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
            return
        } catch (_: AtomicMoveNotSupportedException) {
            // Same-directory rename is atomic on Android/Linux filesystems even when the
            // provider does not advertise ATOMIC_MOVE; fall through to a plain replace.
        }
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (error: IOException) {
            if (!temp.renameTo(target)) {
                throw IOException("Atomic write rename failed: $temp -> $target", error)
            }
        }
    }

    private fun syncDirectoryBestEffort(dir: File) {
        // Persist the rename itself across a crash where the platform allows opening the
        // directory; not all Android filesystems permit this, so it is best-effort only.
        runCatching { FileOutputStream(dir).use { it.fd.sync() } }
    }

    private fun lockFor(target: File): ReentrantLock {
        val key = runCatching { target.canonicalPath }.getOrDefault(target.absolutePath)
        return stripes[(key.hashCode() and Int.MAX_VALUE) % LOCK_STRIPES]
    }
}

/** See [AtomicWrite.writeText]. */
fun File.writeTextAtomically(text: String, charset: Charset = Charsets.UTF_8) {
    AtomicWrite.writeText(this, text, charset)
}

/**
 * Process-wide coordination between spec creation (which materializes the whole set of override
 * files as a side effect) and native compiles (which read that set by path).
 *
 * Atomic rename alone makes each individual file tear-free, but a compile starting halfway
 * through a spec creation could still read a mixed-generation set (new app-binding script with
 * the previous chain-group script). Materialization therefore takes the write lock for the whole
 * set, and the synchronous native compile call takes the read lock; compiles/previews may still
 * run concurrently with each other.
 *
 * The write side is time-bounded: a hung native compile holding the read lock must not block
 * spec creation (and therefore reload) forever. On timeout spec creation fails loudly and the
 * previously running config is left alone, instead of materializing files under a live compile.
 */
object OverrideFileLock {
    private val lock = ReentrantReadWriteLock(true)

    const val DEFAULT_MATERIALIZE_TIMEOUT_MS = 15_000L

    fun <T> withMaterializeLock(
        timeoutMs: Long = DEFAULT_MATERIALIZE_TIMEOUT_MS,
        block: () -> T,
    ): T {
        val writeLock = lock.writeLock()
        val acquired =
            try {
                writeLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted waiting to materialize override files", error)
            }
        if (!acquired) {
            throw IllegalStateException(
                "Override materialization blocked for ${timeoutMs}ms by an in-flight native compile; " +
                    "refusing to rewrite override files under it"
            )
        }
        try {
            return block()
        } finally {
            writeLock.unlock()
        }
    }

    fun <T> withCompileReadLock(block: () -> T): T = lock.readLock().withLock(block)
}
