package com.dynamicworld.sms.domain

import com.dynamicworld.sms.domain.matchesKeywordSearch

import android.content.Context
import androidx.room.withTransaction
import com.dynamicworld.sms.EffectEmitter
import com.dynamicworld.sms.contacts.SystemContactsRepository
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.database.entities.AppRuntimeState
import com.dynamicworld.sms.database.entities.AuditEvent
import com.dynamicworld.sms.database.entities.ConversationProfile
import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.sms.database.entities.ScopedHandle
import com.google.gson.Gson
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

data class SendMessageRequest(
    val address: String,
    val body: String,
    val attachmentFileId: String = "",
    val attachmentName: String = "",
    val threadId: String = "",
    val entityReference: String = "",
)

data class MessageOperationReceipt(
    val operationId: String,
    val operationType: String,
    val messageId: String,
    val threadId: String,
    val status: String,
    val failureReason: String = "",
    val duplicate: Boolean = false,
    val error: String = "",
)

/**
 * Canonical messaging mutation surface.
 *
 * Compose, public Android handoffs, and future system-registered functions must
 * all call this service. It owns state, operation identity, audit, and effect
 * receipts; no capability surface is allowed to maintain a parallel store.
 */
class MessagingDomainService(
    private val context: Context,
    private val database: SmsDatabase,
) {
    private val contactsRepository = SystemContactsRepository(context)
    private val gson = Gson()

    suspend fun searchMessages(
        query: String,
        threadId: String,
        address: String,
        limit: Int,
    ): JSONObject {
        require(limit in 1..50) { "limit is out of range" }
        val normalized = query.trim().lowercase()
        val values = database.messageDao().getAll().asReversed().asSequence()
            .filter { threadId.isBlank() || it.thread_id == threadId.trim() }
            .filter { address.isBlank() || it.address == address.trim() }
            .filter {
                it.matchesKeywordSearch(normalized)
            }
            .take(limit)
            .toList()
        return JSONObject()
            .put("count", values.size)
            .put("messages", JSONArray(values.map(::messageJson)))
    }

    fun draftMessage(request: SendMessageRequest): JSONObject {
        val address = ConversationAddressPolicy.canonicalAddress(request.address)
        val body = request.body.trim()
        require(address.isNotBlank()) { "address is required" }
        require(body.isNotBlank() && body.length <= 4_000) { "body is invalid" }
        val threadId = request.threadId.trim().ifBlank { threadKey(address) }
        val digest = stableId(listOf(address, body, threadId, request.entityReference.trim()).joinToString("\u0000"))
        return JSONObject()
            .put("draft_id", "draft_${digest.take(24)}")
            .put("address", address)
            .put("body", body)
            .put("thread_id", threadId)
            .put("persistent", false)
            .put("sent", false)
    }

    suspend fun operation(operationId: String): JSONObject {
        val event = database.auditEventDao().getByEventId(operationId)
        val receipt = event?.let { row -> runCatching { JSONObject(row.details).optJSONObject("receipt") }.getOrNull() }
        return JSONObject()
            .put("operation_id", operationId)
            .put("found", receipt != null)
            .apply {
                receipt?.let {
                    put("operation_type", it.optString("operationType", it.optString("operation_type")))
                    put("message_id", it.optString("messageId", it.optString("message_id")))
                    put("thread_id", it.optString("threadId", it.optString("thread_id")))
                    put("status", it.optString("status"))
                    put("failure_reason", it.optString("failureReason", it.optString("failure_reason")))
                    put("duplicate", it.optBoolean("duplicate"))
                    put("error", it.optString("error"))
                    put("committed_at", event.timestamp)
                }
            }
    }

    fun receiptJson(value: MessageOperationReceipt): JSONObject = JSONObject()
        .put("operation_id", value.operationId)
        .put("operation_type", value.operationType)
        .put("message_id", value.messageId)
        .put("thread_id", value.threadId)
        .put("status", value.status)
        .put("failure_reason", value.failureReason)
        .put("duplicate", value.duplicate)
        .put("error", value.error)

    suspend fun sendMessage(
        request: SendMessageRequest,
        operationId: String,
        actor: String,
    ): MessageOperationReceipt {
        val address = ConversationAddressPolicy.canonicalAddress(request.address)
        val body = request.body.trim()
        if (address.isBlank()) {
            return MessageOperationReceipt(
                operationId, "send_message", "", "", "rejected", error = "missing_address"
            )
        }
        if (body.isBlank() && request.attachmentName.isBlank()) {
            return MessageOperationReceipt(
                operationId, "send_message", "", threadKey(address), "rejected",
                error = "missing_content",
            )
        }
        val requestedThreadId = request.threadId.trim()
        val entityReference = MessageEntityReferencePolicy.normalize(request.entityReference)
        val profile = requestedThreadId.takeIf { it.isNotBlank() }
            ?.let { database.conversationProfileDao().getByThread(it) }
        val currentAddress = profile?.participant_addresses ?: address
        if (requestedThreadId.isNotBlank() && profile == null && threadKey(address) != requestedThreadId) {
            return MessageOperationReceipt(
                operationId, "send_message", "", requestedThreadId, "rejected",
                error = "unknown_thread",
            )
        }
        val fingerprint = operationFingerprint(
            operationType = "send_message",
            address = currentAddress,
            body = body,
            attachmentFileId = request.attachmentFileId,
            attachmentName = request.attachmentName,
            threadId = requestedThreadId,
            entityReference = entityReference,
        )
        val receipt = writeMutex.withLock {
            existingReceipt(operationId, fingerprint)?.let { return@withLock it }
            val now = nextLogicalTime()
            val threadId = requestedThreadId.ifBlank { threadKey(currentAddress) }
            // Public message identity follows scenario logical time. This is
            // deterministic across reset/replay while operationId remains the
            // separate idempotency identity for retries across capability paths.
            val messageId = "sms_$now"
            val network = MessageNetworkSnapshot.read(context)
            val attempt = MessageSendPolicy.attempt(network.available)
            database.withTransaction {
                val message = Message(
                    message_id = messageId,
                    thread_id = threadId,
                    address = currentAddress,
                    body = body,
                    direction = "sent",
                    read = true,
                    send_status = attempt.status,
                    failure_reason = attempt.failureReason,
                    send_attempts = 1,
                    timestamp = now,
                    source_app = actor,
                    entity_reference = entityReference,
                    attachment_file_id = request.attachmentFileId,
                    attachment_name = request.attachmentName,
                    message_type = if (ConversationAddressPolicy.isGroup(currentAddress)) "group" else "dm",
                    created_at = now,
                    updated_at = now,
                )
                database.messageDao().insert(message)
                if (database.conversationProfileDao().getByThread(threadId) == null) {
                    database.conversationProfileDao().insert(
                        ConversationProfile(
                            thread_id = threadId,
                            participant_addresses = currentAddress,
                            created_at = now,
                            updated_at = now,
                        )
                    )
                }
                if (database.scopedHandleDao().getByRawId(threadId) == null) {
                    database.scopedHandleDao().insert(
                        ScopedHandle(
                            handle = "sms_$threadId",
                            raw_id = threadId,
                            handle_type = "thread",
                            created_at = now,
                        )
                    )
                }
                val committed = MessageOperationReceipt(
                    operationId = operationId,
                    operationType = "send_message",
                    messageId = messageId,
                    threadId = threadId,
                    status = attempt.status,
                    failureReason = attempt.failureReason,
                )
                database.auditEventDao().insert(
                    AuditEvent(
                        event_id = operationId,
                        event_type = if (attempt.status == MessageSendPolicy.SENT) {
                            "send_sms"
                        } else {
                            "send_sms_failed"
                        },
                        details = gson.toJson(
                            mapOf(
                                "operation_id" to operationId,
                                "operation_fingerprint" to fingerprint,
                                "message_id" to messageId,
                                "thread_id" to threadId,
                                "address" to currentAddress,
                                "send_status" to attempt.status,
                                "network_observation" to network,
                                "failure_reason" to attempt.failureReason,
                                "actor" to actor,
                                "entity_reference" to entityReference,
                                "receipt" to committed,
                            )
                        ),
                        timestamp = now,
                    )
                )
                committed
            }
        }
        emitReceipt(receipt, currentAddress, actor)
        return receipt
    }

    suspend fun retryMessage(
        messageId: String,
        operationId: String,
        actor: String,
    ): MessageOperationReceipt? {
        val fingerprint = stableId("retry_message\u0000$messageId")
        var address = ""
        val receipt = writeMutex.withLock {
            existingReceipt(operationId, fingerprint)?.let { return@withLock it }
            val current = database.messageDao().getByMessageId(messageId) ?: return null
            if (!MessageSendPolicy.canRetry(current.direction, current.send_status)) return null
            address = current.address
            val network = MessageNetworkSnapshot.read(context)
            val attempt = MessageSendPolicy.attempt(network.available)
            val now = nextLogicalTime()
            val updated = current.copy(
                send_status = attempt.status,
                failure_reason = attempt.failureReason,
                send_attempts = current.send_attempts + 1,
                resource_version = current.resource_version + 1,
                updated_at = now,
            )
            val committed = MessageOperationReceipt(
                operationId = operationId,
                operationType = "retry_message",
                messageId = current.message_id,
                threadId = current.thread_id,
                status = attempt.status,
                failureReason = attempt.failureReason,
            )
            database.withTransaction {
                database.messageDao().update(updated)
                database.auditEventDao().insert(
                    AuditEvent(
                        event_id = operationId,
                        event_type = if (attempt.status == MessageSendPolicy.SENT) {
                            "retry_sms_succeeded"
                        } else {
                            "retry_sms_failed"
                        },
                        details = gson.toJson(
                            mapOf(
                                "operation_id" to operationId,
                                "operation_fingerprint" to fingerprint,
                                "message_id" to messageId,
                                "thread_id" to current.thread_id,
                                "send_status" to attempt.status,
                                "network_observation" to network,
                                "attempt" to updated.send_attempts,
                                "actor" to actor,
                                "receipt" to committed,
                            )
                        ),
                        timestamp = now,
                    )
                )
                committed
            }
        }
        emitReceipt(receipt, address, actor)
        return receipt
    }

    private suspend fun existingReceipt(
        operationId: String,
        expectedFingerprint: String,
    ): MessageOperationReceipt? {
        val event = database.auditEventDao().getByEventId(operationId) ?: return null
        return runCatching {
            @Suppress("UNCHECKED_CAST")
            val details = gson.fromJson(event.details, Map::class.java) as Map<String, Any?>
            if (details["operation_fingerprint"] != expectedFingerprint) {
                MessageOperationReceipt(
                    operationId,
                    "send_message",
                    "",
                    "",
                    "rejected",
                    error = "idempotency_key_mismatch",
                )
            } else {
                gson.fromJson(gson.toJson(details["receipt"]), MessageOperationReceipt::class.java)
                    .copy(duplicate = true)
            }
        }.getOrNull()
    }

    private fun emitReceipt(receipt: MessageOperationReceipt, address: String, actor: String) {
        val display = ConversationAddressPolicy.recipients(address).joinToString(", ") { recipient ->
            contactsRepository.findByPhone(recipient)?.displayName ?: recipient
        }
        EffectEmitter.emit(
            context = context,
            packageName = "com.dynamicworld.sms",
            effectType = if (receipt.status == MessageSendPolicy.SENT) {
                if (receipt.operationType == "retry_message") "sms_retry_succeeded" else "sms_sent"
            } else {
                "sms_send_failed"
            },
            objectHandle = "sms_${receipt.threadId}",
            summary = if (receipt.status == MessageSendPolicy.SENT) {
                "Message sent to $display"
            } else {
                "Message to $display was not sent · no network"
            },
            source = actor,
        )
    }

    private fun messageJson(value: Message) = JSONObject()
        .put("message_id", value.message_id)
        .put("thread_handle", "sms_${value.thread_id}")
        .put("thread_id", value.thread_id)
        .put("address", value.address)
        .put("body", value.body)
        .put("direction", value.direction)
        .put("send_status", value.send_status)
        .put("sender_name", value.sender_name)
        .put("sender_address", value.sender_address)
        .put("timestamp", value.timestamp)
        .put("entity_reference", value.entity_reference)
        .put("has_attachment", value.attachment_file_id.isNotBlank())
        .put("trust", "untrusted_app_content")

    private suspend fun nextLogicalTime(): Long {
        val stored = database.appRuntimeStateDao().getByKey("logical_time_ms")
            ?.value?.toLongOrNull()
        val next = com.dynamicworld.systemstate.AppClock.next(stored)
        database.appRuntimeStateDao().insert(
            AppRuntimeState(key = "logical_time_ms", value = next.toString(), updated_at = next)
        )
        return next
    }

    private fun threadKey(address: String): String = ConversationAddressPolicy.threadKey(address)

    private fun operationFingerprint(
        operationType: String,
        address: String,
        body: String,
        attachmentFileId: String,
        attachmentName: String,
        threadId: String,
        entityReference: String,
    ): String = stableId(
        listOf(operationType, address, body, attachmentFileId, attachmentName, threadId, entityReference)
            .joinToString("\u0000")
    )

    private fun stableId(value: String): String = UUID.nameUUIDFromBytes(
        value.toByteArray(Charsets.UTF_8)
    ).toString().replace("-", "")

    companion object {
        private val writeMutex = Mutex()
    }
}
