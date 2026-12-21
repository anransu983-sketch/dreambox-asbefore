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

package com.suanran.dreambox.feature.override.domain

import com.suanran.dreambox.core.contract.OverrideApplier
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.contract.ProfileBindingReader
import com.suanran.dreambox.core.contract.ProfileStoreReader
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.core.model.override.OverrideInternalConstants
import com.suanran.dreambox.core.model.override.OverrideMetadata
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.profile.ProfileBinding
import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.locale.FlyTxt
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Encapsulates override config CRUD, import, and binding business logic
 * extracted from OverrideConfigViewModel.
 */
class OverrideCrudUseCase(
    private val configRepo: OverrideConfigRepository,
    private val bindingReader: ProfileBindingReader,
    private val activeProfileOverrideApplier: OverrideApplier,
    private val profileStore: ProfileStoreReader,
) {
    companion object {
        private const val NETWORK_IMPORT_CONNECT_TIMEOUT_MS = 15_000
        private const val NETWORK_IMPORT_READ_TIMEOUT_MS = 30_000

        // ED-08: hard cap for imported overrides (URL and local file alike).
        // Rule-heavy YAML overrides are a few MB at most; anything bigger is
        // treated as a wrong/hostile payload instead of being read into RAM.
        private const val MAX_IMPORT_BYTES = 10 * 1024 * 1024
        private const val MAX_IMPORT_REDIRECTS = 5

        // ED-05: aggregate override rendered by the module system. It must
        // never be edited/deleted through the user override paths.
        private const val MODULES_AGGREGATE_ID = "dreambox-modules"
    }

    private fun isProtectedOverride(id: String): Boolean =
        id == MODULES_AGGREGATE_ID || OverrideInternalConstants.isBuiltInOverrideId(id)

    /** ED-21: generateId() can collide within the same millisecond; retry
     *  until the id is unused so a new/imported override never overwrites an
     *  existing one (core's generator itself is out of this module's reach). */
    private suspend fun generateUniqueId(): String {
        repeat(20) {
            val candidate = OverrideMetadata.generateId()
            if (configRepo.getById(candidate) == null) return candidate
        }
        return OverrideMetadata.generateId() + "-" + System.nanoTime()
    }

    /** Load all configs (built-in + user). */
    suspend fun loadConfigs(): Pair<List<OverrideConfig>, List<OverrideConfig>> {
        val builtIns = configRepo.getBuiltInConfigs()
        val users = configRepo.getUserConfigs()
        return builtIns to users
    }

    /** Get config content by ID. */
    suspend fun getConfigContent(configId: String): String? = configRepo.getConfigContent(configId)

    /**
     * ED-12: metadata for one config by ID, so an editor session restored
     * from its route configId (after process death) can recover the title
     * and content type before reloading the content.
     */
    suspend fun getConfigById(configId: String): OverrideConfig? = configRepo.getById(configId)

    /**
     * Save config content and reapply if the active profile uses it.
     *
     * ED-03: YAML content is really parsed (snakeyaml-engine via [YamlCodec],
     * already a `:core` dependency) before anything is written; blank or
     * unparseable content is rejected and the previous file stays untouched.
     * A failed reapply is reported as failure instead of being discarded.
     */
    suspend fun saveConfigContent(configId: String, content: String): Boolean {
        // ED-04/ED-05: built-in templates and the module aggregate are
        // read-only here; editing them silently loses the change (asset sync
        // / module re-render overwrites it). Duplicate a built-in instead.
        if (isProtectedOverride(configId)) return false
        val existing = configRepo.getById(configId) ?: return false
        val valid = when (existing.contentType) {
            OverrideContentType.Yaml ->
                content.isNotBlank() &&
                    runCatching { YamlCodec.loadValue(content) is Map<*, *> }
                        .getOrDefault(false)
            OverrideContentType.JavaScript -> content.isNotBlank()
        }
        if (!valid) {
            Timber.w("Rejected invalid override content for %s (%s)", configId, existing.contentType)
            return false
        }
        val saved = configRepo.saveConfigContent(configId, content)
        if (!saved) return false
        return activeProfileOverrideApplier.reapplyActiveProfileIfUsingOverride(configId)
    }

    /** Create a new override config. Returns the created config. */
    suspend fun createConfig(name: String, description: String? = null, contentType: OverrideContentType): OverrideConfig {
        val now = System.currentTimeMillis()
        val config = OverrideConfig(
            id = generateUniqueId(),
            name = name,
            description = description,
            contentType = contentType,
            content = "",
            createdAt = now,
            updatedAt = now,
        )
        configRepo.save(config)
        return config
    }

    /** Delete an override config and resync runtime if needed. */
    suspend fun deleteConfig(id: String): Boolean {
        // ED-05: deleting the module aggregate would drop every profile
        // binding to it; built-ins are assets, not user data.
        if (isProtectedOverride(id)) return false
        val shouldResyncRuntime = activeProfileOverrideApplier.isActiveProfileUsingOverride(id)
        val deleted = configRepo.delete(id)
        if (deleted && shouldResyncRuntime) {
            // Do not discard the result: a failed resync leaves the deleted
            // override running, which must surface instead of looking deleted.
            check(activeProfileOverrideApplier.reapplyActiveProfileOverride()) {
                "Deleted override $id but failed to resync the active profile"
            }
        }
        return deleted
    }

    /** Duplicate an override config. Returns the duplicated config or null. */
    suspend fun duplicateConfig(id: String): OverrideConfig? = configRepo.duplicate(id)

    /**
     * ED-15: reorder user configs by ID list. Dragging in the list is a
     * priority change, not just cosmetics, so besides persisting sortOrder
     * this rewrites every profile binding chain: the user overrides in a
     * chain are re-sorted into the new list order within the slots they
     * already occupy (built-in/internal entries keep their positions), and
     * the active profile is reapplied when any chain actually changed.
     * Previously only sortOrder changed and the runtime apply order (the
     * binding chain) silently stayed as it was.
     *
     * Note: ProfileBindingReader exposes no atomic transform, so each chain
     * is re-read right before its setBinding to keep the stale-snapshot
     * window as small as the existing API allows.
     */
    suspend fun reorderUserConfigs(orderedIds: List<String>) {
        configRepo.reorderUserConfigs(orderedIds)
        if (orderedIds.size < 2) return
        val rank = orderedIds.withIndex().associate { (index, id) -> id to index }
        var anyChainChanged = false
        for (binding in bindingReader.getAllBindingsFlow().first()) {
            // Re-read: another writer (apply sheet, module sync) may have
            // changed this chain since the snapshot above.
            val current = bindingReader.getBinding(binding.profileId) ?: continue
            val reordered = reorderBindingChain(current.overrideIds, rank)
            if (reordered != current.overrideIds) {
                bindingReader.setBinding(current.copy(overrideIds = reordered))
                anyChainChanged = true
            }
        }
        if (anyChainChanged) {
            check(activeProfileOverrideApplier.reapplyActiveProfileOverride()) {
                FlyTxt.Override.Error.ReapplyFailed
            }
        }
    }

    /** Sort the [rank]-known ids within their existing slots; others stay put. */
    private fun reorderBindingChain(
        overrideIds: List<String>,
        rank: Map<String, Int>,
    ): List<String> {
        val sortedKnown = overrideIds.filter { it in rank }.sortedBy { rank.getValue(it) }
        if (sortedKnown.size < 2) return overrideIds
        val iterator = sortedKnown.iterator()
        return overrideIds.map { id -> if (id in rank) iterator.next() else id }
    }

    /**
     * Fetch content from a URL and import it as an override config.
     * This is the core network import logic extracted from the ViewModel.
     */
    suspend fun importConfigFromUrl(rawUrl: String): Result<OverrideConfig> =
        // ED-07: all network/file IO on Dispatchers.IO, never the caller's
        // (main) thread.
        withContext(Dispatchers.IO) {
            runCatching<OverrideConfig> {
                var url = URL(rawUrl.trim())
                var redirects = 0
                while (true) {
                    // ED-08: overrides can contain executable JS; importing
                    // over plaintext http lets any on-path party inject code.
                    require(url.protocol.equals("https", ignoreCase = true)) {
                        FlyTxt.Override.Import.HttpsOnly
                    }
                    val connection = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = NETWORK_IMPORT_CONNECT_TIMEOUT_MS
                        readTimeout = NETWORK_IMPORT_READ_TIMEOUT_MS
                        // Follow redirects manually so an https -> http
                        // downgrade hop is rejected instead of followed.
                        instanceFollowRedirects = false
                        requestMethod = "GET"
                    }
                    try {
                        val responseCode = connection.responseCode
                        if (responseCode in 300..399) {
                            val location = connection.getHeaderField("Location")
                            require(!location.isNullOrBlank() && redirects < MAX_IMPORT_REDIRECTS) {
                                FlyTxt.Override.Import.HttpError.format(responseCode)
                            }
                            url = URL(url, location)
                            redirects++
                            continue
                        }
                        require(responseCode in 200..299) {
                            FlyTxt.Override.Import.HttpError.format(responseCode)
                        }
                        val contentTypeHeader = connection.contentType.orEmpty()
                        val sourceName = resolveNetworkImportSourceName(
                            url = url,
                            contentDisposition = connection.getHeaderField("Content-Disposition"),
                            contentType = contentTypeHeader,
                        )
                        val bytes = connection.inputStream.use { readLimited(it) }
                        val content = decodeImportBytes(bytes, contentTypeHeader)
                        val inferredContentType =
                            OverrideContentType.fromFileName(sourceName)
                                ?: inferContentTypeFromHeader(contentTypeHeader)
                                ?: inferContentTypeFromContent(content)
                                ?: throw IllegalArgumentException(
                                    FlyTxt.Override.Import.Failed.format(
                                        FlyTxt.Override.Import.UnsupportedType
                                    )
                                )
                        val normalizedSourceName =
                            ensureSourceNameExtension(sourceName, inferredContentType)
                        val config = buildImportConfigInternal(
                            content = content,
                            sourceName = normalizedSourceName,
                            fallbackContentType = inferredContentType,
                        )
                        val toSave = config.copy(id = generateUniqueId())
                        configRepo.save(toSave)
                        return@runCatching toSave
                    } finally {
                        connection.disconnect()
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                error("unreachable")
            }
        }

    /** ED-08: read at most [MAX_IMPORT_BYTES]; larger payloads are rejected
     *  instead of being buffered whole (OOM / ANR on hostile URLs). */
    private fun readLimited(input: InputStream): ByteArray {
        val buffer = ByteArray(64 * 1024)
        val out = java.io.ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= MAX_IMPORT_BYTES) {
                FlyTxt.Override.Import.TooLarge.format(MAX_IMPORT_BYTES / (1024 * 1024))
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** ED-08: honour the declared charset; undeclared content is decoded as
     *  strict UTF-8 with a GBK fallback (common for CN-hosted rule files)
     *  instead of the platform default silently producing mojibake. */
    private fun decodeImportBytes(bytes: ByteArray, contentTypeHeader: String): String {
        val declared = Regex("""charset=([^;]+)""", RegexOption.IGNORE_CASE)
            .find(contentTypeHeader)?.groupValues?.getOrNull(1)?.trim()?.trim('"', '\'')
        if (!declared.isNullOrBlank()) {
            val charset = runCatching { Charset.forName(declared) }.getOrNull()
            if (charset != null) return String(bytes, charset)
        }
        return runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { String(bytes, Charset.forName("GBK")) }
    }

    /** Validate and build an import config (non-suspend). Does NOT save to repo. */
    fun buildImportConfig(content: String, sourceName: String?): Result<OverrideConfig> = runCatching {
        buildImportConfigInternal(content = content, sourceName = sourceName, fallbackContentType = null)
    }

    /** Save a config to the repo. */
    suspend fun saveConfig(config: OverrideConfig) {
        withContext(Dispatchers.IO) {
            // ED-21: import path builds the config synchronously with a
            // placeholder id; never let it overwrite an existing override.
            val toSave = if (configRepo.getById(config.id) != null) {
                config.copy(id = generateUniqueId())
            } else {
                config
            }
            configRepo.save(toSave)
        }
    }

    /** Import config from raw content string (validate + save). */
    suspend fun importConfig(content: String, sourceName: String?): Result<OverrideConfig> =
        withContext(Dispatchers.IO) {
            runCatching {
                val config = buildImportConfigInternal(content = content, sourceName = sourceName, fallbackContentType = null)
                    .copy(id = generateUniqueId())
                configRepo.save(config)
                config
            }
        }

    /** Load the apply snapshot for binding an override to profiles. */
    suspend fun loadApplySnapshot(overrideId: String): OverrideApplySnapshot {
        val imported = profileStore.loadImported()
        val profiles = imported.map { imp ->
            Profile(
                uuid = imp.uuid, name = imp.name, type = imp.type, source = imp.source,
                active = false, interval = imp.interval, upload = imp.upload, download = imp.download,
                total = imp.total, expire = imp.expire, updatedAt = imp.createdAt, ageSecretKey = imp.ageSecretKey,
            )
        }
        val selectedProfileIds = mutableSetOf<String>()
        for (profile in profiles) {
            val profileId = profile.uuid.toString()
            val isBound = bindingReader.getBinding(profileId)?.overrideIds?.contains(overrideId) == true
            if (isBound) selectedProfileIds += profileId
        }
        return OverrideApplySnapshot(overrideId = overrideId, profiles = profiles, selectedProfileIds = selectedProfileIds)
    }

    /** Apply an override to the selected profiles and resync runtime. */
    suspend fun applyOverrideToProfiles(
        overrideId: String,
        selectedProfileIds: Set<String>,
        knownProfileIds: Set<String>? = null,
    ) {
        val allProfiles = profileStore.loadImported()
        // ED-17: only touch profiles that existed in the snapshot the user
        // confirmed. A profile created/imported while the sheet was open is
        // not in the selection and must not be treated as "unselected"
        // (which would strip a binding it may have just received).
        val allProfileIds = allProfiles.map { it.uuid.toString() }.toSet()
            .let { if (knownProfileIds == null) it else it intersect knownProfileIds }

        for (profileId in allProfileIds) {
            val current = bindingReader.getBinding(profileId)
            val currentIds = current?.overrideIds?.toSet() ?: emptySet()
            val shouldBeBound = profileId in selectedProfileIds
            val isBound = overrideId in currentIds
            if (shouldBeBound && !isBound) {
                val updated = (current ?: ProfileBinding.disabled(profileId)).addOverride(overrideId)
                bindingReader.setBinding(updated)
            } else if (!shouldBeBound && isBound) {
                val updated = current!!.removeOverride(overrideId)
                bindingReader.setBinding(updated)
            }
        }
        // ED-02: reapply unconditionally. After unbinding the active profile,
        // reapplyActiveProfileIfUsingOverride() would see the override is no
        // longer bound and return without notifying the runtime, leaving the
        // old override in effect until the next profile switch / restart.
        // The unconditional path also makes a retry after a failed reapply work
        // (bindings already match the selection, so nothing else would change).
        check(activeProfileOverrideApplier.reapplyActiveProfileOverride()) {
            FlyTxt.Override.Error.ReapplyFailed
        }
    }

    /** Load usage counts for all configs. */
    suspend fun loadUsageCounts(configs: List<OverrideConfig>): Map<String, Int> {
        val countMap = mutableMapOf<String, Int>()
        for (config in configs) {
            countMap[config.id] = bindingReader.getOverrideUsageCount(config.id)
        }
        return countMap
    }

    // ── Internal helpers ──────────────────────────────────────────────────────

    private fun buildImportConfigInternal(
        content: String,
        sourceName: String?,
        fallbackContentType: OverrideContentType?,
    ): OverrideConfig {
        // ED-08: validate before anything is persisted. Blank, oversized,
        // binary or HTML error pages must not become overrides that only
        // explode later when bound to a profile.
        require(content.isNotBlank()) {
            FlyTxt.Override.Import.Failed.format(FlyTxt.Override.Import.EmptyJavaScript)
        }
        require(content.length <= MAX_IMPORT_BYTES) {
            FlyTxt.Override.Import.TooLarge.format(MAX_IMPORT_BYTES / (1024 * 1024))
        }
        require(!looksLikeBinaryOrHtml(content)) {
            FlyTxt.Override.Import.Failed.format(FlyTxt.Override.Import.UnsupportedType)
        }
        val contentType = OverrideContentType.fromFileName(sourceName) ?: fallbackContentType
            ?: inferContentTypeFromContent(content)
            ?: throw IllegalArgumentException(FlyTxt.Override.Import.Failed.format(FlyTxt.Override.Import.UnsupportedType))
        when (contentType) {
            OverrideContentType.Yaml -> require(
                runCatching { YamlCodec.loadValue(content) is Map<*, *> }.getOrDefault(false)
            ) {
                FlyTxt.Override.Import.Failed.format(FlyTxt.Override.Import.UnsupportedType)
            }
            // No JS parser in this module; blank/HTML/binary already rejected.
            OverrideContentType.JavaScript -> Unit
        }
        return OverrideConfig(
            // Placeholder id; callers that persist replace it with
            // generateUniqueId() (ED-21). buildImportConfig() is sync and
            // cannot check the repo.
            id = OverrideMetadata.generateId(),
            name = normalizeImportedConfigSourceName(sourceName) ?: FlyTxt.Override.Save.ImportDefaultName,
            description = null,
            contentType = contentType,
            content = content,
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun looksLikeBinaryOrHtml(content: String): Boolean {
        val head = content.trimStart().take(512).lowercase(Locale.ROOT)
        if (head.startsWith("<!doctype html") || head.startsWith("<html")) return true
        // NUL / C0 controls (tab/newline/CR aside) mean binary garbage.
        return content.any { it == '\u0000' || (it.code < 0x20 && it !in "\t\n\r") }
    }

    data class OverrideApplySnapshot(
        val overrideId: String,
        val profiles: List<Profile>,
        val selectedProfileIds: Set<String>,
    )
}

// ── Private utility functions (file-local) ───────────────────────────────────

private fun resolveNetworkImportSourceName(url: URL, contentDisposition: String?, contentType: String): String {
    parseFilenameFromContentDisposition(contentDisposition)?.let { return it }
    val pathName = url.path.substringAfterLast('/').takeIf(String::isNotBlank)
        ?.let { URLDecoder.decode(it, Charsets.UTF_8.name()) }?.trim().orEmpty()
    if (pathName.isNotBlank()) return pathName
    val extension = inferContentTypeFromHeader(contentType)?.extension ?: OverrideContentType.Yaml.extension
    return "${url.host.ifBlank { FlyTxt.Override.Save.ImportDefaultName }}.$extension"
}

private fun parseFilenameFromContentDisposition(contentDisposition: String?): String? {
    val value = contentDisposition?.takeIf(String::isNotBlank) ?: return null
    val encodedMatch = Regex("""filename\*=([^']*)'[^']*'([^;]+)""", RegexOption.IGNORE_CASE).find(value)
    if (encodedMatch != null) {
        val charset = encodedMatch.groupValues[1].ifBlank { Charsets.UTF_8.name() }
        val encodedName = encodedMatch.groupValues[2].trim().trim('"', '\'')
        return runCatching { URLDecoder.decode(encodedName, charset).trim() }.getOrNull()?.takeIf(String::isNotBlank)
    }
    return Regex("""filename=([^;]+)""", RegexOption.IGNORE_CASE).find(value)
        ?.groupValues?.getOrNull(1)?.trim()?.trim('"', '\'')?.takeIf(String::isNotBlank)
}

private fun inferContentTypeFromHeader(contentType: String): OverrideContentType? {
    val normalized = contentType.lowercase(Locale.ROOT)
    return when {
        "javascript" in normalized || "ecmascript" in normalized -> OverrideContentType.JavaScript
        "yaml" in normalized || "yml" in normalized -> OverrideContentType.Yaml
        else -> null
    }
}

/**
 * ED-08: only claim a type we can substantiate. JS needs recognisable JS
 * markers; YAML must actually parse to a mapping. Anything else returns null
 * so the import is rejected instead of stored as garbage "YAML".
 */
private fun inferContentTypeFromContent(content: String): OverrideContentType? {
    val trimmed = content.trimStart()
    val looksLikeJs = trimmed.startsWith("function") ||
        trimmed.startsWith("const ") || trimmed.startsWith("let ") ||
        trimmed.startsWith("var ") || trimmed.startsWith("//") && "function" in content ||
        "module.exports" in content || "exports." in content
    if (looksLikeJs) return OverrideContentType.JavaScript
    val parsesAsYamlMap =
        runCatching { YamlCodec.loadValue(content) is Map<*, *> }.getOrDefault(false)
    return if (parsesAsYamlMap) OverrideContentType.Yaml else null
}

private fun ensureSourceNameExtension(sourceName: String, contentType: OverrideContentType): String =
    if (OverrideContentType.fromFileName(sourceName) != null) sourceName
    else "$sourceName.${contentType.extension}"

internal fun normalizeImportedConfigSourceName(sourceName: String?): String? {
    var normalizedName = sourceName?.trim()?.takeIf(String::isNotBlank) ?: return null
    normalizedName = normalizedName.substringBeforeLast('.')
    return normalizedName.takeIf(String::isNotBlank)
}
