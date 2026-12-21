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

package com.suanran.dreambox.runtime.service.records

import com.suanran.dreambox.core.model.profile.Imported
import java.util.UUID
import timber.log.Timber

object ImportedDao {
    private val importedLock = Any()

    /**
     * Serializes imported-profile read-modify-write across the app and root
     * processes (same file-lock pattern as SelectionDao): the whole table is
     * one MMKV JSON value, so an unlocked concurrent insert/update/remove
     * from the other process would silently drop this write. The in-process
     * monitor also prevents OverlappingFileLockException between threads of
     * this process. If the lock file cannot be opened we proceed unlocked
     * rather than failing the profile operation outright.
     */
    private fun <T> withImportedLock(block: () -> T): T =
        synchronized(importedLock) {
            val channel =
                runCatching {
                    java.io.RandomAccessFile(
                        java.io.File(com.tencent.mmkv.MMKV.getRootDir(), "imported.lock"),
                        "rw",
                    ).channel
                }.getOrNull()
            val lock = channel?.let { runCatching { it.lock() }.getOrNull() }
            if (lock == null) {
                Timber.w("ImportedDao: cross-process lock unavailable, proceeding unlocked")
            }
            try {
                block()
            } finally {
                runCatching { lock?.release() }
                runCatching { channel?.close() }
            }
        }

    fun queryAll(): List<Imported> = ProfileStore.loadImported()

    fun queryByUUID(uuid: UUID): Imported? = ProfileStore.loadImported().find { it.uuid == uuid }

    /** Returns 1 when inserted, 0 when a profile with this UUID already exists. */
    fun insert(imported: Imported): Long =
        withImportedLock {
            val list = ProfileStore.loadImported().toMutableList()
            if (list.any { it.uuid == imported.uuid }) {
                Timber.w("ImportedDao: insert ignored, duplicate uuid %s", imported.uuid)
                0L
            } else {
                list.add(imported)
                ProfileStore.saveImported(list)
                1L
            }
        }

    fun update(imported: Imported) {
        withImportedLock {
            val list = ProfileStore.loadImported().toMutableList()
            val index = list.indexOfFirst { it.uuid == imported.uuid }
            if (index >= 0) {
                list[index] = imported
                ProfileStore.saveImported(list)
            } else {
                Timber.w("ImportedDao: update ignored, uuid %s not found", imported.uuid)
            }
        }
    }

    fun remove(uuid: UUID) {
        withImportedLock {
            val list = ProfileStore.loadImported().toMutableList()
            if (list.removeAll { it.uuid == uuid }) {
                ProfileStore.saveImported(list)
            }
        }
    }

    fun removeAll(uuids: Collection<UUID>) {
        withImportedLock {
            val list = ProfileStore.loadImported().toMutableList()
            if (list.removeAll { it.uuid in uuids }) {
                ProfileStore.saveImported(list)
            }
        }
    }

    fun exists(uuid: UUID): Boolean = ProfileStore.loadImported().any { it.uuid == uuid }

    fun queryAllUUIDs(): List<UUID> = ProfileStore.loadImported().map { it.uuid }
}
