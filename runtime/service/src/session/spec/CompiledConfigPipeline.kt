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

import android.content.Context
import android.util.Log
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.model.CompileRawSummary
import com.suanran.dreambox.core.model.CompileRequest
import com.suanran.dreambox.core.model.CompileResult
import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.model.override.OverrideInternalConstants
import com.suanran.dreambox.core.model.override.OverrideMetadata
import com.suanran.dreambox.core.model.proxy.ProxyGroup
import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.core.util.path.runtimeHomeDir
import com.suanran.dreambox.runtime.api.session.RuntimeSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class CompiledConfigPipeline(private val context: Context) {
    fun resolveOverrideSpecs(profileUuid: String): List<OverrideSpec> =
        resolveOverrideBundle(profileUuid, logger = null).overrides

    fun resolveOverrideSpecs(profileUuid: String, logger: ((String) -> Unit)?): List<OverrideSpec> =
        resolveOverrideBundle(profileUuid, logger).overrides

    fun resolveOverrideBundle(profileUuid: String): ResolvedOverrideBundle =
        resolveOverrideBundle(profileUuid, logger = null)

    fun resolveOverrideBundle(
        profileUuid: String,
        logger: ((String) -> Unit)?,
    ): ResolvedOverrideBundle {
        val overridesDir = context.filesDir.resolve("overrides")
        val metadataFile = overridesDir.resolve("metadata.yaml")
        val metadata = loadMetadataIndex(overridesDir, metadataFile, logger)

        val binding = metadata.profileChains[profileUuid]
        logger?.invoke(
            "override resolve: profile=$profileUuid overrideIds=${binding?.overrideIds.orEmpty()}"
        )

        val userOverrides = mutableListOf<OverrideSpec>()
        val overrides = mutableListOf<OverrideSpec>()
        binding?.overrideIds.orEmpty().filterNot(::isReservedOverrideId).distinct().forEach {
            overrideId ->
            val file = resolveUserOverrideFile(overridesDir, overrideId, metadata)
            if (file == null) {
                // A-28: a bound override whose file is gone must not silently drop out of the
                // chain while the session starts as if routing/DNS overrides still applied.
                logger?.invoke("override resolve: MISSING id=$overrideId profile=$profileUuid")
                error(
                    "Bound override file missing: id=$overrideId profile=$profileUuid; " +
                        "refusing to start without it"
                )
            }
            val spec = file.toOverrideSpec()
            logger?.invoke(describeOverrideFile(file, overrideId))
            userOverrides += spec
            overrides += spec
        }

        val runtimeInternalOverride =
            resolveRuntimeInternalOverrideFile(overridesDir, profileUuid)
                ?.also { file ->
                    logger?.invoke(describeOverrideFile(file, INTERNAL_RUNTIME_PREFIX))
                }
                ?.toOverrideSpec()

        runtimeInternalOverride?.let(overrides::add)

        logger?.invoke(
            "override resolve: profile=$profileUuid resolved=${overrides.size} " +
                overrides.joinToString(prefix = "[", postfix = "]") { spec ->
                    "${spec.ext}:${spec.path.safeLogHash()}"
                }
        )

        return ResolvedOverrideBundle(
            profileUuid = profileUuid,
            userOverrides = userOverrides,
            runtimeInternalOverride = runtimeInternalOverride,
            overrides = overrides,
        )
    }

    /**
     * Compile-and-load with a process-wide generation guard (audit A-03/A-04/A-05).
     *
     * The native call is synchronous JNI and cannot be interrupted, and its load callback may
     * complete long after the caller gave up. The actual native work therefore runs on a
     * detached worker serialized by [nativeLoadMutex] (shared across every pipeline instance in
     * this process), while the caller only waits up to [COMPILE_AND_LOAD_TIMEOUT_MS]. Timing out
     * or cancelling the caller releases the caller's locks (so stop/destroy are not queued
     * behind a hung compile forever) and marks this generation abandoned; the worker keeps the
     * native mutex until the native side really finishes, so a newer load can never be overtaken
     * by this one. When a superseded/abandoned load does land, [executeLoadLocked] reloads the
     * latest desired spec (or resets the core when nothing is desired anymore) instead of
     * leaving the stale config in place.
     *
     * Residual risk: if the synchronous native call never returns, the native mutex is held
     * forever and no later compile-and-load can proceed in this process (callers still time out
     * and session state stays recoverable, but the core cannot load a new config until the
     * process restarts). There is no safe way to run a second native load in parallel or to
     * cancel the first from Kotlin.
     */
    suspend fun compileAndLoadNative(spec: RuntimeSpec, logger: ((String) -> Unit)?) {
        val generation =
            synchronized(stateLock) {
                val next = generationCounter.incrementAndGet()
                desiredLoad = DesiredLoad(next, spec)
                next
            }
        try {
            logger?.invoke(
                "runtime native: mode=compile-and-load generation=$generation" +
                    " ageKey=${spec.ageSecretKey != null} overrides=${spec.overrideSpecs.size}"
            )
        } catch (error: Throwable) {
            markAbandoned(generation)
            throw error
        }
        // The worker must never be derailed by a throwing logger (callers use it for interrupt
        // checks): a stale-landing correction has to run even if logging/interrupt checks fail.
        val safeLogger: ((String) -> Unit)? =
            logger?.let { delegate -> { message: String -> runCatching { delegate(message) } } }
        val worker =
            detachedScope.async { runNativeLoad(generation, spec, safeLogger, correctiveDepth = 0) }
        try {
            withTimeout(COMPILE_AND_LOAD_TIMEOUT_MS) { worker.await() }
        } catch (e: TimeoutCancellationException) {
            markAbandoned(generation)
            runCatching {
                logger?.invoke(
                    "runtime native: compile-and-load generation=$generation caller timeout after" +
                        " ${COMPILE_AND_LOAD_TIMEOUT_MS}ms; native work continues detached and a" +
                        " late landing will be corrected to the latest desired spec"
                )
            }
            throw IllegalStateException(
                "native compile-and-load timeout (${COMPILE_AND_LOAD_TIMEOUT_MS}ms)",
                e,
            )
        } catch (e: CancellationException) {
            markAbandoned(generation)
            throw e
        }
    }

    private suspend fun runNativeLoad(
        generation: Long,
        spec: RuntimeSpec,
        logger: ((String) -> Unit)?,
        correctiveDepth: Int,
    ) {
        nativeLoadMutex.withLock {
            val desired = synchronized(stateLock) { desiredLoad }
            if (desired?.generation != generation) {
                // Superseded before the native call started, or abandoned/invalidated while
                // queued behind an earlier load: never touch the core, and do not report
                // success for a config that was never loaded. If an earlier stale load landed,
                // its own post-load check already scheduled the correction.
                logger?.invoke(
                    "runtime native: skip generation=$generation" +
                        " desiredGeneration=${desired?.generation}"
                )
                throw IllegalStateException(
                    "native compile-and-load superseded generation=$generation" +
                        " desiredGeneration=${desired?.generation}"
                )
            }
            executeLoadLocked(generation, spec, logger, correctiveDepth)
        }
    }

    /** Runs one native compile-and-load. Caller must hold [nativeLoadMutex]. */
    private suspend fun executeLoadLocked(
        generation: Long,
        spec: RuntimeSpec,
        logger: ((String) -> Unit)?,
        correctiveDepth: Int,
    ) {
        val request = buildRequest(spec)
        removeStaleRuntimeYaml(spec, logger)
        val load = CompletableDeferred<Unit>()
        val summary =
            try {
                // Read lock only around the synchronous call, which is when the native side
                // reads the override files; spec creation cannot rewrite them mid-compile.
                OverrideFileLock.withCompileReadLock {
                    Clash.compileAndLoadConfigSummary(request, load)
                }
            } catch (error: Throwable) {
                markFailed(generation)
                throw error
            }
        logRawCompileWarnings(summary, logger)
        if (!summary.success) {
            // A-05: a failed compile must not proceed to wait for the load callback or publish
            // TUN package lists as if the new config were live.
            load.invokeOnCompletion { /* swallow a late exceptional completion */ }
            markFailed(generation)
            error(
                "native compile failed generation=$generation" +
                    " detail=${summary.error.safeNativeDiagnostic()}"
            )
        }
        try {
            withTimeout(NATIVE_LOAD_TIMEOUT_MS) { load.await() }
        } catch (e: TimeoutCancellationException) {
            markFailed(generation)
            registerLateLoadHandler(generation, load, summary, logger)
            logger?.invoke(
                "runtime native: load callback timeout generation=$generation" +
                    " after ${NATIVE_LOAD_TIMEOUT_MS}ms"
            )
            throw IllegalStateException(
                "native compile-and-load callback timeout (${NATIVE_LOAD_TIMEOUT_MS}ms)",
                e,
            )
        } catch (e: Exception) {
            // The load callback completed exceptionally (in sync native mode this is how a load
            // error is reported even when the compile summary succeeded). Wrap so a native
            // CancellationException is not mistaken for caller cancellation upstream.
            markFailed(generation)
            throw IllegalStateException(
                "native load failed generation=$generation" +
                    " detail=${e.message.safeNativeDiagnostic()}",
                e,
            )
        }
        onLoadLandedLocked(generation, spec, summary, logger, correctiveDepth)
    }

    /**
     * Post-load generation check. Caller must hold [nativeLoadMutex], which guarantees a newer
     * load has not started yet, so "desired is newer" means it is still queued and will overwrite
     * this landing in order.
     */
    private suspend fun onLoadLandedLocked(
        generation: Long,
        spec: RuntimeSpec,
        summary: CompileRawSummary,
        logger: ((String) -> Unit)?,
        correctiveDepth: Int,
    ) {
        val desired = synchronized(stateLock) { desiredLoad }
        when {
            desired?.generation == generation -> {
                synchronized(stateLock) { lastAppliedLoad = DesiredLoad(generation, spec) }
                publishCompiledTunPackages(summary, logger)
            }
            desired != null && desired.generation > generation -> {
                logger?.invoke(
                    "runtime native: stale load landed generation=$generation;" +
                        " newer generation=${desired.generation} queued and will overwrite"
                )
            }
            else -> {
                // Abandoned/invalidated while loading, and the desired state reverted to the
                // previously applied spec (or to nothing): this landing must not stay live.
                logger?.invoke(
                    "runtime native: stale load landed generation=$generation" +
                        " desiredGeneration=${desired?.generation}; correcting"
                )
                correctStaleLandingLocked(desired, logger, correctiveDepth)
                throw IllegalStateException(
                    "native compile-and-load superseded generation=$generation" +
                        " desiredGeneration=${desired?.generation}"
                )
            }
        }
    }

    private suspend fun correctStaleLandingLocked(
        desired: DesiredLoad?,
        logger: ((String) -> Unit)?,
        correctiveDepth: Int,
    ) {
        if (desired == null) {
            runCatching { Clash.reset() }
                .onFailure {
                    logger?.invoke(
                        "runtime native: reset after stale landing failed" +
                            " detail=${it.message.safeNativeDiagnostic()}"
                    )
                }
            CompiledTunPackages.clear()
            synchronized(stateLock) { lastAppliedLoad = null }
            return
        }
        if (correctiveDepth >= MAX_CORRECTIVE_RELOADS) {
            logger?.invoke(
                "runtime native: corrective reload limit reached; resetting core fail-closed"
            )
            runCatching { Clash.reset() }
            CompiledTunPackages.clear()
            synchronized(stateLock) {
                desiredLoad = null
                lastAppliedLoad = null
            }
            return
        }
        executeLoadLocked(desired.generation, desired.spec, logger, correctiveDepth + 1)
    }

    /**
     * A load callback that completes after its timeout already failed the caller: if it landed
     * after a newer config was applied, or after the desired state reverted/was invalidated, run
     * the same correction as an on-time stale landing. If a newer load is merely queued, it will
     * overwrite this landing in mutex order and no correction is needed.
     */
    private fun registerLateLoadHandler(
        generation: Long,
        load: CompletableDeferred<Unit>,
        summary: CompileRawSummary,
        logger: ((String) -> Unit)?,
    ) {
        load.invokeOnCompletion { cause ->
            if (cause != null) return@invokeOnCompletion
            val appliedAtLanding = synchronized(stateLock) { lastAppliedLoad?.generation }
            detachedScope.async {
                nativeLoadMutex.withLock {
                    val desired = synchronized(stateLock) { desiredLoad }
                    when {
                        desired?.generation == generation -> {
                            // Still desired (timeout was reported but nothing superseded it and
                            // no teardown invalidated it): record what actually landed.
                            synchronized(stateLock) {
                                lastAppliedLoad = DesiredLoad(generation, desired.spec)
                            }
                            publishCompiledTunPackages(summary, logger)
                        }
                        desired != null && desired.generation > generation &&
                            (appliedAtLanding == null || appliedAtLanding <= generation) -> {
                            logger?.invoke(
                                "runtime native: late load landed generation=$generation;" +
                                    " newer generation=${desired.generation} will overwrite"
                            )
                        }
                        else -> {
                            logger?.invoke(
                                "runtime native: late load landed generation=$generation" +
                                    " desiredGeneration=${desired?.generation}; correcting"
                            )
                            runCatching {
                                correctStaleLandingLocked(desired, logger, correctiveDepth = 0)
                            }.onFailure {
                                Log.w(
                                    TAG,
                                    "corrective reload after late load failed" +
                                        " generation=$generation",
                                    it,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun markAbandoned(generation: Long) {
        synchronized(stateLock) {
            if (desiredLoad?.generation == generation) {
                desiredLoad = lastAppliedLoad
            }
        }
    }

    private fun markFailed(generation: Long) {
        synchronized(stateLock) {
            if (desiredLoad?.generation == generation &&
                lastAppliedLoad?.generation != generation
            ) {
                desiredLoad = lastAppliedLoad
            }
        }
    }

    /**
     * Loads the active profile into the live core. Every profile — encrypted and non-encrypted
     * alike — goes through the native in-memory compile-and-load path, so no plaintext runtime.yaml
     * is ever written to disk.
     */
    suspend fun compileAndLoad(spec: RuntimeSpec, logger: ((String) -> Unit)?) {
        logger?.invoke(
            "runtime native: compile-and-load begin (ageKey=${spec.ageSecretKey != null})"
        )
        compileAndLoadNative(spec, logger)
        logger?.invoke("runtime native: compile-and-load done")
    }

    /**
     * Deletes any leftover runtime.yaml before loading a profile. runtime.yaml is no longer
     * produced by any code path, but historical builds may have left one on disk; clearing it for
     * every profile keeps the invariant "no runtime.yaml ever exists". A missing file is the normal
     * case and returns silently; only a failed delete of an existing file is treated as an error.
     */
    private fun removeStaleRuntimeYaml(spec: RuntimeSpec, logger: ((String) -> Unit)?) {
        val runtimeFile = File(spec.runtimeConfigPath)
        if (!runtimeFile.exists()) {
            return
        }
        if (!runtimeFile.delete()) {
            error("Stale runtime.yaml cleanup failed")
        }
        logger?.invoke(
            "runtime native: removed stale runtime.yaml output=${runtimeFile.safeLogHash()}"
        )
    }

    /**
     * Authoritative group list straight from the compiled rawConfig. Always goes through the native
     * in-memory compile (`compileAndInspectGroups`) for every profile — encrypted and non-encrypted
     * alike — so no plaintext finalYaml is ever returned to Kotlin and no runtime.yaml is written.
     */
    suspend fun previewTunRouteExcludeAddress(spec: RuntimeSpec): List<String> =
        runPreview("tun route-exclude preview") {
            Clash.compileAndInspectTunRouteExcludeAddress(buildRequest(spec))
        }

    suspend fun applyOverrideToRuntimeFile(spec: RuntimeSpec, logger: ((String) -> Unit)?) {
        // Overrides are applied in-memory during compileAndLoad; no runtime.yaml is written.
        logger?.invoke("runtime override: applied in-memory (no runtime.yaml)")
    }

    suspend fun previewGroups(spec: RuntimeSpec, excludeNotSelectable: Boolean): List<ProxyGroup> =
        runPreview("group preview") {
            Clash.compileAndInspectGroups(
                buildRequest(spec),
                File(spec.profileDir),
                excludeNotSelectable,
            )
        }

    /**
     * Runs a synchronous native preview compile on a detached worker (audit A-04): previews are
     * serialized among themselves, but the caller only waits [PREVIEW_TIMEOUT_MS] so a hung
     * preview cannot hold the caller's locks (e.g. session startup verification) forever. A
     * preview abandoned while queued is skipped when its turn comes; one already inside the
     * native call keeps the preview mutex until it returns, so later previews fail by timeout
     * instead of piling into the native layer.
     */
    private suspend fun <T> runPreview(name: String, block: () -> T): T {
        val abandoned = AtomicBoolean(false)
        val worker =
            detachedScope.async {
                previewMutex.withLock {
                    if (abandoned.get()) {
                        throw CancellationException("$name abandoned while queued")
                    }
                    OverrideFileLock.withCompileReadLock(block)
                }
            }
        try {
            return withTimeout(PREVIEW_TIMEOUT_MS) { worker.await() }
        } catch (e: TimeoutCancellationException) {
            abandoned.set(true)
            throw IllegalStateException(
                "$name timeout (${PREVIEW_TIMEOUT_MS}ms); native preview may still be running",
                e,
            )
        } catch (e: CancellationException) {
            abandoned.set(true)
            throw e
        }
    }

    /**
     * Returns the compiled YAML for non-encrypted profiles (the user-initiated "view compiled
     * config" export). This is the ONLY path that materialises plaintext finalYaml in Kotlin, and
     * it is intentionally retained: it is out of scope for the runtime.yaml elimination because it
     * is an explicit user export, not a runtime/load path. `Clash.compilePreview` returns the YAML
     * in memory and does NOT write `outputPath` to disk. Throws for encrypted profiles since full
     * YAML must not reach the Kotlin heap.
     */
    suspend fun previewCompiledYaml(
        profileUuid: String,
        profileDir: File,
        overrideSpecs: List<OverrideSpec> = resolveOverrideBundle(profileUuid).overrides,
        ageSecretKey: String? = null,
    ): CompileResult {
        require(ageSecretKey == null) {
            "previewCompiledYaml is not supported for encrypted profiles"
        }
        return runPreview("compiled yaml preview") {
            val request =
                CompileRequest(
                    profileUuid = profileUuid,
                    profileDir = profileDir.absolutePath,
                    profilePath = profileDir.resolve("config.yaml").absolutePath,
                    overrides = overrideSpecs,
                    outputPath = profileDir.resolve("runtime.yaml").absolutePath,
                )
            val result = Clash.compilePreview(request)
            check(result.success) { result.error ?: "override preview failed" }
            validateCompiledProviderPaths(result.finalYaml, profileDir)
            result
        }
    }

    private fun buildRequest(spec: RuntimeSpec): CompileRequest {
        val profileDir = File(spec.profileDir)
        return CompileRequest(
            profileUuid = spec.profileUuid,
            profileDir = profileDir.absolutePath,
            profilePath = profileDir.resolve("config.yaml").absolutePath,
            overrides = spec.overrideSpecs,
            outputPath =
                spec.runtimeConfigPath.ifBlank { profileDir.resolve("runtime.yaml").absolutePath },
            ageSecretKey = spec.ageSecretKey,
            runMode = spec.runMode,
            skipRuntimePatches = spec.skipRuntimePatches,
        )
    }

    /**
     * Publishes the compiled `tun.include-package` / `tun.exclude-package` lists for
     * [VpnTunTransport]. A running VPN session does not re-establish the TUN device on profile
     * reload, so a mid-session change only takes effect on the next VPN (re)start — log it so the
     * limitation is diagnosable.
     */
    private fun publishCompiledTunPackages(summary: CompileRawSummary, logger: ((String) -> Unit)?) {
        val changed = CompiledTunPackages.update(summary.tunIncludePackage, summary.tunExcludePackage)
        if (changed) {
            logger?.invoke(
                "runtime native: tun package lists changed include=${summary.tunIncludePackage.size}" +
                    " exclude=${summary.tunExcludePackage.size}; applied at next TUN establish" +
                    " (a running VPN session is not re-established on reload)"
            )
        }
    }

    private fun logRawCompileWarnings(summary: CompileRawSummary, logger: ((String) -> Unit)?) {
        if (logger == null) {
            return
        }
        if (!summary.success) {
            logger("runtime native: warning summary failed=${summary.error.safeNativeDiagnostic()}")
            return
        }
        summary.warnings.forEachIndexed { index, warning ->
            logger("runtime native: warning index=$index detail=${warning.safeNativeDiagnostic()}")
        }
    }

    private fun validateCompiledProviderPaths(finalYaml: String, profileDir: File) {
        val invalidPaths = mutableListOf<String>()
        val runtimeHomeDir = context.runtimeHomeDir
        val expectedRuleBase = profileDir.resolve("providers/rules").canonicalFile
        val expectedProxyBase = profileDir.resolve("providers/proxies").canonicalFile
        pathPattern.findAll(finalYaml).forEach { match ->
            val pathValue = match.groupValues[1].replace('\\', '/').trim()
            if (
                !pathValue.endsWith(".yaml") &&
                    !pathValue.endsWith(".yml") &&
                    !pathValue.endsWith(".mrs")
            ) {
                return@forEach
            }
            val isLegacyPath =
                pathValue.startsWith("./ruleset/") ||
                    pathValue.startsWith("ruleset/") ||
                    pathValue.contains("/clash/")
            val resolvedPath = runtimeHomeDir.resolve(pathValue).canonicalFile
            val inProfileProviders =
                resolvedPath.toPath().startsWith(expectedRuleBase.toPath()) ||
                    resolvedPath.toPath().startsWith(expectedProxyBase.toPath())
            if (isLegacyPath || File(pathValue).isAbsolute || !inProfileProviders) {
                invalidPaths += pathValue
            }
        }
        if (invalidPaths.isNotEmpty()) {
            invalidPaths.forEachIndexed { index, invalidPath ->
                Log.e(
                    TAG,
                    "Compiled provider path invalid index=$index path=${invalidPath.safeLogHash()}",
                )
            }
            error("Compiled provider path escaped profile scope")
        }
        if (pathPattern.containsMatchIn(finalYaml)) {
            Log.i(TAG, "Compiled provider paths validated")
        }
    }

    private fun loadMetadataIndex(
        overridesDir: File,
        metadataFile: File,
        logger: ((String) -> Unit)?,
    ): MetadataIndexPayload {
        if (!metadataFile.exists()) {
            return MetadataIndexPayload()
        }
        // A-28: an existing but unreadable/corrupt metadata index must fail loudly. Falling back
        // to an empty index silently drops the user's whole override chain and starts anyway.
        val metadataRaw =
            runCatching { metadataFile.readText() }
                .getOrElse { error ->
                    logger?.invoke(
                        "override resolve: metadata unreadable file=${metadataFile.safeLogHash()}" +
                            " detail=${error.message.safeNativeDiagnostic()}"
                    )
                    throw IllegalStateException(
                        "Override metadata unreadable; refusing to start without the override chain",
                        error,
                    )
                }
        val metadata =
            runCatching { YamlCodec.decode(MetadataIndexPayload.serializer(), metadataRaw) }
                .getOrElse { error ->
                    logger?.invoke(
                        "override resolve: metadata decode failed file=${metadataFile.safeLogHash()} " +
                            "size=${metadataRaw.length} sha=${metadataRaw.sha256Short()}"
                    )
                    throw IllegalStateException(
                        "Override metadata corrupt (size=${metadataRaw.length}); " +
                            "refusing to start without the override chain",
                        error,
                    )
                }
        val sanitized = sanitizeMetadataIndex(metadata)
        if (sanitized != metadata) {
            // Normalization write-back is best-effort (the sanitized in-memory index is what
            // this resolve uses) but must be atomic: a concurrent resolve/compile must never
            // observe a truncated metadata.yaml (A-17/A-28).
            runCatching {
                overridesDir.mkdirs()
                metadataFile.writeTextAtomically(
                    YamlCodec.encode(MetadataIndexPayload.serializer(), sanitized)
                )
            }.onSuccess {
                logger?.invoke(
                    "override resolve: metadata normalized file=${metadataFile.safeLogHash()}"
                )
            }.onFailure { error ->
                logger?.invoke(
                    "override resolve: metadata normalize write failed" +
                        " file=${metadataFile.safeLogHash()}" +
                        " detail=${error.message.safeNativeDiagnostic()}"
                )
            }
        }
        return sanitized
    }

    private fun sanitizeMetadataIndex(metadata: MetadataIndexPayload): MetadataIndexPayload {
        val sanitizedConfigs = metadata.configs.filterKeys(::isUserOverrideId)
        return metadata.copy(
            configs = sanitizedConfigs,
            profileChains =
                metadata.profileChains.mapValues { (_, binding) ->
                    binding.copy(
                        overrideIds =
                            binding.overrideIds.filter { overrideId ->
                                !isLegacyPresetId(overrideId) &&
                                    (isReservedOverrideId(overrideId) ||
                                        isCustomRoutingOverrideId(overrideId) ||
                                        sanitizedConfigs.containsKey(overrideId))
                            }
                    )
                },
        )
    }

    private fun resolveUserOverrideFile(
        overridesDir: File,
        overrideId: String,
        metadataIndex: MetadataIndexPayload,
    ): File? {
        requireSafePathSegment(overrideId, "overrideId")
        val configsDir = overridesDir.resolve("configs")
        val expectedExtension =
            metadataIndex.configs[overrideId]?.contentType?.toOverrideExtension()
        if (expectedExtension != null) {
            val expectedFile = configsDir.resolve("$overrideId.$expectedExtension")
            requireInsideDir(configsDir, expectedFile, "overrideId")
            if (expectedFile.exists()) {
                return expectedFile
            }
        }

        return userOverrideExtensions.asSequence()
            .map { extension -> configsDir.resolve("$overrideId.$extension") }
            .onEach { requireInsideDir(configsDir, it, "overrideId") }
            .firstOrNull(File::exists)
    }

    private fun resolveRuntimeInternalOverrideFile(overridesDir: File, profileUuid: String): File? {
        requireSafePathSegment(profileUuid, "profileUuid")
        val configsDir = overridesDir.resolve("configs")
        val file =
            configsDir.resolve("${INTERNAL_RUNTIME_PREFIX}-profile-$profileUuid.yaml")
        requireInsideDir(configsDir, file, "profileUuid")
        if (!file.exists()) return null
        val content =
            runCatching { file.readText() }
                .getOrElse {
                    error(
                        "Runtime override file unreadable id=${profileUuid.safeLogHash()} reason=${it.message.safeNativeDiagnostic()}"
                    )
                }
        if (content.isBlank()) {
            runCatching { file.delete() }
            return null
        }
        return file
    }

    /**
     * A-29/C-34: ids from metadata.yaml (which may come from an imported backup) are spliced
     * into file paths; reject anything that is not a safe id per [OverrideMetadata.isSafeId]
     * (the same gate core applies when minting/writing override files — stricter than a plain
     * path-segment check: no leading dot, no `..` substring, bounded length/charset), then
     * verify the canonical result really stays inside the configs directory (symlinks included).
     * Fail-closed: an unsafe id fails spec creation instead of resolving outside configs/.
     */
    private fun requireSafePathSegment(value: String, field: String) {
        require(OverrideMetadata.isSafeId(value)) {
            "Unsafe $field in override metadata: refusing to resolve it as a file path"
        }
    }

    private fun requireInsideDir(dir: File, file: File, field: String) {
        val canonicalDir = dir.canonicalFile
        val canonicalFile = file.canonicalFile
        require(canonicalFile.parentFile == canonicalDir) {
            "Unsafe $field in override metadata: resolved path escapes the overrides directory"
        }
    }

    private fun isInternalRuntimeId(overrideId: String): Boolean =
        overrideId.startsWith(INTERNAL_RUNTIME_PREFIX)

    private fun isLegacyPresetId(overrideId: String): Boolean =
        overrideId.startsWith(LEGACY_PRESET_PREFIX)

    private fun isCustomRoutingOverrideId(overrideId: String): Boolean =
        overrideId == OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID

    private fun isReservedOverrideId(overrideId: String): Boolean =
        isInternalRuntimeId(overrideId) || isLegacyPresetId(overrideId)

    private fun isUserOverrideId(overrideId: String): Boolean =
        !isInternalRuntimeId(overrideId) && !isLegacyPresetId(overrideId)

    private fun describeOverrideFile(file: File, overrideId: String): String {
        // Diagnostic only: a read failure here must not mask the real resolve result.
        val content =
            runCatching { file.takeIf(File::exists)?.readText().orEmpty() }.getOrDefault("")
        return buildString {
            append("override resolve: file id=")
            append(overrideId)
            append(" file=")
            append(file.safeLogHash())
            append(" exists=")
            append(file.exists())
            append(" size=")
            append(content.length)
            append(" sha=")
            append(content.sha256Short())
        }
    }

    suspend fun previewGroupNames(spec: RuntimeSpec, excludeNotSelectable: Boolean): List<String> =
        previewGroups(spec, excludeNotSelectable).map(ProxyGroup::name).filter(String::isNotBlank)

    private fun File.toOverrideSpec(): OverrideSpec {
        val extension =
            extension.lowercase().ifBlank {
                error("Override file missing extension")
            }
        return OverrideSpec(path = absolutePath, ext = extension)
    }

    private fun File.safeLogHash(): String = absolutePath.safeLogHash()

    private fun String.safeLogHash(): String = sha256Short()

    private fun String?.safeNativeDiagnostic(): String {
        val raw = this?.takeIf(String::isNotBlank) ?: return "unknown"
        return "len=${raw.length} sha=${raw.sha256Short()}"
    }

    private fun String.sha256Short(): String {
        if (isBlank()) return "empty"
        val digest = MessageDigest.getInstance("SHA-256").digest(toByteArray())
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    data class ResolvedOverrideBundle(
        val profileUuid: String,
        val userOverrides: List<OverrideSpec>,
        val runtimeInternalOverride: OverrideSpec?,
        val overrides: List<OverrideSpec>,
    )

    @Serializable
    private data class MetadataIndexPayload(
        val configs: Map<String, ConfigMetadataPayload> = emptyMap(),
        val profileChains: Map<String, ProfileChainPayload> = emptyMap(),
    )

    @Serializable private data class ConfigMetadataPayload(val contentType: String = "yaml")

    @Serializable
    private data class ProfileChainPayload(val overrideIds: List<String> = emptyList())

    companion object {
        private const val TAG = "CompiledConfigPipeline"
        private const val NATIVE_LOAD_TIMEOUT_MS = 30_000L

        /** Caller-side bound for queue wait + native compile + load callback (A-04). */
        private const val COMPILE_AND_LOAD_TIMEOUT_MS = 60_000L
        private const val PREVIEW_TIMEOUT_MS = 45_000L
        private const val MAX_CORRECTIVE_RELOADS = 2
        private val pathPattern = Regex("""(?m)path:\s*["']?([^"'\n]+)["']?""")
        private val userOverrideExtensions = listOf("yaml", "yml", "js")
        const val INTERNAL_RUNTIME_PREFIX = "__runtime__"
        const val LEGACY_PRESET_PREFIX = "preset-"

        // Generation state is process-wide, not per-instance: several pipeline instances exist
        // (session runtime, spec factory, local helpers) but they all drive the same native
        // core, so serialization and the desired/applied generations must be shared.
        private val detachedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val nativeLoadMutex = Mutex()
        private val previewMutex = Mutex()
        private val generationCounter = AtomicLong(0)
        private val stateLock = Any()
        private var desiredLoad: DesiredLoad? = null
        private var lastAppliedLoad: DesiredLoad? = null

        /**
         * Declares that no config is desired anymore (session stop/teardown). Any load still in
         * flight becomes stale: when it lands, the core is reset instead of the previously
         * applied spec being reloaded. Session teardown should call this alongside
         * [CompiledTunPackages.clear]; without it, a load abandoned by stop is corrected back
         * to the previously applied spec, which can resurrect the core after teardown.
         */
        fun invalidatePendingLoads() {
            synchronized(stateLock) {
                generationCounter.incrementAndGet()
                desiredLoad = null
                lastAppliedLoad = null
            }
        }
    }

    private data class DesiredLoad(
        val generation: Long,
        val spec: RuntimeSpec,
    )
}

private fun String.toOverrideExtension(): String? =
    when (lowercase()) {
        "yaml",
        "yml" -> "yaml"
        "js",
        "javascript" -> "js"
        else -> null
    }
