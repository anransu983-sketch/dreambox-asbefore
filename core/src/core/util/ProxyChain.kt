package com.suanran.dreambox.core.util

import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo

object ProxyChainResolver {
    /**
     * Walks the proxy-group hierarchy from [startNodeName] and returns the
     * resolved chain path. Names are matched exactly — group/member names may
     * legitimately carry leading/trailing spaces, so nothing is trimmed.
     * Iterative (with a visited set against cycles) so arbitrarily deep group
     * chains cannot overflow the stack. Duplicate group names resolve to the
     * first group with that name, as before.
     */
    fun buildChainPath(startNodeName: String, groups: List<ProxyGroupInfo>): List<String> {
        if (startNodeName.isEmpty()) return emptyList()
        val byName = HashMap<String, ProxyGroupInfo>(groups.size)
        for (group in groups) byName.putIfAbsent(group.name, group)
        val path = mutableListOf<String>()
        val visited = mutableSetOf<String>()
        var current: String? = startNodeName
        while (true) {
            val name = current?.takeIf { it.isNotEmpty() } ?: break
            if (!visited.add(name)) break
            path.add(name)
            current = byName[name]?.now
        }
        return path
    }

    /** Reverses a resolved chain for display (leaf-first → root-first by default). */
    fun resolveProxyChainOrder(chain: List<String>, reverse: Boolean = true): List<String> {
        val normalized = chain.filter { it.isNotBlank() }
        return if (reverse) normalized.asReversed() else normalized
    }

    /** Prepends [rule] to the reversed chain for connection-detail display. */
    fun buildRuleChain(rule: String, chain: List<String>, reverse: Boolean = true): List<String> {
        val orderedChain = resolveProxyChainOrder(chain, reverse)
        return buildList {
            if (rule.isNotBlank()) add(rule)
            addAll(orderedChain)
        }
    }

    /** Joins chain parts into a human-readable string. */
    fun formatProxyChain(parts: List<String>, separator: String = " -> "): String {
        return parts.filter { it.isNotBlank() }.joinToString(separator)
    }
}
