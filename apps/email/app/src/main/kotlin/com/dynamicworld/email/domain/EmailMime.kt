package com.dynamicworld.email.domain

import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

data class MimeAttachment(val id: String, val filename: String, val mimeType: String,
    val inline: Boolean, val bytes: ByteArray)

/** Builds actual RFC 5322/MIME bytes for the local simulation delivery spool. */
object EmailMime {
    fun build(messageId: String, from: String, to: List<String>, cc: List<String>,
        subject: String, plaintext: String, html: String, timestamp: Long,
        attachments: List<MimeAttachment>, replyMessageId: String = ""): ByteArray {
        val mixed = "email-mixed-${messageId.replace(Regex("[^A-Za-z0-9]"), "") }"
        val alternative = "$mixed-alternative"
        val mail = StringBuilder()
        fun line(value: String = "") { mail.append(value).append("\r\n") }
        fun header(value: String): String {
            if (value.contains('\r') || value.contains('\n')) throw EmailFailure("INVALID_HEADER", "Header contains newline")
            return value
        }
        fun encoded(value: String) = "=?UTF-8?B?${Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))}?="
        fun bodyPart(type: String, body: String) {
            line("Content-Type: $type; charset=UTF-8")
            line("Content-Transfer-Encoding: base64"); line()
            line(Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(body.toByteArray(StandardCharsets.UTF_8)))
        }
        line("From: ${header(from)}")
        if (to.isNotEmpty()) line("To: ${header(to.joinToString(", "))}")
        if (cc.isNotEmpty()) line("Cc: ${header(cc.joinToString(", "))}")
        line("Subject: ${encoded(header(subject))}")
        line("Date: ${DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(timestamp).atZone(ZoneOffset.UTC))}")
        line("Message-ID: <$messageId@dynamicworld.example.test>")
        if (replyMessageId.isNotEmpty()) line("In-Reply-To: <${header(replyMessageId)}@dynamicworld.example.test>")
        line("MIME-Version: 1.0")
        line("X-DynamicWorld-Transport: simulation-local")
        line("Content-Type: multipart/mixed; boundary=\"$mixed\""); line()
        line("--$mixed")
        if (html.isNotEmpty()) {
            line("Content-Type: multipart/alternative; boundary=\"$alternative\""); line()
            line("--$alternative"); bodyPart("text/plain", plaintext)
            line("--$alternative"); bodyPart("text/html", html)
            line("--$alternative--")
        } else bodyPart("text/plain", plaintext)
        for (attachment in attachments) {
            if (!attachment.mimeType.matches(Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")))
                throw EmailFailure("UNSUPPORTED_MIME", "Invalid MIME type")
            val safeName = attachment.filename.replace('"', '_').replace('\\', '_')
            header(safeName)
            line("--$mixed")
            line("Content-Type: ${attachment.mimeType}; name=\"${encoded(safeName)}\"")
            line("Content-Disposition: ${if (attachment.inline) "inline" else "attachment"}; filename=\"${encoded(safeName)}\"")
            line("Content-ID: <${attachment.id}>")
            line("Content-Transfer-Encoding: base64"); line()
            line(Base64.getMimeEncoder(76, "\r\n".toByteArray()).encodeToString(attachment.bytes))
        }
        line("--$mixed--")
        return mail.toString().toByteArray(StandardCharsets.UTF_8)
    }
}
