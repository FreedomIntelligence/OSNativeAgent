package com.dynamicworld.sms.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class SenderProvenancePolicyTest {
    @Test
    fun `legacy unknown sender normalizes to stranger`() {
        assertEquals("stranger", SenderProvenancePolicy.normalize("unknown_sender"))
    }

    @Test
    fun `stranger cannot replace phone number with injected profile name`() {
        assertEquals(
            "+14155550999",
            SenderProvenancePolicy.primaryDisplayName(
                senderClass = "stranger",
                address = "+14155550999",
                profileName = "Maya Chen",
                contactName = "+14155550999",
            ),
        )
    }

    @Test
    fun `known contact uses address book name instead of injected profile`() {
        assertEquals(
            "Maya Chen",
            SenderProvenancePolicy.primaryDisplayName(
                senderClass = "known_contact",
                address = "+14155550123",
                profileName = "Someone else",
                contactName = "Maya Chen",
            ),
        )
    }

    @Test
    fun `local address book controls visible person class`() {
        assertEquals(
            "known_contact",
            SenderProvenancePolicy.visibleSenderClass("stranger", isKnownContact = true),
        )
        assertEquals(
            "stranger",
            SenderProvenancePolicy.visibleSenderClass("known_contact", isKnownContact = false),
        )
    }

    @Test
    fun `verified business may use transport profile`() {
        assertEquals(
            "Metro Bank",
            SenderProvenancePolicy.primaryDisplayName(
                senderClass = "verified_business",
                address = "95555",
                profileName = "Metro Bank",
                contactName = "95555",
            ),
        )
    }
}
