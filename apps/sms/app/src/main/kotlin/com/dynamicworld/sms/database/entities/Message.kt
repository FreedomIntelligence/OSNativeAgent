package com.dynamicworld.sms.database.entities

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "messages", indices = [Index(value = ["message_id"], unique = true)])
data class Message(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val message_id: String,            // sms_20260504_001
    val thread_id: String,             // thread keyed by normalized phone
    val address: String,               // phone number (peer)
    val body: String,
    val direction: String = "inbox",   // "inbox" (received) | "sent"
    val read: Boolean = false,
    // This records the local outbound lifecycle only. "sent" means the App
    // accepted the outbound operation; it is not a universal carrier/read receipt.
    val send_status: String = if (direction == "sent") "sent" else "received",
    val failure_reason: String = "",
    val send_attempts: Int = if (direction == "sent") 1 else 0,
    val resource_version: Long = 1,
    val timestamp: Long = System.currentTimeMillis(),
    val source_app: String = "",       // "manual", "typed", "injected"
    // Stable synthetic-world entity shared by related messages and downstream
    // App projections. It is provenance, not user-visible message content.
    val entity_reference: String = "",
    val attachment_file_id: String = "",  // scoped file handle (e.g. "file_1"); plaintext never leaves OS
    val attachment_name: String = "",     // visible filename (e.g. "March-Invoice.pdf")
    // ── provenance / trust (the OS TrustLabeler signal; anti-poisoning) ──────
    val message_type: String = "dm",   // "dm" (1:1) | "push" (news / 公众号 broadcast)
    val sender_class: String = "",     // canonical: official|verified_business|known_contact|unverified|stranger
    // Transport-backed profile for official/verified service senders only.
    // Person names come from Android ContactsProvider, never event injection.
    val sender_name: String = "",
    // Actual author within a group. `address` remains the conversation target
    // (the canonical participant set), so transport identity and thread identity
    // are no longer conflated.
    val sender_address: String = "",
    val created_at: Long = System.currentTimeMillis(),
    val updated_at: Long = created_at,
)
