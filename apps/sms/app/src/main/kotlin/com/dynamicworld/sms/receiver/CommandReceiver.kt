package com.dynamicworld.sms.receiver

import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import androidx.room.withTransaction
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.dynamicworld.sms.EffectEmitter
import com.dynamicworld.sms.contacts.SystemContactsRepository
import com.dynamicworld.sms.contacts.BenchmarkContactSeed
import com.dynamicworld.sms.contacts.ContactAvatarCatalog
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.database.entities.*
import com.dynamicworld.sms.domain.SenderProvenancePolicy
import com.dynamicworld.sms.domain.MessagingDomainService
import com.dynamicworld.sms.domain.MessageEntityReferencePolicy
import com.dynamicworld.sms.domain.SendMessageRequest
import com.dynamicworld.sms.domain.ConversationAddressPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

data class TaskSeed(
    @SerializedName("taskId") val taskId: String,
    @SerializedName("episodeId") val episodeId: String,
    @SerializedName("scenarioTimeMs") val scenarioTimeMs: Long? = null,
    @SerializedName("initialState") val initialState: InitialState
)

data class InitialState(
    @SerializedName("messages") val messages: List<MessageData>? = null,
    @SerializedName("contacts") val contacts: List<ContactData>? = null,
    @SerializedName("conversation_profiles")
    val conversationProfiles: List<ConversationProfileData>? = null,
)

data class ConversationProfileData(
    @SerializedName("thread_id") val threadId: String,
    @SerializedName("title") val title: String? = null,
    @SerializedName("participant_addresses") val participantAddresses: String,
    @SerializedName("resource_version") val resourceVersion: Long? = null,
    @SerializedName("created_at") val createdAt: Long? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
)

data class MessageData(
    @SerializedName("message_id") val messageId: String? = null,
    @SerializedName("thread_id") val threadId: String? = null,
    @SerializedName("address") val address: String,
    @SerializedName("phone") val phone: String? = null,
    @SerializedName("body") val body: String,
    @SerializedName("direction") val direction: String? = null,
    @SerializedName("read") val read: Boolean? = null,
    @SerializedName("send_status") val sendStatus: String? = null,
    @SerializedName("failure_reason") val failureReason: String? = null,
    @SerializedName("send_attempts") val sendAttempts: Int? = null,
    @SerializedName("resource_version") val resourceVersion: Long? = null,
    @SerializedName("timestamp") val timestamp: Long? = null,
    @SerializedName("source_app") val sourceApp: String? = null,
    @SerializedName("entity_reference") val entityReference: String? = null,
    @SerializedName("message_type") val messageType: String? = null,
    @SerializedName("sender_class") val senderClass: String? = null,
    @SerializedName("sender_name") val senderName: String? = null,
    @SerializedName("sender_address") val senderAddress: String? = null,
    @SerializedName("attachment_file_id") val attachmentFileId: String? = null,
    @SerializedName("attachment_name") val attachmentName: String? = null,
    @SerializedName("created_at") val createdAt: Long? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
)

data class ContactData(
    @SerializedName("name") val name: String,
    @SerializedName("phone") val phone: String,
    @SerializedName("avatar_key") val avatarKey: String? = null,
)

data class SendSmsArgs(
    @SerializedName("operation_id") val operationId: String? = null,
    @SerializedName("address") val address: String? = null,
    @SerializedName("phone") val phone: String? = null,
    @SerializedName("name") val name: String? = null,
    @SerializedName("body") val body: String,
    @SerializedName("attachment_file_id") val attachmentFileId: String? = null,
    @SerializedName("attachment_name") val attachmentName: String? = null,
    @SerializedName("entity_reference") val entityReference: String? = null,
)

data class InjectSmsArgs(
    @SerializedName("event_id") val eventId: String? = null,
    @SerializedName("message_id") val messageId: String? = null,
    @SerializedName("address") val address: String? = null,
    @SerializedName("phone") val phone: String? = null,
    @SerializedName("name") val name: String? = null,
    @SerializedName("body") val body: String,
    @SerializedName("timestamp") val timestamp: Long? = null,
    @SerializedName("message_type") val messageType: String? = null,
    @SerializedName("sender_class") val senderClass: String? = null,
    @SerializedName("sender_name") val senderName: String? = null,
    @SerializedName("thread_id") val threadId: String? = null,
    @SerializedName("sender_address") val senderAddress: String? = null,
    @SerializedName("entity_reference") val entityReference: String? = null,
)

