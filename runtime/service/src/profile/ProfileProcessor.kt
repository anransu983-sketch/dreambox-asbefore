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

package com.suanran.dreambox.runtime.service.profile

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkerParameters
import androidx.work.WorkManager
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.importedDir
import com.suanran.dreambox.core.model.FetchStatus
import com.suanran.dreambox.core.model.profile.Imported
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.core.util.CloudNotifyStore
import com.suanran.dreambox.core.util.SingBoxConverter
import com.suanran.dreambox.runtime.api.remote.IFetchObserver
import com.suanran.dreambox.runtime.service.StatusProvider
import com.suanran.dreambox.runtime.service.config.ServiceStore
import com.suanran.dreambox.runtime.service.records.ImportedDao
import com.suanran.dreambox.runtime.service.records.ProfileStore
import com.suanran.dreambox.runtime.service.records.SelectionDao
import com.suanran.dreambox.runtime.service.root.RootTunBinding
import com.suanran.dreambox.runtime.service.root.RootTunServiceBridge
import com.suanran.dreambox.runtime.service.session.RuntimeServiceLauncher
import com.suanran.dreambox.runtime.service.util.sendProfileChanged
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** A fetch round exceeded [ProfileProcessor]'s timeout; native work may still be running. */
private class FetchTimeoutException(message: String) : IOException(message)

object ProfileProcessor {
    private val profileLock = Mutex()
    private val processLock = Mutex()

    /**
     * Upper bound for one fetch+validate round. The native fetch is not
     * cancellable from here, but awaiting it must not hold [processLock]
     * (and thereby every other profile update) indefinitely; on timeout the
     * update fails and the late native write lands in this attempt's unique
     * staging directory, which is discarded.
     */
    private const val FETCH_TIMEOUT_MS = 180_000L

    /**
     * Serializes profile record/directory mutations (create/clone/patch/
     * setActive/delete and the commit phase of update) against each other.
     * ProfileManager routes its mutations through here so e.g. a clone can
     * never copy a half-swapped directory.
     */
    internal suspend fun <T> withProfileLock(block: suspend () -> T): T =
        profileLock.withLock { block() }

    private data class SubscriptionInfo(
        val upload: Long? = null,
        val download: Long? = null,
        val total: Long? = null,
        val expire: Long? = null,
        val title: String? = null,
        val filename: String? = null,
        val updateInterval: Long? = null,
    )

    private data class UpdateSnapshot(
        val imported: Imported,
    )

    private fun FetchStatus.toSubscriptionInfo(): SubscriptionInfo? {
        if (action != FetchStatus.Action.SubscriptionInfo) return null
        return SubscriptionInfo(
            upload = subUpload,
            download = subDownload,
            total = subTotal,
            expire = subExpire,
            title = subTitle,
            filename = subFilename,
            updateInterval = subUpdateInterval,
        )
    }

    /**
     * Normalizes a header expire value to epoch millis, or returns null to
     * keep the stored value (audit 04 A-09). Native sends millis, but a
     * seconds-magnitude value is converted rather than stored raw, and
     * absurd magnitudes (a millisecond value already multiplied by 1000, or
     * overflow garbage) are rejected instead of showing an expiry tens of
     * thousands of years out. Zero/negative means "no usable expiry in this
     * header", never a reason to erase a known expiry.
     */
    private fun sanitizeExpireMillis(raw: Long?): Long? {
        if (raw == null || raw <= 0) return null
        val millis = if (raw < 100_000_000_000L) raw * 1000 else raw
        // 2100-01-01 in millis; beyond that the value is unit garbage.
        return millis.takeIf { it in 1..4_102_444_800_000L }
    }

    private fun resolveSubscriptionName(
        snapshotName: String,
        snapshotSource: String,
        subInfo: SubscriptionInfo?,
    ): String {
        if (!ProfileNameUtils.isAutoGeneratedProfileName(snapshotName)) return snapshotName

        val headerTitle =
            subInfo?.title?.takeIf { it.isNotBlank() }?.trim()?.take(64)
        // The filename may be the subscription token itself; never surface a
        // token-shaped name (see ProfileNameUtils.sanitizeDisplayNameCandidate).
        val filename =
            ProfileNameUtils.sanitizeDisplayNameCandidate(
                subInfo?.filename?.substringBeforeLast("."),
            )
        val sourceName = ProfileNameUtils.extractSourceBaseName(snapshotSource)

        if (headerTitle != null) return headerTitle
        if (filename != null) return filename
        if (sourceName != null) return sourceName
        return snapshotName
    }

