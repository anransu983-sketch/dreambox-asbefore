package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import java.io.File
import org.json.JSONObject

/**
 * 上次吞吐测速结果（1.255）：iPerf 页测完写、网络诊断页的下载/上传带宽
 * 两行读。存 filesDir/speedtest-last.json，只存展示串与时间/策略，
 * 网络诊断页不自动跑测速（防烧流量），只显示这一份。
 */
data class SpeedTestLast(
    val downText: String,
    val upText: String,
    val policyLabel: String,
    val timeMillis: Long,
)

object SpeedTestStore {
    private const val FILE_NAME = "speedtest-last.json"

    fun save(filesDir: File, last: SpeedTestLast) {
        // TB-S6：上下行全失败不覆盖上一份好结果（诊断页继续显示旧结果并
        // 带其时间戳）；没有旧结果时照常存失败串。时间戳始终随结果保存，
        // 诊断页已按 timeMillis 展示「上次 <时间>」。
        if (last.downText.startsWith("失败") && last.upText.startsWith("失败") &&
            load(filesDir) != null
        ) {
            return
        }
        runCatching {
            val obj = JSONObject().apply {
                put("downText", last.downText)
                put("upText", last.upText)
                put("policyLabel", last.policyLabel)
                put("timeMillis", last.timeMillis)
            }
            filesDir.mkdirs()
            val target = filesDir.resolve(FILE_NAME)
            val tmp = filesDir.resolve("$FILE_NAME.tmp")
            tmp.writeText(obj.toString())
            if (!tmp.renameTo(target)) {
                target.writeText(obj.toString())
                tmp.delete()
            }
        }
    }

    fun load(filesDir: File): SpeedTestLast? {
        val file = filesDir.resolve(FILE_NAME)
        if (!file.isFile) return null
        return runCatching {
            val obj = JSONObject(file.readText())
            val time = obj.optLong("timeMillis", 0L)
            if (time <= 0L) return null
            SpeedTestLast(
                downText = obj.optString("downText", "未测试"),
                upText = obj.optString("upText", "未测试"),
                policyLabel = obj.optString("policyLabel", ""),
                timeMillis = time,
            )
        }.getOrNull()
    }
}
