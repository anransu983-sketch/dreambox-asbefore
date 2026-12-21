package com.suanran.dreambox.core.util

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import timber.log.Timber
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * 配置版本记录（工具箱第 10 项）。
 *
 * 每次配置成功保存/更新后，把 filesDir/imported/<uuid>/config.yaml 的当前内容
 * 快照一份到 filesDir/toolbox/config-versions/<uuid>/<时间戳>.yaml，
 * 索引记在同目录的 versions.json 里（时间、配置名、大小、内容 SHA-256 前 8 位）。
 * 每个配置最多保留 20 个版本，超了删最旧的。
 * 回滚 = 把快照写回 config.yaml，再由调用方请求代理重载；不触碰订阅 URL，
 * 下次手动更新订阅会重新拉取并产生新快照。
 */
object ConfigVersionStore {
    data class Version(
        val timestampMillis: Long,
        val profileName: String,
        val sizeBytes: Long,
        val sha8: String,
    )

    private const val MAX_VERSIONS_PER_PROFILE = 20
    private const val DIR_NAME = "config-versions"

    private fun profileDir(filesDir: File, uuid: String): File =
        File(filesDir, "toolbox/$DIR_NAME/$uuid")

    private fun indexFile(filesDir: File, uuid: String): File =
        File(profileDir(filesDir, uuid), "versions.json")

    fun snapshot(filesDir: File, uuid: String, profileName: String): Version? {
        return runCatching {
            val source = File(filesDir, "imported/$uuid/config.yaml")
            if (!source.isFile) return null
            val bytes = source.readBytes()
            if (bytes.isEmpty()) return null
            // TB-D4：索引损坏时拒绝快照/裁剪。旧实现 readIndex 损坏返空，
            // 随后 kept 只剩新版，目录里旧快照被删光。
            val existing =
                when (val result = readIndexResult(filesDir, uuid)) {
                    is IndexResult.Ok -> result.versions
                    IndexResult.Missing -> emptyList()
                    is IndexResult.Corrupt -> {
                        Timber.e(result.error, "ConfigVersionStore: index corrupt, snapshot refused")
                        return null
                    }
                }
            val dir = profileDir(filesDir, uuid).apply { mkdirs() }
            migrateLegacySnapshots(dir)
            val ts = System.currentTimeMillis()
            // TB-C3：新快照加密落盘（KeyStore AES/GCM），不再明文复制节点凭据。
            val snap = File(dir, "$ts.yaml.enc")
            writeAtomically(snap, KeyVaultStore.encryptBytes(bytes).toByteArray(Charsets.UTF_8))
            val version = Version(
                timestampMillis = ts,
                profileName = profileName,
                sizeBytes = bytes.size.toLong(),
                sha8 = sha256Hex(bytes).take(8),
            )
            val versions = (existing + version)
                .sortedByDescending { it.timestampMillis }
                .take(MAX_VERSIONS_PER_PROFILE)
            try {
                writeIndex(filesDir, uuid, versions)
            } catch (error: Exception) {
                snap.delete()
                throw error
            }
            // 只删旧索引里被裁掉的快照，绝不按目录扫描删未知文件。
            val kept = versions.map { it.timestampMillis }.toSet()
            existing.forEach { old ->
                if (old.timestampMillis !in kept) deleteSnapshotFiles(dir, old.timestampMillis)
            }
            version
        }.getOrNull()
    }

    fun list(filesDir: File, uuid: String): List<Version> =
        when (val result = readIndexResult(filesDir, uuid)) {
            is IndexResult.Ok -> result.versions.sortedByDescending { it.timestampMillis }
            else -> emptyList()
        }

    /** TB-D4：索引是否存在但已损坏（原文件已备份）。true 时空列表不可信。 */
    fun hasCorruptIndex(filesDir: File, uuid: String): Boolean =
        readIndexResult(filesDir, uuid) is IndexResult.Corrupt

    fun readContent(filesDir: File, uuid: String, timestampMillis: Long): String? =
        readSnapshotBytes(filesDir, uuid, timestampMillis)?.let { String(it, Charsets.UTF_8) }

