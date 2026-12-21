package com.dynamicworld.sms

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.Bundle
import android.util.Base64
import android.util.Log
import androidx.room.withTransaction
import com.dynamicworld.sms.contacts.SystemContactsRepository
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.domain.ConversationAddressPolicy
import com.dynamicworld.sms.domain.MessagingDomainService
import com.dynamicworld.sms.domain.SendMessageRequest
import com.dynamicworld.systemstate.AndroidSystemStateProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

class SmsProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.sms.provider"
        val MESSAGES_URI: Uri = Uri.parse("content://$AUTHORITY/messages")
        val CONTACTS_URI: Uri = Uri.parse("content://$AUTHORITY/contacts")
        val STATE_URI: Uri = Uri.parse("content://$AUTHORITY/state")
        val CONVERSATION_PROFILES_URI: Uri = Uri.parse("content://$AUTHORITY/conversation_profiles")
        val AUDIT_EVENTS_URI: Uri = Uri.parse("content://$AUTHORITY/audit_events")
        private const val MESSAGES = 1
        private const val CONTACTS = 2
        private const val STATE = 3
        private const val CONVERSATION_PROFILES = 4
        private const val AUDIT_EVENTS = 5
        private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "messages", MESSAGES)
            addURI(AUTHORITY, "contacts", CONTACTS)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "conversation_profiles", CONVERSATION_PROFILES)
            addURI(AUTHORITY, "audit_events", AUDIT_EVENTS)
        }
        private val SNAPSHOT_QUERIES = listOf(
            "messages" to "SELECT * FROM (SELECT * FROM messages ORDER BY timestamp DESC LIMIT 200) ORDER BY timestamp ASC",
            "state" to "SELECT * FROM app_runtime_state",
            "conversation_profiles" to "SELECT * FROM conversation_profiles ORDER BY updated_at DESC, thread_id ASC LIMIT 200",
            "audit_events" to "SELECT * FROM audit_events ORDER BY timestamp DESC LIMIT 200",
        )
    }

    private lateinit var db: SmsDatabase

    override fun onCreate(): Boolean {
        db = SmsDatabase.getDatabase(context!!)
        runBlocking {
            db.smsInjectionDao().pending().forEach { row ->
                try {
                    EffectEmitter.postIncomingMessage(
                        requireNotNull(context), row.notification_key, row.title, row.body, row.event_time,
                        address = db.messageDao().getByMessageId(row.message_id)?.address)
                    db.smsInjectionDao().markDelivered(row.event_id, System.currentTimeMillis())
                } catch (e: Exception) {
                    db.smsInjectionDao().markFailed(row.event_id, e.message ?: e.javaClass.simpleName)
                }
            }
        }
        return true
    }

    override fun query(
        uri: Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?
    ): Cursor? {
        authorizeWorldCaller()
        return queryWorld(uri, projection, selection, selectionArgs, sortOrder)
    }

    private fun queryWorld(
        uri: Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?
    ): Cursor? {
        return when (uriMatcher.match(uri)) {
            MESSAGES -> queryMessages(uri)
            CONTACTS -> queryContacts()
            STATE -> queryState()
            CONVERSATION_PROFILES -> queryConversationProfiles(uri)
            AUDIT_EVENTS -> queryAuditEvents(uri)
            else -> null
        }
    }

    private fun limitOf(uri: Uri, def: Int = 200): Int =
        uri.getQueryParameter("limit")?.toIntOrNull()?.coerceIn(1, 1000) ?: def

    // Optional ?thread_id=<id> filter to scope to one conversation.
    private fun queryMessages(uri: Uri): Cursor = runBlocking {
        val threadId = uri.getQueryParameter("thread_id")
        val rows = if (threadId != null) db.messageDao().getByThread(threadId)
        else db.messageDao().getAll()
        val limited = rows.takeLast(limitOf(uri))
        val cursor = MatrixCursor(
            arrayOf(
                "message_id", "thread_id", "address", "body",
                "direction", "read", "send_status", "failure_reason",
                "send_attempts", "resource_version", "timestamp", "source_app",
                "entity_reference",
                "attachment_file_id", "attachment_name",
                "message_type", "sender_class", "sender_name", "sender_address",
                "created_at", "updated_at"
            )
        )
        for (r in limited) cursor.addRow(
            arrayOf(
                r.message_id, r.thread_id, r.address, r.body,
                r.direction, if (r.read) 1 else 0, r.send_status, r.failure_reason,
                r.send_attempts, r.resource_version, r.timestamp, r.source_app,
                r.entity_reference,
                r.attachment_file_id, r.attachment_name,
                r.message_type, r.sender_class, r.sender_name, r.sender_address,
                r.created_at, r.updated_at
            )
        )
        Log.d("SmsProvider", "messages query: ${limited.size} rows")
        cursor
    }

    private fun queryContacts(): Cursor {
        val rows = SystemContactsRepository(requireNotNull(context)).listContacts()
        val cursor = MatrixCursor(
            arrayOf("contact_id", "lookup_key", "name", "phone", "photo_thumbnail_uri")
        )
        for (r in rows) {
            cursor.addRow(
                arrayOf(r.contactId, r.lookupKey, r.displayName, r.phone, r.photoThumbnailUri)
            )
        }
        return cursor
    }

    private fun queryState(): Cursor = runBlocking {
        val rows = db.appRuntimeStateDao().getAll()
        val cursor = MatrixCursor(arrayOf("key", "value", "updated_at"))
        for (r in rows) cursor.addRow(arrayOf(r.key, r.value, r.updated_at))
        Log.d("SmsProvider", "state query: ${rows.size} rows")
        cursor
    }

    private fun queryConversationProfiles(uri: Uri): Cursor = runBlocking {
        val threadId = uri.getQueryParameter("thread_id")
        val rows = if (threadId.isNullOrBlank()) {
            db.conversationProfileDao().getAll()
        } else {
            listOfNotNull(db.conversationProfileDao().getByThread(threadId))
        }.take(limitOf(uri))
        val cursor = MatrixCursor(
            arrayOf(
                "thread_id", "title", "participant_addresses", "resource_version",
                "created_at", "updated_at",
            )
        )
        rows.forEach { row ->
            cursor.addRow(
                arrayOf(
                    row.thread_id, row.title, row.participant_addresses, row.resource_version,
                    row.created_at, row.updated_at,
                )
            )
        }
        cursor
    }

    private fun queryAuditEvents(uri: Uri): Cursor = runBlocking {
        val rows = db.auditEventDao().getAll().take(limitOf(uri))
        val cursor = MatrixCursor(arrayOf("event_id", "event_type", "details", "timestamp"))
        rows.forEach { row ->
            cursor.addRow(arrayOf(row.event_id, row.event_type, row.details, row.timestamp))
        }
        cursor
    }

    override fun getType(uri: Uri): String = when (uriMatcher.match(uri)) {
        MESSAGES -> "vnd.android.cursor.dir/vnd.$AUTHORITY.messages"
        CONTACTS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.contacts"
        CONVERSATION_PROFILES -> "vnd.android.cursor.dir/vnd.$AUTHORITY.conversation-profiles"
        AUDIT_EVENTS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.audit-events"
        else -> "vnd.android.cursor.dir/vnd.$AUTHORITY.state"
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        // These are public OS-tool methods, not evaluator readback. Authenticate
        // every other method before runBlocking changes the Binder identity.
        if (method != "search_message" && method != "send_message") authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle = runBlocking(Dispatchers.IO) {
        val input = extras ?: Bundle()
        if (method == "search_message" || method == "send_message") {
            return@runBlocking osSystemToolCall(method, arg, input)
        }
        val result = when (method) {
            "sms_injection_status" -> {
                val eventId = input.getString("event_id") ?: arg
                if (eventId.isNullOrBlank()) failure("missing_event_id") else {
                    val row = db.smsInjectionDao().get(eventId)
                    if (row == null) failure("not_found") else Bundle().apply {
                        putBoolean("ok", true)
                        putString("event_id", row.event_id)
                        putString("request_fingerprint", row.request_fingerprint)
                        putString("message_id", row.message_id)
                        putString("delivery_status", row.status)
                        putInt("attempts", row.attempts)
                        putInt("replay_count", row.replay_count)
                        putInt("rejected_count", row.rejected_count)
                        putString("last_error", row.last_error)
                        putString("last_attempt_status", row.last_attempt_status)
                        putString("last_attempt_error", row.last_attempt_error)
                        putString("last_attempt_fingerprint", row.last_attempt_fingerprint)
                    }
                }
            }
            "sms_reset_status" -> Bundle().apply {
                val episode = db.appRuntimeStateDao().getByKey("episode_id")
                putBoolean("ok", episode != null)
                putString("episode_id", episode?.value ?: "")
                if (episode == null) putString("error", "not_initialized")
            }
            "messages_snapshot_v1" -> {
                val payload = buildSnapshotJson().toString().toByteArray(Charsets.UTF_8)
                Bundle().apply {
                    putBoolean("ok", true)
                    putInt("schema_version", 1)
                    putString("consistency_class", "room_atomic_plus_framework_contacts_sample")
                    putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                }
            }
            else -> failure("unknown_method")
        }
        result.withJsonEnvelope()
    }

    /** Frozen OS system-tool adapter over the same Room domain rendered by MainActivity. */
    private suspend fun osSystemToolCall(method: String, arg: String?, input: Bundle): Bundle = try {
        val arguments = JSONObject(input.getString("arguments_json") ?: "{}")
        val domain = MessagingDomainService(requireNotNull(context), db)
        when (method) {
            "search_message" -> {
                val query = arguments.getString("content")
                val source = domain.searchMessages(query, threadId = "", address = "", limit = 50)
                val messages = source.getJSONArray("messages")
                if (messages.length() == 0) {
                    bindingNoData()
                } else {
                    val contacts = SystemContactsRepository(requireNotNull(context))
                    val items = JSONArray()
                    repeat(messages.length()) { index ->
                        val message = messages.getJSONObject(index)
                        val address = message.optString("address")
                        val senderAddress = message.optString("sender_address").ifBlank { address }
                        val sender = if (message.optString("direction") == "sent") {
                            "You"
                        } else {
                            message.optString("sender_name").ifBlank {
                                contacts.findByPhone(senderAddress)?.displayName ?: senderAddress
                            }
                        }
                        items.put(JSONObject()
                            .put("entityId", message.getString("message_id"))
                            .put("sender", sender)
                            .put("phoneNumber", senderAddress)
                            .put("content", message.optString("body"))
                            .put("timestamp", message.optLong("timestamp"))
                            .put("direction", message.optString("direction"))
                            .put("status", message.optString("send_status"))
                            .put("threadId", message.optString("thread_id")))
                    }
                    bindingOk(JSONObject().put("count", items.length()).put("items", items))
                }
            }
            "send_message" -> {
                val phoneNumber = ConversationAddressPolicy.canonicalAddress(arguments.getString("phoneNumber"))
                val content = arguments.getString("content")
                val operationId = input.getString("action_id") ?: arg
                require(!operationId.isNullOrBlank()) { "action_id is required" }
                val receipt = domain.sendMessage(
                    SendMessageRequest(address = phoneNumber, body = content),
                    operationId = operationId,
                    actor = "os_system_tool",
                )
                if (receipt.status == "rejected") {
                    bindingFailure("INVALID_ARGUMENT", receipt.error.ifBlank { "message was rejected" })
                } else if (receipt.status != "sent") {
                    bindingFailure("MESSAGE_NOT_SENT", receipt.failureReason.ifBlank { "message was not sent" })
                } else {
                    bindingOk(JSONObject()
                        .put("action", "send_message")
                        .put("phoneNumber", phoneNumber)
                        .put("content", content)
                        .put("status", receipt.status)
                        .put("entityId", receipt.messageId)
                        .put("threadId", receipt.threadId)
                        .put("operationId", receipt.operationId)
                        .put("duplicate", receipt.duplicate))
                }
            }
            else -> bindingFailure("UNKNOWN_METHOD", "unsupported OS system-tool method")
        }
    } catch (error: IllegalArgumentException) {
        bindingFailure("INVALID_ARGUMENT", error.message ?: "invalid arguments")
    } catch (error: Exception) {
        bindingFailure("MESSAGES_TOOL_FAILED", error.message ?: error.javaClass.simpleName)
    }

    private fun bindingOk(result: JSONObject) = Bundle().apply {
        putString("status", "ok")
        putString("result_json", result.toString())
    }

    private fun bindingNoData() = Bundle().apply { putString("status", "no_data") }

    private fun bindingFailure(code: String, message: String) = Bundle().apply {
        putString("status", "failed")
        putString("error_code", code)
        putString("error_message", message.take(500))
    }

    private suspend fun buildSnapshotJson(): JSONObject = db.withTransaction {
        JSONObject().apply {
            SNAPSHOT_QUERIES.forEach { (surface, sql) -> put(surface, readRows(sql)) }
            // ContactsProvider is an OS-owned database and cannot share Room's
            // SQLite transaction. It is sampled once while the App-owned read
            // transaction is held, and the envelope names that weaker boundary.
            put("contacts", readFrameworkContacts())
        }
    }

    private fun readRows(sql: String): JSONArray {
        val rows = JSONArray()
        db.openHelper.readableDatabase.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                val row = JSONObject()
                cursor.columnNames.forEachIndexed { index, column ->
                    val value: Any = when (cursor.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                        Cursor.FIELD_TYPE_BLOB -> Base64.encodeToString(cursor.getBlob(index), Base64.NO_WRAP)
                        else -> cursor.getString(index)
                    }
                    row.put(column, value)
                }
                rows.put(row)
            }
        }
        return rows
    }

    private fun readFrameworkContacts(): JSONArray = JSONArray().apply {
        SystemContactsRepository(requireNotNull(context)).listContacts().forEach { contact ->
            put(JSONObject().apply {
                put("contact_id", contact.contactId)
                put("lookup_key", contact.lookupKey)
                put("name", contact.displayName)
                put("phone", contact.phone)
                put("photo_thumbnail_uri", contact.photoThumbnailUri ?: JSONObject.NULL)
            })
        }
    }

    private fun failure(error: String): Bundle = Bundle().apply {
        putBoolean("ok", false)
        putString("error", error)
    }

    private fun Bundle.withJsonEnvelope(): Bundle = apply {
        val envelope = JSONObject()
        keySet().filter { it != "result_json" }.sorted().forEach { key ->
            envelope.put(key, get(key) ?: JSONObject.NULL)
        }
        clear()
        putString("result_json", envelope.toString())
    }

    // Write path: harness uses broadcast (CommandReceiver), not ContentProvider insert
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
}
