package com.suanran.dreambox.feature.settings.presentation.module

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.app.Notification
import com.suanran.dreambox.core.bridge.Bridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * 面板脚本宿主：boa 引擎在 Rust 侧（Bridge.nativeRunPanelScript），
 * 这里管三件安卓侧的事——脚本拉取、$persistentStore 落盘、$notification。
 *
 * store 按模块隔离：modules/<moduleId>/panel-store.json，脚本只能看到
 * 自己模块的快照，写回也只写自己的文件，读不到别的模块存的 token。
 */
class PanelScriptRunner(context: Context) {
    private val appContext = context.applicationContext
    private val http = OkHttpClient()

    data class PanelResult(
        val ok: Boolean,
        val title: String,
        val content: String,
        val error: String?,
        val logs: List<String>,
    )

    private fun storeFile(moduleId: String): File =
        File(appContext.filesDir, "modules/$moduleId/panel-store.json")

    private fun loadStore(moduleId: String): JSONObject {
        val file = storeFile(moduleId)
        if (!file.isFile) return JSONObject()
        return runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
    }

    private fun applyStoreWrites(moduleId: String, writes: JSONObject) {
        if (writes.length() == 0) return
        val store = loadStore(moduleId)
        val keys = writes.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (writes.isNull(key)) store.remove(key) else store.put(key, writes.optString(key))
        }
        val file = storeFile(moduleId)
        file.parentFile?.mkdirs()
        file.writeText(store.toString())
    }

    private suspend fun fetchScript(panel: PanelDef): String {
        if (panel.script.isNotEmpty()) return panel.script
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(panel.scriptUrl).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("脚本下载失败（HTTP ${response.code}）")
                }
                val body = response.body
                if (body.contentLength() > 512 * 1024) {
                    throw IllegalStateException("脚本超过 512KB")
                }
                val text = body.string()
                if (text.length > 512 * 1024) throw IllegalStateException("脚本超过 512KB")
                text
            }
        }
    }

    private fun postNotifications(notifications: org.json.JSONArray) {
        if (notifications.length() == 0) return
        val manager =
            appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "模块面板",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        for (i in 0 until notifications.length()) {
            val item = notifications.optJSONObject(i) ?: continue
            val title = item.optString("title").ifBlank { "梦盒模块" }
            val body = listOf(item.optString("subtitle"), item.optString("body"))
                .filter { it.isNotBlank() }
                .joinToString("\n")
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(appContext, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(appContext)
            }
            val notification = builder
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .build()
            runCatching {
                manager.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt() + i, notification)
            }
        }
    }

    suspend fun run(module: ModuleDef, panel: PanelDef): PanelResult {
        val script = try {
            fetchScript(panel)
        } catch (t: Throwable) {
            return PanelResult(false, panel.title, "", t.message, emptyList())
        }
        val request = JSONObject()
            .put("moduleId", module.id)
            .put("script", script)
            .put("argument", panel.argument)
            .put("store", loadStore(module.id))
            .put("timeoutSecs", 30)
        val outcomeJson = withContext(Dispatchers.IO) {
            Bridge.nativeRunPanelScript(request.toString())
        }
        val outcome = runCatching { JSONObject(outcomeJson) }.getOrElse {
            return PanelResult(false, panel.title, "", "面板结果解析失败", emptyList())
        }
        outcome.optJSONObject("storeWrites")?.let { applyStoreWrites(module.id, it) }
        outcome.optJSONArray("notifications")?.let { postNotifications(it) }
        val done = outcome.optJSONObject("done")
        val logs = mutableListOf<String>()
        outcome.optJSONArray("logs")?.let { arr ->
            for (i in 0 until arr.length()) logs += arr.optString(i)
        }
        return PanelResult(
            ok = outcome.optBoolean("ok"),
            title = done?.optString("title")?.ifBlank { panel.title } ?: panel.title,
            content = done?.optString("content") ?: "",
            error = if (outcome.isNull("error")) null else outcome.optString("error"),
            logs = logs,
        )
    }

    companion object {
        private const val CHANNEL_ID = "dreambox-module-panel"
    }
}