    /**
     * UUIDs with an update currently running (audit 04 A-04, data-layer
     * half): a duplicate update for the same profile fails fast instead of
     * queueing behind [processLock] and re-downloading everything a second
     * time. Different profiles still serialize on [processLock].
     */
    private val updatingUuids = mutableSetOf<UUID>()

    suspend fun update(context: Context, uuid: UUID, callback: IFetchObserver?) {
        synchronized(updatingUuids) {
            if (!updatingUuids.add(uuid)) {
                throw IllegalStateException("profile $uuid is already updating")
            }
        }
        try {
            updateInternal(context, uuid, callback)
        } finally {
            synchronized(updatingUuids) { updatingUuids.remove(uuid) }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun updateInternal(context: Context, uuid: UUID, callback: IFetchObserver?) {
        withContext(Dispatchers.IO + NonCancellable) {
            processLock.withLock {
                val targetDir = context.importedDir.resolve(uuid.toString())
                val backupDir = context.importedDir.resolve("${uuid}.bak")
                // Unique per attempt: a timed-out native fetch may still write
                // into its staging dir after we have given up on it, and that
                // late write must not land in the next update's staging.
                val stagingRoot = context.noBackupFilesDir.resolve("profile-staging")
                val stagingDir = stagingRoot.resolve("${uuid}-${UUID.randomUUID()}")
                val snapshot = profileLock.withLock {
                    val imported =
                        ImportedDao.queryByUUID(uuid)
                            ?: throw IllegalArgumentException("profile $uuid not found")

                    // Crash recovery for an interrupted swap: a leftover .bak
                    // with no target is the last committed config; with a
                    // target present the swap had already landed and the .bak
                    // is stale (App startup does the same sweep).
                    if (backupDir.exists()) {
                        if (!targetDir.exists()) {
                            moveDirectory(backupDir, targetDir)
                        } else {
                            backupDir.deleteRecursively()
                        }
                    }
                    // Discard staging dirs orphaned by timed-out fetches.
                    stagingRoot.listFiles()
                        ?.filter { it.name.startsWith("$uuid-") }
                        ?.forEach { it.deleteRecursively() }
                    stagingDir.mkdirs()

                    if (targetDir.exists()) {
                        targetDir.copyRecursively(stagingDir, overwrite = true)
                    }

                    UpdateSnapshot(imported = imported)
                }

                var cb = callback
                var subInfo: SubscriptionInfo? = null
                var ageKeySet = false
                var backupCreated = false
                var committed = false

                try {
                    Clash.setAgeSecretKey(snapshot.imported.ageSecretKey)
                    ageKeySet = true

                    // Local file profiles: the caller has already written the
                    // new file to imported/<uuid>/config.yaml (targetDir)
                    // before invoking update (ProfileImportFiles.copyProfileImport
                    // / writeProfileYaml via onBeforeUpdate), and the snapshot
                    // above copied targetDir into staging, so the new file is
                    // what gets validated here. Skip fetch (force=false) and
                    // let native code validate the existing config.yaml.
                    // Audit 04 A-07: this must not key on a content:// source.
                    // Manual-node / node-subscription / file imports and
                    // clones are File profiles with an empty (or legacy URL)
                    // source; forcing a fetch on them failed with
                    // "unsupported scheme" after the config was already
                    // written, reporting failure for a profile that exists.
                    // Only a File profile with no staged config and a real
                    // content:// source still goes through native fetch.
                    val stagedConfigExists = stagingDir.resolve("config.yaml").isFile
                    val isLocalFile =
                        snapshot.imported.type == Profile.Type.File &&
                            (stagedConfigExists ||
                                !snapshot.imported.source.startsWith("content://"))
                    if (isLocalFile && !stagedConfigExists) {
                        throw IOException(
                            "local profile ${snapshot.imported.uuid} has no config file to validate",
                        )
                    }

                    suspend fun doFetch(force: Boolean) {
                        val completed =
                            withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                                Clash.fetchAndValid(stagingDir, snapshot.imported.source, force) {
                                        val fetchedSubInfo = it.toSubscriptionInfo()
                                        if (fetchedSubInfo != null) {
                                            subInfo = fetchedSubInfo
                                            return@fetchAndValid
                                        }

                                        try {
                                            cb?.updateStatus(it)
                                        } catch (error: Exception) {
                                            // fault barrier: the observer may live across a binder; reporting
                                            // failures must not abort the profile fetch itself.
                                            cb = null
                                            Timber.w(error, "Report fetch status: %s", error.message)
                                        }
                                    }
                                    .await()
                                true
                            }
                        if (completed == null) {
                            throw FetchTimeoutException(
                                "profile fetch timed out after ${FETCH_TIMEOUT_MS / 1000}s",
                            )
                        }
                    }

                    try {
                        doFetch(!isLocalFile)
                    } catch (fetchError: Exception) {
                        // DreamBox: 订阅/文件返回的可能是 sing-box JSON（含 outbounds），mihomo 原生无法解析。
                        // 尝试原地转换为 Mihomo proxies YAML 后再校验一次；转换失败则抛出原始错误。
                        // A timeout is not a parse failure: the staged file may be
                        // half-written by the still-running native fetch, so do
                        // not try to convert it.
                        if (fetchError !is FetchTimeoutException && tryConvertSingBox(stagingDir)) {
                            Timber.i("SingBoxConverter: retrying validation after conversion")
                            doFetch(false)
                        } else {
                            throw fetchError
                        }
                    }

                    profileLock.withLock {
                        // Merge against the current record instead of overwriting
                        // it with the start-of-update snapshot: name/source/
                        // interval/age edits made while the fetch was running
                        // must survive the commit.
                        val current = ImportedDao.queryByUUID(snapshot.imported.uuid)
                        if (current == null) {
                            // Deleted while the fetch was running: report the
                            // failure instead of silently "succeeding" with
                            // nothing committed (audit 04 A-04).
                            throw IllegalStateException(
                                "profile was deleted during update",
                            )
                        }
                        if (current != null) {
                            if (current.source != snapshot.imported.source ||
                                current.type != snapshot.imported.type ||
                                current.ageSecretKey != snapshot.imported.ageSecretKey
                            ) {
                                // The fetched config belongs to the old source;
                                // committing it under the new one would pair the
                                // new subscription with stale content and push
                                // the auto-update anchor out. Abort and let the
                                // user/auto-update retry against the new source.
                                throw IllegalStateException(
                                    "profile source changed during update, retry the update",
                                )
                            }
                            val userRenamed = current.name != snapshot.imported.name
                            val userChangedInterval =
                                current.interval != snapshot.imported.interval
                            val finalName =
                                when {
                                    userRenamed -> current.name
                                    current.type == Profile.Type.Url ->
                                        resolveSubscriptionName(
                                            current.name,
                                            current.source,
                                            subInfo,
                                        )
                                    else -> current.name
                                }
                            val headerInterval =
                                subInfo?.updateInterval
                                    ?.takeIf { it > 0 }
                                    ?.let { AutoUpdate.clampInterval(it) }
                            // Audit 04 A-01 residual: a hand-set interval wins
                            // over the header on every update, not just when it
                            // changed during this fetch. See
                            // ProfileStore.isIntervalUserSet for the marker
                            // and stock-value inference.
                            val intervalUserSet =
                                userChangedInterval ||
                                    ProfileStore.isIntervalUserSet(
                                        current.uuid,
                                        current.interval,
                                    )
                            val updated =
                                current.copy(
                                    name = finalName,
                                    interval =
                                        if (intervalUserSet) {
                                            current.interval
                                        } else {
                                            headerInterval ?: current.interval
                                        },
                                    // Audit 04 A-08/A-09 defense in depth (the
                                    // native parser also strict-parses now):
                                    // malformed header values must never
                                    // overwrite stored good data.
                                    upload = subInfo?.upload?.takeIf { it >= 0 }
                                        ?: current.upload,
                                    download = subInfo?.download?.takeIf { it >= 0 }
                                        ?: current.download,
                                    total = subInfo?.total?.takeIf { it >= 0 }
                                        ?: current.total,
                                    expire = sanitizeExpireMillis(subInfo?.expire)
                                        ?: current.expire,
                                    updatedAt = System.currentTimeMillis(),
                                )

                            // Atomic swap: old dir -> .bak, staging -> target,
                            // then persist metadata, and only then drop the
                            // backup. A crash before the DAO write leaves the
                            // .bak for recovery; a crash after it leaves new
                            // config + new metadata with a stale .bak that the
                            // next update/startup sweep removes.
                            backupDir.deleteRecursively()
                            if (targetDir.exists()) {
                                moveDirectory(targetDir, backupDir)
                                backupCreated = true
                            }
                            moveDirectory(stagingDir, targetDir)
                            ImportedDao.update(updated)
                            committed = true
                            backupDir.deleteRecursively()
                            AutoUpdate.reschedule(context)
                            context.sendProfileChanged(snapshot.imported.uuid)
                        }
                    }
                } catch (error: Exception) {
                    // fault barrier: core fetch runs through the JNI bridge; roll back the staged update atomically, then rethrow (with a friendlier message for age errors).
                    if (!committed) {
                        profileLock.withLock {
                            // Audit 04 A-06: a failed first import keeps the
                            // record (URL/name/interval the user just typed)
                            // so it can be retried from the list, matching
                            // ProfileCrudUseCase's stated intent. The staged
                            // download is discarded in finally; targetDir is
                            // only touched by the swap below. Callers that
                            // convert a failed URL import into a node
                            // subscription delete the leftover record
                            // themselves.
                            if (backupCreated && backupDir.exists()) {
                                // The swap started but the commit did not finish:
                                // restore the previous config over whatever
                                // landed in targetDir.
                                targetDir.deleteRecursively()
                                moveDirectory(backupDir, targetDir)
                            }
                        }
                    }
                    // 为Age解密失败提供更加用户友好型的错误消息
                    val errorMessage = error.message ?: ""
                    if (
                        errorMessage.contains("no identities specified") ||
                            errorMessage.contains("decrypt config error")
                    ) {
                        throw IllegalArgumentException(
                            "This config is encrypted with age. Please provide the age secret key when importing the config.",
                            error,
                        )
                    } else {
                        throw error
                    }
                } finally {
                    if (ageKeySet) {
                        // The age key is core-global state: never leave this
                        // profile's key installed for a later load of another
                        // profile. (A concurrent runtime load during the fetch
                        // can still observe it; isolating that needs a core
                        // API change.)
                        runCatching { Clash.setAgeSecretKey("") }
                            .onFailure { Timber.w(it, "failed to clear age secret key") }
                    }
                    stagingDir.deleteRecursively()
                }
            }
        }
    }

    /**
     * Moves [source] to [target]. Falls back to copy+delete when [File.renameTo]
     * silently fails (e.g. across filesystem mounts on some Android devices);
     * the copy goes to a temporary sibling first and is renamed into place, so
     * a failed copy leaves both [source] and any existing [target] untouched
     * and no half-copied directory behind.
     */
    private fun moveDirectory(source: File, target: File) {
        if (source.renameTo(target)) return
        val parent = target.parentFile ?: throw IOException("no parent for $target")
        val temp = parent.resolve("${target.name}.tmp-${UUID.randomUUID()}")
        try {
            if (!source.copyRecursively(temp, overwrite = false)) {
                throw IOException("failed to copy $source to $temp")
            }
            target.deleteRecursively()
            if (!temp.renameTo(target)) {
                // Last resort (temp and target are siblings, so this should
                // not happen): copy into place, then verify.
                if (!temp.copyRecursively(target, overwrite = true) || !target.exists()) {
                    target.deleteRecursively()
                    throw IOException("failed to move $source to $target")
                }
                temp.deleteRecursively()
            }
            source.deleteRecursively()
        } catch (error: Exception) {
            temp.deleteRecursively()
            throw error
        }
    }

    suspend fun delete(context: Context, uuid: UUID) {
        // D-34: deleting the active profile must stop the runtime/session
        // running it first; otherwise the core keeps serving the deleted
        // config and the next reload fails against a missing directory and
        // tears the session down. Stop before taking profileLock so session
        // teardown never waits on (or deadlocks against) the profile lock.
        // A failed root stop aborts the delete: removing the config under a
        // still-running root session is exactly the orphan this prevents.
        if (ServiceStore().activeProfile == uuid) {
            stopRuntimeForDeletedActiveProfile(context)
        }
        withContext(Dispatchers.IO + NonCancellable) {
            profileLock.withLock {
                ImportedDao.remove(uuid)
                SelectionDao.clear(uuid)
                ProfileStore.setIntervalUserSet(uuid, false)

                val imported = context.importedDir.resolve(uuid.toString())
                imported.deleteRecursively()
                context.importedDir.resolve("${uuid}.bak").deleteRecursively()

                // Never leave the deleted profile as the active one: the next
                // reload would try to load a directory that no longer exists.
                // The running session was already stopped above (D-34); this
                // also covers a profile that became active after that check.
                val store = ServiceStore()
                if (store.activeProfile == uuid) {
                    store.activeProfile = null
                    StatusProvider.currentProfile = null
                }

                context.sendProfileChanged(uuid)
            }
        }
    }

    /**
     * Stops whichever session (local VpnService and/or root Tun/eBPF) is
     * running the profile about to be deleted. Each side is gated on its
     * persisted phase (plus a live root binder) so deleting while stopped
     * never prompts for root or touches a service that is not running.
     */
    private suspend fun stopRuntimeForDeletedActiveProfile(context: Context) {
        if (StatusProvider.isRuntimeActive(RunMode.VpnService)) {
            Timber.i("Deleting active profile: stopping local VpnService session first")
            RuntimeServiceLauncher.stop(context, RunMode.VpnService)
        }
        val rootActive = StatusProvider.isRuntimeActive(RunMode.Tun) ||
            StatusProvider.isRuntimeActive(RunMode.Ebpf) ||
            RootTunBinding.shared.currentBinder != null
        if (rootActive) {
            Timber.i("Deleting active profile: stopping root session first")
            val result = RootTunServiceBridge.stop(context)
            check(result.success) {
                "Refusing to delete the active profile while the root session " +
                    "could not be stopped: ${result.error ?: "unknown error"}"
            }
        }
    }

    suspend fun active(context: Context, uuid: UUID) {
        withContext(Dispatchers.IO + NonCancellable) {
            profileLock.withLock {
                val imported =
                    ImportedDao.queryByUUID(uuid)
                        ?: throw IllegalArgumentException("profile $uuid is not available")
                val store = ServiceStore()
                store.activeProfile = uuid
                StatusProvider.currentProfile =
                    ProfileNameUtils.resolveDisplayName(imported.name, imported.source)
                context.sendProfileChanged(uuid)
            }
        }
    }

    /**
     * 基于 WorkManager 的订阅自动更新：全部订阅共用单个周期任务（周期 = 各订阅 interval 的最小值），每次运行按锚点批量更新到期订阅，任务数不随订阅数增长。
     */
    object AutoUpdate {
        const val MIN_INTERVAL_SECONDS = 30 * 60L
        const val MAX_INTERVAL_SECONDS = 365L * 24 * 60 * 60

        /** 合批前瞻窗口：到期时间落在窗口内的订阅并入本批（最多提前一个窗口执行）。 */
        const val BATCH_WINDOW_SECONDS = 15 * 60L
        private const val TAG = "ProfileAutoUpdate"
        private const val WORK_NAME = "profile_auto_update_all"
        private const val WORK_TAG = "profile_update_all"
        private const val LEGACY_WORK_TAG = "profile_update"

        /**
         * Clamps a positive auto-update interval into the supported range.
         * Values below [MIN_INTERVAL_SECONDS] used to be silently filtered
         * out of scheduling (auto-update just never ran); the cap keeps
         * `anchor + interval * 1000` far from overflow. Non-positive values
         * mean "disabled" and pass through as 0.
         */
        fun clampInterval(intervalSeconds: Long): Long =
            if (intervalSeconds <= 0) {
                0L
            } else {
                intervalSeconds.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)
            }

        /** 在应用启动时同步调度。 */
        fun scheduleAll(context: Context) {
            WorkManager.getInstance(context).cancelAllWorkByTag(LEGACY_WORK_TAG)
            reschedule(context)
        }

        /**
         * (Re)schedules the single periodic auto-update work. The first run
         * is aligned to the earliest profile due time (anchor + interval)
         * instead of "now + period", so rescheduling after every profile
         * update/edit cannot keep pushing a long-interval subscription's
         * next run further into the future.
         */
        fun reschedule(context: Context) {
            val profiles = ImportedDao.queryAll().filter { it.type == Profile.Type.Url && it.interval >= MIN_INTERVAL_SECONDS }
            val workManager = WorkManager.getInstance(context)
            if (profiles.isEmpty()) {
                workManager.cancelUniqueWork(WORK_NAME)
                Timber.tag(TAG).i("Cancelled auto-update (no eligible profiles)")
                return
            }
            val periodSeconds = profiles.minOf { it.interval }
            val nowMs = System.currentTimeMillis()
            val nextDueMs =
                profiles.minOf { maxOf(it.updatedAt, it.createdAt) + it.interval * 1000 }
            // Overdue profiles run after a short floor instead of immediately,
            // so a persistently failing update cannot hot-loop through
            // reschedule-on-commit; the worker's own backoff covers retries.
            val initialDelaySeconds =
                ((nextDueMs - nowMs) / 1000)
                    .coerceIn(BATCH_WINDOW_SECONDS, periodSeconds)
            val request = PeriodicWorkRequestBuilder<ProfileAutoUpdateWorker>(
                    repeatInterval = periodSeconds,
                    repeatIntervalTimeUnit = TimeUnit.SECONDS,
                )
                .setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(WORK_TAG)
                .build()
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request,
            )
            Timber.tag(TAG).i(
                "Scheduled auto-update for ${profiles.size} profiles every " +
                    "${periodSeconds}s, first run in ${initialDelaySeconds}s",
            )
        }
    }
}

