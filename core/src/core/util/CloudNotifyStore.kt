package com.suanran.dreambox.core.util

import android.content.Context
import java.io.File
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
* - 通用 Webhook：向 webhookUrl POST {"text": "..."}。
* 发送一律 fire-and-forget、永不抛异常：通知失败不能拖垮主流程。
* Bot token 只存在本机配置文件里，不进日志、不进事件详情。
*/
object CloudNotifyStore {
enum class Mode { OFF, TELEGRAM, WEBHOOK}
enum class Kind { NODE, ISOLATION, SUBSCRIPTION}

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
return runCatching {
val f = file(filesDir)
if (!f.isFile) return Config()
val j = JSONObject(f.readText())
Config(
mode = runCatching { Mode.valueOf(j.optString("mode", "OFF"))}.getOrDefault(Mode.OFF),
botToken = j.optString("botToken", ""),
chatId = j.optString("chatId", ""),
webhookUrl = j.optString("webhookUrl", ""),
notifyNode = j.optBoolean("notifyNode", true),
notifyIsolation = j.optBoolean("notifyIsolation", true),
notifySubscription = j.optBoolean("notifySubscription", true),
)
}.getOrDefault(Config())
}

fun save(filesDir: File, config: Config) {
runCatching {
val f = file(filesDir)
f.parentFile?.mkdirs()
val j = JSONObject().apply {
put("mode", config.mode.name)
put("botToken", config.botToken)
put("chatId", config.chatId)
put("webhookUrl", config.webhookUrl)
put("notifyNode", config.notifyNode)
put("notifyIsolation", config.notifyIsolation)
put("notifySubscription", config.notifySubscription)
}
val tmp = File(f.parentFile, "$FILE_NAME.tmp")
tmp.writeText(j.toString())
if (!tmp.renameTo(f)) f.writeText(j.toString())
}
}

fun kindEnabled(config: Config, kind: Kind): Boolean = when (kind) {
Kind.NODE -> config.notifyNode
Kind.ISOLATION -> config.notifyIsolation
Kind.SUBSCRIPTION -> config.notifySubscription
}

/** 按当前配置发一条通知。返回 null 表示已发出；返回错误信息表示未发出（原因写在字符串里）。 */
suspend fun send(context: Context, kind: Kind, title: String, body: String): String? {
return withContext(Dispatchers.IO) {
val config = load(context.filesDir)
if (config.mode == Mode.OFF) return@withContext "云通知未开启"
if (!kindEnabled(config, kind)) return@withContext "该类通知已关闭"
val text = if (body.isBlank()) "$title" else "$title\n$body"
runCatching {
when (config.mode) {
Mode.TELEGRAM -> {
if (config.botToken.isBlank() || config.chatId.isBlank()) {
return@withContext "Bot token 或 chat id 未填"
}
val url = URL("https://api.telegram.org/bot${config.botToken}/sendMessage")
val conn = (url.openConnection() as HttpURLConnection).apply {
connectTimeout = 10_000
readTimeout = 10_000
requestMethod = "POST"
doOutput = true
setRequestProperty("Content-Type", "application/json")
}
val payload = JSONObject().apply {
put("chat_id", config.chatId)
put("text", text)
}.toString()
conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8))}
val code = conn.responseCode
conn.disconnect()
if (code in 200..299) null else "Telegram 返回 HTTP $code"
}
Mode.WEBHOOK -> {
if (config.webhookUrl.isBlank()) return@withContext "Webhook 地址未填"
val url = URL(config.webhookUrl)
val conn = (url.openConnection() as HttpURLConnection).apply {
connectTimeout = 10_000
readTimeout = 10_000
requestMethod = "POST"
doOutput = true
setRequestProperty("Content-Type", "application/json")
}
val payload = JSONObject().apply { put("text", text)}.toString()
conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8))}
val code = conn.responseCode
conn.disconnect()
if (code in 200..299) null else "Webhook 返回 HTTP $code"
}
Mode.OFF -> "云通知未开启"
}
}.getOrElse { e ->
Timber.tag("CloudNotify").w(e, "push failed: $title")
"发送失败：${e.message}"
}
}
}

/** 事件落点调用：按配置与开关发，不阻塞、不抛异常。 */
suspend fun push(context: Context, kind: Kind, title: String, body: String = "") {
runCatching { send(context, kind, title, body)}
}
}
