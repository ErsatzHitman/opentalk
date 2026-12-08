package com.opentalk.android.util

import java.util.Locale

/**
 * Scheme / private-host rule for user-supplied endpoints (custom STT server, custom LLM base URL), port of
 * desktop `stt/providers/custom.rs` `parse_url`, `is_secure_endpoint` and `is_private_host` (OpenWhispr
 * `isSecureHttpEndpoint`). https is always accepted; http only for private / loopback / LAN / tailnet hosts.
 *
 * Cleartext is permitted at manifest level (network-security-config cannot express CIDR ranges), so THIS is the
 * enforcement point. Pure JVM: no `android.net.Uri`.
 */
object UrlPolicy {
    private const val BACKSLASH = '\\'

    /** A parsed http(s) URL. [origin] is `scheme://authority` exactly as written, [host] is lower-cased without brackets. */
    data class Parsed(val scheme: String, val host: String, val origin: String, val path: String, val query: String)

    /** Null when [url] is not an absolute http(s) URL with a host. */
    fun parse(url: String): Parsed? {
        val trimmed = url.trim()
        // OkHttp treats a backslash like a slash and drops tabs and newlines, so `http://evil.example` + backslash + `@10.0.0.5/`
        // connects to evil.example while a naive parse sees the private 10.0.0.5. Anything that could make the two
        // parsers disagree is rejected.
        if (trimmed.any { it == BACKSLASH || it.isISOControl() || it.isWhitespace() }) return null
        val noHash = trimmed.substringBefore('#')
        val query = if ('?' in noHash) noHash.substringAfter('?') else ""
        val rest = noHash.substringBefore('?')
        val schemeEnd = rest.indexOf("://")
        if (schemeEnd < 0) return null
        val scheme = rest.substring(0, schemeEnd)
        val after = rest.substring(schemeEnd + 3)
        val authEnd = after.indexOf('/').let { if (it < 0) after.length else it }
        val authority = after.substring(0, authEnd)
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close < 0) return null
            hostPort.substring(1, close)
        } else {
            hostPort.substringBefore(':')
        }
        if (host.isEmpty() || (scheme != "http" && scheme != "https")) return null
        return Parsed(
            scheme = scheme,
            host = host.lowercase(Locale.ROOT),
            origin = rest.substring(0, schemeEnd + 3 + authEnd),
            path = after.substring(authEnd),
            query = query,
        )
    }

    /** https, or http to a private host. A URL without a scheme is NOT allowed (callers add `https://` first). */
    fun isAllowed(url: String): Boolean {
        val p = parse(url.trim()) ?: return false
        return p.scheme == "https" || isPrivateHost(p.host)
    }

    /** `scheme://host[:port]` of an allowed URL, else null (used for prewarm and request routing). */
    fun originOrNull(url: String): String? {
        val trimmed = url.trim()
        val p = parse(trimmed) ?: return null
        return if (p.scheme == "https" || isPrivateHost(p.host)) p.origin else null
    }

    /** `localhost`, `0.0.0.0`, `::1`, `*.local`, `*.ts.net`, 127/8, 10/8, 192.168/16, 172.16-31/12, 100.64-127/10, 169.254/16, IPv6 fc/fd/fe8-feb. */
    fun isPrivateHost(rawHost: String): Boolean {
        val h = rawHost.lowercase(Locale.ROOT)
        if (h == "localhost" || h == "0.0.0.0" || h == "::1" || h.endsWith(".local") || h.endsWith(".ts.net")) return true
        val parts = h.split('.')
        if (parts.size == 4) {
            val octets = parts.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 && it.all(Char::isDigit) } }
            if (octets.all { it != null }) {
                val a = octets[0]!!
                val b = octets[1]!!
                return a == 127 || a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
                    (a == 100 && b in 64..127) || (a == 169 && b == 254)
            }
        }
        return ':' in h && (h.startsWith("fc") || h.startsWith("fd") || listOf("fe8", "fe9", "fea", "feb").any { h.startsWith(it) })
    }
}
