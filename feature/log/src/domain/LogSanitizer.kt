package com.suanran.dreambox.feature.log.domain

/**
 * HOME-41：日志详情展示与导出前的脱敏。
 *
 * 核心日志内容不在本模块控制内，可能带订阅链接、节点凭据、连接 IP。
 * 这里只做展示/导出层的掩码，不改日志源文件本身：
 * - URL 的 userinfo、敏感 query 参数、路径中的长 token 段；
 * - password/secret/token/authorization 等 key=value、Bearer 令牌；
 * - 非回环 IPv4（保留前两段便于粗定位）、IPv6/MAC 形式的长冒号串。
 * 脱敏是尽力而为，导出前界面仍会提示用户自行检查。
 */
object LogSanitizer {

    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]+""")
    private val keyValueRegex = Regex(
        """(?i)\b(password|passwd|pwd|secret|token|authorization|api[_-]?key|access[_-]?token|refresh[_-]?token)\b(\s*[:=]\s*)("[^"]*"|'[^']*'|[^\s,;\]]+)""",
    )
    private val urlRegex = Regex("""(?i)\bhttps?://[^\s"'<>\]]+""")
    private val sensitiveQueryRegex = Regex(
        """(?i)([?&](?:token|password|passwd|pwd|secret|auth|api[_-]?key|access_token|refresh_token|key|sign|signature)=)[^&\s"'#]+""",
    )
    private val ipv4Regex = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")
    private val ipv6Regex = Regex("""\b(?:[0-9a-fA-F]{1,4}:){3,}[0-9a-fA-F:]{1,}\b""")
    private val longTokenSegmentRegex = Regex("""^[A-Za-z0-9_\-]{24,}$""")

    fun sanitize(text: String): String {
        if (text.isEmpty()) return text
        var result = bearerRegex.replace(text, "Bearer ***")
        result = keyValueRegex.replace(result) { match ->
            "${match.groupValues[1]}${match.groupValues[2]}***"
        }
        result = urlRegex.replace(result) { match -> sanitizeUrl(match.value) }
        result = ipv4Regex.replace(result) { match ->
            val octets = match.groupValues.drop(1).map { it.toIntOrNull() ?: -1 }
            when {
                octets.any { it !in 0..255 } -> match.value
                octets[0] == 127 || octets.all { it == 0 } -> match.value
                else -> "${octets[0]}.${octets[1]}.*.*"
            }
        }
        result = ipv6Regex.replace(result) { match ->
            if (match.value == "::1") match.value else "***"
        }
        return result
    }

    private fun sanitizeUrl(url: String): String {
        // 分离尾部标点，避免把句号/括号吞进 URL 处理。
        val trailing = url.takeLastWhile { it in ".,;:!?)" }
        val core = url.dropLast(trailing.length)
        val schemeEnd = core.indexOf("://")
        if (schemeEnd < 0) return url
        val scheme = core.substring(0, schemeEnd + 3)
        val rest = core.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) rest.length else it }
        var authority = rest.substring(0, authorityEnd)
        val tail = rest.substring(authorityEnd)
        val atIndex = authority.lastIndexOf('@')
        if (atIndex >= 0) {
            authority = "***@" + authority.substring(atIndex + 1)
        }
        val sanitizedTail = sensitiveQueryRegex.replace(tail) { "${it.groupValues[1]}***" }
            .split('/')
            .joinToString("/") { segment ->
                val bare = segment.substringBefore('?').substringBefore('#')
                if (longTokenSegmentRegex.matches(bare)) {
                    "***" + segment.drop(bare.length)
                } else {
                    segment
                }
            }
        return scheme + authority + sanitizedTail + trailing
    }
}