    /** 读快照字节：优先加密版，兼容存量明文 .yaml（下次 snapshot 时迁移加密）。 */
    private fun readSnapshotBytes(filesDir: File, uuid: String, timestampMillis: Long): ByteArray? {
        val dir = profileDir(filesDir, uuid)
        val enc = File(dir, "$timestampMillis.yaml.enc")
        if (enc.isFile) {
            return runCatching { KeyVaultStore.decryptBytes(enc.readText().trim()) }.getOrNull()
        }
        val plain = File(dir, "$timestampMillis.yaml")
        return if (plain.isFile) runCatching { plain.readBytes() }.getOrNull() else null
    }

    private fun deleteSnapshotFiles(dir: File, timestampMillis: Long) {
        File(dir, "$timestampMillis.yaml.enc").delete()
        File(dir, "$timestampMillis.yaml").delete()
    }

    /** TB-C3 存量迁移：明文快照逐个加密后删明文；单个失败保留原文件不丢数据。 */
    private fun migrateLegacySnapshots(dir: File) {
        dir.listFiles()?.forEach { f ->
            if (!f.name.endsWith(".yaml")) return@forEach
            val enc = File(dir, f.name + ".enc")
            if (enc.isFile) {
                f.delete()
                return@forEach
            }
            runCatching {
                writeAtomically(enc, KeyVaultStore.encryptBytes(f.readBytes()).toByteArray(Charsets.UTF_8))
                f.delete()
            }.onFailure { Timber.w(it, "ConfigVersionStore: legacy snapshot migration failed") }
        }
    }

    fun currentContent(filesDir: File, uuid: String): String? {
        return runCatching {
            val f = File(filesDir, "imported/$uuid/config.yaml")
            if (f.isFile) f.readText() else null
        }.getOrNull()
    }

    /**
     * 回滚：快照写回 config.yaml。TB-D3：先验索引条目/大小/SHA/YAML 合法性，
     * 回滚前给当前配置留一版快照，目标原子写（tmp+fsync+rename）。
     * 任一校验失败返回 false 且不动当前配置。
     */
    fun rollback(filesDir: File, uuid: String, timestampMillis: Long): Boolean {
        return runCatching {
            val entry =
                when (val result = readIndexResult(filesDir, uuid)) {
                    is IndexResult.Ok ->
                        result.versions.firstOrNull { it.timestampMillis == timestampMillis }
                            ?: return false
                    else -> return false
                }
            val bytes = readSnapshotBytes(filesDir, uuid, timestampMillis) ?: return false
            if (bytes.isEmpty() || bytes.size.toLong() != entry.sizeBytes) return false
            if (entry.sha8.isNotEmpty() && sha256Hex(bytes).take(8) != entry.sha8) return false
            val text = String(bytes, Charsets.UTF_8)
            YamlCodec.validate(text)
            if (YamlCodec.loadMap(text).isEmpty()) return false
            val target = File(filesDir, "imported/$uuid/config.yaml")
            if (target.isFile && target.length() > 0) {
                // 留当前版退路；留版失败则拒绝回滚，避免无退路覆盖。
                snapshot(filesDir, uuid, entry.profileName) ?: return false
            }
            target.parentFile?.mkdirs()
            writeAtomically(target, bytes)
            true
        }.getOrDefault(false)
    }

    /** TB-D4 三态索引读取：损坏备份原文件并与真空区分，调用方据此拒绝删除/写入。 */
    private sealed interface IndexResult {
        data object Missing : IndexResult
        data class Ok(val versions: List<Version>) : IndexResult
        data class Corrupt(val error: Throwable) : IndexResult
    }

    private fun readIndexResult(filesDir: File, uuid: String): IndexResult {
        val f = indexFile(filesDir, uuid)
        if (!f.isFile) return IndexResult.Missing
        return runCatching {
            val arr = JSONArray(f.readText())
            IndexResult.Ok(
                buildList {
                    for (i in 0 until arr.length()) {
                        val j = arr.getJSONObject(i)
                        add(
                            Version(
                                timestampMillis = j.optLong("ts", 0L),
                                profileName = j.optString("name", ""),
                                sizeBytes = j.optLong("size", 0L),
                                sha8 = j.optString("sha8", ""),
                            ),
                        )
                    }
                },
            )
        }.getOrElse { error ->
            Timber.e(error, "ConfigVersionStore: versions.json corrupt, backed up")
            backupCorruptIndex(f)
            IndexResult.Corrupt(error)
        }
    }

