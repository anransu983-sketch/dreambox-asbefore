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

package com.suanran.dreambox.presentation.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suanran.dreambox.presentation.editor.LanguageScope
import com.tencent.mmkv.MMKV

/**
 * Hand-off for the generic editor preview, plus the ED-12 persisted
 * descriptor of the current override-editing session.
 *
 * The in-memory fields alone die with the process: after process death the
 * editor came back blank with no save callback. For override editing the
 * route now carries the configId (Route.OverrideEditor) and this store
 * persists the session descriptor (configId/title/language — never the
 * content, which is reloaded from the override repository by configId, and
 * never the callback, which the navigation layer reconstructs from the
 * configId). Generic previews (custom routing / profile config, no
 * configId) clear the persisted descriptor so a stale override session is
 * never mistaken for the current one.
 */
object OverrideEditorStore {
    private const val MMKV_ID = "override_editor_session"
    private const val KEY_CONFIG_ID = "config_id"
    private const val KEY_TITLE = "title"
    private const val KEY_LANGUAGE = "language"

    /** Persisted override-editing session descriptor (ED-12). */
    data class PersistedSession(
        val configId: String,
        val title: String,
        val language: LanguageScope,
    )

    var configPreviewConfigId by mutableStateOf<String?>(null)
        private set

    var configPreviewTitle by mutableStateOf("")
        private set

    var configPreviewContent by mutableStateOf("")
        private set

    var configPreviewLanguage by mutableStateOf(LanguageScope.Yaml)
        private set

    var configPreviewCallback by mutableStateOf<(suspend (String) -> Unit)?>(null)
        private set

    fun setupConfigPreview(
        title: String,
        content: String,
        language: LanguageScope,
        callback: (suspend (String) -> Unit)?,
        configId: String? = null,
    ) {
        configPreviewTitle = title
        configPreviewContent = content
        configPreviewLanguage = language
        configPreviewCallback = callback
        configPreviewConfigId = configId
        if (configId != null) {
            persistSession(PersistedSession(configId, title, language))
        } else {
            clearPersistedSession()
        }
    }

    fun clearConfigPreview() {
        configPreviewTitle = ""
        configPreviewContent = ""
        configPreviewLanguage = LanguageScope.Yaml
        configPreviewCallback = null
        configPreviewConfigId = null
        clearPersistedSession()
    }

    /**
     * The persisted descriptor for [configId], or null when there is none or
     * it belongs to a different config. Used after process death to restore
     * title/language while the content is reloaded by configId.
     */
    fun persistedSessionFor(configId: String): PersistedSession? {
        val session = readPersistedSession() ?: return null
        return session.takeIf { it.configId == configId }
    }

    private fun persistSession(session: PersistedSession) {
        // MMKV is initialised in App.onCreate; guard so previews/tests that
        // never initialised it degrade to the old in-memory-only behaviour
        // instead of crashing the editor hand-off.
        runCatching {
            MMKV.mmkvWithID(MMKV_ID).apply {
                encode(KEY_CONFIG_ID, session.configId)
                encode(KEY_TITLE, session.title)
                encode(KEY_LANGUAGE, session.language.name)
            }
        }
    }

    private fun readPersistedSession(): PersistedSession? =
        runCatching {
            val mmkv = MMKV.mmkvWithID(MMKV_ID)
            val configId = mmkv.decodeString(KEY_CONFIG_ID)?.takeIf { it.isNotBlank() }
                ?: return@runCatching null
            PersistedSession(
                configId = configId,
                title = mmkv.decodeString(KEY_TITLE).orEmpty(),
                language = mmkv.decodeString(KEY_LANGUAGE)
                    ?.let { name -> LanguageScope.entries.firstOrNull { it.name == name } }
                    ?: LanguageScope.Yaml,
            )
        }.getOrNull()

    private fun clearPersistedSession() {
        runCatching {
            MMKV.mmkvWithID(MMKV_ID).apply {
                remove(KEY_CONFIG_ID)
                remove(KEY_TITLE)
                remove(KEY_LANGUAGE)
            }
        }
    }
}