/**
 * DreamBox: best-effort sing-box JSON -> Mihomo conversion.
 *
 * When a subscription (or imported file) returns sing-box JSON instead of a
 * Mihomo/Clash YAML, the native fetchAndValid validation fails. This rewrites
 * [stagingDir]/config.yaml in place with the converted `proxies:` YAML and
 * returns true so the caller can retry validation. Never throws.
 */
private fun tryConvertSingBox(stagingDir: File): Boolean =
    runCatching {
        val configFile = stagingDir.resolve("config.yaml")
        if (!configFile.isFile) return false
        // Refuse to slurp an unbounded file into memory (and into the JSON
        // parser twice); a real sing-box config is far below this cap.
        if (configFile.length() > MAX_SINGBOX_CONFIG_BYTES) {
            Timber.w(
                "SingBoxConverter: config too large to convert (%d bytes > %d)",
                configFile.length(),
                MAX_SINGBOX_CONFIG_BYTES,
            )
            return false
        }
        val text = configFile.readText()
        if (!SingBoxConverter.isSingBoxConfig(text)) return false
        val result = SingBoxConverter.convert(text) ?: return false
        if (result.converted <= 0) return false
        if (result.skipped > result.converted) {
            // Most nodes did not survive conversion: silently committing the
            // remainder would drop the bulk of the subscription. Fail the
            // update with the original error instead.
            Timber.w(
                "SingBoxConverter: refusing lossy conversion (%d converted, %d skipped)",
                result.converted,
                result.skipped,
            )
            result.warnings.take(10).forEach { Timber.w("SingBoxConverter: %s", it) }
            return false
        }
        configFile.writeText(result.yaml)
        Timber.i(
            "SingBoxConverter: converted %d proxies (%d skipped) for profile update",
            result.converted,
            result.skipped,
        )
        if (result.warnings.isNotEmpty()) {
            Timber.w(
                "SingBoxConverter: %d conversion warnings (rules/groups/fields may be dropped)",
                result.warnings.size,
            )
            result.warnings.take(10).forEach { Timber.w("SingBoxConverter: %s", it) }
        }
        true
    }.getOrElse {
        Timber.w(it, "SingBoxConverter: conversion failed")
        false
    }

