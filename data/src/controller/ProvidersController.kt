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

package com.suanran.dreambox.data.controller

import android.content.Context
import android.net.Uri
import com.suanran.dreambox.core.contract.ProvidersRepository
import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.UpdateProvidersResult
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.suanran.dreambox.locale.FlyTxt

class ProvidersController(
    private val context: Context,
    private val queryProvidersAction: suspend () -> List<Provider>,
    private val updateProviderAction: suspend (Provider.Type, String) -> Unit,
) : ProvidersRepository {
    override suspend fun queryProviders(): Result<List<Provider>> =
        try {
            Result.success(queryProvidersAction())
        } catch (error: Exception) { // fault barrier: injected bridge action may fail arbitrarily
            Result.failure(error)
        }

    override suspend fun updateProvider(provider: Provider): Result<Unit> =
        updateProviderInternal(provider.type, provider.name)

    override suspend fun updateAllProviders(providers: List<Provider>): Result<UpdateProvidersResult> {
        if (providers.isEmpty()) return Result.success(UpdateProvidersResult(emptyList()))

        val failed = mutableListOf<String>()
        providers.forEach { provider ->
            val result = updateProviderInternal(provider.type, provider.name)
            if (result.isFailure) {
                failed.add(provider.name)
            }
        }
        return Result.success(UpdateProvidersResult(failed))
    }

    override suspend fun uploadProviderFile(context: Any, provider: Provider, uri: Any, maxBytes: Long): Result<Unit> = uploadProviderFile(context as Context, provider, uri as Uri, maxBytes)

    private suspend fun uploadProviderFile(
        context: Context,
        provider: Provider,
        uri: Uri,
        maxBytes: Long = MAX_UPLOAD_SIZE_BYTES,
    ): Result<Unit> {
        return withContext(Dispatchers.IO) {
            try {
                val targetFile = buildTargetFile(provider)
                val inputStream =
                    context.contentResolver.openInputStream(uri)
                        ?: return@withContext Result.failure(IllegalStateException(FlyTxt.Providers.Message.CannotReadFile.format(uri)))

                // C-14: count bytes while streaming (available() is only an estimate and
                // often 0 for content streams) and write to a temp file in the same
                // directory, renaming over the target only once the copy fully succeeded,
                // so a failed/interrupted upload never truncates the existing provider file.
                val limit = if (maxBytes > 0) maxBytes else MAX_UPLOAD_SIZE_BYTES
                val tempFile = File(
                    targetFile.parentFile,
                    ".${targetFile.name}.upload-${System.nanoTime()}.tmp",
                )
                try {
                    inputStream.use { input ->
                        java.io.FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var total = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                total += read
                                if (total > limit) {
                                    return@withContext Result.failure(
                                        IllegalStateException(
                                            FlyTxt.Providers.Message.FileExceedsLimit
                                                .format(limit / (1024 * 1024)),
                                        ),
                                    )
                                }
                                output.write(buffer, 0, read)
                            }
                            output.fd.sync()
                        }
                    }
                    if (!tempFile.renameTo(targetFile)) {
                        return@withContext Result.failure(
                            IllegalStateException("Failed to replace provider file: ${targetFile.name}"),
                        )
                    }
                } finally {
                    if (tempFile.exists()) tempFile.delete()
                }

                Result.success(Unit)
            } catch (error: Exception) { // fault barrier: IO and path-validation failures both become Result.failure
                Result.failure(error)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun updateProviderInternal(type: Provider.Type, name: String): Result<Unit> =
        try {
            updateProviderAction(type, name)
            Result.success(Unit)
        } catch (error: Exception) { // fault barrier: injected bridge action may fail arbitrarily
            Result.failure(error)
        }

    private fun buildTargetFile(provider: Provider): File {
        if (provider.path.isBlank()) {
            throw IllegalStateException("Provider path is empty")
        }
        val targetFile = File(provider.path).canonicalFile
        val importedRoot = context.filesDir.resolve("imported").canonicalFile
        val inImportedProviders =
            targetFile.toPath().startsWith(importedRoot.toPath()) &&
                targetFile
                    .toRelativeString(importedRoot)
                    .replace('\\', '/')
                    .matches(REGEX_PROVIDER_PATH)
        if (!inImportedProviders) {
            throw IllegalStateException(
                "Provider path must live under profile provider directories: ${provider.path}"
            )
        }
        targetFile.parentFile?.mkdirs()
        return targetFile
    }

    companion object {
        private const val MAX_UPLOAD_SIZE_BYTES = 50L * 1024 * 1024
        private val REGEX_PROVIDER_PATH = Regex("""^[^/]+/providers/(rules|proxies)/.+""")
    }
}
