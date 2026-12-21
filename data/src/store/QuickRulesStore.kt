package com.suanran.dreambox.data.store

import com.suanran.dreambox.core.contract.OverrideApplier
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.contract.QuickRulesRepository
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideContentType
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.data.repository.OverrideBindingRepository
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [QuickRulesRepository] 实现：快速规则就是一份普通用户覆写（覆写页里可见可改），
 * 内容形如：
 *   rules-start:
 *     - "DOMAIN-SUFFIX,example.com,DIRECT"
 * rules-start 的语义由编译器（liboverride）保证：这些规则排在配置自带规则之前。
 */
class QuickRulesStore(
    private val configRepo: OverrideConfigRepository,
    private val bindingRepository: OverrideBindingRepository,
    private val applier: OverrideApplier,
    private val queryActiveProfile: suspend () -> Profile?,
) : QuickRulesRepository {

    /**
     * C-15: serializes the read-modify-write of the quick-rules config
     * (plus its binding) so concurrent adds/removes cannot lose each
     * other's rule. Reapplying the profile happens after the lock is
     * released; it re-reads the latest file, so ordering is preserved.
     */
    private val mutationMutex = Mutex()

    override suspend fun addQuickRule(ruleLine: String): Boolean {
        // A rule is a single line; embedded newlines would otherwise
        // inject extra YAML lines into the rendered override (C-15).
        val line = ruleLine.trim().replace(NEWLINES, " ")
        if (line.isBlank()) return false
        // (newlyAdded, needReapply): re-adding an existing rule reports
        // false, but still re-binds and reapplies if it was unbound.
        val (added, needReapply) = mutationMutex.withLock {
            val existing = configRepo.getById(QUICK_RULES_ID)
            val current = parseRules(existing?.content)
            if (line in current) {
                // Already present but possibly unbound (user unbound it,
                // switched profile, or it was created with no active
                // profile): still ensure it is bound so it takes effect.
                false to ensureBoundToActiveProfile()
            } else {
                // New rule first: within rules-start it also matches
                // first, matching "the rule I just added wins".
                saveLocked(existing, listOf(line) + current, ensureBound = true)
                true to true
            }
        }
        if (needReapply) applier.reapplyActiveProfileIfUsingOverride(QUICK_RULES_ID)
        return added
    }

    override suspend fun quickRules(): List<String> =
        mutationMutex.withLock { parseRules(configRepo.getById(QUICK_RULES_ID)?.content) }

    override suspend fun removeQuickRule(ruleLine: String): Boolean {
        val line = ruleLine.trim().replace(NEWLINES, " ")
        val removed = mutationMutex.withLock {
            val existing = configRepo.getById(QUICK_RULES_ID) ?: return@withLock false
            val current = parseRules(existing.content)
            if (line !in current) return@withLock false
            // Removing never binds: activating the remaining rules as a
            // side effect of a removal would surprise the user.
            saveLocked(existing, current - line, ensureBound = false)
            true
        }
        if (removed) applier.reapplyActiveProfileIfUsingOverride(QUICK_RULES_ID)
        return removed
    }

    /** Caller must hold [mutationMutex]. */
    private suspend fun saveLocked(
        existing: OverrideConfig?,
        rules: List<String>,
        ensureBound: Boolean,
    ) {
        val now = System.currentTimeMillis()
        val content = renderContent(existing?.content, rules)
        val config = (existing ?: OverrideConfig(
            id = QUICK_RULES_ID,
            name = "快速规则",
            description = "连接页长按一键添加的规则，排在配置自带规则之前",
            contentType = OverrideContentType.Yaml,
            content = content,
            createdAt = now,
            updatedAt = now,
        )).copy(content = content, updatedAt = now)
        configRepo.save(config)
        if (ensureBound) ensureBoundToActiveProfile()
    }

    /**
     * C-15: bind the quick-rules override to the active profile whenever
     * a rule is added, not only when the config is first created — it
     * may have been unbound, or the active profile may have changed
     * since creation. Returns true if a binding was added. With no
     * active profile there is nothing to bind to; the next add under a
     * profile binds then.
     */
    private suspend fun ensureBoundToActiveProfile(): Boolean {
        val profile = queryActiveProfile() ?: return false
        val profileId = profile.uuid.toString()
        val binding = bindingRepository.getBinding(profileId)
        if (binding?.overrideIds?.contains(QUICK_RULES_ID) == true) return false
        bindingRepository.bindOverride(profileId, QUICK_RULES_ID)
        return true
    }

    /**
     * ED-06: rewrite only the `rules-start:` section, preserving every other
     * top-level section (dns:, proxies-merge:, …) verbatim — text-level, so
     * comments, ordering and formatting the user added in the override
     * editor survive a quick-rule add/remove. A YAML round-trip would drop
     * comments and reorder keys, so it is deliberately not used here.
     */
    private fun renderContent(existingContent: String?, rules: List<String>): String {
        val itemLines = rules.map { rule ->
            // C-15: escape instead of stripping, so a rule containing a
            // quote or backslash survives verbatim; control characters
            // (incl. newlines) become spaces so a rule can never break
            // out of its double-quoted YAML scalar or inject lines.
            "  - \"" + escapeYamlDoubleQuoted(rule) + "\""
        }
        if (existingContent.isNullOrBlank()) {
            return buildString {
                append("# 梦盒快速规则（连接页长按添加；rules-start = 排在配置规则之前）\n")
                append("rules-start:\n")
                itemLines.forEach { append(it).append("\n") }
            }
        }
        val out = mutableListOf<String>()
        var sectionSeen = false
        var inRulesSection = false
        var itemIndent: Int? = null
        for (rawLine in existingContent.lines()) {
            val topLevelKey = TOP_LEVEL_KEY.matchEntire(rawLine)?.groupValues?.get(1)
            if (topLevelKey != null) {
                inRulesSection = topLevelKey == "rules-start"
                itemIndent = null
                if (inRulesSection) {
                    if (sectionSeen) {
                        // Duplicate rules-start section (invalid YAML): drop
                        // its header and items; the first section wins.
                        inRulesSection = true
                        continue
                    }
                    sectionSeen = true
                    out += "rules-start:"
                    out += itemLines
                    continue
                }
                out += rawLine
                continue
            }
            if (inRulesSection && isTopLevelLine(rawLine)) {
                // Quoted key / document marker / other column-0 content ends
                // the section even though TOP_LEVEL_KEY did not match it.
                inRulesSection = false
                itemIndent = null
                out += rawLine
                continue
            }
            if (inRulesSection) {
                val item = LIST_ITEM.matchEntire(rawLine)
                if (item != null) {
                    itemIndent = item.groupValues[1].length
                    continue // old rule item, replaced above
                }
                val indent = rawLine.takeWhile { it == ' ' || it == '\t' }.length
                val trimmed = rawLine.trim()
                // Continuation lines of a (malformed) multi-line item belong
                // to the dropped item; comments/blank lines are the user's
                // and stay.
                if (itemIndent != null && trimmed.isNotEmpty() && !trimmed.startsWith("#") &&
                    indent > itemIndent!!
                ) {
                    continue
                }
                out += rawLine
                continue
            }
            out += rawLine
        }
        if (!sectionSeen) {
            // User removed rules-start but kept other sections: append ours
            // without touching what is there.
            while (out.isNotEmpty() && out.last().isBlank()) out.removeAt(out.lastIndex)
            out += "rules-start:"
            out += itemLines
        }
        return out.joinToString("\n").trimEnd('\n') + "\n"
    }

    private fun parseRules(content: String?): List<String> {
        if (content.isNullOrBlank()) return emptyList()
        val rules = mutableListOf<String>()
        var inRulesSection = false
        for (rawLine in content.lineSequence()) {
            val topLevel = TOP_LEVEL_KEY.matchEntire(rawLine)
            if (topLevel != null) {
                inRulesSection = topLevel.groupValues[1] == "rules-start"
                if (inRulesSection) {
                    // Inline flow style: rules-start: ["A", 'B']
                    val inline = topLevel.groupValues[2].trim()
                    if (inline.startsWith("[")) {
                        QUOTED_VALUE.findAll(inline).forEach { match ->
                            val value = if (match.groupValues[1].isNotEmpty() ||
                                match.value.startsWith("\"")
                            ) {
                                unescapeYamlDoubleQuoted(match.groupValues[1])
                            } else {
                                match.groupValues[2].replace("''", "'")
                            }.trim()
                            if (value.isNotBlank()) rules += value
                        }
                    }
                }
                continue
            }
            if (!inRulesSection) continue
            if (isTopLevelLine(rawLine)) {
                inRulesSection = false
                continue
            }
            val item = LIST_ITEM.matchEntire(rawLine) ?: continue
            val value = unquoteRule(item.groupValues[2])
            if (value.isNotBlank()) rules += value
        }
        return rules
    }

    /** Column-0 content that is not a list item, comment or blank line. */
    private fun isTopLevelLine(line: String): Boolean =
        line.isNotEmpty() && !line.first().isWhitespace() &&
            !line.startsWith("#") && !line.startsWith("-")

    private fun unquoteRule(raw: String): String {
        val value = raw.trim()
        if (value.length >= 2 && value.first() == '"') {
            // Scan for the closing quote, honoring backslash escapes so
            // an escaped quote inside the rule does not end it early.
            var i = 1
            while (i < value.length) {
                when (value[i]) {
                    '\\' -> i += 2
                    '"' -> return unescapeYamlDoubleQuoted(value.substring(1, i)).trim()
                    else -> i++
                }
            }
            return unescapeYamlDoubleQuoted(value.substring(1)).trim()
        }
        if (value.length >= 2 && value.first() == '\'') {
            var i = 1
            while (i < value.length) {
                if (value[i] == '\'') {
                    if (i + 1 < value.length && value[i + 1] == '\'') {
                        i += 2 // YAML single-quote escape
                    } else {
                        return value.substring(1, i).replace("''", "'").trim()
                    }
                } else {
                    i++
                }
            }
            return value.substring(1).replace("''", "'").trim()
        }
        // Unquoted scalar: drop a trailing comment.
        return value.substringBefore(" #").trim()
    }

    /** C-15: escape a rule for a YAML double-quoted scalar. */
    private fun escapeYamlDoubleQuoted(rule: String): String = buildString(rule.length) {
        for (ch in rule) {
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\t' -> append("\\t")
                ch == '\n' || ch == '\r' || ch < ' ' || ch == '\u007F' -> append(' ')
                else -> append(ch)
            }
        }
    }

    /** Inverse of [escapeYamlDoubleQuoted] (plus common YAML escapes). */
    private fun unescapeYamlDoubleQuoted(raw: String): String {
        if ('\\' !in raw) return raw
        return buildString(raw.length) {
            var i = 0
            while (i < raw.length) {
                val ch = raw[i]
                if (ch == '\\' && i + 1 < raw.length) {
                    when (val next = raw[i + 1]) {
                        'n' -> append('\n')
                        'r' -> append('\r')
                        't' -> append('\t')
                        '0' -> append('\u0000')
                        else -> append(next)
                    }
                    i += 2
                } else {
                    append(ch)
                    i++
                }
            }
        }
    }

    companion object {
        const val QUICK_RULES_ID = "dreambox-quick-rules"

        /** Top-level YAML key at column 0; group 2 is the inline value, if any. */
        private val TOP_LEVEL_KEY = Regex("""^([A-Za-z0-9_-]+)\s*:(.*)$""")

        /** List item; group 1 is the indent, group 2 the scalar. */
        private val LIST_ITEM = Regex("""^(\s*)-(?:\s+(.*))?$""")

        /** Quoted scalar; group 1 = double-quoted body, group 2 = single-quoted. */
        private val QUOTED_VALUE = Regex("""\"((?:\\.|[^\"\\])*)\"|'((?:''|[^'])*)'""")

        private val NEWLINES = Regex("[\\r\\n]+")
    }
}
