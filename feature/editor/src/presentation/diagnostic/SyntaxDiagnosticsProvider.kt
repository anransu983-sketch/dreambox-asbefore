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

import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.locale.FlyTxt
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticDetail
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticRegion
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticsContainer

/**
 * ED-10: YAML and JavaScript previously got no diagnostics at all, even
 * though overrides only come in those two languages.
 *
 * YAML is really parsed with [YamlCodec] (snakeyaml-engine via `:core`).
 * JavaScript has no parser available in this module, so it only gets a
 * bracket/quote/comment balance check; the diagnostic wording says so
 * instead of pretending to be a full parse. Save-time validation
 * (CodeFormatter.validationError) remains the authoritative gate.
 *
 * ED-22: diagnostic details are fixed wording plus line/column. Raw parser
 * messages are never surfaced, because they can embed a fragment of the
 * source (possibly a token).
 */
object SyntaxDiagnosticsProvider {

    @Suppress("TooGenericExceptionCaught")
    fun analyzeYaml(content: String): DiagnosticsContainer {
        val container = DiagnosticsContainer()
        if (content.isBlank()) {
            container.addDiagnostic(errorAt(content, 0, FlyTxt.Editor.Diagnostic.YamlSyntaxError, FlyTxt.Editor.Diagnostic.YamlEmpty))
            return container
        }
        try {
            if (YamlCodec.loadValue(content) == null) {
                container.addDiagnostic(errorAt(content, 0, FlyTxt.Editor.Diagnostic.YamlSyntaxError, FlyTxt.Editor.Diagnostic.YamlEmpty))
            }
        } catch (error: Exception) { // fault barrier: diagnostics must never crash the editor
            container.addDiagnostic(yamlErrorDiagnostic(content, error.message))
        }
        return container
    }

    private fun yamlErrorDiagnostic(content: String, message: String?): DiagnosticRegion {
        // snakeyaml messages carry "..., line N, column M:" markers (the
        // last one is where parsing actually failed). Extract only the
        // numbers; the rest of the message may quote the source text.
        val marker = Regex("""line (\d+), column (\d+)""")
            .findAll(message.orEmpty())
            .lastOrNull()
        if (marker == null) {
            return DiagnosticRegion(
                0,
                content.length,
                DiagnosticRegion.SEVERITY_ERROR,
                0,
                DiagnosticDetail(
                    briefMessage = FlyTxt.Editor.Diagnostic.YamlSyntaxError,
                    detailedMessage = FlyTxt.Editor.Diagnostic.InvalidYaml,
                ),
            )
        }
        val line = marker.groupValues[1].toIntOrNull() ?: 1
        val column = marker.groupValues[2].toIntOrNull() ?: 1
        val offset = offsetOf(content, line, column)
        return errorAt(content, offset, FlyTxt.Editor.Diagnostic.YamlSyntaxError, FlyTxt.Editor.Diagnostic.InvalidYamlAt.format(line, column))
    }

    fun analyzeJavaScript(content: String): DiagnosticsContainer {
        val container = DiagnosticsContainer()
        if (content.isBlank()) {
            container.addDiagnostic(
                errorAt(content, 0, FlyTxt.Editor.Diagnostic.JavaScriptSyntaxCheck, FlyTxt.Editor.Diagnostic.JavaScriptEmpty)
            )
            return container
        }
        JsBalanceChecker(content).check()?.let { (index, problem) ->
            val (line, column) = lineColumnOf(content, index)
            container.addDiagnostic(
                errorAt(
                    content,
                    index,
                    FlyTxt.Editor.Diagnostic.JavaScriptSyntaxCheck,
                    FlyTxt.Editor.Diagnostic.JavaScriptProblemAt.format(problem, line, column),
                )
            )
        }
        return container
    }

    private fun errorAt(
        content: String,
        index: Int,
        brief: String,
        detail: String,
    ): DiagnosticRegion {
        val safeIndex = index.coerceIn(0, (content.length - 1).coerceAtLeast(0))
        return DiagnosticRegion(
            safeIndex,
            (safeIndex + 1).coerceAtMost(content.length),
            DiagnosticRegion.SEVERITY_ERROR,
            0,
            DiagnosticDetail(briefMessage = brief, detailedMessage = detail),
        )
    }

    private fun offsetOf(content: String, line: Int, column: Int): Int {
        var currentLine = 1
        var lineStart = 0
        var i = 0
        while (i < content.length && currentLine < line) {
            if (content[i] == '\n') {
                currentLine++
                lineStart = i + 1
            }
            i++
        }
        if (currentLine < line) return (content.length - 1).coerceAtLeast(0)
        var lineEnd = content.indexOf('\n', lineStart)
        if (lineEnd < 0) lineEnd = content.length
        return (lineStart + (column - 1).coerceAtLeast(0)).coerceAtMost((lineEnd - 1).coerceAtLeast(lineStart))
    }

    private fun lineColumnOf(content: String, index: Int): Pair<Int, Int> {
        val before = content.substring(0, index.coerceIn(0, content.length))
        val line = before.count { it == '\n' } + 1
        val column = index - before.lastIndexOf('\n')
        return line to column
    }
}

/**
 * Lightweight JavaScript balance check: brackets, string/template literals,
 * comments and (heuristically) regex literals. Returns the first problem as
 * (offset, description), or null when everything balances. This is not a
 * parser and cannot catch grammar errors.
 */
private class JsBalanceChecker(private val content: String) {
    private enum class State { NORMAL, SINGLE_QUOTE, DOUBLE_QUOTE, TEMPLATE, LINE_COMMENT, BLOCK_COMMENT, REGEX }

    private data class Frame(val opener: Char, val index: Int)

