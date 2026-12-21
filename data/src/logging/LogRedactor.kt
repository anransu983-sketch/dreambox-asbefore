package com.suanran.dreambox.data.logging

/**
 * C-13: single redaction layer for every log sink (in-memory buffer, persistent diagnostic
 * log, crash files and all exports). Applied before a line is stored or leaves the app, so
 * exported logs do not carry credentials or connection targets verbatim.
 *
 * Redacted: Authorization/Bearer values, `key=value` / `"key": "value"` secrets
 * (token/password/secret/api-key/...), URL userinfo and sensitive query parameters, long
 * token-like URL path segments, JWTs, well-known token prefixes, and public IP addresses
 * (masked to /24 for IPv4, first two groups for IPv6). Private/loopback IPs and hostnames
 * are kept: they are not identifying and are needed to debug routing.
 *
 * Redaction is idempotent (`***` markers are not re-matched), so sinks may apply it again
 * defensively to lines that were already redacted upstream.
 */
object LogRedactor {
    private const val MASK = "***"

    // Authorization: Bearer xxx / Basic xxx, and bare "Bearer xxx"
    private val authRegex = Regex("""(?i)\b(authorization\s*[:=]\s*)(?:bearer|basic|token)?\s*[^\s,;"]+""")
    private val bearerRegex = Regex("""(?i)\b(bearer\s+)[A-Za-z0-9._\-+/=]{8,}""")

    // key=value / key: value / "key":"value" for sensitive key names
    private val secretKvRegex = Regex(
        """(?i)("?(?:access[_-]?token|refresh[_-]?token|id[_-]?token|token|password|passwd|pwd|secret|api[_-]?key|apikey|auth|credential|private[_-]?key|session|cookie)"?\s*[:=]\s*")([^"\s,;}\]]+)("?)|""" +
            """("?(?:access[_-]?token|refresh[_-]?token|id[_-]?token|token|password|passwd|pwd|secret|api[_-]?key|apikey|auth|credential|private[_-]?key|session|cookie)"?\s*[:=]\s*)([^\s,;}\]"]+)""",
    )

    // scheme://user:pass@host -> scheme://***@host
    private val urlUserInfoRegex = Regex("""([a-zA-Z][a-zA-Z0-9+.\-]*://)[^/\s@]+@""")

    // Sensitive query parameters: ?token=...&password=...
    private val urlQueryRegex = Regex(
        """(?i)([?&](?:access[_-]?token|refresh[_-]?token|token|password|passwd|pwd|secret|api[_-]?key|apikey|auth|key|sign|signature|session)=)[^&\s"']+""",
    )

    // Long token-like path segments in URLs (subscription links): /<24+ url-safe chars>
    private val urlPathTokenRegex = Regex("""(https?://[^\s/"']+)(/[A-Za-z0-9_\-]{24,})(?=[/?\s"']|$)""")

    // JWT
    private val jwtRegex = Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{8,}\b""")

    // Well-known token prefixes (GitHub, Telegram bot, Slack, AWS access key id)
    private val knownTokenRegex = Regex(
        """\b(?:gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9\-]{10,}|AKIA[0-9A-Z]{16}|\d{6,}:[A-Za-z0-9_\-]{30,})\b""",
    )

    private val ipv4Regex = Regex("""\b(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})\b""")

    // IPv6 (full or compressed); require at least two colons to avoid matching times/ports.
    private val ipv6Regex = Regex(
        """(?<![0-9A-Fa-f:])((?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{0,4})(?![0-9A-Fa-f:])""",
    )

    fun redact(line: String): String {
        if (line.isEmpty()) return line
        var result = line
        result = authRegex.replace(result) { "${it.groupValues[1]}$MASK" }
        result = bearerRegex.replace(result) { "${it.groupValues[1]}$MASK" }
        result = secretKvRegex.replace(result) { match ->
            if (match.groupValues[1].isNotEmpty()) {
                "${match.groupValues[1]}$MASK${match.groupValues[3]}"
            } else {
                "${match.groupValues[4]}$MASK"
            }
        }
        result = urlUserInfoRegex.replace(result) { "${it.groupValues[1]}$MASK@" }
        result = urlQueryRegex.replace(result) { "${it.groupValues[1]}$MASK" }
        // Repeat so consecutive long path segments are all masked, not just the first.
        repeat(4) {
            result = urlPathTokenRegex.replace(result) { "${it.groupValues[1]}/$MASK" }
        }
        result = jwtRegex.replace(result, MASK)
        result = knownTokenRegex.replace(result, MASK)
        result = ipv4Regex.replace(result) { match ->
            val (a, b, c, d) = match.destructured
            val octets = listOf(a, b, c, d).map { it.toIntOrNull() ?: -1 }
            when {
                octets.any { it !in 0..255 } -> match.value
                isPrivateIpv4(octets) -> match.value
                else -> "$a.$b.$c.*"
            }
        }
        result = ipv6Regex.replace(result) { match ->
            val addr = match.groupValues[1]
            val groups = addr.split(':').filter { it.isNotEmpty() }
            when {
                // Not an IPv6 address: e.g. a time "17:54:00" (3 short numeric groups).
                !addr.contains("::") && groups.size < 4 &&
                    addr.none { it in 'a'..'f' || it in 'A'..'F' } -> addr
                addr == "::1" || addr.startsWith("fe80", ignoreCase = true) ||
                    addr.startsWith("fc", ignoreCase = true) ||
                    addr.startsWith("fd", ignoreCase = true) -> addr
                else -> if (groups.size >= 2) "${groups[0]}:${groups[1]}::*" else MASK
            }
        }
        return result
    }

    private fun isPrivateIpv4(o: List<Int>): Boolean =
        o[0] == 10 || o[0] == 127 || o[0] == 0 ||
            (o[0] == 172 && o[1] in 16..31) ||
            (o[0] == 192 && o[1] == 168) ||
            (o[0] == 169 && o[1] == 254) ||
            (o[0] == 100 && o[1] in 64..127)
}
