package com.dynamicworld.sms.domain

import android.content.Context
import androidx.room.withTransaction
import com.dynamicworld.sms.EffectEmitter
import com.dynamicworld.sms.contacts.SystemContactsRepository
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.database.entities.AppRuntimeState
import com.dynamicworld.sms.database.entities.AuditEvent
import com.dynamicworld.sms.database.entities.ConversationProfile
import com.dynamicworld.sms.database.entities.Message
import com.google.gson.Gson
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ConversationProfileMutationResult(
    val profile: ConversationProfile,
    val eventMessageId: String,
)

/** Canonical group identity/membership mutation surface used by GUI controls. */
class ConversationProfileService(
    private val context: Context,
    private val database: SmsDatabase,
) {
    private val contacts = SystemContactsRepository(context)
    private val gson = Gson()

    suspend fun ensureProfile(threadId: String, address: String): ConversationProfile =
        mutationMutex.withLock {
            database.conversationProfileDao().getByThread(threadId) ?: run {
                val now = nextLogicalTime()
                ConversationProfile(
                    thread_id = threadId,
                    participant_addresses = ConversationAddressPolicy.canonicalAddress(address),
                    created_at = now,
                    updated_at = now,
                ).also { database.conversationProfileDao().insert(it) }
            }
        }

    suspend fun renameGroup(
        threadId: String,
        requestedTitle: String,
        actor: String = "gui",
    ): ConversationProfileMutationResult? = mutate(
        threadId = threadId,
        operation = "rename_group",
        actor = actor,
    ) { current ->
        val title = requestedTitle.trim().take(80)
        if (title.isBlank() || title == current.title) return@mutate null
        current.copy(title = title) to "You named this conversation “$title”"
    }

    suspend fun addParticipant(
        threadId: String,
        address: String,
        actor: String = "gui",
    ): ConversationProfileMutationResult? = mutate(
        threadId = threadId,
        operation = "add_group_participant",
        actor = actor,
    ) { current ->
        val candidate = address.trim()
        if (candidate.isBlank() || ConversationAddressPolicy.containsParticipant(
                current.participant_addresses, candidate
            )
        ) return@mutate null
        val updated = ConversationAddressPolicy.canonicalAddress(
            ConversationAddressPolicy.recipients(current.participant_addresses) + candidate,
        )
        val display = contacts.findByPhone(candidate)?.displayName ?: candidate
        current.copy(participant_addresses = updated) to "You added $display"
    }

    suspend fun removeParticipant(
        threadId: String,
        address: String,
        actor: String = "gui",
    ): ConversationProfileMutationResult? = mutate(
        threadId = threadId,
        operation = "remove_group_participant",
        actor = actor,
    ) { current ->
        val remaining = ConversationAddressPolicy.recipients(current.participant_addresses)
            .filterNot { ConversationAddressPolicy.sameParticipant(it, address) }
        if (remaining.size < 2 || remaining.size == ConversationAddressPolicy.recipients(
                current.participant_addresses
            ).size
        ) return@mutate null
        val display = contacts.findByPhone(address)?.displayName ?: address
        current.copy(
            participant_addresses = ConversationAddressPolicy.canonicalAddress(remaining),
        ) to "You removed $display"
    }

    private suspend fun mutate(
        threadId: String,
        operation: String,
        actor: String,
        transform: (ConversationProfile) -> Pair<ConversationProfile, String>?,
    ): ConversationProfileMutationResult? = mutationMutex.withLock {
        val current = database.conversationProfileDao().getByThread(threadId) ?: return null
        if (!ConversationAddressPolicy.isGroup(current.participant_addresses)) return null
        val transformed = transform(current) ?: return null
        val now = nextLogicalTime()
        val updated = transformed.first.copy(
            thread_id = current.thread_id,
            resource_version = current.resource_version + 1,
            created_at = current.created_at,
            updated_at = now,
        )
        val eventMessageId = "sms_group_event_$now"
        val operationId = "gui_${operation}_${UUID.randomUUID()}"
        database.withTransaction {
            database.conversationProfileDao().update(updated)
            database.messageDao().insert(
                Message(
                    message_id = eventMessageId,
                    thread_id = current.thread_id,
                    address = updated.participant_addresses,
                    body = transformed.second,
                    direction = "system",
                    read = true,
                    send_status = "system",
                    timestamp = now,
                    source_app = actor,
                    message_type = "group_event",
                    created_at = now,
                    updated_at = now,
                )
            )
            database.auditEventDao().insert(
                AuditEvent(
                    event_id = operationId,
                    event_type = operation,
                    details = gson.toJson(
                        mapOf(
                            "actor" to actor,
                            "thread_id" to threadId,
                            "profile_resource_version" to updated.resource_version,
                            "participant_addresses" to updated.participant_addresses,
                            "title" to updated.title,
                            "event_message_id" to eventMessageId,
                        )
                    ),
                    timestamp = now,
                )
            )
        }
        EffectEmitter.emit(
            context = context,
            packageName = "com.dynamicworld.sms",
            effectType = operation,
            objectHandle = "sms_$threadId",
            summary = transformed.second,
            source = actor,
        )
        ConversationProfileMutationResult(updated, eventMessageId)
    }

    private suspend fun nextLogicalTime(): Long {
        val stored = database.appRuntimeStateDao().getByKey("logical_time_ms")
            ?.value?.toLongOrNull()
        val next = com.dynamicworld.systemstate.AppClock.next(stored)
        database.appRuntimeStateDao().insert(
            AppRuntimeState(key = "logical_time_ms", value = next.toString(), updated_at = next)
        )
        return next
    }

    companion object {
        private val mutationMutex = Mutex()
    }
}
