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

package com.suanran.dreambox.runtime.service.config

import android.content.Context
import com.suanran.dreambox.core.Clash
import com.tencent.mmkv.MMKV

object CoreRuntimeConfig {
    private const val SETTINGS_STORE_ID = "settings"
    private const val CUSTOM_USER_AGENT_KEY = "customUserAgent"

    fun applyCustomUserAgentIfPresent(context: Context) {
        val settings = MMKV.mmkvWithID(SETTINGS_STORE_ID, MMKV.MULTI_PROCESS_MODE)
        val userAgent = settings.decodeString(CUSTOM_USER_AGENT_KEY, "").orEmpty()
        // D-44: always push the current value, including blank. Skipping a
        // cleared UA left the core using the previous custom UA until the
        // process restarted; the native setter treats "" as "no custom UA".
        Clash.setCustomUserAgent(userAgent)
    }
}
