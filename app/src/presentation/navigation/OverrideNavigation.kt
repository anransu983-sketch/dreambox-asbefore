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

package com.suanran.dreambox.presentation.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.feature.editor.presentation.screen.ConfigPreviewScreen
import com.suanran.dreambox.feature.override.presentation.screen.OverrideListScreen
import com.suanran.dreambox.feature.override.presentation.viewmodel.OverrideConfigViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.editor.LanguageScope
import com.suanran.dreambox.presentation.state.OverrideEditorStore
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.Text

@Composable
fun OverrideScreen(navigator: Navigator) {
    val overrideConfigViewModel: OverrideConfigViewModel = koinInject()
    val scope = rememberCoroutineScope()

    OverrideListScreen(
        onNavigateBack = { navigator.pop() },
        onOpenCodeEditor = { config: OverrideConfig ->
            scope.launch {
                val content = overrideConfigViewModel.getConfigContent(config.id) ?: config.content
                // ED-12: the store is only a fast path now. The route carries
                // the configId and the store persists the session descriptor,
                // so the session can be rebuilt if the process is recycled
                // while the editor is open.
                OverrideEditorStore.setupConfigPreview(
                    title = config.name,
                    content = content,
                    language = config.contentType.toLanguageScope(),
                    callback = saveCallback(overrideConfigViewModel, config.id),
                    configId = config.id,
                )
                navigator.push(Route.OverrideEditor(config.id))
            }
        }
    )
}

/**
 * Editor route. With a [configId] this is override editing (ED-12): if the
 * in-process store still holds this config's session it is used as-is,
 * otherwise (process death, store overwritten) the content is reloaded by
 * configId and the save callback is reconstructed, restoring save ability.
 * Only when the config itself is gone does the editor fall back to its
 * session-expired prompt. Without a [configId] this is the legacy generic
 * preview (custom routing / profile config) served from the store.
 */
@Composable
fun OverrideConfigPreviewRoute(navigator: Navigator, configId: String? = null) {
    if (configId == null) {
        ConfigPreviewScreen(
            navigator = navigator,
            title = OverrideEditorStore.configPreviewTitle,
            initialContent = OverrideEditorStore.configPreviewContent,
            language = OverrideEditorStore.configPreviewLanguage,
            onSave = OverrideEditorStore.configPreviewCallback,
        )
    } else {
        OverrideEditorRoute(navigator, configId)
    }
}

@Composable
private fun OverrideEditorRoute(navigator: Navigator, configId: String) {
    val overrideConfigViewModel: OverrideConfigViewModel = koinInject()

    // Normal exit clears the persisted descriptor; process death does not run
    // onDispose, so the descriptor survives exactly when it is needed.
    DisposableEffect(configId) {
        onDispose {
            if (OverrideEditorStore.configPreviewConfigId == configId) {
                OverrideEditorStore.clearConfigPreview()
            }
        }
    }

    // Snapshot the session once per configId: feeding live store values into
    // the editor would recreate its state (remember(initialContent, ...))
    // and drop in-progress edits if the store changed underneath it.
    var session by remember(configId) {
        mutableStateOf<EditorSession?>(
            if (OverrideEditorStore.configPreviewConfigId == configId &&
                OverrideEditorStore.configPreviewCallback != null
            ) {
                EditorSession.Ready(
                    title = OverrideEditorStore.configPreviewTitle,
                    content = OverrideEditorStore.configPreviewContent,
                    language = OverrideEditorStore.configPreviewLanguage,
                )
            } else {
                EditorSession.Loading
            }
        )
    }

    LaunchedEffect(configId) {
        if (session is EditorSession.Ready) return@LaunchedEffect
        val loaded = overrideConfigViewModel.loadConfigForEdit(configId)
        session = if (loaded == null) {
            EditorSession.Unavailable
        } else {
            val (config, content) = loaded
            val language = config.contentType.toLanguageScope()
            // Re-seed the store (and its persisted descriptor) so later
            // recompositions / pane migrations see a consistent session.
            OverrideEditorStore.setupConfigPreview(
                title = config.name,
                content = content,
                language = language,
                callback = saveCallback(overrideConfigViewModel, configId),
                configId = configId,
            )
            EditorSession.Ready(title = config.name, content = content, language = language)
        }
    }

    when (val current = session) {
        null -> Box(modifier = Modifier.fillMaxSize())

        EditorSession.Loading -> Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(FlyTxt.Component.Editor.ConfigPreview.Loading)
        }

        EditorSession.Unavailable -> ConfigPreviewScreen(
            navigator = navigator,
            // The config is gone; keep the persisted title if we have one and
            // let the editor's session-expired fallback explain (onSave null).
            title = OverrideEditorStore.persistedSessionFor(configId)?.title
                ?: FlyTxt.Component.Editor.ConfigPreview.Title,
            initialContent = "",
            language = OverrideEditorStore.persistedSessionFor(configId)?.language
                ?: LanguageScope.Yaml,
            onSave = null,
        )

        is EditorSession.Ready -> ConfigPreviewScreen(
            navigator = navigator,
            title = current.title,
            initialContent = current.content,
            language = current.language,
            onSave = saveCallback(overrideConfigViewModel, configId),
        )
    }
}

private sealed interface EditorSession {
    data object Loading : EditorSession

    data object Unavailable : EditorSession

    data class Ready(
        val title: String,
        val content: String,
        val language: LanguageScope,
    ) : EditorSession
}

private fun saveCallback(
    viewModel: OverrideConfigViewModel,
    configId: String,
): suspend (String) -> Unit = { savedContent ->
    if (!viewModel.saveConfigContent(configId, savedContent)) {
        error(FlyTxt.Override.Error.SaveFailed)
    }
}

private fun OverrideContentType.toLanguageScope(): LanguageScope =
    when (this) {
        OverrideContentType.Yaml -> LanguageScope.Yaml
        OverrideContentType.JavaScript -> LanguageScope.JavaScript
    }
