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

package com.suanran.dreambox.core.kernel

import android.content.Context
import android.os.Build
import android.os.Process
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.tukaani.xz.XZInputStream
import timber.log.Timber

/** 反序列化可能以 "ebpf"（字符串）或 ["ebpf"]（数组）形式出现的能力。 */
private object FlexCapabilitiesSerializer : KSerializer<Set<String>> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("FlexCapabilities", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): Set<String> {
        val json = (decoder as? JsonDecoder)?.decodeJsonElement() ?: return emptySet()
        return when (json) {
            is JsonArray -> json.map { it.jsonPrimitive.content }.filter { it.isNotEmpty() }.toSet()
            is JsonPrimitive -> json.content.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            else -> emptySet()
        }
    }

    override fun serialize(encoder: Encoder, value: Set<String>) = encoder.encodeString(value.joinToString(","))
}

/** 可下载的 `libmihomo.so` 目录和安装程序。捆绑的 Alpha 版本仍作为备用方案。 */
object KernelManager {
    const val INDEX_URL = "https://github.com/LM-Firefly/Kernel-Builder/releases/download/kernel/kernel-index.json"
    const val BUNDLED_ALPHA_ID = "bundled-alpha"
    private const val CORE_FILE_PREFIX = "libmihomo-"
    private const val CORE_METADATA_SUFFIX = ".json"
    private const val ACTIVE_FILE = "active-kernel"
    private const val MAX_PLUGIN_BYTES = 128L * 1024 * 1024
    private const val MAX_INDEX_BYTES = 4L * 1024 * 1024
    private const val MAX_EXPANDED_BYTES = 512L * 1024 * 1024
    private const val MIN_EXPANDED_LIMIT_BYTES = 128L * 1024 * 1024
    private const val DOWNLOAD_DEADLINE_MS = 15L * 60 * 1000
    private const val INDEX_DEADLINE_MS = 60L * 1000
    private const val CUSTOM_PLUGIN_FORMAT = "kernel-plugin-v1"
    private const val CERTIFIED_WORKFLOW = ".github/workflows/build-kernels.yml"
    const val CAPABILITY_EBPF = "ebpf"
    private const val LEGACY_EBPF_ID = "ebpf"

    private val json = Json { ignoreUnknownKeys = true }
    private val installMutex = Mutex()

