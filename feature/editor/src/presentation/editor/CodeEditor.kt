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

package com.suanran.dreambox.feature.editor.presentation.editor

import android.util.TypedValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.suanran.dreambox.feature.editor.presentation.language.TextMateInitializer
import com.suanran.dreambox.feature.editor.presentation.theme.EditorThemeManager
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.subscribeAlways
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber

private const val EDITOR_DEFAULT_TEXT_SIZE_SP = 14f

// ED-18: diagnostics parse the full content (JSON/YAML), so they are
// debounced instead of running on every keystroke.
private const val DIAGNOSTICS_DEBOUNCE_MS = 300L

@Suppress("TooGenericExceptionCaught")
@Composable
fun CodeEditor(
    state: CodeEditorState,
    modifier: Modifier = Modifier,
    onTextChange: ((String) -> Unit)? = null,
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val editorRef = remember { mutableStateOf<CodeEditor?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    Timber.d("CodeEditor: onPause")
                }
                Lifecycle.Event.ON_RESUME -> {
                    Timber.d("CodeEditor: onResume")
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            Timber.d("CodeEditor: Disposing...")
            lifecycleOwner.lifecycle.removeObserver(observer)
            editorRef.value?.let { editor ->
                try {
                    editor.release()
                } catch (error: Exception) { // fault barrier: best-effort Sora editor cleanup
                    Timber.e(error, "Failed to release editor")
                }
            }
            state.editor = null
            editorRef.value = null
        }
    }

    val editorThemeState = EditorThemeManager.rememberEditorTheme()
    LaunchedEffect(editorThemeState.isDark) {
        editorRef.value?.let { editor ->
            EditorThemeManager.updateTheme(editor, editorThemeState.isDark)
        }
    }

    LaunchedEffect(state.content) {
        val editor = editorRef.value
        if (editor != null && editor.text.toString() != state.content) {
            editor.setText(state.content)
        }
    }

    // ED-18: debounced diagnostics. Keying on content cancels the pending
    // run on every keystroke, and leaving composition cancels it outright,
    // so no parse outlives the editor. The full-content parse runs on
    // Dispatchers.Default; if content changes mid-parse the cancelled
    // withContext discards the stale result instead of applying it.
    LaunchedEffect(state.content, state.language) {
        delay(DIAGNOSTICS_DEBOUNCE_MS)
        val diagnostics = withContext(Dispatchers.Default) { state.computeDiagnostics() }
        state.applyDiagnostics(diagnostics)
    }

    AndroidView(
        factory = { ctx ->
            createCodeEditor(ctx, state, editorThemeState.isDark, onTextChange).also { editor ->
                state.editor = editor
                state.refreshHistoryState()
                editorRef.value = editor
            }
        },
        modifier = modifier,
        onRelease = { editor ->
            try {
                editor.release()
            } catch (error: Exception) { // fault barrier: best-effort Sora editor cleanup
                Timber.e(error, "Failed to release editor in onRelease")
            }
        },
    )
}

private fun createCodeEditor(
    context: android.content.Context,
    state: CodeEditorState,
    isDark: Boolean,
    onTextChange: ((String) -> Unit)?,
): CodeEditor {
    TextMateInitializer.initialize(context)

    return CodeEditor(context).apply {
        isEditable = !state.readOnly

        // Sora's default text size is quite large; pin a comfortable editor default (sp). Users can
        // still pinch-to-zoom from here.
        setTextSize(EDITOR_DEFAULT_TEXT_SIZE_SP)

        val font = EditorFontManager.getEditorTypeface(context)
        typefaceText = font
        typefaceLineNumber = font

        setLineNumberMarginLeft(
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                12f,
                context.resources.displayMetrics,
            )
        )

        setScrollBarEnabled(false)

        nonPrintablePaintingFlags = CodeEditor.FLAG_DRAW_LINE_SEPARATOR

        TextMateInitializer.setLanguage(this, state.language)

        EditorThemeManager.applyTheme(this, isDark)
        EditorThemeManager.updateTheme(this, isDark)

        setText(state.content)

        subscribeAlways<ContentChangeEvent> {
            state.syncContentFromEditor()

            // Diagnostics are debounced in the composable (ED-18), not run
            // synchronously per keystroke here.
            onTextChange?.invoke(state.content)
        }

        Timber.d("CodeEditor created: language=${state.language}, readOnly=${state.readOnly}")
    }
}
