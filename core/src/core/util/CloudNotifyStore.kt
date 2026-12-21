package com.suanran.dreambox.core.util

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import timber.log.Timber

/**
 * 云通知配置与发送（工具箱第 9 项）。
 *
 * 配置存 filesDir/toolbox/cloud-notify.json。两种通道：
 * - Telegram Bot：botToken + chatId，调 api.telegram.org/bot<token>/sendMessage。
 * - 通用 Webhook：向 webhookUrl POST {"text": "..."}，只许 https（TB-C9）。
 * TB-C2：botToken/chatId/webhookUrl 用 KeyVaultStore 的 KeyStore AES/GCM 加密落盘
 * （*Enc 字段）；存量明文字段仍可读，下次 save 自动迁移为加密并去掉明文。
 * 发送 fire-and-forget、永不抛异常；错误信息与日志脱敏（TB-S1），
 * 绝不回显含 Bot token 的 URL/异常 message。
 */
object CloudNotifyStore {
    enum class Mode { OFF, TELEGRAM, WEBHOOK }
    enum class Kind { NODE, ISOLATION, SUBSCRIPTION }

    data class Config(
        val mode: Mode = Mode.OFF,
        val botToken: String = "",
        val chatId: String = "",
        val webhookUrl: String = "",
        val notifyNode: Boolean = true,
        val notifyIsolation: Boolean = true,
        val notifySubscription: Boolean = true,
    )

    private const val FILE_NAME = "cloud-notify.json"

    private fun file(filesDir: File): File = File(filesDir, "toolbox/$FILE_NAME")

    fun load(filesDir: File): Config {
        val f = file(filesDir)
        if (!f.isFile) return Config()
        return runCatching {
            val j = JSONObject(f.readText())
            Config(
                mode = runCatching { Mode.valueOf(j.optString("mode", "OFF")) }
                    .getOrDefault(Mode.OFF),
                // 加密字段优先；无加密字段时读存量明文（兼容迁移）。
                botToken = decryptField(j, "botTokenEnc") ?: j.optString("botToken", ""),
                chatId = decryptField(j, "chatIdEnc") ?: j.optString("chatId", ""),
                webhookUrl = decryptField(j, "webhookUrlEnc") ?: j.optString("webhookUrl", ""),
                notifyNode = j.optBoolean("notifyNode", true),
                notifyIsolation = j.optBoolean("notifyIsolation", true),
                notifySubscription = j.optBoolean("notifySubscription", true),
            )
        }.getOrElse { error ->
            Timber.w("CloudNotify: config unreadable (${error.javaClass.simpleName}), backed up")
            runCatching {
                val backup = File(f.parentFile, "$FILE_NAME.corrupt.bak")
                if (!backup.isFile || !backup.readBytes().contentEquals(f.readBytes())) {
                    backup.writeBytes(f.readBytes())
                }
            }
            Config()
        }
    }

    private fun decryptField(j: JSONObject, key: String): String? {
        val enc = j.optString(key, "")
        if (enc.isEmpty()) return null
        return KeyVaultStore.decrypt(enc) ?: ""
    }

    /** TB-D7：保存失败抛错，不再吞异常让 UI 假报「已保存」。凭据只写加密字段。 */
    fun save(filesDir: File, config: Config) {
        val f = file(filesDir)
        f.parentFile?.mkdirs()
        val j = JSONObject().apply {
            put("mode", config.mode.name)
            put("botTokenEnc", encryptField(config.botToken))
            put("chatIdEnc", encryptField(config.chatId))
            put("webhookUrlEnc", encryptField(config.webhookUrl))
            put("notifyNode", config.notifyNode)
            put("notifyIsolation", config.notifyIsolation)
            put("notifySubscription", config.notifySubscription)
        }
        val tmp = File(f.parentFile, "$FILE_NAME.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(j.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) throw java.io.IOException("CloudNotify: rename failed")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun encryptField(plain: String): String =
        if (plain.isEmpty()) "" else KeyVaultStore.encrypt(plain)

    fun kindEnabled(config: Config, kind: Kind): Boolean = when (kind) {
        Kind.NODE -> config.notifyNode
        Kind.ISOLATION -> config.notifyIsolation
        Kind.SUBSCRIPTION -> config.notifySubscription
    }

    /** 按当前配置发一条通知。返回 null 表示已发出；返回错误信息表示未发出。 */
    suspend fun send(context: Context, kind: Kind, title: String, body: String): String? {
        return withContext(Dispatchers.IO) {
            val config = load(context.filesDir)
            if (config.mode == Mode.OFF) return@withContext "云通知未开启"
            if (!kindEnabled(config, kind)) return@withContext "该类通知已关闭"
            val text = if (body.isBlank()) title else "$title\n$body"
            runCatching {
                when (config.mode) {
                    Mode.TELEGRAM -> {
                        if (config.botToken.isBlank() || config.chatId.isBlank()) {
                            return@withContext "Bot token 或 chat id 未填"
                        }
                        val url = URL("https://api.telegram.org/bot${config.botToken}/sendMessage")
                        val payload = JSONObject().apply {
                            put("chat_id", config.chatId)
                            put("text", text)
                        }.toString()
                        val code = postJson(url, payload)
                        if (code in 200..299) null else "Telegram 返回 HTTP $code"
                    }
                    Mode.WEBHOOK -> {
                        if (config.webhookUrl.isBlank()) return@withContext "Webhook 地址未填"
                        // TB-C9：只许 https，http 会明文发送正文与 URL 内凭据。
                        val url = runCatching { URL(config.webhookUrl) }.getOrNull()
                        if (url == null || !url.protocol.equals("https", ignoreCase = true)) {
                            return@withContext "Webhook 只允许 https:// 地址，未发送"
                        }
                        val payload = JSONObject().apply { put("text", text) }.toString()
                        val code = postJson(url, payload)
                        if (code in 200..299) null else "Webhook 返回 HTTP $code"
                    }
                    Mode.OFF -> "云通知未开启"
                }
            }.getOrElse { e ->
                // TB-S1：异常 message 常含完整 URL（bot<token>），日志与回显只给类型。
                Timber.tag("CloudNotify").w("push failed: ${e.javaClass.simpleName}")
                "发送失败（${e.javaClass.simpleName}），请检查网络与配置"
            }
        }
    }

    private fun postJson(url: URL, payload: String): Int {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            requestMethod = "POST"
            doOutput = true
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            return conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    /** 事件落点调用：按配置与开关发，不阻塞、不抛异常。 */
    suspend fun push(context: Context, kind: Kind, title: String, body: String = "") {
        runCatching { send(context, kind, title, body) }
    }
}
