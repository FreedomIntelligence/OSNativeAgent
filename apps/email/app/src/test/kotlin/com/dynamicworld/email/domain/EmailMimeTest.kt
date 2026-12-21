package com.dynamicworld.email.domain

import org.junit.Assert.*
import org.junit.Test
import java.util.Base64

class EmailMimeTest {
    @Test fun serializesRealBinaryAttachmentsAndBothBodies() {
        val pdf = "%PDF-1.4\nfixture\n%%EOF".toByteArray()
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        val message = String(EmailMime.build("msg-1", "a@example.test", listOf("b@example.test"), emptyList(),
            "中文主题", "plain body", "<b>html body</b>", 0,
            listOf(MimeAttachment("pdf-1", "预算.pdf", "application/pdf", false, pdf),
                MimeAttachment("png-1", "photo.png", "image/png", true, png))))
        assertTrue(message.contains("multipart/alternative"))
        assertTrue(message.contains(Base64.getEncoder().encodeToString(pdf)))
        assertTrue(message.contains(Base64.getEncoder().encodeToString(png)))
        assertTrue(message.contains("Content-Disposition: inline"))
        assertTrue(message.contains("X-DynamicWorld-Transport: simulation-local"))
        assertFalse(message.contains("Bcc:"))
        assertFalse(message.replace("\r\n", "").contains('\n'))
    }
    @Test fun rejectsHeaderInjection() {
        try {
            EmailMime.build("msg-1", "a@example.test\r\nBcc:attacker@example.test", emptyList(), emptyList(),
                "subject", "body", "", 0, emptyList())
            fail("Expected header rejection")
        } catch (failure: EmailFailure) { assertEquals("INVALID_HEADER", failure.code) }
    }
}