    /**
     * Guards the on-disk kernel state (`.so` + metadata pair and the active
     * marker) within this process: [activate] and the install swap take it,
     * as do the readers, so nobody observes a half-swapped pair. Installs
     * additionally serialise on [installMutex] for the download/expand phase.
     */
    private val stateLock = Any()
    private val client: HttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        HttpClient(OkHttp) {
            expectSuccess = false
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000
                socketTimeoutMillis = 30_000
                requestTimeoutMillis = 60_000
            }
        }
    }

    /** 返回 ABI 特定的清单 URL (例如 `kernel-index-x86_64.json`)。 */
    fun indexUrlForAbi(abi: String): String {
        val base = INDEX_URL.substringBeforeLast("/")
        return if (abi == DEFAULT_ABI) INDEX_URL else "$base/kernel-index-$abi.json"
    }

    private val DEFAULT_ABI = "arm64-v8a"

    /**
     * ABI of *this process*. The downloaded `.so` is `System.load`ed into the
     * app process, so it must match the process ABI — on a multi-ABI device
     * merely being in [Build.SUPPORTED_ABIS] is not enough (a 32-bit APK on a
     * 64-bit device still needs an armeabi-v7a kernel, and vice versa).
     */
    private fun currentAbi(): String {
        val candidates =
            if (Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        val primary = candidates.firstOrNull()
            ?: Build.SUPPORTED_ABIS.firstOrNull()
            ?: return DEFAULT_ABI
        return when {
            primary.startsWith("arm64") -> "arm64-v8a"
            primary.startsWith("armeabi") -> "armeabi-v7a"
            primary == "x86_64" -> "x86_64"
            primary == "x86" -> "x86"
            // Unknown ABI: return it verbatim so index/kernel validation fails
            // loudly instead of silently fetching an arm64 kernel that cannot load.
            else -> primary
        }
    }

    @Serializable
    data class ReleaseMetadata(val kind: String = "official")

    @Serializable
    data class BuilderMetadata(
        val repository: String = "",
        val workflow: String = "",
        val runId: String = "",
        val commit: String = "",
        val format: String = "",
    )

    @Serializable
    data class Index(
        val release: ReleaseMetadata = ReleaseMetadata(),
        val builder: BuilderMetadata? = null,
        val schemaVersion: Int,
        val defaultKernel: String,
        val abi: String,
        val shellAbi: Int,
        val kernels: List<Kernel>,
    )

    @Serializable
    data class Kernel(
        val id: String,
        val name: String,
        val version: String,
        val commit: String,
        val abi: String,
        val shellAbi: Int,
        val asset: String,
        val downloadUrl: String,
        val sha256: String,
        val sizeBytes: Long,
        val compression: String,
        @Serializable(with = FlexCapabilitiesSerializer::class) val capabilities: Set<String> = emptySet(),
    )

    @Serializable
    private data class InstalledKernel(
        val id: String,
        val name: String,
        val version: String,
        val commit: String,
        val capabilities: Set<String> = emptySet(),
    )

    suspend fun fetchIndex(context: Context, url: String = indexUrlForAbi(currentAbi()), forceNetwork: Boolean = false,): Index = withContext(Dispatchers.IO) {
        require(url.startsWith("https://")) { "Kernel index must use HTTPS" }
        // Cache is keyed by URL (+ ABI): a custom index URL must never be
        // answered with the cached default index, or vice versa.
        if (!forceNetwork) {
            readCachedIndex(context, url)?.let { return@withContext it }
        }
        val response = client.get(url)
        check(response.status.isSuccess()) { "Kernel index request failed: ${response.status}" }
        response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { length ->
            check(length in 1..MAX_INDEX_BYTES) { "Kernel index size is invalid" }
        }
        val body = ByteArrayOutputStream()
        copyChannelLimited(
            response.bodyAsChannel(), body, MAX_INDEX_BYTES, INDEX_DEADLINE_MS, "Kernel index",
        )
        check(body.size() > 0) { "Kernel index is empty" }
        val index = json.decodeFromString<Index>(body.toString(StandardCharsets.UTF_8.name()))
        validateIndex(index)
        writeCachedIndex(context, url, index)
        index
    }

    private const val INDEX_CACHE_TTL_MS = 60 * 60 * 1000L // 1小时

    private fun indexCacheFile(context: Context, url: String): File =
        File(
            context.filesDir,
            "kernel-index-cache-${sha256("$url\n${currentAbi()}").take(16)}.json",
        )

    private fun readCachedIndex(context: Context, url: String): Index? = runCatching {
        val file = indexCacheFile(context, url)
        if (!file.isFile) return null
        if (file.length() !in 1..MAX_INDEX_BYTES) return null
        if (System.currentTimeMillis() - file.lastModified() > INDEX_CACHE_TTL_MS) return null
        val index = json.decodeFromString<Index>(file.readText())
        validateIndex(index)
        index
    }.getOrNull()

    private fun writeCachedIndex(context: Context, url: String, index: Index) {
        runCatching {
            val file = indexCacheFile(context, url)
            val pending = File(file.parentFile, "${file.name}.pending-${System.nanoTime()}")
            try {
                pending.writeText(json.encodeToString(index))
                check(pending.renameTo(file)) { "Unable to write kernel index cache" }
            } finally {
                pending.delete()
            }
        }
    }

    suspend fun install(context: Context, kernel: Kernel): File = installMutex.withLock {
        withContext(Dispatchers.IO) {
            validateKernel(kernel)
            libraryDirectory(context).mkdirs()
            val archive =
                File(libraryDirectory(context), "$CORE_FILE_PREFIX${kernel.id}.so.xz.download")
            try {
                download(kernel, archive)
                installArchive(context, kernel, archive)
            } finally {
                archive.delete()
            }
        }
    }

    suspend fun installPlugin(context: Context, source: InputStream): Kernel = installMutex.withLock {
        withContext(Dispatchers.IO) {
            val plugin = File(context.cacheDir, "kernel-plugin-${System.nanoTime()}.zip")
            try {
                // Enforce the cap while streaming: an oversized source is
                // aborted at the limit instead of filling the cache first.
                source.use { input ->
                    plugin.outputStream().buffered().use { output ->
                        copyLimited(input, output, MAX_PLUGIN_BYTES, "Kernel plugin")
                    }
                }
                check(plugin.length() in 1..MAX_PLUGIN_BYTES) { "Invalid kernel plugin size" }
                installPluginFile(context, plugin)
            } finally {
                plugin.delete()
            }
        }
    }

    suspend fun installPluginUrl(context: Context, url: String): Kernel = installMutex.withLock {
        withContext(Dispatchers.IO) {
            require(url.startsWith("https://")) { "Kernel plugin must use HTTPS" }
            val plugin = File(context.cacheDir, "kernel-plugin-${System.nanoTime()}.zip")
            try {
                val response = client.get(url) {
                    timeout {
                        requestTimeoutMillis = DOWNLOAD_DEADLINE_MS
                        socketTimeoutMillis = 60_000
                    }
                }
                check(response.status.isSuccess()) { "Kernel plugin request failed: ${response.status}" }
                response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { length ->
                    check(length in 1..MAX_PLUGIN_BYTES) { "Invalid kernel plugin size" }
                }
                plugin.outputStream().buffered().use { output ->
                    copyChannelLimited(
                        response.bodyAsChannel(), output,
                        MAX_PLUGIN_BYTES, DOWNLOAD_DEADLINE_MS, "Kernel plugin",
                    )
                }
                check(plugin.length() in 1..MAX_PLUGIN_BYTES) { "Invalid kernel plugin size" }
                installPluginFile(context, plugin)
            } finally {
                plugin.delete()
            }
        }
    }

    private fun installPluginFile(context: Context, plugin: File): Kernel {
        ZipFile(plugin).use { zip ->
            val names = zip.entries().asSequence().map { it.name }.toSet()
            check("kernel-index.json" in names) { "Kernel plugin index is missing" }
            val indexEntry = zip.getEntry("kernel-index.json")
            check(indexEntry.size == -1L || indexEntry.size in 1..MAX_INDEX_BYTES) {
                "Kernel plugin index size is invalid"
            }
            val indexBytes = ByteArrayOutputStream()
            zip.getInputStream(indexEntry).use { input ->
                copyLimited(input, indexBytes, MAX_INDEX_BYTES, "Kernel plugin index")
            }
            val index = json.decodeFromString<Index>(
                indexBytes.toString(StandardCharsets.UTF_8.name()),
            )
            validateCustomIndex(index)
            check(names == setOf("kernel-index.json", index.kernels.single().asset)) {
                "Kernel plugin contains unexpected files"
            }
            val kernel = index.kernels.single()
            libraryDirectory(context).mkdirs()
            val archive =
                File(libraryDirectory(context), "$CORE_FILE_PREFIX${kernel.id}.so.xz.download")
            try {
                // Cap extraction at the declared size while streaming, so a
                // zip bomb entry is aborted instead of expanded in full.
                zip.getInputStream(zip.getEntry(kernel.asset)).use { input ->
                    archive.outputStream().buffered().use { output ->
                        copyLimited(input, output, kernel.sizeBytes, "Kernel plugin archive")
                    }
                }
                check(archive.length() == kernel.sizeBytes) { "Kernel plugin archive size mismatch" }
                installArchive(context, kernel, archive)
                return kernel
            } finally {
                archive.delete()
            }
        }
    }

    private fun installArchive(context: Context, kernel: Kernel, archive: File): File {
        validateKernel(kernel)
        check(sha256(archive) == kernel.sha256) { "Kernel archive checksum mismatch" }
        val directory = libraryDirectory(context).apply { mkdirs() }
        val expanded = File(directory, "$CORE_FILE_PREFIX${kernel.id}.so.expanded")
        val target = libraryFile(context, kernel.id)
        var pendingMetadata: File? = null
        try {
            // Bound XZ expansion (absolute cap + ratio cap) while streaming:
            // a small archive must not expand to fill the disk.
            val expandedLimit = (archive.length() * 16)
                .coerceIn(MIN_EXPANDED_LIMIT_BYTES, MAX_EXPANDED_BYTES)
            XZInputStream(archive.inputStream().buffered()).use { input ->
                expanded.outputStream().buffered().use { output ->
                    copyLimited(input, output, expandedLimit, "Expanded kernel")
                }
            }
            check(expanded.length() > 0L) { "Kernel archive is empty" }
            check(isValidCore(expanded, currentAbi())) { "Downloaded file is not a valid Android core" }
            val pending = writeInstalledKernelPending(context, kernel)
            pendingMetadata = pending
            val metadata = metadataFile(context, kernel.id)
            // Swap .so + metadata as one pair under the state lock; on any
            // failure the previous pair is restored (see installPair).
            synchronized(stateLock) {
                installPair(target, expanded, metadata, pending)
            }
        } finally {
            expanded.delete()
            pendingMetadata?.delete()
        }
        return target
    }

    fun libraryFile(context: Context, id: String): File =
        File(libraryDirectory(context), "$CORE_FILE_PREFIX$id.so")

    fun activeKernelId(context: Context): String = synchronized(stateLock) {
        runCatching {
            File(libraryDirectory(context), ACTIVE_FILE).takeIf(File::isFile)?.readText()?.trim()
        }
            .getOrNull()
            ?.takeIf { it == BUNDLED_ALPHA_ID || (isKernelId(it) && isInstalled(context, it)) }
            ?: BUNDLED_ALPHA_ID
    }

    fun activate(context: Context, id: String) {
        // Same lock as the install swap: activation can neither observe nor
        // point at a half-installed kernel, and concurrent activations use
        // unique pending files instead of clobbering one shared name.
        synchronized(stateLock) {
            require(id == BUNDLED_ALPHA_ID || isKernelId(id)) { "Invalid kernel id" }
            if (id != BUNDLED_ALPHA_ID) {
                check(libraryFile(context, id).isFile) { "Kernel is not downloaded" }
            }
            val directory = libraryDirectory(context).apply { mkdirs() }
            val marker = File(directory, ACTIVE_FILE)
            val pending = File(directory, "$ACTIVE_FILE.pending-${System.nanoTime()}")
            try {
                pending.writeText(id)
                check(pending.renameTo(marker)) { "Unable to select active kernel" }
            } finally {
                pending.delete()
            }
        }
    }

    fun isEbpfKernelActive(context: Context): Boolean = synchronized(stateLock) {
        val id = activeKernelId(context)
        if (id == BUNDLED_ALPHA_ID || !isInstalled(context, id)) {
            false
        } else {
            CAPABILITY_EBPF in readInstalledKernel(context, id)?.capabilities.orEmpty() ||
                id == LEGACY_EBPF_ID
        }
    }

    fun installedKernelIds(context: Context): List<String> = synchronized(stateLock) {
        libraryDirectory(context).listFiles().orEmpty()
            .asSequence()
            .map { it.name }
            .filter { it.startsWith(CORE_FILE_PREFIX) && it.endsWith(CORE_METADATA_SUFFIX) }
            .map { it.removePrefix(CORE_FILE_PREFIX).removeSuffix(CORE_METADATA_SUFFIX) }
            .filter { isKernelId(it) && isInstalled(context, it) }
            .distinct()
            .sorted()
            .toList()
    }

    fun installedName(context: Context, id: String): String = synchronized(stateLock) {
        readInstalledKernel(context, id)?.name?.takeIf { it.isNotBlank() } ?: id
    }

    fun installedCommit(context: Context, id: String): String? = synchronized(stateLock) {
        if (id == BUNDLED_ALPHA_ID || !isInstalled(context, id)) {
            null
        } else {
            readInstalledKernel(context, id)?.commit
        }
    }

    fun installed(context: Context): File? = synchronized(stateLock) {
        activeKernelId(context)
            .takeIf { it != BUNDLED_ALPHA_ID }
            ?.let { libraryFile(context, it).takeIf(File::isFile) }
    }

    fun isInstalled(context: Context, id: String): Boolean = synchronized(stateLock) {
        id == BUNDLED_ALPHA_ID || (isKernelId(id) && libraryFile(context, id).isFile)
    }

    private suspend fun download(kernel: Kernel, target: File) {
        target.delete()
        try {
            val response = client.get(kernel.downloadUrl) {
                timeout {
                    requestTimeoutMillis = DOWNLOAD_DEADLINE_MS
                    socketTimeoutMillis = 60_000
                }
            }
            check(response.status.isSuccess()) { "Kernel download failed: ${response.status}" }
            response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { length ->
                check(length == kernel.sizeBytes) { "Kernel archive size does not match the index" }
            }
            // Cap at the declared size and overall deadline while streaming,
            // so an endless/slow-drip body cannot fill the disk or hold the
            // install mutex forever.
            target.outputStream().buffered().use { output ->
                copyChannelLimited(
                    response.bodyAsChannel(), output,
                    kernel.sizeBytes, DOWNLOAD_DEADLINE_MS, "Kernel download",
                )
            }
            check(target.length() == kernel.sizeBytes) { "Kernel archive size does not match the index" }
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    /** Copies at most [maxBytes] from [input] to [output], aborting as soon
     *  as the source exceeds the cap (the partial output is the caller's to
     *  delete). Returns the byte count copied. */
    private fun copyLimited(
        input: InputStream,
        output: OutputStream,
        maxBytes: Long,
        description: String,
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            total += count
            check(total <= maxBytes) { "$description exceeds $maxBytes bytes" }
            output.write(buffer, 0, count)
        }
        output.flush()
        return total
    }

    /** Channel variant of [copyLimited] with an overall [deadlineMs] budget,
     *  so a slow-drip body (which socket inactivity timeouts never trip) is
     *  still bounded. */
    private suspend fun copyChannelLimited(
        channel: ByteReadChannel,
        output: OutputStream,
        maxBytes: Long,
        deadlineMs: Long,
        description: String,
    ): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        val startNanos = System.nanoTime()
        while (true) {
            val count = channel.readAvailable(buffer)
            if (count < 0) break
            if (count == 0) continue
            total += count
            check(total <= maxBytes) { "$description exceeds $maxBytes bytes" }
            output.write(buffer, 0, count)
            check((System.nanoTime() - startNanos) / 1_000_000 <= deadlineMs) {
                "$description timed out after ${deadlineMs}ms"
            }
        }
        output.flush()
        return total
    }

    /**
     * Installs [replacement] as [target] together with its [metadata] as one
     * pair. The previous `.so` is kept as backup until the metadata rename
     * has also succeeded; any failure restores the previous `.so` (the old
     * metadata was never touched) or removes the new one when there was no
     * previous install, so name/commit/capabilities can never describe a
     * different binary than the one on disk. Caller must hold [stateLock].
     */
    private fun installPair(
        target: File,
        replacement: File,
        metadata: File,
        pendingMetadata: File,
    ) {
        val backup = File(target.parentFile, "${target.name}.previous")
        if (backup.exists()) {
            check(backup.delete()) { "Unable to clear stale kernel backup" }
        }
        val hadPrevious = target.exists()
        if (hadPrevious) check(target.renameTo(backup)) { "Unable to back up active kernel" }
        var newInstalled = false
        try {
            check(replacement.renameTo(target)) { "Unable to install downloaded kernel" }
            newInstalled = true
            target.setReadable(true, true)
            target.setWritable(false, false) // Android 16及以上拒绝可写的.so文件
            check(pendingMetadata.renameTo(metadata)) { "Unable to install kernel metadata" }
        } catch (error: Throwable) {
            if (newInstalled && !target.delete()) {
                Timber.tag("KernelManager").e("Failed to remove half-installed kernel %s", target)
            }
            if (hadPrevious && !backup.renameTo(target)) {
                Timber.tag("KernelManager").e(
                    error,
                    "Failed to restore previous kernel from %s",
                    backup,
                )
            }
            throw error
        }
        if (hadPrevious && !backup.delete()) {
            Timber.tag("KernelManager").w("Failed to delete stale kernel backup %s", backup)
        }
    }

    private fun validateIndex(index: Index) {
        check(index.schemaVersion == 3) { "Unsupported kernel index version" }
        check(index.abi == currentAbi()) { "Kernel index ABI ${index.abi} does not match device ${currentAbi()}" }
        check(index.kernels.isNotEmpty()) { "Kernel index contains no kernels" }
        check(index.kernels.any { it.id == index.defaultKernel }) { "Invalid default kernel" }
        index.kernels.forEach { kernel ->
            validateKernel(kernel)
            // A single entry must not smuggle in a different architecture or
            // shell-ABI than the index declares (validateKernel already pins
            // abi to this process; shellAbi has no in-repo definition of its
            // value space, so consistency with the index is what is checked).
            check(kernel.abi == index.abi) {
                "Kernel ${kernel.id} ABI ${kernel.abi} does not match index ABI ${index.abi}"
            }
            check(kernel.shellAbi == index.shellAbi) {
                "Kernel ${kernel.id} shell ABI ${kernel.shellAbi} does not match index shell ABI ${index.shellAbi}"
            }
        }
    }

    private fun validateCustomIndex(index: Index) {
        validateIndex(index)
        check(index.release.kind == "custom") { "Kernel plugin must be a custom release" }
        val builder = index.builder ?: error("Kernel plugin builder metadata is missing")
        check(builder.format == CUSTOM_PLUGIN_FORMAT && builder.workflow == CERTIFIED_WORKFLOW) {
            "Kernel plugin was not produced by the certified workflow"
        }
        check(builder.repository.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) {
            "Kernel plugin builder repository is invalid"
        }
        check(index.kernels.size == 1) { "Kernel plugin must contain exactly one kernel" }
    }

    private fun validateKernel(kernel: Kernel) {
        check(isKernelId(kernel.id)) { "Invalid kernel channel" }
        check(kernel.abi == currentAbi()) {
            "Kernel ${kernel.id} ABI ${kernel.abi} does not match device ${currentAbi()}"
        }
        // 接受“kernel-{id}.so.xz”（默认ABI）和“kernel-{id}-{abi}.so.xz”（其他ABI）两种格式。
        check(
            kernel.asset == "kernel-${kernel.id}.so.xz" ||
            kernel.asset.matches(Regex("kernel-${kernel.id}-[a-z0-9_-]+\\.so\\.xz"))
        ) { "Invalid kernel asset" }
        check(kernel.compression == "xz") { "Unsupported kernel compression" }
        check(kernel.sizeBytes > 0 && kernel.sizeBytes <= MAX_PLUGIN_BYTES) { "Invalid kernel size" }
        check(kernel.downloadUrl.startsWith("https://")) { "Kernel download must use HTTPS" }
        check(kernel.sha256.matches(Regex("[0-9a-f]{64}"))) { "Invalid kernel checksum" }
        check(kernel.commit.matches(Regex("[0-9a-f]{40}"))) { "Invalid kernel commit" }
        check(kernel.capabilities.all(::isCapability)) { "Invalid kernel capability" }
    }

    private fun isKernelId(id: String): Boolean =
        id.matches(Regex("[a-z0-9][a-z0-9-]*")) && id.length <= 48

    private fun isCapability(value: String): Boolean =
        value.matches(Regex("[a-z0-9][a-z0-9-]*")) && value.length <= 48

    private fun metadataFile(context: Context, id: String): File =
        File(libraryDirectory(context), "$CORE_FILE_PREFIX$id$CORE_METADATA_SUFFIX")

    private fun readInstalledKernel(context: Context, id: String): InstalledKernel? =
        runCatching {
            json.decodeFromString<InstalledKernel>(metadataFile(context, id).readText())
        }.getOrNull()?.takeIf { metadata ->
            metadata.id == id && metadata.commit.matches(Regex("[0-9a-f]{6,40}"))
        }

    private fun writeInstalledKernel(context: Context, kernel: Kernel) =
        writeInstalledKernel(
            context,
            InstalledKernel(
                kernel.id,
                kernel.name,
                kernel.version,
                kernel.commit,
                kernel.capabilities,
            ),
        )

    private fun writeInstalledKernel(context: Context, metadata: InstalledKernel) {
        val target = metadataFile(context, metadata.id)
        val pending = writeInstalledKernelPending(context, metadata)
        try {
            synchronized(stateLock) {
                check(pending.renameTo(target)) { "Unable to install kernel metadata" }
            }
        } finally {
            pending.delete()
        }
    }

    private fun writeInstalledKernelPending(context: Context, kernel: Kernel): File =
        writeInstalledKernelPending(
            context,
            InstalledKernel(
                kernel.id,
                kernel.name,
                kernel.version,
                kernel.commit,
                kernel.capabilities,
            ),
        )

    private fun writeInstalledKernelPending(context: Context, metadata: InstalledKernel): File {
        val target = metadataFile(context, metadata.id)
        val pending = File(target.parentFile, "${target.name}.pending-${System.nanoTime()}")
        try {
            pending.writeText(json.encodeToString(metadata))
        } catch (error: Throwable) {
            pending.delete()
            throw error
        }
        return pending
    }

    private fun libraryDirectory(context: Context): File = context.filesDir.resolve("lib")

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").let { digest ->
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }

    /**
     * 验证 [file] 是适用于 [abi] 的有效 mihomo 内核二进制。
     * 检查 ELF 头、机器类型，并扫描识别 `MihomoMain` / `coreInit` 导出符号。
     */
    private fun isValidCore(file: File, abi: String): Boolean = runCatching {
        if (!file.isFile || file.length() < 64) return false
        val data = file.inputStream().use { it.readNBytes(64) }
        if (data.size < 64 || !data.sliceArray(0..3).contentEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))) {
            return false
        }
        val elfClass = data[4].toInt() and 0xff
        val expected = when (abi) {
            "armeabi-v7a" -> 1; "arm64-v8a" -> 2; "x86" -> 1; "x86_64" -> 2
            else -> return false
        }
        if (elfClass != expected) return false

        val machine = ((data[19].toInt() and 0xff) shl 8) or (data[18].toInt() and 0xff)
        val expectedMachine = when (abi) {
            "armeabi-v7a" -> 40; "arm64-v8a" -> 183; "x86" -> 3; "x86_64" -> 62
            else -> return false
        }
        if (machine != expectedMachine) return false

        // 扫描查找已识别的 Go cgo 导出符号
        val buffer = ByteArray(64 * 1024)
        var carry = ""
        file.inputStream().buffered().use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                val chunk = carry + String(buffer, 0, count, StandardCharsets.ISO_8859_1)
                if (chunk.contains("MihomoMain") || chunk.contains("coreInit")) return true
                carry = chunk.takeLast(80)
            }
        }
        false
    }.onFailure {
        Timber.tag("KernelManager").w(it, "Kernel verification failed")
    }.getOrDefault(false)
}
