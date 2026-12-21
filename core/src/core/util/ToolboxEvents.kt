package com.suanran.dreambox.core.util

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import org.json.JSONObject

/**
 * 工具箱共享事件线（1.251）：各处关键事件落盘成 JSONL，供事件时间线页展示，
 * 也供云通知等功能消费。写盘失败静默丢弃，绝不影响主流程。
 *
 * 放 core/util 而不是 feature/settings：启停/切节点在 runtime/service 层记，
 * 网络切换在 ServiceNetworkObserver 记，UI 在 feature/settings 读——三方
 * 都只能依赖 core，所以事件 store 必须住在 core。
 *
 * kind 取值：start_stop（启停）、node（切节点）、config（切配置/保存配置）、
 * isolation（隔离熔断）、subscription（订阅更新）、network（网络切换）、
 * rule（临时规则）、diagnostics（诊断）、other。
 *
 * TB-C5：新事件逐行 AES/GCM 加密落盘（"enc:" 前缀，KeyVaultStore 同一 KeyStore
 * 密钥），且写入前对 IP/URL 凭据/长令牌脱敏；存量明文行仍可读。
 * TB-S4：进程内锁 + 跨进程文件锁（UI/runtime 两进程同写），trim 原子重写。
 */
object ToolboxEvents {
    data class Event(
        val timeMillis: Long,
        val kind: String,
        val title: String,
        val detail: String = "",
    )

    /** TB-A12：区分真空与读失败/损坏，UI 不再把失败装成「暂无事件」。 */
    data class ListResult(
        val events: List<Event>,
        val error: String? = null,
        val corruptLines: Int = 0,
    )

    private const val MAX_EVENTS = 500
    private const val ENC_PREFIX = "enc:"

    private fun eventsFile(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "toolbox")
        if (!dir.isDirectory) dir.mkdirs()
        return File(dir, "events.jsonl")
    }

    /** TB-S4：文件锁串行化跨进程读写；锁文件与事件文件同目录。 */
    @Synchronized
    private fun <T> withFileLock(context: Context, block: (File) -> T): T {
        val file = eventsFile(context)
        val lockFile = File(file.parentFile, "events.jsonl.lock")
        RandomAccessFile(lockFile, "rw").use { raf ->
            raf.channel.lock().use {
                return block(file)
            }
        }
    }

    @Synchronized
    fun record(context: Context, kind: String, title: String, detail: String = "") {
        runCatching {
            val obj = JSONObject().apply {
                put("t", System.currentTimeMillis())
                put("kind", kind)
                put("title", redact(title))
                put("detail", redact(detail))
            }
            // 加密失败宁可丢弃事件，也不回退明文落盘。
            val line = ENC_PREFIX + KeyVaultStore.encrypt(obj.toString())
            withFileLock(context) { file ->
                file.appendText(line + "\n")
                trimIfNeeded(file)
            }
        }
    }

    /**
     * TB-A12：读失败抛 IOException（旧实现吞异常返空）；逐行损坏计数，
     * 文件非空却一条都解不出时同样抛错，调用方 runCatching 即可区分。
     */
    @Synchronized
    fun list(context: Context): List<Event> {
        val result = listResult(context)
        if (result.error != null) throw IOException(result.error)
        return result.events
    }

    @Synchronized
    fun listResult(context: Context): ListResult =
        try {
            withFileLock(context) { file ->
                if (!file.isFile) return@withFileLock ListResult(emptyList())
                val lines = file.readLines().filter { it.isNotBlank() }
                var corrupt = 0
                val events = lines.mapNotNull { line ->
                    parseLine(line) ?: run {
                        corrupt++
                        null
                    }
                }.sortedByDescending { it.timeMillis }
                if (lines.isNotEmpty() && events.isEmpty()) {
                    ListResult(emptyList(), "事件文件损坏：${lines.size} 行均无法解析", corrupt)
                } else {
                    ListResult(events, null, corrupt)
                }
            }
        } catch (error: Exception) {
            ListResult(emptyList(), "事件读取失败：${error.javaClass.simpleName}")
        }

    private fun parseLine(line: String): Event? =
        runCatching {
            val jsonText =
                if (line.startsWith(ENC_PREFIX)) {
                    KeyVaultStore.decrypt(line.removePrefix(ENC_PREFIX).trim()) ?: return null
                } else {
                    line // 存量明文行兼容读
                }
            val obj = JSONObject(jsonText)
            Event(
                timeMillis = obj.optLong("t"),
                kind = obj.optString("kind"),
                title = obj.optString("title"),
                detail = obj.optString("detail"),
            )
        }.getOrNull()

    @Synchronized
    fun clear(context: Context) {
        runCatching { withFileLock(context) { file -> file.delete() } }
    }

    /** TB-S4：trim 原子重写（唯一 tmp + fsync + rename），不再原地截断。 */
    private fun trimIfNeeded(file: File) {
        runCatching {
            val lines = file.readLines()
            if (lines.size > MAX_EVENTS) {
                val tmp = File(file.parentFile, "events.jsonl.${System.nanoTime()}.tmp")
                try {
                    FileOutputStream(tmp).use { out ->
                        out.write(
                            (lines.takeLast(MAX_EVENTS).joinToString("\n") + "\n")
                                .toByteArray(Charsets.UTF_8),
                        )
                        out.fd.sync()
                    }
                    if (!tmp.renameTo(file)) throw IOException("events trim rename failed")
                } finally {
                    if (tmp.exists()) tmp.delete()
                }
            }
        }
    }

    /**
     * TB-C5 脱敏：IP 字面量、URL 的 userinfo/query、Bot token 形态与长令牌
     * 不进事件线（域名/节点名/配置名保留，时间线仍可读；落盘另有加密）。
     */
    internal fun redact(text: String): String {
        var out = text
        out = out.replace(Regex("""https?://[^\s/@:]+:[^\s/@]+@"""), "https://***@")
        out = out.replace(Regex("""(https?://[^\s?#]+)\?[^\s]*"""), "$1?***")
        out = out.replace(Regex("""\b\d{6,}:[A-Za-z0-9_-]{20,}\b"""), "***")
        out = out.replace(
            Regex("""\b(?:\d{1,3}\.){3}\d{1,3}\b"""),
        ) { match ->
            val parts = match.value.split(".")
            if (parts.all { it.toIntOrNull() in 0..255 }) "${parts[0]}.${parts[1]}.*.*" else match.value
        }
        out = out.replace(Regex("""\b[0-9a-fA-F:]*::[0-9a-fA-F:.]*\b"""), "***:*")
        out = out.replace(
            Regex("""\b(?:[0-9a-fA-F]{1,4}:){7}[0-9a-fA-F]{1,4}\b"""),
            "***:*",
        )
        return out
    }
}
