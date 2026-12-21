package com.suanran.dreambox.feature.settings.presentation.module

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.app.Notification
import com.suanran.dreambox.core.bridge.Bridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 面板脚本宿主：boa 引擎在 Rust 侧（Bridge.nativeRunPanelScript），
 * 这里管三件安卓侧的事——脚本拉取、$persistentStore 落盘、$notification。
 *
 * store 按模块隔离：modules/<moduleId>/panel-store.json，脚本只能看到
 * 自己模块的快照，写回也只写自己的文件，读不到别的模块存的 token。
 */
class PanelScriptRunner(context: Context) {
    private val appContext = context.applicationContext
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    data class PanelResult(
        val ok: Boolean,
        val title: String,
        val content: String,
        val error: String?,
        val logs: List<String>,
    )

    /** A-37：moduleId 格式校验，防路径穿越。 */
    private fun storeFile(moduleId: String): File {
        require(moduleId.matches(Regex("^[a-z0-9][a-z0-9_-]*$"))) {
            "模块 id 不合法：$moduleId"
        }
        return File(appContext.filesDir, "modules/$moduleId/panel-store.json")
    }

    /** A-22：store 损坏先试 .bak，主备都坏抛错，不静默清零后覆盖写回。 */
    private fun loadStore(moduleId: String): JSONObject {
        val file = storeFile(moduleId)
        if (!file.isFile) return JSONObject()
        runCatching { return JSONObject(file.readText()) }
        val bak = File(file.parentFile, file.name + ".bak")
        if (bak.isFile) {
            runCatching { return JSONObject(bak.readText()) }
        }
        throw IllegalStateException("模块 $moduleId 的面板数据损坏，已保留原文件")
    }

    private fun applyStoreWrites(moduleId: String, writes: JSONObject) {
        if (writes.length() == 0) return
        // A-24：store 写入设上限，脚本不能无限撑大文件。
        require(writes.length() <= MAX_STORE_KEYS) { "面板 store 写入键数超限" }
        val store = loadStore(moduleId)
        val keys = writes.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            require(key.length <= 256) { "面板 store 键名过长" }
            if (writes.isNull(key)) {
                store.remove(key)
            } else {
                val value = writes.optString(key)
                require(value.length <= MAX_STORE_VALUE_CHARS) { "面板 store 值过长" }
                store.put(key, value)
            }
        }
        require(store.length() <= MAX_STORE_KEYS) { "面板 store 键数超限" }
        val text = store.toString()
        require(text.length <= MAX_STORE_BYTES) { "面板 store 总大小超限" }
        val file = storeFile(moduleId)
        file.parentFile?.mkdirs()
        // A-22：原子写 + .bak。
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (file.isFile) {
            runCatching { file.copyTo(File(file.parentFile, file.name + ".bak"), overwrite = true) }
        }
        if (!tmp.renameTo(file)) {
            file.writeText(text)
            tmp.delete()
        }
    }

    private suspend fun fetchScript(panel: PanelDef): String {
        if (panel.script.isNotEmpty()) return panel.script
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(panel.scriptUrl).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("脚本下载失败（HTTP ${response.code}）")
                }
                // A-24：流式限大小读，chunked 响应也拦得住，不全量进内存再查。
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                (response.body ?: throw IllegalStateException("脚本下载响应体为空"))
                    .byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > 512 * 1024) {
                            throw IllegalStateException("脚本超过 512KB")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                out.toString(Charsets.UTF_8.name())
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
        // A-24：通知条数与长度设上限，防脚本通知轰炸。
        for (i in 0 until minOf(notifications.length(), MAX_NOTIFICATIONS)) {
            val item = notifications.optJSONObject(i) ?: continue
            val title = item.optString("title").ifBlank { "梦盒模块" }.take(128)
            val body = listOf(item.optString("subtitle"), item.optString("body"))
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .take(1024)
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
        val request = try {
            JSONObject()
                .put("moduleId", module.id)
                .put("script", script)
                // A-23：面板 argument 同样渲染 {{{key}}} 占位符，与 MITM 脚本一致。
                .put("argument", module.renderArgument(panel.argument))
                .put("store", loadStore(module.id))
                .put("timeoutSecs", 30)
        } catch (t: Throwable) {
            return PanelResult(false, panel.title, "", t.message, emptyList())
        }
        // A-24：Kotlin 侧超时兜底。JNI 同步调用本身不可取消（Rust/boa 死循环时
        // IO 线程仍被占，根治在引擎 RuntimeLimits），但 UI 不再永久挂起。
        // 已知跟进：直调 native 改走 Bridge.requireReady() 门控。
        val outcomeJson = withTimeoutOrNull(35_000) {
            withContext(Dispatchers.IO) {
                Bridge.requireReady().nativeRunPanelScript(request.toString())
            }
        } ?: return PanelResult(
            false,
            panel.title,
            "",
            "面板脚本超时（35 秒），已放弃等待",
            emptyList(),
        )
        val outcome = runCatching { JSONObject(outcomeJson) }.getOrElse {
            return PanelResult(false, panel.title, "", "面板结果解析失败", emptyList())
        }
        val storeError = runCatching {
            outcome.optJSONObject("storeWrites")?.let { applyStoreWrites(module.id, it) }
        }.exceptionOrNull()
        outcome.optJSONArray("notifications")?.let { postNotifications(it) }
        val done = outcome.optJSONObject("done")
        val logs = mutableListOf<String>()
        outcome.optJSONArray("logs")?.let { arr ->
            // A-23/A-24：日志保留给 UI 展示，条数/长度设上限。
            for (i in 0 until minOf(arr.length(), MAX_LOG_LINES)) {
                logs += arr.optString(i).take(512)
            }
        }
        if (storeError != null) {
            return PanelResult(
                false,
                panel.title,
                "",
                "面板数据保存失败：${storeError.message}",
                logs,
            )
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
        private const val MAX_STORE_KEYS = 256
        private const val MAX_STORE_VALUE_CHARS = 64 * 1024
        private const val MAX_STORE_BYTES = 1024 * 1024
        private const val MAX_NOTIFICATIONS = 5
        private const val MAX_LOG_LINES = 100
    }
}
