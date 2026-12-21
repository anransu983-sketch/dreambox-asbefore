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

package com.suanran.dreambox.feature.editor.presentation.diagnostic

import com.suanran.dreambox.locale.FlyTxt
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticDetail
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticRegion
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticsContainer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber

object JsonDiagnosticsProvider {
    @Suppress("TooGenericExceptionCaught")
    fun analyze(content: String): DiagnosticsContainer {
        val container = DiagnosticsContainer()

        // ED-10: blank content is an error, consistent with
        // CodeFormatter.validateJson which rejects it. Previously this
        // returned no diagnostic, so an emptied editor looked valid.
        if (content.isBlank()) {
            container.addDiagnostic(
                DiagnosticRegion(
                    0,
                    content.length.coerceAtMost(1),
                    DiagnosticRegion.SEVERITY_ERROR,
                    0,
                    DiagnosticDetail(
                        briefMessage = FlyTxt.Editor.JsonDiagnostic.FormatError,
                        detailedMessage = FlyTxt.Editor.Diagnostic.JsonEmpty,
                    ),
                )
            )
            return container
        }

        // ED-10: org.json error positions are relative to the trimmed text;
        // remember the leading-whitespace offset so the underline lands on
        // the right character in the untrimmed editor content.
        val leadingWhitespace = content.indexOfFirst { !it.isWhitespace() }
        val trimmed = content.trim()

        try {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> {
                    container.addDiagnostic(
                        DiagnosticRegion(
                            leadingWhitespace,
                            (leadingWhitespace + 1).coerceAtMost(content.length),
                            DiagnosticRegion.SEVERITY_ERROR,
                            0,
                            DiagnosticDetail(
                                briefMessage = FlyTxt.Editor.JsonDiagnostic.FormatError,
                                detailedMessage = FlyTxt.Editor.JsonDiagnostic.MustStartWithBraceOrBracket,
                            ),
                        )
                    )
                }
            }
        } catch (error: JSONException) {
            container.addDiagnostic(parseJsonException(error, content, leadingWhitespace))
        } catch (error: Exception) { // fault barrier: diagnostics must never crash the editor
            // ED-22: do not log the throwable; org.json messages can embed a
            // fragment of the source (possibly a token) after "of ...".
            Timber.w("JSON analysis failed")
        }

        return container
    }

    private fun parseJsonException(
        error: JSONException,
        content: String,
        leadingWhitespace: Int,
    ): DiagnosticRegion {
        val message = error.message.orEmpty()

        val indexPattern = "character (\\d+)".toRegex()
        val match = indexPattern.find(message)

        // Position is relative to the trimmed text; shift it back into
        // editor coordinates (ED-10).
        val errorIndex = (match?.groupValues?.get(1)?.toIntOrNull() ?: 0) + leadingWhitespace

        val safeIndex = errorIndex.coerceIn(0, (content.length - 1).coerceAtLeast(0))
        val endIndex = (safeIndex + 1).coerceAtMost(content.length)

        return DiagnosticRegion(
            safeIndex,
            endIndex,
            DiagnosticRegion.SEVERITY_ERROR,
            0,
            DiagnosticDetail(
                briefMessage = FlyTxt.Editor.JsonDiagnostic.SyntaxError,
                detailedMessage = formatErrorMessage(message, content, safeIndex),
            ),
        )
    }

    /**
     * ED-22: fixed wording only. The raw org.json message is never shown: it
     * can embed a fragment of the source text. Line/column are derived from
     * the error offset instead. (The old "Duplicate" branch was dead code:
     * org.json silently overwrites duplicate keys instead of throwing.)
     */
    private fun formatErrorMessage(message: String, content: String, errorIndex: Int): String {
        val category = when {
            message.contains("Unterminated") -> FlyTxt.Editor.JsonDiagnostic.UnterminatedStringOrObject
            message.contains("Expected") -> FlyTxt.Editor.Diagnostic.UnexpectedToken
            message.contains("No value") -> FlyTxt.Editor.JsonDiagnostic.MissingValue
            else -> FlyTxt.Editor.JsonDiagnostic.SyntaxError
        }
        val before = content.substring(0, errorIndex.coerceAtMost(content.length))
        val line = before.count { it == '\n' } + 1
        val column = errorIndex - before.lastIndexOf('\n')
        return FlyTxt.Editor.Diagnostic.AtLineColumn.format(category, line, column)
    }
}
