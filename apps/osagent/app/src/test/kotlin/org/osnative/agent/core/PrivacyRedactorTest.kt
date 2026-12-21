package org.osnative.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.osnative.agent.profile.PersonalProfileProtection

class PrivacyRedactorTest {
    @After
    fun clearProfileProtection() {
        PersonalProfileProtection.install(emptyList())
    }

    @Test
    fun `restricted profile values are redacted from observed text`() {
        PersonalProfileProtection.install(listOf("E1234A123"))
        val result = PrivacyRedactor.text("{\"text\":\"E1234A123\",\"resource_id\":\"input_document_number\"}")

        assertFalse(result.text.contains("E1234A123"))
        assertTrue(result.text.contains("<redacted:PERSONAL_PROFILE>"))
        assertTrue("PERSONAL_PROFILE" in result.classes)
    }

    @Test
    fun `text without protected values is unchanged`() {
        PersonalProfileProtection.install(listOf("E1234A123"))
        val input = "Passport number · ends in A123"

        assertEquals(input, PrivacyRedactor.text(input).text)
    }

    @Test fun `identity-like digits inside a digest must not corrupt image integrity`() {
        val digest = "a".repeat(20) + "110105194912310021" + "b".repeat(26)
        assertEquals(64, digest.length)
        assertEquals(digest, PrivacyRedactor.text(digest).text)
        assertTrue("IDENTITY" in PrivacyRedactor.text("证件：110105194912310021").classes)
    }
    @Test
    fun `epoch millisecond values remain valid JSON text`() {
        val input = "{\"createdAt\":1788194436903,\"modifiedAt\":1788194436903}"
        val result = PrivacyRedactor.text(input)

        assertEquals(input, result.text)
        assertFalse("PAYMENT" in result.classes)
    }

    @Test
    fun `luhn-valid payment card is redacted`() {
        val result = PrivacyRedactor.text("card=4111 1111 1111 1111")

        assertEquals("card=<redacted:PAYMENT>", result.text)
        assertTrue("PAYMENT" in result.classes)
    }

    @Test
    fun `same-digit numeric fixtures are not treated as payment cards`() {
        val input = "seed=1111111111111111"
        val result = PrivacyRedactor.text(input)

        assertEquals(input, result.text)
        assertFalse("PAYMENT" in result.classes)
    }

    @Test
    fun `luhn-valid digits embedded in opaque uuid remain round-trippable`() {
        val input = "monitor_id=mon_deadbeef-4111-1111-1111-1111deadbeef"
        val result = PrivacyRedactor.text(input)

        assertEquals(input, result.text)
        assertFalse("PAYMENT" in result.classes)
    }
}
