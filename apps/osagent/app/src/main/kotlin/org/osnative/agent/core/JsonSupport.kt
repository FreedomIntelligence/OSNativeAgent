package org.osnative.agent.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.profile.PersonalProfileProtection
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object JsonSupport {
    fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is Boolean -> if (value) "true" else "false"
        is Byte, is Short, is Int, is Long -> value.toString()
        is Float, is Double -> {
            require(value.toDouble().isFinite()) { "non-finite JSON number" }
            BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        }
        is Number -> BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
        is String -> canonicalQuote(value)
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .joinToString(",", "{", "}") { key -> "${canonicalQuote(key)}:${canonical(value.get(key))}" }
        is Map<*, *> -> canonical(JSONObject(value))
        is Iterable<*> -> canonical(JSONArray(value.toList()))
        else -> canonical(value.toString())
    }

    /** Match JavaScript JSON.stringify used by the computer-side signer. */
    private fun canonicalQuote(value: String): String = JSONObject.quote(value).replace("\\/", "/")

    fun sha256(value: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(value)
        .joinToString("") { "%02x".format(it) }

    fun sha256(value: String): String = sha256(value.toByteArray(StandardCharsets.UTF_8))

    fun hmacBase64Url(secret: String, canonicalPayload: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return Base64.encodeToString(mac.doFinal(canonicalPayload.toByteArray(StandardCharsets.UTF_8)), Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING)
    }

    fun now(): String = Instant.now().toString()

    fun objectSchema(
        properties: JSONObject = JSONObject(),
        required: JSONArray = JSONArray(),
        additionalProperties: Boolean = false,
    ): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", properties)
        .put("required", required)
        .put("additionalProperties", additionalProperties)

    fun openObjectSchema(): JSONObject = objectSchema(additionalProperties = true)

    fun property(type: String, description: String? = null): JSONObject = JSONObject()
        .put("type", type)
        .apply { if (description != null) put("description", description) }

    fun enumProperty(vararg values: String): JSONObject = JSONObject()
        .put("type", "string")
        .put("enum", JSONArray(values))
}

object PrivacyRedactor {
    data class TextResult(val text: String, val classes: Set<String>)

    fun text(input: String): TextResult {
        var output = input.take(MAX_TEXT_CHARS)
        val classes = linkedSetOf<String>()
        val profileSafe = PersonalProfileProtection.redact(output)
        if (profileSafe != output) {
            classes += "PERSONAL_PROFILE"
            output = profileSafe
        }
        val rules = listOf(
            "PASSWORD" to Regex("(?i)(password|passwd|密码)\\s*[:=：]?\\s*[^\\s,;，；]{4,}"),
            "OTP" to Regex("(?i)(otp|验证码|校验码)\\D{0,8}\\d{4,8}"),
            "IDENTITY" to Regex("(?<![A-Za-z0-9])\\d{17}[0-9Xx](?![A-Za-z0-9])"),
            "TOKEN" to Regex("(?i)(bearer\\s+|token\\s*[:=]\\s*|sk-)[A-Za-z0-9._-]{12,}"),
        )
        for ((name, pattern) in rules) {
            if (pattern.containsMatchIn(output)) {
                classes += name
                output = pattern.replace(output, "<redacted:$name>")
            }
        }
        output = PAYMENT_CANDIDATE.replace(output) { match ->
            val digits = match.value.filter(Char::isDigit)
            if (validPaymentCard(digits)) {
                classes += "PAYMENT"
                "<redacted:PAYMENT>"
            } else {
                match.value
            }
        }
        return TextResult(output, classes)
    }

    private fun validPaymentCard(digits: String): Boolean {
        if (digits.length !in 13..19 || digits.toSet().size == 1) return false
        var sum = 0
        var double = false
        for (index in digits.indices.reversed()) {
            var value = digits[index].digitToInt()
            if (double) {
                value *= 2
                if (value > 9) value -= 9
            }
            sum += value
            double = !double
        }
        return sum % 10 == 0
    }

    // Card-like digit runs may contain spaces or hyphens, but they must not be
    // carved out of an opaque alphanumeric identifier.  A UUID can
    // coincidentally contain a Luhn-valid run across its hyphens; redacting
    // that substring corrupts monitor/action handles that the caller must
    // round-trip into a later capability call.
    private val PAYMENT_CANDIDATE =
        Regex("(?<![A-Za-z0-9])(?:\\d[ -]?){12,18}\\d(?![A-Za-z0-9])")
    private const val MAX_TEXT_CHARS = 32_000
}
