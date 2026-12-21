package com.dynamicworld.sms.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationAddressPolicyTest {
    @Test
    fun singleRecipientKeepsLegacyThreadIdentity() {
        assertEquals("thread_+15550142200", ConversationAddressPolicy.threadKey("+1 555 014 2200"))
    }

    @Test
    fun groupIdentityIsOrderIndependentAndCanonical() {
        val first = ConversationAddressPolicy.canonicalAddress(
            listOf("+15550143333", "+15550142200", "+15550143333"),
        )
        val second = ConversationAddressPolicy.canonicalAddress(
            listOf("+15550142200", "+15550143333"),
        )

        assertEquals("+15550142200,+15550143333", first)
        assertEquals(first, second)
        assertEquals(ConversationAddressPolicy.threadKey(first), ConversationAddressPolicy.threadKey(second))
        assertTrue(ConversationAddressPolicy.threadKey(first).startsWith("thread_group_"))
    }

    @Test
    fun groupParticipantMatchingUsesNormalizedPhoneIdentity() {
        val group = ConversationAddressPolicy.canonicalAddress(
            listOf("+1 555 014 2200", "+15550143333"),
        )

        assertTrue(ConversationAddressPolicy.containsParticipant(group, "+1 (555) 014-2200"))
        assertTrue(ConversationAddressPolicy.sameParticipant("+1 555 014 2200", "+15550142200"))
    }
}
