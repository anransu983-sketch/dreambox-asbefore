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
 * Copyright (c) YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.core.util

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * One app-to-node isolation binding: traffic from [packageName] is pinned to the outbound node
 * named [nodeName] and fails closed (no fallback to another node or DIRECT) when that node is
 * unreachable or absent from the active profile. See AppBindingOverride in the runtime service
 * for how the pin is compiled into PROCESS-NAME rules.
 *
 * Bindings are global, not per-profile, on purpose: the point of the feature is that the bound
 * app only ever leaves through its designated node. If the user switches to a profile that does
 * not contain [nodeName], the binding compiles to REJECT instead of silently following the new
 * profile's routing.
 */
data class AppBinding(
    val packageName: String,
    val appLabel: String,
    val nodeName: String,
    val enabled: Boolean = true,
    /** 该包被绑定的 Android 用户（主用户/工作资料等）；为空表示只认当前用户。 */
    val userIds: List<Int> = emptyList(),
    /**
     * Environment baseline captured when the binding was created: the bound node's endpoint
     * fingerprint (`host|port|type`, host/type lowercased), the IP that host resolved to, and
     * that IP's ASN. Any later drift in these is an environment change and trips the guard.
     * Empty fields mean "not captured" and disable the corresponding check.
     */
    val baselineEndpoint: String = "",
    val baselineIp: String = "",
    val baselineAsn: String = "",
    /** 真实出口基线（经绑定节点探针测得）；为空时由监视器首次成功探针时采纳。 */
    val baselineExitIp: String = "",
    val baselineExitAsn: String = "",
    /** True once the environment drifted from the baseline; the binding compiles to REJECT until the user confirms the new environment. */
    val guardTripped: Boolean = false,
    val observedIp: String = "",
    val observedAsn: String = "",
)

/**
 * Global store for [AppBinding]s, kept as `app-bindings.json` in the app files directory so both
 * the UI process (proxy page) and the runtime service process (config compilation) read the same
 * file, mirroring how [NodeVisibilityStore] shares state through the profile directory.
 */
object AppBindingStore {
    const val FILE_NAME = "app-bindings.json"

    /** 损坏原文件的备份名：损坏时先把原内容原样留底，绝不直接覆盖。 */
    const val CORRUPT_BACKUP_FILE_NAME = "app-bindings.json.corrupt.bak"

    private const val LOCK_FILE_NAME = "$FILE_NAME.lock"

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")

    @Serializable
    private data class Payload(
        val bindings: List<Entry> = emptyList(),
        /** 触发时强停绑定应用（需 Shizuku）：环境变化或守护期间直接强停，而不只是断网。 */
        val forceStopOnTrip: Boolean = false,
        /** 触发时冻结绑定应用（需 root/Shizuku）：冻结进程并压待机，恢复时解冻。 */
        val freezeOnTrip: Boolean = false,
        /** 已下常驻内核规则（只放行 TUN 出口）的 UID 列表；解绑/停用时据此撤掉对应规则。 */
        val residentUids: List<Int> = emptyList(),
    )

