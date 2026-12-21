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

package com.suanran.dreambox.feature.editor.presentation.screen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import com.suanran.dreambox.feature.editor.presentation.editor.CodeEditor
import com.suanran.dreambox.feature.editor.presentation.editor.rememberConfiguredCodeEditorState
import com.suanran.dreambox.feature.editor.presentation.format.CodeFormatter
import com.suanran.dreambox.feature.editor.presentation.format.FormatOutcome
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.dialog.AppConfirmDialog
import com.suanran.dreambox.presentation.component.navigation.SmallTopBar
import com.suanran.dreambox.presentation.editor.LanguageScope
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.ArrowLeft
import com.suanran.dreambox.presentation.icon.flycat.ArrowRight
import com.suanran.dreambox.presentation.icon.flycat.ListCollapse
import com.suanran.dreambox.presentation.icon.flycat.Save
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.UiDp
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text

@Composable
fun ConfigPreviewScreen(
    navigator: Navigator,
    title: String = FlyTxt.Component.Editor.ConfigPreview.Title,
    initialContent: String = "",
    language: LanguageScope = LanguageScope.Yaml,
    readOnly: Boolean = false,
    onSave: (suspend (String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    var isSaving by remember { mutableStateOf(false) }
    var showDiscardDialog by remember { mutableStateOf(false) }

    // ED-12: override editing now carries its configId in the route and the
    // navigation layer reloads the content / reconstructs the save callback
    // after process death, so this is only the fallback for sessions that
    // still arrive without a save callback (generic previews whose store was
    // lost, or an override config that no longer exists). Say so instead of
    // showing a blank editable page. Read-only previews legitimately have
    // no onSave and are unaffected.
    val sessionInvalid = !readOnly && onSave == null
    val effectiveReadOnly = readOnly || sessionInvalid

    // ED-09: no auto-format on open. JSON used to be reformatted immediately,
    // so changing one character rewrote the whole file on save; formatting
    // now only happens when the user explicitly taps the format button.
    val editorState =
        rememberConfiguredCodeEditorState(
            initialContent = initialContent,
            language = language,
            readOnly = effectiveReadOnly,
        )
    val scrollBehavior = MiuixScrollBehavior()

    // ED-11: system back must not silently discard unsaved edits, and must
    // not leave mid-save either.
    BackHandler(enabled = !sessionInvalid && (editorState.isModified || isSaving)) {
        if (isSaving) {
            context.toast(FlyTxt.Component.Editor.ConfigPreview.SavingPleaseWait)
        } else {
            showDiscardDialog = true
        }
    }

    AppConfirmDialog(
        show = showDiscardDialog,
        title = FlyTxt.Component.Editor.ConfigPreview.DiscardTitle,
        message = FlyTxt.Component.Editor.ConfigPreview.DiscardMessage,
        confirmText = FlyTxt.Component.Editor.ConfigPreview.Discard,
        onDismissRequest = { showDiscardDialog = false },
        onConfirm = {
            showDiscardDialog = false
            navigator.navigateUp()
        },
    )

    Scaffold(
        topBar = {
            SmallTopBar(
                title = title,
                scrollBehavior = scrollBehavior,
                navigationIcon = {
                    if (!effectiveReadOnly) Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp12)) {
                        IconButton(
                            onClick = { editorState.undo() },
                            enabled = editorState.canUndo(),
                        ) {
                            Icon(FlyCat.ArrowLeft, null)
                        }
                        IconButton(
                            onClick = { editorState.redo() },
                            enabled = editorState.canRedo(),
                        ) {
                            Icon(FlyCat.ArrowRight, null)
                        }
                    }
                },
                actions = {
                    if (!effectiveReadOnly) {
                    IconButton(
                        modifier = Modifier.padding(end = UiDp.dp12),
                        onClick = {
                            // ED-09: always give feedback; YAML/JS/Text have
                            // no lossless formatter and must not be silently
                            // rewritten or silently ignored.
                            when (editorState.format()) {
                                is FormatOutcome.Formatted -> Unit
                                FormatOutcome.AlreadyFormatted ->
                                    context.toast(FlyTxt.Component.Editor.ConfigPreview.AlreadyFormatted)
                                FormatOutcome.Unsupported -> context.toast(
                                    if (language == LanguageScope.Yaml) {
                                        FlyTxt.Component.Editor.ConfigPreview.YamlFormatDisabled
                                    } else {
                                        FlyTxt.Component.Editor.ConfigPreview.FormatUnavailable
                                    }
                                )
                                FormatOutcome.Invalid ->
                                    context.toast(FlyTxt.Component.Editor.ConfigPreview.CannotFormatInvalidJson)
                            }
                        },
                    ) {
                        Icon(FlyCat.ListCollapse, contentDescription = FlyTxt.Component.Editor.ConfigPreview.Format)
                    }
                    IconButton(
                        onClick = {
                            if (isSaving || onSave == null) return@IconButton
                            // ED-11: save a snapshot; input typed while the
                            // save runs is compared against it afterwards
                            // instead of being discarded with it.
                            val snapshot = editorState.content
                            // ED-03: validate before saving; invalid content is
                            // never handed to onSave, the editor stays open with
                            // the edits intact, and nothing is written to disk.
                            val validationError =
                                CodeFormatter.validationError(snapshot, language)
                            if (validationError != null) {
                                context.toast(
                                    "${FlyTxt.Component.Editor.ConfigPreview.SaveFailed}: $validationError"
                                )
                                return@IconButton
                            }
                            coroutineScope.launch {
                                isSaving = true
                                runCatching { onSave(snapshot) }
                                    .onSuccess {
                                        editorState.markSaved(snapshot)
                                        if (editorState.content == snapshot) {
                                            navigator.navigateUp()
                                        } else {
                                            // Newer edits arrived during the
                                            // save; stay so they are not lost.
                                            context.toast(FlyTxt.Component.Editor.ConfigPreview.SavedNewerChangesUnsaved)
                                        }
                                    }
                                    .onFailure { context.toast(it.message ?: FlyTxt.Component.Editor.ConfigPreview.SaveFailed) }
                                isSaving = false
                            }
                        },
                        enabled = onSave != null && editorState.isModified && !isSaving,
                    ) {
                        Icon(FlyCat.Save, contentDescription = FlyTxt.Component.Editor.ConfigPreview.Save)
                    }
                    }
                },
            )
        }
    ) { paddingValues ->
        Box(modifier = Modifier.padding(paddingValues)) {
            if (sessionInvalid) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(UiDp.dp24),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = FlyTxt.Component.Editor.ConfigPreview.SessionExpired,
                        textAlign = TextAlign.Center,
                    )
                    Button(
                        modifier = Modifier.padding(top = UiDp.dp16),
                        onClick = { navigator.navigateUp() },
                    ) {
                        Text(FlyTxt.Component.Editor.ConfigPreview.GoBack)
                    }
                }
            } else {
                CodeEditor(state = editorState, modifier = Modifier.fillMaxSize())
            }
        }
    }
}