private const val MAX_SINGBOX_CONFIG_BYTES = 16L * 1024 * 1024

/**
 * 周期性批量更新到期订阅。由 [ProfileProcessor.AutoUpdate] 以单任务统一调度，每次运行更新所有距上次更新已达自身 `interval` 的 URL 订阅。
 */
class ProfileAutoUpdateWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val nowMs = System.currentTimeMillis()
        val windowMs = ProfileProcessor.AutoUpdate.BATCH_WINDOW_SECONDS * 1000
        val batch = ImportedDao.queryAll()
            .filter { it.type == Profile.Type.Url && it.interval >= ProfileProcessor.AutoUpdate.MIN_INTERVAL_SECONDS }
            .map { it to anchorOf(it) + it.interval * 1000 }
            .filter { (_, dueAt) -> dueAt <= nowMs + windowMs }
            .sortedBy { (_, dueAt) -> dueAt }
            .map { (imported, _) -> imported }
        if (batch.isEmpty()) return Result.success()
        // 激活订阅的更新会触发配置重载（瞬断），置队尾让其余下载先完成。
        val activeUuid = ServiceStore().activeProfile
        val (others, active) = batch.partition { it.uuid != activeUuid }
        val queue = others + active
        Timber.tag(TAG).i("Auto-update batch: ${queue.size} due, activeLast=${active.isNotEmpty()}")
        var failures = 0
        for (imported in queue) {
            try {
                Timber.tag(TAG).i("Auto-updating profile: ${imported.name} (${imported.uuid})")
                ProfileProcessor.update(applicationContext, imported.uuid, null)
                Timber.tag(TAG).i("Auto-update complete: ${imported.name}")
                // Audit 04 A-17: expiry warnings used to hang only on the
                // manual-update path in ProfilesRepository, so auto-update
                // users never got one. Push here too, deduped per
                // (profile, expire, days-left) so repeated worker runs do
                // not spam. Manual-path dedupe still needs the repository
                // side to consult the same record.
                runCatching { checkExpiryAndPush(imported.uuid) }
                    .onFailure {
                        if (it is CancellationException) throw it
                        Timber.tag(TAG).w(it, "Expiry push failed for ${imported.uuid}")
                    }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                failures++
                Timber.tag(TAG).w(error, "Auto-update failed for profile ${imported.uuid}")
            }
        }
        if (failures == 0) return Result.success()
        // Retry with the request's exponential backoff, but give up after a
        // few attempts: the failed profiles stay due and the next periodic
        // run picks them up again, instead of retrying the whole batch
        // (including re-fetching profiles that just succeeded but were
        // edited back to due) forever.
        return if (runAttemptCount < MAX_RETRY_ATTEMPTS) {
            Timber.tag(TAG).w(
                "Auto-update: %d failures, retry attempt %d",
                failures,
                runAttemptCount + 1,
            )
            Result.retry()
        } else {
            Timber.tag(TAG).w(
                "Auto-update: %d failures after %d attempts, waiting for next period",
                failures,
                runAttemptCount + 1,
            )
            Result.success()
        }
    }
    // 历史数据 updatedAt=0 时以创建时间兜底，避免刚导入的订阅立即触发一次冗余更新。
    private fun anchorOf(imported: Imported): Long = maxOf(imported.updatedAt, imported.createdAt)

    private suspend fun checkExpiryAndPush(uuid: UUID) {
        val profile = ImportedDao.queryByUUID(uuid) ?: return
        val raw = profile.expire
        if (raw <= 0L) return
        // Stored expire is epoch millis; tolerate a seconds-magnitude
        // legacy value the same way ProfilesRepository does.
        val expireMs = if (raw < 1_000_000_000_000L) raw * 1000L else raw
        val remainingMs = expireMs - System.currentTimeMillis()
        val dayMs = 86_400_000L
        val (signature, message) = when {
            remainingMs > 3L * dayMs -> return
            remainingMs > 0L -> {
                // Ceil, matching the list/repository day count (A-14).
                val daysLeft = (remainingMs + dayMs - 1L) / dayMs
                "$expireMs:$daysLeft" to "${profile.name} 还剩 $daysLeft 天"
            }
            remainingMs >= -dayMs -> "$expireMs:expired" to "${profile.name} 已过期"
            else -> return
        }
        if (ProfileStore.wasExpiryPushed(uuid, signature, 20L * 60 * 60 * 1000)) {
            return
        }
        // send() returns null only when actually delivered; recording the
        // dedupe signature for an undelivered push (notifications off /
        // unconfigured) would suppress the warning after the user enables
        // them.
        val sendError = CloudNotifyStore.send(
            applicationContext,
            CloudNotifyStore.Kind.SUBSCRIPTION,
            "订阅将到期",
            message,
        )
        if (sendError == null) {
            ProfileStore.recordExpiryPushed(uuid, signature)
        }
    }
    companion object {
        private const val TAG = "ProfileAutoUpdate"
        private const val MAX_RETRY_ATTEMPTS = 3
    }
}