    @Serializable
    private data class Entry(
        val packageName: String = "",
        val appLabel: String = "",
        val nodeName: String = "",
        val enabled: Boolean = true,
        val userIds: List<Int> = emptyList(),
        val baselineEndpoint: String = "",
        val baselineIp: String = "",
        val baselineAsn: String = "",
        val baselineExitIp: String = "",
        val baselineExitAsn: String = "",
        val guardTripped: Boolean = false,
        val observedIp: String = "",
        val observedAsn: String = "",
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** 进程内锁；跨进程靠 [withStoreLock] 的文件锁（UI 与 runtime 两进程同写）。 */
    private val processLock = Any()

    fun isValidPackageName(packageName: String): Boolean =
        PACKAGE_NAME_REGEX.matches(packageName.trim())

    /**
     * 读取结果必须区分「文件不存在（真空）」与「文件在但读不出/解析不了（损坏）」：
     * C-01 旧实现两者都返回 null→空绑定，隔离 fail-open，且下一次保存把空表写实、
     * 绑定永久丢失。损坏时进入安全状态：原文件留底备份、拒绝一切覆盖写，
     * 调用方经 [hasCorruptPayload] 可见并应下兜底/提示，而不是当作无绑定放行。
     *
     * C-14：所有读-改-写都在 [withStoreLock] 内单次读取完成。旧 save 把
     * readPayload 调三次拼字段且无锁，期间并发 saveForceStopOnTrip 等会被
     * 覆盖回滚；固定 tmp 名跨进程同写还会互相覆盖/rename 抢跑。
     */
    private sealed interface ReadResult {
        data object Missing : ReadResult
        data class Ok(val payload: Payload) : ReadResult
        data class Corrupt(val error: Throwable) : ReadResult
    }

    /** 调用方必须已持有 [withStoreLock]。 */
    private fun readResultLocked(filesDir: File): ReadResult {
        val file = filesDir.resolve(FILE_NAME)
        if (!file.isFile) return ReadResult.Missing
        return runCatching {
                ReadResult.Ok(json.decodeFromString(Payload.serializer(), file.readText()))
            }
            .getOrElse { error ->
                Timber.e(error, "AppBindingStore: $FILE_NAME unreadable/corrupt, fail-closed")
                backupCorruptFileLocked(filesDir)
                ReadResult.Corrupt(error)
            }
    }

    /** 绑定文件是否存在但已损坏（读不出/解析失败）。true 时 load() 的空表不可信。 */
    fun hasCorruptPayload(filesDir: File): Boolean =
        withStoreLock(filesDir, createDir = false) {
            readResultLocked(filesDir) is ReadResult.Corrupt
        }

    /** 把损坏原文件原样备份一份（内容未变不重复写）；备份失败只记日志，不动原文件。 */
    private fun backupCorruptFileLocked(filesDir: File) {
        runCatching {
            val source = filesDir.resolve(FILE_NAME)
            if (!source.isFile) return
            val backup = filesDir.resolve(CORRUPT_BACKUP_FILE_NAME)
            val bytes = source.readBytes()
            if (backup.isFile && backup.readBytes().contentEquals(bytes)) return
            if (writeAtomicallyLocked(filesDir, CORRUPT_BACKUP_FILE_NAME, bytes)) {
                Timber.e("AppBindingStore: corrupt payload backed up to ${backup.name}")
            }
        }.onFailure { error ->
            Timber.e(error, "AppBindingStore: failed to back up corrupt payload")
        }
    }

    /**
     * 用户确认放弃损坏文件后的恢复入口（供 UI 在提示后调用）：先备份再删除原文件，
     * 此后 store 回到真空状态可正常写入。文件未损坏时不做任何事并返回 false。
     */
    fun discardCorruptPayload(filesDir: File): Boolean =
        withStoreLock(filesDir, createDir = false) {
            if (readResultLocked(filesDir) !is ReadResult.Corrupt) {
                return@withStoreLock false
            }
            backupCorruptFileLocked(filesDir)
            val deleted =
                runCatching { filesDir.resolve(FILE_NAME).delete() }.getOrDefault(false)
            if (deleted) Timber.w("AppBindingStore: corrupt payload discarded after backup")
            deleted
        }

    /**
     * 锁内读-改-写：单次读取当前 Payload 后变换再原子写回。原文件损坏时
     * 拒绝写入返回 false，绝不把空/半截 Payload 写实覆盖损坏原文件。
     */
    private fun updatePayload(filesDir: File, transform: (Payload) -> Payload): Boolean =
        withStoreLock(filesDir, createDir = true) {
            val current =
                when (val result = readResultLocked(filesDir)) {
                    is ReadResult.Ok -> result.payload
                    ReadResult.Missing -> Payload()
                    is ReadResult.Corrupt -> {
                        Timber.e(
                            "AppBindingStore: refusing to overwrite corrupt $FILE_NAME",
                        )
                        return@withStoreLock false
                    }
                }
            writeAtomicallyLocked(
                filesDir,
                FILE_NAME,
                json.encodeToString(Payload.serializer(), transform(current))
                    .toByteArray(Charsets.UTF_8),
            )
        }

    fun loadForceStopOnTrip(filesDir: File): Boolean =
        withStoreLock(filesDir, createDir = false) {
            (readResultLocked(filesDir) as? ReadResult.Ok)?.payload?.forceStopOnTrip
                ?: false
        }

    fun saveForceStopOnTrip(filesDir: File, enabled: Boolean): Boolean =
        updatePayload(filesDir) { it.copy(forceStopOnTrip = enabled) }

    fun loadFreezeOnTrip(filesDir: File): Boolean =
        withStoreLock(filesDir, createDir = false) {
            (readResultLocked(filesDir) as? ReadResult.Ok)?.payload?.freezeOnTrip
                ?: false
        }

    fun saveFreezeOnTrip(filesDir: File, enabled: Boolean): Boolean =
        updatePayload(filesDir) { it.copy(freezeOnTrip = enabled) }

    fun loadResidentUids(filesDir: File): List<Int> =
        withStoreLock(filesDir, createDir = false) {
            (readResultLocked(filesDir) as? ReadResult.Ok)?.payload?.residentUids
                .orEmpty()
        }

    fun saveResidentUids(filesDir: File, uids: List<Int>): Boolean =
        updatePayload(filesDir) { it.copy(residentUids = uids.distinct().sorted()) }

    /**
     * 文件缺失返回空表；文件损坏也返回空表但 [hasCorruptPayload] 为 true——
     * 隔离相关调用方必须先查损坏状态并 fail-closed，不得把损坏的空表当无绑定。
     */
    fun load(filesDir: File): List<AppBinding> =
        withStoreLock(filesDir, createDir = false) {
            val payload =
                (readResultLocked(filesDir) as? ReadResult.Ok)?.payload
                    ?: return@withStoreLock emptyList()
            runCatching {
                    sanitize(
                        payload.bindings.map {
                            AppBinding(
                                packageName = it.packageName.trim(),
                                appLabel = it.appLabel.trim(),
                                // nodeName 原样保留：带首尾空格的合法节点名
                                // trim 后按名查找必 miss（与 C-13 同族）。
                                nodeName = it.nodeName,
                                enabled = it.enabled,
                                userIds = it.userIds,
                                baselineEndpoint = it.baselineEndpoint.trim(),
                                baselineIp = it.baselineIp.trim(),
                                baselineAsn = it.baselineAsn.trim(),
                                baselineExitIp = it.baselineExitIp.trim(),
                                baselineExitAsn = it.baselineExitAsn.trim(),
                                guardTripped = it.guardTripped,
                                observedIp = it.observedIp.trim(),
                                observedAsn = it.observedAsn.trim(),
                            )
                        },
                    )
                }
                .getOrElse { error ->
                    Timber.e(error, "AppBindingStore: failed to sanitize bindings")
                    emptyList()
                }
        }

    fun save(filesDir: File, bindings: List<AppBinding>): Boolean =
        updatePayload(filesDir) { current ->
            // 单次读取的 current 拼字段：并发改的开关/residentUids 不再被
            // 三次 readPayload 之间的窗口覆盖回滚（C-14）。
            Payload(
                forceStopOnTrip = current.forceStopOnTrip,
                freezeOnTrip = current.freezeOnTrip,
                residentUids = current.residentUids,
                bindings =
                    sanitize(bindings).map {
                        Entry(
                            packageName = it.packageName,
                            appLabel = it.appLabel,
                            nodeName = it.nodeName,
                            enabled = it.enabled,
                            userIds = it.userIds,
                            baselineEndpoint = it.baselineEndpoint,
                            baselineIp = it.baselineIp,
                            baselineAsn = it.baselineAsn,
                            baselineExitIp = it.baselineExitIp,
                            baselineExitAsn = it.baselineExitAsn,
                            guardTripped = it.guardTripped,
                            observedIp = it.observedIp,
                            observedAsn = it.observedAsn,
                        )
                    },
            )
        }

    /**
     * Drops malformed entries and keeps at most one binding per package (the last one wins, so a
     * rebind replaces the old pin). Package names end up inside PROCESS-NAME rule strings, so
     * anything outside the package-name charset is rejected here rather than at rule compile time.
     */
    private fun sanitize(bindings: List<AppBinding>): List<AppBinding> =
        bindings
            .filter { isValidPackageName(it.packageName) && it.nodeName.isNotBlank() }
            .map {
                it.copy(
                    packageName = it.packageName.trim(),
                    userIds = it.userIds.filter { userId -> userId >= 0 }.distinct().sorted(),
                )
            }
            .associateBy { it.packageName }
            .values
            .sortedBy { it.packageName }

    /**
     * C-14 原子写：唯一 tmp 名（旧固定 `<file>.tmp` 跨进程同写互相覆盖/
     * rename 抢跑）+ 写后 fsync + 原子 rename。rename 失败不再回退
     * `target.writeText`（先截断再写，崩溃即损坏），报错返回 false、
     * 原文件保持完好。
     */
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
            Timber.e(e, "AppBindingStore: failed to write $fileName atomically")
            false
        } finally {
            tmp?.let { if (it.exists()) it.delete() }
        }
    }

    private fun syncDirectoryQuietly(dir: File) {
        // rename 后 fsync 目录，断电时目录项才落盘；部分文件系统不支持，忽略。
        runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use {
                it.force(true)
            }
        }
    }

    /**
     * 进程内 synchronized + 跨进程文件锁。文件锁拿不到（超时/不支持）时
     * 记日志后继续：原子 rename 仍保证不写坏文件，只是退化为
     * last-writer-wins，好过隔离绑定整表不可用。
     */
    private fun <T> withStoreLock(dir: File, createDir: Boolean, block: () -> T): T =
        synchronized(processLock) {
            var lockFile: RandomAccessFile? = null
            var fileLock: FileLock? = null
            try {
                runCatching {
                    // 只读路径不创建目录，避免 load 把已删目录复活成空目录。
                    if (createDir) dir.mkdirs()
                    if (!dir.isDirectory) return@runCatching
                    val raf = RandomAccessFile(dir.resolve(LOCK_FILE_NAME), "rw")
                    lockFile = raf
                    fileLock = acquireFileLock(raf)
                }.onFailure { error ->
                    Timber.w(
                        error,
                        "AppBindingStore: file lock unavailable, " +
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
                    "AppBindingStore: file lock timeout after ${LOCK_TIMEOUT_MS}ms, " +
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