    private val stack = ArrayDeque<Frame>()
    private var state = State.NORMAL
    private var stateStart = 0
    private var regexInClass = false

    // Previous significant token, for telling `/regex/` from division.
    // 'a' is a sentinel meaning "a value just ended" (identifier, number,
    // string, `)`, `]`), after which `/` must be division.
    private var lastSignificant: Char? = null
    private var lastWord: String = ""
    private val currentWord = StringBuilder()

    fun check(): Pair<Int, String>? {
        var i = 0
        while (i < content.length) {
            val c = content[i]
            val next = content.getOrNull(i + 1)
            when (state) {
                State.SINGLE_QUOTE, State.DOUBLE_QUOTE -> {
                    val quote = if (state == State.SINGLE_QUOTE) '\'' else '"'
                    when {
                        c == '\\' -> i++
                        c == quote -> {
                            state = State.NORMAL
                            lastSignificant = 'a'
                            lastWord = ""
                        }
                        c == '\n' -> return stateStart to FlyTxt.Editor.Diagnostic.UnterminatedString
                    }
                }
                State.TEMPLATE -> {
                    when {
                        c == '\\' -> i++
                        c == '`' -> {
                            state = State.NORMAL
                            lastSignificant = 'a'
                            lastWord = ""
                        }
                        c == '$' && next == '{' -> {
                            stack.addLast(Frame('T', stateStart))
                            state = State.NORMAL
                            lastSignificant = '('
                            lastWord = ""
                            i++
                        }
                    }
                }
                State.LINE_COMMENT -> if (c == '\n') state = State.NORMAL
                State.BLOCK_COMMENT -> if (c == '*' && next == '/') {
                    state = State.NORMAL
                    i++
                }
                State.REGEX -> {
                    when {
                        c == '\\' -> i++
                        c == '[' -> regexInClass = true
                        c == ']' -> regexInClass = false
                        c == '/' && !regexInClass -> {
                            state = State.NORMAL
                            lastSignificant = 'a'
                            lastWord = ""
                        }
                        c == '\n' -> return stateStart to FlyTxt.Editor.Diagnostic.UnterminatedRegex
                    }
                }
                State.NORMAL -> {
                    val problem = stepNormal(c, next, i)
                    if (problem != null) return problem
                    if (state != State.NORMAL && c == '/' && (next == '/' || next == '*')) {
                        // stepNormal consumed a two-char opener (//, /*).
                        i++
                    }
                }
            }
            i++
        }
        return when (state) {
            State.SINGLE_QUOTE, State.DOUBLE_QUOTE -> stateStart to FlyTxt.Editor.Diagnostic.UnterminatedString
            State.TEMPLATE -> stateStart to FlyTxt.Editor.Diagnostic.UnterminatedTemplate
            State.BLOCK_COMMENT -> stateStart to FlyTxt.Editor.Diagnostic.UnterminatedBlockComment
            State.REGEX -> stateStart to FlyTxt.Editor.Diagnostic.UnterminatedRegex
            else -> stack.firstOrNull()?.let { frame ->
                if (frame.opener == 'T') {
                    frame.index to FlyTxt.Editor.Diagnostic.UnterminatedTemplate
                } else {
                    frame.index to FlyTxt.Editor.Diagnostic.Unclosed.format(frame.opener.toString())
                }
            }
        }
    }

    private fun stepNormal(c: Char, next: Char?, i: Int): Pair<Int, String>? {
        if (c.isLetterOrDigit() || c == '_' || c == '$') {
            currentWord.append(c)
            lastSignificant = 'a'
            return null
        }
        if (currentWord.isNotEmpty()) {
            lastWord = currentWord.toString()
            currentWord.clear()
        }
        if (c.isWhitespace()) return null
        when (c) {
            '\'', '"' -> {
                state = if (c == '\'') State.SINGLE_QUOTE else State.DOUBLE_QUOTE
                stateStart = i
            }
            '`' -> {
                state = State.TEMPLATE
                stateStart = i
            }
            '/' -> when {
                next == '/' -> {
                    state = State.LINE_COMMENT
                    stateStart = i
                }
                next == '*' -> {
                    state = State.BLOCK_COMMENT
                    stateStart = i
                }
                regexAllowedHere() -> {
                    state = State.REGEX
                    stateStart = i
                    regexInClass = false
                }
                else -> lastSignificant = '/'
            }
            '(', '[', '{' -> {
                stack.addLast(Frame(c, i))
                lastSignificant = c
            }
            ')', ']', '}' -> {
                val top = stack.lastOrNull()
                if (c == '}' && top?.opener == 'T') {
                    stack.removeLast()
                    state = State.TEMPLATE
                    stateStart = top.index
                    return null
                }
                val expected = when (c) {
                    ')' -> '('
                    ']' -> '['
                    else -> '{'
                }
                if (top == null || top.opener != expected) {
                    return i to FlyTxt.Editor.Diagnostic.Unmatched.format(c.toString())
                }
                stack.removeLast()
                lastSignificant = if (c == '}') '}' else 'a'
            }
            // `i++ / 2`: postfix ++/-- ends a value, so `/` is division.
            '+', '-' -> lastSignificant = if (lastSignificant == c) 'a' else c
            else -> lastSignificant = c
        }
        if (state == State.NORMAL && c != '/') lastWord = ""
        return null
    }

    private fun regexAllowedHere(): Boolean {
        if (lastWord in REGEX_PREFIX_KEYWORDS) return true
        val prev = lastSignificant ?: return true
        return prev in "(,=:[!&|?{};+-*%<>^~"
    }

    private companion object {
        val REGEX_PREFIX_KEYWORDS = setOf(
            "return", "typeof", "case", "in", "of", "new", "delete", "void",
            "instanceof", "yield", "await", "do", "else",
        )
    }
}
