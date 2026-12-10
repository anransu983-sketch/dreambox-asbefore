package com.suanran.dreambox.core.util

import android.content.Context
import org.json.JSONObject
import java.io.File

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
 */
object ToolboxEvents {
    data class Event(
        val timeMillis: Long,
        val kind: String,
        val title: String,
        val detail: String = "",
    )

    private const val MAX_EVENTS = 500

    private fun eventsFile(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "toolbox")
        if (!dir.isDirectory) dir.mkdirs()
        return File(dir, "events.jsonl")
    }

    @Synchronized
    fun record(context: Context, kind: String, title: String, detail: String = "") {
        runCatching {
            val file = eventsFile(context)
            val obj = JSONObject().apply {
                put("t", System.currentTimeMillis())
                put("kind", kind)
                put("title", title)
                put("detail", detail)
            }
            file.appendText(obj.toString() + "\n")
            trimIfNeeded(file)
        }
    }

    @Synchronized
    fun list(context: Context): List<Event> {
        val file = eventsFile(context)
        if (!file.isFile) return emptyList()
        return runCatching {
            file.readLines().mapNotNull { line ->
                runCatching {
                    val obj = JSONObject(line)
                    Event(
                        timeMillis = obj.optLong("t"),
                        kind = obj.optString("kind"),
                        title = obj.optString("title"),
                        detail = obj.optString("detail"),
                    )
                }.getOrNull()
            }.sortedByDescending { it.timeMillis }
        }.getOrDefault(emptyList())
    }

    @Synchronized
    fun clear(context: Context) {
        runCatching { eventsFile(context).delete() }
    }

    private fun trimIfNeeded(file: File) {
        runCatching {
            val lines = file.readLines()
            if (lines.size > MAX_EVENTS) {
                file.writeText(lines.takeLast(MAX_EVENTS).joinToString("\n") + "\n")
            }
        }
    }
}
