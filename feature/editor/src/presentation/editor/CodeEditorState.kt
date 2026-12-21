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

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suanran.dreambox.feature.editor.presentation.diagnostic.JsonDiagnosticsProvider
import com.suanran.dreambox.feature.editor.presentation.diagnostic.SyntaxDiagnosticsProvider
import com.suanran.dreambox.feature.editor.presentation.format.CodeFormatter
import com.suanran.dreambox.feature.editor.presentation.format.FormatOutcome
import com.suanran.dreambox.presentation.editor.LanguageScope
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticsContainer
import io.github.rosemoe.sora.widget.CodeEditor

class CodeEditorState(
    initialContent: String = "",
    val language: LanguageScope = LanguageScope.Yaml,
    val readOnly: Boolean = false,
    val showLineNumbers: Boolean = true,
    val wordWrap: Boolean = false,
) {
    var editor: CodeEditor? by mutableStateOf(null)
        internal set

    private var canUndoState: Boolean by mutableStateOf(false)
    private var canRedoState: Boolean by mutableStateOf(false)

    var content: String by mutableStateOf(initialContent)
        private set

    /**
     * ED-20: the last saved (or initially loaded) content. [isModified] is
     * derived from it, so editing back to the original text — including via
     * undo — clears the modified flag instead of leaving Save lit forever.
     */
    private var baselineContent: String by mutableStateOf(initialContent)

    val isModified: Boolean
        get() = content != baselineContent

    fun syncContentFromEditor() {
        editor?.text?.toString()?.let { editorContent ->
            if (content != editorContent) {
                content = editorContent
            }
        }
        refreshHistoryState()
    }

    /**
     * ED-11: mark exactly [savedContent] (the snapshot handed to onSave) as
     * saved. Anything typed while the save was in flight still differs from
     * the new baseline, so it stays modified instead of being swallowed by
     * an unconditional reset.
     */
    fun markSaved(savedContent: String) {
        baselineContent = savedContent
    }

    fun undo() {
        editor?.undo()
        syncContentFromEditor()
    }

    fun redo() {
        editor?.redo()
        syncContentFromEditor()
    }

    fun canUndo(): Boolean = canUndoState

    fun canRedo(): Boolean = canRedoState

    internal fun refreshHistoryState() {
        canUndoState = editor?.canUndo() == true
        canRedoState = editor?.canRedo() == true
    }

    /** ED-09: returns a distinguishable outcome so the UI can give feedback. */
    fun format(): FormatOutcome {
        val outcome = CodeFormatter.format(content, language)
        if (outcome is FormatOutcome.Formatted) {
            content = outcome.content
            editor?.setText(outcome.content)
        }
        return outcome
    }

    fun validate(): Boolean = CodeFormatter.validate(content, language)

    /**
     * ED-10: every language gets diagnostics now — JSON via org.json, YAML
     * via a real YamlCodec parse, JavaScript via a balance check. This
     * parses the full content, so callers debounce it and run it off the
     * main thread (see CodeEditor, ED-18), then [applyDiagnostics] on main.
     */
    fun computeDiagnostics(): DiagnosticsContainer? = when (language) {
        LanguageScope.Json -> JsonDiagnosticsProvider.analyze(content)
        LanguageScope.Yaml -> SyntaxDiagnosticsProvider.analyzeYaml(content)
        LanguageScope.JavaScript -> SyntaxDiagnosticsProvider.analyzeJavaScript(content)
        LanguageScope.Text -> null
    }

    fun applyDiagnostics(diagnostics: DiagnosticsContainer?) {
        editor?.diagnostics = diagnostics
    }
}
