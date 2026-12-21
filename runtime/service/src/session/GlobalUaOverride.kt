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
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.runtime.service.session

import com.suanran.dreambox.core.model.OverrideSpec
import com.tencent.mmkv.MMKV
import java.io.File
import java.io.IOException

/**
 * Injects app-level `global-ua` into the compile override chain so core provider refresh uses the
 * same User-Agent as Kotlin subscription downloads. Always appended last so it beats subscription
 * and user override values; not gated by disable-all.
 */
object GlobalUaOverride {
    const val FILE_NAME = "__global_ua_override__.yaml"
    private const val SETTINGS_STORE_ID = "settings"
    private const val CUSTOM_USER_AGENT_KEY = "customUserAgent"

    fun buildYaml(userAgent: String = resolveUserAgent()): String {
        if (userAgent.isBlank()) return ""
        // YAML 双引号标量完整转义（A-45）：除反斜杠/引号外，tab 与全部
        // 控制字符（含 DEL、NEL、行分隔符）也必须转义，否则生成的 YAML
        // 可能解析失败、整份配置被拒载。
        val escaped = buildString(userAgent.length) {
            for (ch in userAgent) {
                when {
                    ch == '\\' -> append("\\\\")
                    ch == '"' -> append("\\\"")
                    ch == '\n' -> append("\\n")
                    ch == '\r' -> append("\\r")
                    ch == '\t' -> append("\\t")
                    ch.code < 0x20 || ch.code == 0x7f -> append("\\x%02X".format(ch.code))
                    ch.code == 0x85 -> append("\\N")
                    ch.code == 0x2028 -> append("\\L")
                    ch.code == 0x2029 -> append("\\P")
                    else -> append(ch)
                }
            }
        }
        return "global-ua: \"$escaped\"\n"
    }

    fun materialize(
        dir: File,
        userAgent: String = resolveUserAgent(),
    ): OverrideSpec {
        dir.mkdirs()
        val file = File(dir, FILE_NAME)
        writeAtomically(file, buildYaml(userAgent))
        return OverrideSpec(path = file.absolutePath, ext = "yaml")
    }

    /** tmp+rename 原子写，避免并发编译读到半截文件（A-17）。 */
    private fun writeAtomically(file: File, text: String) {
        val dir = file.parentFile
        dir?.mkdirs()
        val tmp = File.createTempFile(file.name + ".", ".tmp", dir)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) throw IOException("atomic rename failed for ${file.name}")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun resolveUserAgent(): String {
        val settings = MMKV.mmkvWithID(SETTINGS_STORE_ID, MMKV.MULTI_PROCESS_MODE)
        return settings.decodeString(CUSTOM_USER_AGENT_KEY, "").orEmpty()
    }
}
