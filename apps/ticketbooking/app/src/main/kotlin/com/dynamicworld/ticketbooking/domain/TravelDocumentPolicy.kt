package com.dynamicworld.ticketbooking.domain

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

/** Full booking credentials are stored locally; last-four values are display metadata only. */
object TravelDocumentPolicy {
    fun normalize(number: String): String = number.filterNot(Char::isWhitespace).uppercase(Locale.ROOT)

    fun valid(type: String, number: String): Boolean {
        val value = normalize(number)
        return when (type) {
            "national_id" -> validNationalId(value)
            // Passport formats vary by issuing country. This checks a complete identifier, not authenticity.
            "passport" -> value.matches(Regex("[A-Z0-9]{6,20}"))
            else -> false
        }
    }

    private fun validNationalId(value: String): Boolean {
        if (!value.matches(Regex("[1-9][0-9]{16}[0-9X]"))) return false
        val birthday = runCatching {
            LocalDate.parse(value.substring(6, 14), DateTimeFormatter.ofPattern("uuuuMMdd").withResolverStyle(ResolverStyle.STRICT))
        }.getOrNull() ?: return false
        if (birthday.year < 1800 || value.substring(14, 17) == "000") return false
        // GB 11643-1999, MOD 11-2. https://zjw.beijing.gov.cn/Portals/0/zhuanti/fazhan/身份证GB11643-1999.pdf
        val weights = intArrayOf(7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2)
        return value.last() == "10X98765432"[weights.indices.sumOf { (value[it] - '0') * weights[it] } % 11]
    }

    fun last4(number: String): String = normalize(number).takeLast(4)

    fun masked(number: String, legacyLast4: String = ""): String =
        (number.takeIf(String::isNotBlank)?.let(::last4) ?: legacyLast4).takeIf(String::isNotBlank)
            ?.let { "•••• $it" }.orEmpty()
}
