package com.suanran.dreambox.core.util

import android.content.Context
import java.io.File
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
            val dir = profileDir(filesDir, uuid).apply { mkdirs() }
            val ts = System.currentTimeMillis()
            val snap = File(dir, "$ts.yaml")
            snap.writeBytes(bytes)
            val version = Version(
                timestampMillis = ts,
                profileName = profileName,
                sizeBytes = bytes.size.toLong(),
                sha8 = sha256Hex(bytes).take(8),
            )
            val versions = (readIndex(filesDir, uuid) + version)
                .sortedByDescending { it.timestampMillis }
                .take(MAX_VERSIONS_PER_PROFILE)
            // 删掉被裁掉的旧快照文件。
            val kept = versions.map { it.timestampMillis }.toSet()
            dir.listFiles()?.forEach { f ->
                val nameTs = f.nameWithoutExtension.toLongOrNull()
                if (f.name.endsWith(".yaml") && nameTs != null && nameTs !in kept) f.delete()
            }
            writeIndex(filesDir, uuid, versions)
            version
        }.getOrNull()
    }

    fun list(filesDir: File, uuid: String): List<Version> =
        readIndex(filesDir, uuid).sortedByDescending { it.timestampMillis }

    fun readContent(filesDir: File, uuid: String, timestampMillis: Long): String? {
        return runCatching {
            val f = File(profileDir(filesDir, uuid), "$timestampMillis.yaml")
            if (f.isFile) f.readText() else null
        }.getOrNull()
    }

    fun currentContent(filesDir: File, uuid: String): String? {
        return runCatching {
            val f = File(filesDir, "imported/$uuid/config.yaml")
            if (f.isFile) f.readText() else null
        }.getOrNull()
    }

    /** 回滚：快照写回 config.yaml。成功返回 true；调用方随后请求代理重载。 */
    fun rollback(filesDir: File, uuid: String, timestampMillis: Long): Boolean {
        return runCatching {
            val snap = File(profileDir(filesDir, uuid), "$timestampMillis.yaml")
            if (!snap.isFile) return false
            val target = File(filesDir, "imported/$uuid/config.yaml")
            target.parentFile?.mkdirs()
            target.writeBytes(snap.readBytes())
            true
        }.getOrDefault(false)
    }

    private fun readIndex(filesDir: File, uuid: String): List<Version> {
        return runCatching {
            val f = indexFile(filesDir, uuid)
            if (!f.isFile) return emptyList()
            val arr = JSONArray(f.readText())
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
            }
        }.getOrDefault(emptyList())
    }

    private fun writeIndex(filesDir: File, uuid: String, versions: List<Version>) {
        runCatching {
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
            f.writeText(arr.toString())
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
        if (n * m > 4_000_000) {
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
