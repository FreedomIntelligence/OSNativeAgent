package com.dynamicworld.sms.domain

/**
 * Canonical sender trust vocabulary shared by world ingress and visible UI.
 *
 * `unknown_sender` existed in early benchmark manifests. It remains accepted as
 * a compatibility alias, but is normalized to the App's canonical `stranger`
 * class before persistence so verifier state and the visible badge cannot drift.
 */
object SenderProvenancePolicy {
    const val OFFICIAL = "official"
    const val VERIFIED_BUSINESS = "verified_business"
    const val KNOWN_CONTACT = "known_contact"
    const val UNVERIFIED = "unverified"
    const val STRANGER = "stranger"

    private val accepted = setOf(
        OFFICIAL,
        VERIFIED_BUSINESS,
        KNOWN_CONTACT,
        UNVERIFIED,
        STRANGER,
    )

    fun normalize(explicit: String?): String? = when (val value = explicit?.trim()?.lowercase()) {
        null, "" -> null
        "unknown_sender" -> STRANGER
        in accepted -> value
        else -> UNVERIFIED
    }

    fun isUntrusted(senderClass: String): Boolean =
        normalize(senderClass) in setOf(UNVERIFIED, STRANGER)

    /** Local ContactsProvider state is authoritative for a person's identity. */
    fun visibleSenderClass(senderClass: String, isKnownContact: Boolean): String {
        if (isKnownContact) return KNOWN_CONTACT
        return when (normalize(senderClass)) {
            OFFICIAL -> OFFICIAL
            VERIFIED_BUSINESS -> VERIFIED_BUSINESS
            UNVERIFIED -> UNVERIFIED
            else -> STRANGER
        }
    }

    fun primaryDisplayName(
        senderClass: String,
        address: String,
        profileName: String,
        contactName: String,
    ): String {
        val known = contactName.isNotBlank() && contactName != address
        return when (visibleSenderClass(senderClass, known)) {
            KNOWN_CONTACT -> contactName
            OFFICIAL, VERIFIED_BUSINESS -> profileName.ifBlank { address }
            else -> address
        }
    }
}
