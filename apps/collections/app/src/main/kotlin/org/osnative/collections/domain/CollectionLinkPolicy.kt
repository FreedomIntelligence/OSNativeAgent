package org.osnative.collections.domain

import java.net.IDN
import java.net.URI
import java.util.Locale

/** The supported web-link format, shared by GUI and public mutation entry points. */
object CollectionLinkPolicy {
    fun isWebLink(value: String): Boolean = runCatching {
        val parsed = URI(value)
        require(parsed.scheme?.lowercase(Locale.ROOT) in setOf("http", "https") && !parsed.isOpaque)
        val authority = requireNotNull(parsed.rawAuthority).substringAfterLast('@')
        require(authority.isNotBlank())
        if (authority.startsWith("[")) {
            // java.net.URI validates bracketed IP literals and their port syntax.
            require(!parsed.host.isNullOrBlank())
        } else {
            val parts = authority.split(':')
            require(parts.size <= 2)
            val host = IDN.toASCII(parts[0], IDN.USE_STD3_ASCII_RULES)
            require(host.isNotBlank() && host.length <= 253)
            if (parts.size == 2) require(parts[1].isNotEmpty() && parts[1].all(Char::isDigit))
        }
        require(parsed.port in -1..65535)
        if (authority.contains(':') && !authority.startsWith("[")) {
            require(authority.substringAfterLast(':').toInt() in 0..65535)
        }
        true
    }.getOrDefault(false)
}
