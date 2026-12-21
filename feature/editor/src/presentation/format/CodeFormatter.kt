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

package com.suanran.dreambox.feature.editor.presentation.format

import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.editor.LanguageScope
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * ED-09: distinguishable format outcomes so the UI can tell the user what
 * happened instead of silently doing nothing (JS/Text) or silently rewriting
 * content (the old YAML/JSON formatters).
 */
sealed class FormatOutcome {
    data class Formatted(val content: String) : FormatOutcome()
    object AlreadyFormatted : FormatOutcome()
    object Unsupported : FormatOutcome()
    object Invalid : FormatOutcome()
}

object CodeFormatter {
    /**
     * ED-09: YAML is deliberately not formatted. The old implementation
     * trimmed trailing whitespace on every line and collapsed 3+ blank lines,
     * which corrupts literal block scalars (`|`), where trailing spaces and
     * blank lines are content, and rewrote CRLF line endings. There is no
     * lossless text-level YAML formatter available here, so formatting YAML
     * (like JavaScript/Text, which never had a formatter) reports
     * [FormatOutcome.Unsupported] and leaves the content untouched.
     */
    fun format(content: String, language: LanguageScope): FormatOutcome =
        when (language) {
            LanguageScope.Json -> formatJson(content)
            LanguageScope.Yaml,
            LanguageScope.JavaScript,
            LanguageScope.Text -> FormatOutcome.Unsupported
        }

    fun validate(content: String, language: LanguageScope): Boolean =
        validationError(content, language) == null

    /**
     * ED-03: real syntax check before saving. YAML is parsed with
     * snakeyaml-engine through [YamlCodec] (`:core` already depends on it and
     * this module already depends on `:core`, so no new dependency is needed).
     * Blank YAML/JavaScript is rejected: clearing an override and saving must
     * not silently persist an empty config. JavaScript has no parser available
     * in this module, so only the blank check applies there.
     *
     * @return a human-readable error, or null when [content] is acceptable.
     */
    fun validationError(content: String, language: LanguageScope): String? =
        when (language) {
            LanguageScope.Json ->
                if (validateJson(content)) null else FlyTxt.Editor.Diagnostic.InvalidJson
            LanguageScope.Yaml ->
                if (content.isBlank()) {
                    FlyTxt.Editor.Diagnostic.YamlEmpty
                } else {
                    runCatching { YamlCodec.loadValue(content) }
                        .fold(
                            onSuccess = { if (it == null) FlyTxt.Editor.Diagnostic.YamlEmpty else null },
                            onFailure = {
                                it.message?.lineSequence()?.firstOrNull() ?: FlyTxt.Editor.Diagnostic.InvalidYaml
                            },
                        )
                }
            LanguageScope.JavaScript ->
                if (content.isBlank()) FlyTxt.Editor.Diagnostic.JavaScriptEmpty else null
            LanguageScope.Text -> null
        }

    /**
     * ED-09: lossless JSON re-indent. The old `JSONObject.toString(2)` path
     * dropped duplicate keys, reordered keys and could lose big-integer
     * precision. This only rewrites whitespace outside string literals, so
     * key order, duplicate keys and number lexemes are preserved verbatim.
     * Syntax is still checked with org.json first; anything it rejects (or
     * trailing garbage after the root value, which org.json tolerates) is
     * reported [FormatOutcome.Invalid] and left untouched.
     */
    private fun formatJson(content: String): FormatOutcome {
        val trimmed = content.trim()
        try {
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> return FormatOutcome.Invalid
            }
        } catch (_: JSONException) {
            return FormatOutcome.Invalid
        }
        val formatted = reindentJson(content) ?: return FormatOutcome.Invalid
        return if (formatted == content) {
            FormatOutcome.AlreadyFormatted
        } else {
            FormatOutcome.Formatted(formatted)
        }
    }

    private fun reindentJson(content: String): String? {
        val out = StringBuilder(content.length + 16)
        var depth = 0
        var rootClosed = false
        var i = 0
        fun newlineIndent() {
            out.append('\n')
            repeat(depth) { out.append("  ") }
        }
        while (i < content.length) {
            val c = content[i]
            when {
                c.isWhitespace() -> i++
                rootClosed -> return null // trailing garbage after the root value
                c == '"' || c == '\'' -> {
                    // Copy the string literal verbatim (org.json tolerates
                    // single-quoted strings, so handle both quote kinds).
                    out.append(c)
                    i++
                    while (i < content.length) {
                        val s = content[i]
                        out.append(s)
                        i++
                        if (s == '\\' && i < content.length) {
                            out.append(content[i])
                            i++
                        } else if (s == c) {
                            break
                        }
                    }
                }
                c == '{' || c == '[' -> {
                    val close = if (c == '{') '}' else ']'
                    var j = i + 1
                    while (j < content.length && content[j].isWhitespace()) j++
                    if (j < content.length && content[j] == close) {
                        out.append(c).append(close)
                        i = j + 1
                        if (depth == 0) rootClosed = true
                    } else {
                        out.append(c)
                        depth++
                        newlineIndent()
                        i++
                    }
                }
                c == '}' || c == ']' -> {
                    depth--
                    if (depth < 0) return null
                    newlineIndent()
                    out.append(c)
                    i++
                    if (depth == 0) rootClosed = true
                }
                c == ',' -> {
                    out.append(c)
                    newlineIndent()
                    i++
                }
                c == ':' -> {
                    out.append(": ")
                    i++
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return if (depth == 0 && rootClosed) out.toString() else null
    }

    private fun validateJson(content: String): Boolean {
        return try {
            val trimmed = content.trim()
            when {
                trimmed.startsWith("{") -> JSONObject(trimmed)
                trimmed.startsWith("[") -> JSONArray(trimmed)
                else -> return false
            }
            true
        } catch (_: JSONException) {
            false
        }
    }
}
