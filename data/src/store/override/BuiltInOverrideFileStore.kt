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

package com.suanran.dreambox.data.store

import android.content.Context
import com.suanran.dreambox.data.model.BuiltInOverrideCatalog
import timber.log.Timber
import java.io.File
import java.security.MessageDigest

/**
 * Keeps materialized built-ins byte-for-byte aligned with the APK assets.
 *
 * ED-04: sync only ever touches the built-in's own file
 * (`<builtin-id>.<ext>`). A user copy made via duplicate() gets a fresh
 * `cfg-…` id, so asset-hash sync can never overwrite the user's edited copy.
 */
class BuiltInOverrideFileStore(
    private val context: Context,
    private val overridesDir: File = File(context.filesDir, "overrides"),
) {
    private val configsDir = overridesDir.resolve("configs")

    fun sync(id: String): File? {
        val definition = BuiltInOverrideCatalog.find(id) ?: return null
        val target =
            configsDir.resolve("${definition.id}.${definition.contentType.extension}")
        return synchronized(lock) {
            runCatching {
                val assetBytes = context.assets.open(definition.assetPath).use { it.readBytes() }
                val assetHash = sha256(assetBytes)
                val currentHash =
                    target.takeIf(File::isFile)?.let { file ->
                        runCatching { sha256(file.readBytes()) }.getOrNull()
                    }
                if (currentHash == null || !currentHash.contentEquals(assetHash)) {
                    configsDir.mkdirs()
                    // ED-14: atomic write; a truncated built-in would be
                    // re-synced on next read, but the runtime may resolve
                    // the path before that.
                    target.writeBytesAtomically(assetBytes)
                }
                // ED-14: clean stale extensions only after the new file is
                // in place, so a failed write keeps the previous copy.
                extensions
                    .filterNot { it == definition.contentType.extension }
                    .forEach { extension ->
                        configsDir.resolve("${definition.id}.$extension").delete()
                    }
                target
            }
                .onFailure { error ->
                    Timber.w(error, "Failed to synchronize built-in override: %s", id)
                }
                // A failed re-sync must not hide the previous copy: the
                // atomic write left it intact, so keep resolving to it
                // instead of reporting the built-in as missing.
                .getOrElse { target.takeIf(File::isFile) }
        }
    }

    private companion object {
        private val lock = Any()
        private val extensions = listOf("yaml", "yml", "js")

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)
    }
}
