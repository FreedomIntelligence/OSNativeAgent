package com.dynamicworld.sms.domain

import java.util.UUID

/** Stable participant identity shared by GUI, reset fixtures, and the send domain. */
object ConversationAddressPolicy {
    fun recipients(raw: String): List<String> = raw
        .split(',')
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy(::normalizedParticipant)

    fun canonicalAddress(values: List<String>): String = values
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinctBy(::normalizedParticipant)
        .sortedBy(::normalizedParticipant)
        .joinToString(",")

    fun canonicalAddress(raw: String): String = canonicalAddress(recipients(raw))

    fun threadKey(raw: String): String {
        val participants = recipients(canonicalAddress(raw))
        if (participants.size <= 1) {
            val address = participants.firstOrNull().orEmpty()
            return "thread_" + normalizedParticipant(address).ifEmpty { address }
        }
        val digest = UUID.nameUUIDFromBytes(
            participants.joinToString("\u0000").toByteArray(Charsets.UTF_8),
        ).toString().replace("-", "").take(20)
        return "thread_group_$digest"
    }

    fun isGroup(raw: String): Boolean = recipients(raw).size > 1

    fun containsParticipant(raw: String, candidate: String): Boolean {
        val normalized = normalizedParticipant(candidate)
        return recipients(raw).any { normalizedParticipant(it) == normalized }
    }

    fun sameParticipant(first: String, second: String): Boolean =
        normalizedParticipant(first) == normalizedParticipant(second)

    private fun normalizedParticipant(value: String): String = value.trim()
        .filter { it.isDigit() || it == '+' }
        .ifEmpty { value.trim().lowercase() }
}