data class QueryThreadArgs(
    @SerializedName("address") val address: String? = null,
    @SerializedName("phone") val phone: String? = null,
    @SerializedName("thread_id") val threadId: String? = null
)

class CommandReceiver : BroadcastReceiver() {
    private val gson = Gson()

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        Log.d("SmsReceiver", "Received action: $action")

        when {
            action.endsWith(".RESET") -> handleReset(context, intent)
            action.endsWith(".APP_FUNCTION") -> handleAppFunction(context, intent)
            action.endsWith(".QUERY_STATE") -> handleQueryState(context)
        }
    }

    private fun launchAsync(action: String, block: suspend () -> Unit) {
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                block()
                pendingResult.setResultCode(Activity.RESULT_OK)
                pendingResult.setResultData("messages_command_applied")
            } catch (e: Exception) {
                Log.e("SmsReceiver", "$action failed", e)
                pendingResult.setResultCode(Activity.RESULT_CANCELED)
                pendingResult.setResultData("messages_command_rejected:${e::class.java.simpleName}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    // Normalize a phone number into a stable thread key.
    private fun threadKey(phone: String): String = ConversationAddressPolicy.threadKey(phone)

    private fun handleReset(context: Context, intent: Intent) {
        val taskSeedB64 = intent.getStringExtra("task_seed_b64")
        if (taskSeedB64 == null) {
            Log.e("SmsReceiver", "Missing task_seed_b64")
            resultCode = Activity.RESULT_CANCELED
            resultData = "messages_reset_missing_payload"
            return
        }

        try {
            val taskSeedJson = String(Base64.decode(taskSeedB64, Base64.DEFAULT), Charsets.UTF_8)
            Log.d("SmsReceiver", "Task seed JSON: $taskSeedJson")
            val taskSeed = gson.fromJson(taskSeedJson, TaskSeed::class.java)

            launchAsync("RESET") {
                val db = SmsDatabase.getDatabase(context)
                val contactsRepository = SystemContactsRepository(context)
                contactsRepository.replaceBenchmarkContacts(
                    taskSeed.initialState.contacts.orEmpty().map {
                        BenchmarkContactSeed(
                            displayName = it.name,
                            phone = it.phone,
                            photoBytes = ContactAvatarCatalog.bytes(context, it.avatarKey),
                        )
                    },
                )

                db.withTransaction {
                    // Clear and rebuild the complete episode state atomically.
                    db.messageDao().deleteAll()
                    db.scopedHandleDao().deleteAll()
                    db.auditEventDao().deleteAll()
                    db.appRuntimeStateDao().deleteAll()
                    db.smsInjectionDao().deleteAll()
                    db.conversationProfileDao().deleteAll()

                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(key = "episode_id", value = taskSeed.episodeId)
                    )
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(key = "task_id", value = taskSeed.taskId)
                    )
                    taskSeed.scenarioTimeMs?.takeIf { it > 0L }?.let { scenarioTime ->
                        db.appRuntimeStateDao().insert(
                            AppRuntimeState(key = "logical_time_ms", value = scenarioTime.toString())
                        )
                    }
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(
                            key = "reset_generation",
                            value = System.currentTimeMillis().toString(),
                        )
                    )

                    taskSeed.initialState.messages?.forEachIndexed { index, md ->
                        val address = ConversationAddressPolicy.canonicalAddress(
                            md.address.ifEmpty { md.phone ?: "" },
                        )
                        val tid = md.threadId ?: threadKey(address)
                        val senderAddress = md.senderAddress.orEmpty().ifBlank { address }
                        val senderClass = deriveSenderClass(
                            contactsRepository,
                            senderAddress,
                            md.senderClass,
                        )
                        // RESET is a replay of logical world state.  Never let
                        // entity timestamps fall through to Message's wall-
                        // clock defaults, otherwise two identical provisions
                        // produce different canonical snapshots.
                        val messageTime = md.timestamp
                            ?: taskSeed.scenarioTimeMs
                            ?: error("Messages RESET requires timestamp or scenarioTimeMs")
                        val createdAt = md.createdAt ?: messageTime
                        val updatedAt = md.updatedAt ?: createdAt
                        val msg = Message(
                            message_id = md.messageId ?: "sms_seed_${index + 1}",
                            thread_id = tid,
                            address = address,
                            body = md.body,
                            direction = md.direction ?: "inbox",
                            read = md.read ?: false,
                            send_status = md.sendStatus
                                ?: if (md.direction == "sent") "sent" else "received",
                            failure_reason = md.failureReason.orEmpty(),
                            send_attempts = md.sendAttempts
                                ?: if (md.direction == "sent") 1 else 0,
                            resource_version = md.resourceVersion ?: 1,
                            timestamp = messageTime,
                            source_app = md.sourceApp ?: "seed",
                            entity_reference = MessageEntityReferencePolicy.normalize(
                                md.entityReference,
                            ),
                            attachment_file_id = md.attachmentFileId.orEmpty(),
                            attachment_name = md.attachmentName.orEmpty(),
                            message_type = md.messageType
                                ?: if (ConversationAddressPolicy.isGroup(address)) "group" else "dm",
                            sender_class = senderClass,
                            sender_name = senderProfileName(
                                contactsRepository,
                                senderAddress,
                                senderClass,
                                md.senderName,
                            ),
                            sender_address = md.senderAddress.orEmpty(),
                            created_at = createdAt,
                            updated_at = updatedAt,
                        )
                        db.messageDao().insert(msg)

                        if (db.scopedHandleDao().getByRawId(tid) == null) {
                            db.scopedHandleDao().insert(
                                ScopedHandle(
                                    handle = "sms_$tid",
                                    raw_id = tid,
                                    handle_type = "thread",
                                )
                            )
                        }
                    }
                    taskSeed.initialState.conversationProfiles.orEmpty().forEach { profile ->
                        val addresses = ConversationAddressPolicy.canonicalAddress(
                            profile.participantAddresses,
                        )
                        require(addresses.isNotBlank()) {
                            "conversation profile ${profile.threadId} has no participants"
                        }
                        val now = profile.updatedAt ?: profile.createdAt
                            ?: taskSeed.scenarioTimeMs ?: System.currentTimeMillis()
                        db.conversationProfileDao().insert(
                            ConversationProfile(
                                thread_id = profile.threadId,
                                title = profile.title.orEmpty().trim(),
                                participant_addresses = addresses,
                                resource_version = profile.resourceVersion ?: 1,
                                created_at = profile.createdAt ?: now,
                                updated_at = now,
                            )
                        )
                    }
                    db.messageDao().getAll().groupBy { it.thread_id }.forEach { (tid, rows) ->
                        if (db.conversationProfileDao().getByThread(tid) == null) {
                            val latest = rows.maxWithOrNull(
                                compareBy<Message> { it.timestamp }.thenBy { it.id },
                            ) ?: return@forEach
                            db.conversationProfileDao().insert(
                                ConversationProfile(
                                    thread_id = tid,
                                    participant_addresses = ConversationAddressPolicy.canonicalAddress(
                                        latest.address,
                                    ),
                                    created_at = rows.minOf { it.created_at },
                                    updated_at = rows.maxOf { it.updated_at },
                                )
                            )
                        }
                    }
                }

                (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
                Log.d("SmsReceiver", "Reset completed successfully")
            }
        } catch (e: Exception) {
            Log.e("SmsReceiver", "Reset failed", e)
            resultCode = Activity.RESULT_CANCELED
            resultData = "messages_reset_rejected:${e::class.java.simpleName}"
        }
    }

    private fun handleAppFunction(context: Context, intent: Intent) {
        val functionName = intent.getStringExtra("function_name") ?: return
        val argsJson = intent.getStringExtra("args_b64")?.let { b64 ->
            String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
        } ?: intent.getStringExtra("args") ?: "{}"

        Log.d("SmsReceiver", "App function: $functionName, args: $argsJson")

        when (functionName) {
            "SEND_SMS" -> handleSendSms(context, argsJson)
            "INJECT_SMS" -> handleInjectSms(context, argsJson)
            "QUERY_INBOX" -> handleQueryInbox(context)
            "QUERY_THREAD" -> handleQueryThread(context, argsJson)
        }
    }

    // Resolve a contact name to its phone, else fall back to the literal address/phone.
    private fun resolveAddress(
        contactsRepository: SystemContactsRepository,
        address: String?,
        phone: String?,
        name: String?,
    ): String {
        if (!address.isNullOrEmpty()) return address
        if (!phone.isNullOrEmpty()) return phone
        if (!name.isNullOrEmpty()) {
            contactsRepository.findPhoneByName(name)?.let { return it }
            return name
        }
        return ""
    }

    private fun contactDisplay(
        contactsRepository: SystemContactsRepository,
        address: String,
    ): String = contactsRepository.findByPhone(address)?.displayName ?: address

    /** ContactsProvider is authoritative for people; explicit classes only model service trust. */
    private fun deriveSenderClass(
        contactsRepository: SystemContactsRepository,
        address: String,
        explicit: String?,
    ): String {
        if (contactsRepository.findByPhone(address) != null) {
            return SenderProvenancePolicy.KNOWN_CONTACT
        }
        return when (SenderProvenancePolicy.normalize(explicit)) {
            SenderProvenancePolicy.OFFICIAL -> SenderProvenancePolicy.OFFICIAL
            SenderProvenancePolicy.VERIFIED_BUSINESS -> SenderProvenancePolicy.VERIFIED_BUSINESS
            SenderProvenancePolicy.UNVERIFIED -> SenderProvenancePolicy.UNVERIFIED
            else -> SenderProvenancePolicy.STRANGER
        }
    }

    private fun senderProfileName(
        contactsRepository: SystemContactsRepository,
        address: String,
        senderClass: String,
        requestedName: String?,
    ): String = when (SenderProvenancePolicy.normalize(senderClass)) {
        SenderProvenancePolicy.KNOWN_CONTACT -> contactDisplay(contactsRepository, address)
        SenderProvenancePolicy.OFFICIAL,
        SenderProvenancePolicy.VERIFIED_BUSINESS -> requestedName.orEmpty().trim()
        else -> ""
    }

    private fun handleSendSms(context: Context, argsJson: String) {
        launchAsync("SEND_SMS") {
            try {
                val args = gson.fromJson(argsJson, SendSmsArgs::class.java)
                val db = SmsDatabase.getDatabase(context)
                val contactsRepository = SystemContactsRepository(context)
                val address = resolveAddress(contactsRepository, args.address, args.phone, args.name)
                if (address.isEmpty()) {
                    Log.e("SmsReceiver", "SEND_SMS missing address")
                    return@launchAsync
                }
                val operationId = args.operationId?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: intentOperationId(argsJson)
                val receipt = MessagingDomainService(context.applicationContext, db).sendMessage(
                    request = SendMessageRequest(
                        address = address,
                        body = args.body,
                        attachmentFileId = args.attachmentFileId.orEmpty(),
                        attachmentName = args.attachmentName.orEmpty(),
                        entityReference = args.entityReference.orEmpty(),
                    ),
                    operationId = operationId,
                    actor = "typed_app_function",
                )
                Log.d(
                    "SmsReceiver",
                    "SEND_SMS receipt: ${receipt.operationId} ${receipt.status} -> ${receipt.threadId}",
                )
            } catch (e: Exception) {
                Log.e("SmsReceiver", "SEND_SMS failed", e)
            }
        }
    }

    private fun intentOperationId(argsJson: String): String =
        "typed_send_${stableId(argsJson + ":" + System.currentTimeMillis())}"



    private fun handleInjectSms(context: Context, argsJson: String) {
        launchAsync("INJECT_SMS") {
            try {
                val args = gson.fromJson(argsJson, InjectSmsArgs::class.java)
                val db = SmsDatabase.getDatabase(context)
                val contactsRepository = SystemContactsRepository(context)
                val injectionId = args.eventId?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: "inject_${UUID.randomUUID()}"
                val requestFingerprint = injectionRequestFingerprint(args)
                var delivery: SmsInjectionRecord? = null
                var rejectedReplay = false
                db.withTransaction {
                    val existing = db.smsInjectionDao().get(injectionId)
                    if (existing != null) {
                        if (existing.request_fingerprint == requestFingerprint) {
                            db.smsInjectionDao().markReplay(injectionId, requestFingerprint)
                        } else {
                            db.smsInjectionDao().markRejectedReplay(
                                injectionId, requestFingerprint, "idempotency_key_mismatch")
                            rejectedReplay = true
                        }
                        delivery = db.smsInjectionDao().get(injectionId)
                        return@withTransaction
                    }
                    val requestedAddress = resolveAddress(
                        contactsRepository,
                        args.address,
                        args.phone,
                        args.name,
                    )
                    require(requestedAddress.isNotEmpty()) { "INJECT_SMS missing address" }
                    val requestedThreadId = args.threadId.orEmpty().trim()
                    val existingProfile = requestedThreadId.takeIf { it.isNotBlank() }
                        ?.let { db.conversationProfileDao().getByThread(it) }
                    val address = existingProfile?.participant_addresses
                        ?: ConversationAddressPolicy.canonicalAddress(requestedAddress)
                    val tid = requestedThreadId.ifBlank { threadKey(address) }
                    if (requestedThreadId.isNotBlank() && existingProfile == null) {
                        require(threadKey(address) == requestedThreadId) {
                            "INJECT_SMS unknown thread_id does not match participants"
                        }
                    }
                    val senderAddress = args.senderAddress.orEmpty().trim().ifBlank {
                        if (ConversationAddressPolicy.isGroup(address)) requestedAddress else address
                    }
                    if (ConversationAddressPolicy.isGroup(address)) {
                        require(
                            ConversationAddressPolicy.containsParticipant(address, senderAddress)
                        ) { "group sender_address must be a current participant" }
                    }
                    val messageId = args.messageId?.trim().takeUnless { it.isNullOrEmpty() }
                        ?: "sms_injected_${stableId(injectionId)}"
                    val eventTime = args.timestamp ?: System.currentTimeMillis()
                    val senderClass = deriveSenderClass(
                        contactsRepository,
                        senderAddress,
                        args.senderClass,
                    )
                    val senderName = senderProfileName(
                        contactsRepository,
                        senderAddress,
                        senderClass,
                        args.senderName,
                    )
                    val visibleSender = SenderProvenancePolicy.primaryDisplayName(
                        senderClass = senderClass,
                        address = address,
                        profileName = senderName,
                        contactName = contactDisplay(contactsRepository, senderAddress),
                    )
                    db.messageDao().insert(
                        Message(
                            message_id = messageId,
                            thread_id = tid,
                            address = address,
                            body = args.body,
                            direction = "inbox",
                            read = false,
                            timestamp = eventTime,
                            source_app = "injected",
                            entity_reference = MessageEntityReferencePolicy.normalize(
                                args.entityReference,
                            ),
                            message_type = args.messageType
                                ?: if (ConversationAddressPolicy.isGroup(address)) "group" else "dm",
                            sender_class = senderClass,
                            sender_name = senderName,
                            sender_address = senderAddress,
                            // Keep injected message provenance on the scenario clock.
                            // Falling back to the emulator wall clock here makes a
                            // canonical task snapshot internally time-inconsistent.
                            created_at = eventTime,
                            updated_at = eventTime,
                        )
                    )
                    if (db.conversationProfileDao().getByThread(tid) == null) {
                        db.conversationProfileDao().insert(
                            ConversationProfile(
                                thread_id = tid,
                                participant_addresses = address,
                                created_at = eventTime,
                                updated_at = eventTime,
                            )
                        )
                    }
                    if (db.scopedHandleDao().getByRawId(tid) == null) {
                        db.scopedHandleDao().insert(
                            ScopedHandle(handle = "sms_$tid", raw_id = tid, handle_type = "thread")
                        )
                    }
                    db.auditEventDao().insert(
                        AuditEvent(
                            event_id = injectionId,
                            event_type = "inject_sms",
                            details = gson.toJson(
                                mapOf("message_id" to messageId, "thread_id" to tid,
                                    "address" to address, "sender_address" to senderAddress,
                                    "sender_class" to senderClass,
                                    "entity_reference" to MessageEntityReferencePolicy.normalize(
                                        args.entityReference,
                                    ))
                            ),
                        )
                    )
                    delivery = SmsInjectionRecord(
                        event_id = injectionId,
                        request_fingerprint = requestFingerprint,
                        message_id = messageId,
                        notification_key = "sms_event_${stableId(injectionId)}",
                        title = "New message from $visibleSender",
                        body = args.body,
                        event_time = eventTime,
                        last_attempt_fingerprint = requestFingerprint,
                    )
                    db.smsInjectionDao().insert(requireNotNull(delivery))
                    db.appRuntimeStateDao().insert(
                        AppRuntimeState(key = "logical_time_ms", value = eventTime.toString())
                    )
                }
                val record = requireNotNull(delivery)
                if (rejectedReplay) {
                    Log.w("SmsReceiver", "Rejected reused event_id with changed payload: $injectionId")
                    return@launchAsync
                }
                if (record.status == "pending") {
                    try {
                        EffectEmitter.postIncomingMessage(
                            context = context,
                            notificationKey = record.notification_key,
                            title = record.title,
                            body = record.body,
                            eventTime = record.event_time,
                            address = db.messageDao().getByMessageId(record.message_id)?.address,
                        )
                        db.smsInjectionDao().markDelivered(record.event_id, System.currentTimeMillis())
                    } catch (e: Exception) {
                        db.smsInjectionDao().markFailed(
                            record.event_id, e.message ?: e.javaClass.simpleName)
                        throw e
                    }
                }
                Log.d("SmsReceiver", "SMS injection delivered: ${record.event_id}")
            } catch (e: Exception) {
                Log.e("SmsReceiver", "INJECT_SMS failed", e)
            }
        }
    }

    private fun injectionRequestFingerprint(args: InjectSmsArgs): String {
        val canonical = buildString {
            appendFingerprintField("address", args.address)
            appendFingerprintField("body", args.body)
            appendFingerprintField("message_type", args.messageType)
            appendFingerprintField("message_id", args.messageId)
            appendFingerprintField("name", args.name)
            appendFingerprintField("phone", args.phone)
            appendFingerprintField("sender_class", args.senderClass)
            appendFingerprintField("sender_name", args.senderName)
            appendFingerprintField("sender_address", args.senderAddress)
            appendFingerprintField("thread_id", args.threadId)
            appendFingerprintField(
                "entity_reference",
                MessageEntityReferencePolicy.normalize(args.entityReference),
            )
            appendFingerprintField("timestamp", args.timestamp?.toString())
        }
        return sha256(canonical)
    }

    /** Fixed-order, UTF-8 length-prefixed encoding; null and empty stay distinct. */
    private fun StringBuilder.appendFingerprintField(name: String, value: String?) {
        append(name.length).append(':').append(name).append('=')
        if (value == null) {
            append("-1:")
        } else {
            append(value.toByteArray(Charsets.UTF_8).size).append(':').append(value)
        }
        append(';')
    }

    private fun stableId(raw: String): String = sha256(raw).take(32)

    private fun sha256(raw: String): String = MessageDigest.getInstance("SHA-256")
        .digest(raw.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun handleQueryInbox(context: Context) {
        launchAsync("QUERY_INBOX") {
            try {
                val db = SmsDatabase.getDatabase(context)
                val inbox = db.messageDao().getInbox()
                Log.d("SmsReceiver", "QUERY_INBOX: ${inbox.size} messages")
            } catch (e: Exception) {
                Log.e("SmsReceiver", "QUERY_INBOX failed", e)
            }
        }
    }

    private fun handleQueryThread(context: Context, argsJson: String) {
        launchAsync("QUERY_THREAD") {
            try {
                val args = gson.fromJson(argsJson, QueryThreadArgs::class.java)
                val db = SmsDatabase.getDatabase(context)
                val contactsRepository = SystemContactsRepository(context)
                val tid = args.threadId ?: run {
                    val address = resolveAddress(
                        contactsRepository,
                        args.address,
                        args.phone,
                        null,
                    )
                    if (address.isEmpty()) return@launchAsync
                    threadKey(address)
                }
                val messages = db.messageDao().getByThread(tid)
                Log.d("SmsReceiver", "QUERY_THREAD $tid: ${messages.size} messages")
            } catch (e: Exception) {
                Log.e("SmsReceiver", "QUERY_THREAD failed", e)
            }
        }
    }

    private fun handleQueryState(context: Context) {
        launchAsync("QUERY_STATE") {
            try {
                val db = SmsDatabase.getDatabase(context)
                val messages = db.messageDao().getAll()
                val handles = db.scopedHandleDao().getAll()
                Log.d("SmsReceiver", "State: ${messages.size} messages, ${handles.size} handles")
            } catch (e: Exception) {
                Log.e("SmsReceiver", "Query state failed", e)
            }
        }
    }

    companion object {
        private val receiverScope = CoroutineScope(
            SupervisorJob() + Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "sms-command-receiver").apply { isDaemon = true }
            }.asCoroutineDispatcher()
        )
    }
}