    private fun backupCorruptIndex(index: File) {
        runCatching {
            val bytes = index.readBytes()
            val backup = File(index.parentFile, "versions.json.corrupt-${sha256Hex(bytes).take(8)}.bak")
            if (!backup.isFile) backup.writeBytes(bytes)
        }.onFailure { Timber.e(it, "ConfigVersionStore: corrupt index backup failed") }
    }

    /** 索引原子写，失败抛错（snapshot 据此回滚新快照文件）。 */
    private fun writeIndex(filesDir: File, uuid: String, versions: List<Version>) {
        val f = indexFile(filesDir, uuid)
        f.parentFile?.mkdirs()
        val arr = JSONArray()
        versions.forEach { v ->
            arr.put(
                JSONObject().apply {
                    put("ts", v.timestampMillis)
                    put("name", v.profileName)
                    put("size", v.sizeBytes)
                    put("sha8", v.sha8)
                },
            )
        }
        writeAtomically(f, arr.toString().toByteArray(Charsets.UTF_8))
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                throw java.io.IOException("ConfigVersionStore: rename ${target.name} failed")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun formatTime(millis: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(millis))

    /** 行级 diff：以行为单位的 LCS，输出带 +/-/空格前缀的行（最多 [maxLines] 行）。 */
    data class DiffLine(val kind: Char, val text: String) // ' ' 相同，'-' 删，'+' 增

    fun diff(oldText: String, newText: String, maxLines: Int = 400): List<DiffLine> {
        val oldLines = oldText.lines()
        val newLines = newText.lines()
        val n = oldLines.size
        val m = newLines.size
        //  capped LCS：配置通常几百行，直接建表；超大时退化为“全删全增”。
        if (n.toLong() * m.toLong() > 4_000_000L) { // TB-D5：Int 乘法溢出
            return (oldLines.map { DiffLine('-', it) } + newLines.map { DiffLine('+', it) }).take(maxLines)
        }
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                dp[i][j] = if (oldLines[i] == newLines[j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
        val out = ArrayList<DiffLine>()
        var i = 0
        var j = 0
        while (i < n && j < m && out.size < maxLines) {
            when {
                oldLines[i] == newLines[j] -> { out.add(DiffLine(' ', oldLines[i])); i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> { out.add(DiffLine('-', oldLines[i])); i++ }
                else -> { out.add(DiffLine('+', newLines[j])); j++ }
            }
        }
        while (i < n && out.size < maxLines) { out.add(DiffLine('-', oldLines[i])); i++ }
        while (j < m && out.size < maxLines) { out.add(DiffLine('+', newLines[j])); j++ }
        return out
    }
}

/** 配置版本保存方式（1.254，Surge「保存配置时询问/总是保存/总进入预览」的借鉴）。 */
enum class ConfigSaveMode {
    /** 每次手动留版/回滚前弹确认。 */
    ASK,

    /** 直接留版/回滚，不确认。 */
    ALWAYS,

    /** 手动留版前先看与上一版的 diff，确认后再点一次。 */
    PREVIEW,
}

/** 工具箱小开关（SharedPreferences，不含敏感值）。 */
object ToolboxPrefs {
    private const val PREFS = "toolbox_prefs"
    private const val KEY_FINGERPRINT_LOCK = "fingerprint_lock"
    private const val KEY_CONFIG_SAVE_MODE = "config_save_mode"
    private const val KEY_FLOAT_WINDOW = "float_window"

    fun isFingerprintLockEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_FINGERPRINT_LOCK, false)

    fun setFingerprintLockEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FINGERPRINT_LOCK, enabled).apply()
    }

    /** 保存方式默认 ASK：手动留版/回滚先确认一次，自动快照（保存配置时）不受影响。 */
    fun getConfigSaveMode(context: Context): ConfigSaveMode =
        runCatching {
            ConfigSaveMode.valueOf(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_CONFIG_SAVE_MODE, ConfigSaveMode.ASK.name)
                    ?: ConfigSaveMode.ASK.name,
            )
        }.getOrDefault(ConfigSaveMode.ASK)

    fun setConfigSaveMode(context: Context, mode: ConfigSaveMode) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_CONFIG_SAVE_MODE, mode.name).apply()
    }

    fun isFloatWindowEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_FLOAT_WINDOW, false)

    fun setFloatWindowEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_FLOAT_WINDOW, enabled).apply()
    }
}
