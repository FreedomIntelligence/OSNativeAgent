package com.dynamicworld.email.domain

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.withTransaction
import com.dynamicworld.email.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID

/** The only Email domain write path. Ordinary reads never repair or reseed mutable data. */
class EmailRepository internal constructor(private val context: Context,
    private val database: EmailDatabase = EmailDatabase.open(context),
    filesRoot: File = context.filesDir,
) {
    private val dao = database.dao()
    private val mutex = Mutex()
    private val attachmentDirectory = File(filesRoot, "attachments").apply { mkdirs() }
    private val spoolDirectory = File(filesRoot, "email_delivery_spool").apply { mkdirs() }

    fun observeRevision(): Flow<Long> = dao.observeRevision()

    suspend fun execute(function: String, args: JSONObject, actor: String = "gui"): JSONObject {
        if (function == "import_attachment") return guarded { importAttachment(string(args, "draftId"), Uri.parse(string(args, "uri")), actor) }
        return guarded {
            mutex.withLock {
                filesTransaction(reclaimUnlinked = function !in READ_FUNCTIONS) {
                    ensureState()
                    if (function in READ_FUNCTIONS) read(function, args)
                    else {
                        if (function !in WRITE_FUNCTIONS) throw EmailFailure("INVALID_ARGUMENT", "Unknown function: $function")
                        val requestId = optionalString(args, "requestId").ifEmpty { id("op") }
                        val hash = sha256((function + "\n" + canonical(args)).toByteArray())
                        dao.operation(requestId)?.let { previous ->
                            if (previous.function != function || previous.argumentHash != hash)
                                throw EmailFailure("IDEMPOTENCY_CONFLICT", "requestId was used for different arguments")
                            return@filesTransaction JSONObject(previous.resultJson)
                        }
                        val revision = nextRevision()
                        val result = write(function, args, revision)
                        result.put("revision", revision)
                        dao.operation(EmailOperation(requestId, function, hash, actor, result.toString(), revision))
                        result
                    }
                }
            }
        }
    }

    suspend fun reset(seed: JSONObject): JSONObject = guarded {
        mutex.withLock {
            filesTransaction {
                dao.clearLinks(); dao.clearAttachments(); dao.clearDrafts(); dao.clearMessages()
                dao.clearOperations(); dao.clearWorldEvents(); dao.clearDeliveries()
                val account = optionalString(seed, "account").ifEmpty { DEFAULT_ACCOUNT }
                validateAddress(account)
                dao.state(EmailState(account = account, revision = 1, epoch = id("epoch")))
                val messages = optionalArray(seed, "messages")
                for (index in 0 until messages.length()) {
                    val value = messages.getJSONObject(index)
                    val message = buildMessage(value, null, 1, forcedLabels = null)
                    dao.message(message)
                    importPayloadAttachments(message.id, value, 1)
                }
                val drafts = optionalArray(seed, "drafts")
                for (index in 0 until drafts.length()) {
                    val value = drafts.getJSONObject(index)
                    val payload = value.optJSONObject("message") ?: value
                    val message = buildMessage(payload, null, 1, listOf("DRAFT"))
                    dao.message(message)
                    dao.draft(EmailDraft(optionalString(value, "id").ifEmpty { id("draft") }, message.id))
                    importPayloadAttachments(message.id, payload, 1)
                }
                JSONObject().put("ok", true).put("revision", 1).put("account", account)
                    .put("messageCount", dao.messages().size).put("draftCount", dao.drafts().size)
            }
        }
    }

    suspend fun applyEvent(event: JSONObject): JSONObject = guarded {
        mutex.withLock {
            filesTransaction {
                ensureState()
                val eventId = optionalString(event, "eventId").ifEmpty { optionalString(event, "id") }
                if (eventId.isEmpty()) throw EmailFailure("INVALID_EVENT", "eventId is required")
                val type = string(event, "type")
                val payload = event.optJSONObject("payload") ?: event.optJSONObject("message") ?: JSONObject().also {
                    if (event.has("messageId")) it.put("messageId", event.get("messageId"))
                }
                if (!payload.has("internalDate") && event.has("logicalTime") && type != "delete_message")
                    payload.put("internalDate", event.get("logicalTime"))
                val hash = sha256(canonical(event).toByteArray())
                dao.worldEvent(eventId)?.let { previous ->
                    if (previous.eventHash != hash) throw EmailFailure("IDEMPOTENCY_CONFLICT", "eventId changed payload")
                    return@filesTransaction JSONObject(previous.resultJson).put("duplicate", true).put("replayed", true).also { it.remove("notification") }
                }
                val revision = nextRevision()
                val result = when (type) {
                    "receive_message", "upsert_message" -> {
                        val messageId = optionalString(payload, "id").ifEmpty { optionalString(payload, "messageId") }
                        val existing = if (messageId.isEmpty()) null else dao.message(messageId)
                        if (type == "receive_message" && existing != null)
                            throw EmailFailure("MESSAGE_EXISTS", "receive_message requires a new message id")
                        val labels = if (type == "receive_message" && !payload.has("labelIds")) listOf("INBOX", "UNREAD") else null
                        val message = buildMessage(payload, existing, revision, labels)
                        dao.message(message)
                        if (payload.has("attachments")) {
                            dao.deleteLinks(message.id)
                            importPayloadAttachments(message.id, payload, revision)
                        }
                        JSONObject().put("ok", true).put("message", messageJson(message)).also {
                            if (type == "receive_message") it.put("notification", JSONObject()
                                .put("id", message.id.hashCode() and Int.MAX_VALUE)
                                .put("tag", "email:${message.id}")
                                .put("title", message.fromAddress).put("text", message.subject))
                        }
                    }
                    "delete_message" -> {
                        val messageId = optionalString(payload, "messageId").ifEmpty { string(payload, "id") }
                        requireMessage(messageId)
                        dao.deleteLinks(messageId); dao.deleteDraftForMessage(messageId); dao.deleteMessage(messageId)
                        JSONObject().put("ok", true).put("deletedMessageId", messageId)
                    }
                    else -> throw EmailFailure("UNKNOWN_EVENT", "Unsupported Email event: $type")
                }
                result.put("revision", revision).put("replayed", false)
                dao.worldEvent(EmailWorldEvent(eventId, hash, type, result.toString(), revision))
                result
            }
        }
    }

    /** Complete canonical tables, including empty arrays, for separate evaluator readback. */
    suspend fun snapshot(): JSONObject = guarded {
        mutex.withLock {
            filesTransaction(reclaimUnlinked = false) {
                val state = ensureState()
                JSONObject().put("ok", true).put("schemaVersion", 1)
                    .put("messages", jsonArray(dao.messages().map { messageJson(it) }))
                    .put("drafts", jsonArray(dao.drafts().map { draftJson(it) }))
                    .put("attachments", jsonArray(dao.attachments().map { attachmentJson(it, false) }))
                    .put("message_attachments", jsonArray(dao.links().map { JSONObject()
                        .put("messageId", it.messageId).put("attachmentId", it.attachmentId).put("inline", it.inline) }))
                    .put("operations", jsonArray(dao.operations().map { JSONObject().put("requestId", it.requestId)
                        .put("function", it.function).put("argumentHash", it.argumentHash).put("actor", it.actor)
                        .put("result", JSONObject(it.resultJson)).put("revision", it.revision) }))
                    .put("world_events", jsonArray(dao.worldEvents().map { JSONObject().put("eventId", it.eventId)
                        .put("eventHash", it.eventHash).put("type", it.type).put("result", JSONObject(it.resultJson))
                        .put("revision", it.revision) }))
                    .put("deliveries", jsonArray(dao.deliveries().map { deliveryJson(it) }))
                    .put("state", jsonArray(listOf(JSONObject().put("id", state.id).put("account", state.account)
                        .put("revision", state.revision).put("epoch", state.epoch))))
            }
        }
    }

    suspend fun importAttachment(draftId: String, uri: Uri, actor: String = "gui"): JSONObject = guarded {
        if (uri.scheme != "content") throw EmailFailure("INVALID_ARGUMENT", "Only granted content URIs may be imported")
        val ownAttachmentId = if (uri.authority == "${context.packageName}.attachments") {
            if (uri.pathSegments.size != 1 || !uri.pathSegments.single().matches(Regex("[A-Za-z0-9_-]{1,160}")))
                throw EmailFailure("INVALID_ARGUMENT", "Invalid public attachment URI")
            uri.pathSegments.single()
        } else null
        val initialRemaining = mutex.withLock {
            val draft = requireDraft(draftId)
            if (ownAttachmentId != null) requireVisibleAttachment(ownAttachmentId)
            MAX_ATTACHMENT_BYTES - attachmentSize(draft.messageId)
        }
        // ContentResolver can call our own provider, whose visibility checks
        // acquire this repository's mutex. Never hold it across provider I/O.
        // Normal resolver access retains Android's URI permission enforcement.
        var filename = "attachment"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) filename = cursor.getString(0) ?: filename
        }
        val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"
        val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
            val result = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var count: Int
            while (stream.read(buffer).also { count = it } != -1) {
                if (result.size().toLong() + count > initialRemaining)
                    throw EmailFailure("ATTACHMENT_TOO_LARGE", "Draft attachments exceed 25 MiB")
                result.write(buffer, 0, count)
            }
            result.toByteArray()
        } ?: throw EmailFailure("ATTACHMENT_UNREADABLE", "Unable to read content URI")
        mutex.withLock {
            filesTransaction {
                ensureState()
                val draft = requireDraft(draftId)
                if (ownAttachmentId != null) {
                    val currentSource = requireVisibleAttachment(ownAttachmentId)
                    if (currentSource.size != bytes.size.toLong() || currentSource.sha256 != sha256(bytes))
                        throw EmailFailure("ATTACHMENT_UNREADABLE", "Public attachment changed during import")
                }
                if (attachmentSize(draft.messageId) + bytes.size > MAX_ATTACHMENT_BYTES)
                    throw EmailFailure("ATTACHMENT_TOO_LARGE", "Draft attachments exceed 25 MiB")
                val revision = nextRevision()
                val attachment = storeAttachment(filename, mimeType, bytes)
                dao.link(EmailAttachmentLink(draft.messageId, attachment.id, false))
                val message = requireMessage(draft.messageId).copy(resourceVersion = revision)
                dao.message(message)
                val result = draftJson(draft).put("ok", true).put("importedAttachmentId", attachment.id).put("revision", revision)
                dao.operation(EmailOperation(id("op"), "import_attachment", sha256(uri.toString().toByteArray()),
                    actor, result.toString(), revision))
                result
            }
        }
    }

    /** GUI field editing preserves existing attachment membership atomically; public update_draft remains a full replacement. */
    suspend fun saveDraftFields(draftId: String, fields: JSONObject, actor: String = "gui"): JSONObject = guarded {
        mutex.withLock {
            filesTransaction {
                ensureState()
                val draft = requireDraft(draftId)
                val current = requireMessage(draft.messageId)
                val arguments = JSONObject(fields.toString()).put("draftId", draftId)
                if (!arguments.has("to")) arguments.put("to", JSONArray(current.toRecipients))
                if (!arguments.has("cc")) arguments.put("cc", JSONArray(current.ccRecipients))
                if (!arguments.has("bcc")) arguments.put("bcc", JSONArray(current.bccRecipients))
                if (!arguments.has("subject")) arguments.put("subject", current.subject)
                if (!arguments.has("body")) arguments.put("body", current.plaintextBody)
                if (!arguments.has("htmlBody")) arguments.put("htmlBody", current.htmlBody)
                if (!arguments.has("replyToMessageId")) arguments.put("replyToMessageId", current.replyToMessageId)
                val retained = dao.linksFor(current.id)
                val revision = nextRevision()
                val result = write("update_draft", arguments, revision, retained, quoteReplyBody = false).put("revision", revision)
                dao.operation(EmailOperation(id("op"), "update_draft", sha256(canonical(arguments).toByteArray()),
                    actor, result.toString(), revision))
                result
            }
        }
    }

    /** Internal GUI read helper; public AppFunctions keep the declared capability set. */
    suspend fun getDraftForGui(draftId: String): JSONObject = guarded {
        mutex.withLock { filesTransaction(reclaimUnlinked = false) { draftJson(requireDraft(draftId)).put("ok", true) } }
    }

    /** Provider access is limited to attachments still referenced by current visible messages/drafts. */
    fun publicAttachmentFile(attachmentId: String): File? = runBlocking(Dispatchers.IO) {
        mutex.withLock {
            val attachment = dao.attachment(attachmentId) ?: return@withLock null
            val visible = dao.links().filter { it.attachmentId == attachmentId }.any { link ->
                dao.message(link.messageId)?.let { "TRASH" !in labels(it) } ?: false
            }
            if (!visible) null else File(attachmentDirectory, attachment.fileName).takeIf {
                it.isFile && it.length() == attachment.size && sha256(it.readBytes()) == attachment.sha256
            }
        }
    }
    fun publicAttachmentMetadata(attachmentId: String): JSONObject? = runBlocking(Dispatchers.IO) {
        if (publicAttachmentFile(attachmentId) == null) null
        else dao.attachment(attachmentId)?.let { attachmentJson(it, false) }
    }

    private suspend fun read(function: String, args: JSONObject): JSONObject = when (function) {
        "list_messages" -> {
            val predicate = EmailSearch.compile(optionalString(args, "q"))
            val requiredLabels = strings(args, "labelIds").toSet()
            val includeSpamTrash = boolean(args, "includeSpamTrash", false)
            val records = dao.messages().filter { message ->
                val currentLabels = labels(message)
                "DRAFT" !in currentLabels && (includeSpamTrash || currentLabels.none { it == "SPAM" || it == "TRASH" }) &&
                    currentLabels.containsAll(requiredLabels) && predicate(SearchDocument(message.subject,
                        message.fromAddress, jsonStrings(message.toRecipients), message.plaintextBody + "\n" + message.htmlBody,
                        dao.linksFor(message.id).mapNotNull { dao.attachment(it.attachmentId)?.filename },
                        currentLabels, message.internalDate, recipients(message)))
            }
            val page = paginate(records, args)
            JSONObject().put("ok", true).put("messages", jsonArray(page.first.map { JSONObject().put("id", it.id).put("threadId", it.threadId) }))
                .put("resultSizeEstimate", records.size).also { if (page.second != null) it.put("nextPageToken", page.second) }
        }
        "get_message" -> messageJson(requireMessage(string(args, "messageId"))).put("ok", true)
        "list_drafts" -> {
            val predicate = EmailSearch.compile(optionalString(args, "q"))
            val records = dao.drafts().map { it to requireMessage(it.messageId) }.filter { (_, message) ->
                predicate(searchDocument(message))
            }.sortedWith(compareByDescending<Pair<EmailDraft, EmailMessage>> { it.second.internalDate }.thenBy { it.first.id }).map { it.first }
            val page = paginate(records, args)
            JSONObject().put("ok", true).put("drafts", jsonArray(page.first.map { draftJson(it) }))
                .put("resultSizeEstimate", records.size).also { if (page.second != null) it.put("nextPageToken", page.second) }
        }
        "get_attachment" -> {
            val message = requireMessage(string(args, "messageId"))
            val attachmentId = string(args, "attachmentId")
            if ("TRASH" in labels(message) || dao.linksFor(message.id).none { it.attachmentId == attachmentId })
                throw EmailFailure("NOT_FOUND", "Attachment is not visible on that message")
            val attachment = dao.attachment(attachmentId) ?: throw EmailFailure("NOT_FOUND", "Attachment not found")
            verifyAttachmentFile(attachment)
            val metadata = attachmentJson(attachment, dao.linksFor(message.id).first { it.attachmentId == attachmentId }.inline)
            JSONObject().put("ok", true).put("attachment", metadata).put("contentUri", metadata.getString("contentUri"))
        }
        else -> throw EmailFailure("INVALID_ARGUMENT", "Unknown function: $function")
    }

    private suspend fun write(function: String, args: JSONObject, revision: Long,
        retainedAttachments: List<EmailAttachmentLink>? = null, quoteReplyBody: Boolean = true): JSONObject = when (function) {
        "create_draft" -> {
            val message = resolveReply(buildMessage(args, null, revision, listOf("DRAFT")).copy(id = id("msg")), args)
            dao.message(message)
            importPayloadAttachments(message.id, args, revision)
            val draft = EmailDraft(id("draft"), message.id)
            dao.draft(draft)
            draftJson(draft).put("ok", true)
        }
        "update_draft" -> {
            val draft = requireDraft(string(args, "draftId"))
            val previous = requireMessage(draft.messageId)
            // Full replacement, including recipients, bodies, and attachment membership.
            val message = resolveReply(buildMessage(args, null, revision, listOf("DRAFT"))
                .copy(id = id("msg"), threadId = previous.threadId, internalDate = previous.internalDate), args, quoteReplyBody)
            dao.message(message)
            if (retainedAttachments != null) retainedAttachments.forEach { dao.link(it.copy(messageId = message.id)) }
            else importPayloadAttachments(message.id, args, revision)
            dao.deleteLinks(previous.id); dao.deleteMessage(previous.id)
            val updated = draft.copy(messageId = message.id)
            dao.draft(updated)
            draftJson(updated).put("ok", true)
        }
        "send_draft" -> sendDraft(requireDraft(string(args, "draftId")), revision)
        "delete_draft" -> {
            val draft = requireDraft(string(args, "draftId"))
            dao.deleteLinks(draft.messageId); dao.deleteMessage(draft.messageId); dao.deleteDraft(draft.id)
            JSONObject().put("ok", true).put("deleted", true).put("draftId", draft.id)
        }
        "modify_message" -> {
            val message = requireMessage(string(args, "messageId"))
            if ("DRAFT" in labels(message)) throw EmailFailure("INVALID_ARGUMENT", "Draft labels are controlled by draft operations")
            val add = strings(args, "addLabelIds"); val remove = strings(args, "removeLabelIds")
            if ((add + remove).any { it !in EDITABLE_LABELS }) throw EmailFailure("INVALID_ARGUMENT", "Editable labels are INBOX, UNREAD, TRASH, STARRED, SPAM")
            if (add.any { it.isBlank() } || remove.any { it.isBlank() }) throw EmailFailure("INVALID_ARGUMENT", "Empty label")
            if (add.toSet().intersect(remove.toSet()).isNotEmpty()) throw EmailFailure("INVALID_ARGUMENT", "addLabelIds and removeLabelIds overlap")
            val changedLabels = (labels(message) + add - remove.toSet()).toMutableSet()
            if ("TRASH" in changedLabels) changedLabels.remove("INBOX")
            val changed = message.copy(labelIds = JSONArray(changedLabels.sorted()).toString(), resourceVersion = revision)
            dao.message(changed); messageJson(changed).put("ok", true)
        }
        "attach_to_draft" -> {
            val draft = requireDraft(string(args, "draftId"))
            val attachment = dao.attachment(string(args, "attachmentId")) ?: throw EmailFailure("NOT_FOUND", "Attachment not found")
            // Reuse only publicly reachable bytes, not arbitrary orphan attachment identifiers.
            if (dao.links().none { link -> link.attachmentId == attachment.id && dao.message(link.messageId)?.let { "TRASH" !in labels(it) } == true })
                throw EmailFailure("NOT_FOUND", "Attachment is no longer visible")
            verifyAttachmentFile(attachment)
            val alreadyLinked = dao.linksFor(draft.messageId).any { it.attachmentId == attachment.id }
            if (!alreadyLinked && attachmentSize(draft.messageId) + attachment.size > MAX_ATTACHMENT_BYTES)
                throw EmailFailure("ATTACHMENT_TOO_LARGE", "Draft attachments exceed 25 MiB")
            dao.link(EmailAttachmentLink(draft.messageId, attachment.id, boolean(args, "inline", false)))
            dao.message(requireMessage(draft.messageId).copy(resourceVersion = revision))
            draftJson(draft).put("ok", true)
        }
        "remove_attachment" -> {
            val draft = requireDraft(string(args, "draftId"))
            val attachmentId = string(args, "attachmentId")
            if (dao.linksFor(draft.messageId).none { it.attachmentId == attachmentId }) throw EmailFailure("NOT_FOUND", "Attachment is not on draft")
            dao.deleteLink(draft.messageId, attachmentId)
            dao.message(requireMessage(draft.messageId).copy(resourceVersion = revision))
            draftJson(draft).put("ok", true)
        }
        else -> throw EmailFailure("INVALID_ARGUMENT", "Unknown function: $function")
    }

    private suspend fun sendDraft(draft: EmailDraft, revision: Long): JSONObject {
        val oldMessage = requireMessage(draft.messageId)
        val recipients = recipients(oldMessage)
        if (recipients.isEmpty()) throw EmailFailure("INVALID_ARGUMENT", "At least one to, cc, or bcc recipient is required")
        recipients.forEach(::validateAddress)
        val state = ensureState()
        val sentId = id("msg")
        val timestamp = System.currentTimeMillis()
        val currentLinks = dao.linksFor(oldMessage.id)
        val mimeAttachments = currentLinks.map { link ->
            val attachment = dao.attachment(link.attachmentId) ?: throw EmailFailure("ATTACHMENT_MISSING", "Attachment metadata is missing")
            val file = verifyAttachmentFile(attachment)
            MimeAttachment(attachment.id, attachment.filename, attachment.mimeType, link.inline, file.readBytes())
        }
        val mime = EmailMime.build(sentId, state.account, jsonStrings(oldMessage.toRecipients), jsonStrings(oldMessage.ccRecipients),
            oldMessage.subject, oldMessage.plaintextBody, oldMessage.htmlBody, timestamp, mimeAttachments, oldMessage.replyToMessageId)
        val deliveryId = id("delivery")
        val fileName = "$deliveryId.eml"
        writePrivateFile(spoolDirectory, fileName, mime)
        val sentLabels = mutableListOf("SENT")
        if (recipients.any { it.equals(state.account, true) }) sentLabels += listOf("INBOX", "UNREAD")
        val sent = oldMessage.copy(id = sentId, fromAddress = state.account, internalDate = timestamp,
            labelIds = JSONArray(sentLabels).toString(), resourceVersion = revision)
        dao.message(sent)
        currentLinks.forEach { dao.link(it.copy(messageId = sentId)) }
        dao.deleteLinks(oldMessage.id); dao.deleteMessage(oldMessage.id); dao.deleteDraft(draft.id)
        val delivery = EmailDelivery(deliveryId, sentId, JSONArray(recipients).toString(), "simulation_local",
            "LOCAL_DELIVERED", fileName, sha256(mime), timestamp)
        dao.delivery(delivery)
        return messageJson(sent).put("ok", true).put("delivery", deliveryJson(delivery))
    }

    private suspend fun buildMessage(payload: JSONObject, previous: EmailMessage?, revision: Long,
        forcedLabels: List<String>?): EmailMessage {
        val state = ensureState()
        val messageId = previous?.id ?: optionalString(payload, "id").ifEmpty { optionalString(payload, "messageId").ifEmpty { id("msg") } }
        fun field(name: String, old: String, alias: String? = null): String = when {
            payload.has(name) -> optionalString(payload, name)
            alias != null && payload.has(alias) -> optionalString(payload, alias)
            else -> old
        }
        fun addresses(name: String, old: String, alias: String): String {
            val values = when { payload.has(name) -> strings(payload, name)
                payload.has(alias) -> strings(payload, alias); else -> jsonStrings(old) }
            values.forEach(::validateAddress)
            return JSONArray(values).toString()
        }
        val currentLabels = forcedLabels ?: if (payload.has("labelIds")) strings(payload, "labelIds")
            else previous?.let { labels(it).toList() } ?: listOf("INBOX", "UNREAD")
        if (currentLabels.any { it.isBlank() }) throw EmailFailure("INVALID_ARGUMENT", "Label ids cannot be empty")
        val date = if (payload.has("internalDate")) long(payload, "internalDate") else previous?.internalDate ?: System.currentTimeMillis()
        if (date < 0) throw EmailFailure("INVALID_ARGUMENT", "internalDate cannot be negative")
        val from = field("from", previous?.fromAddress ?: state.account, "fromAddress")
        validateAddress(from)
        val subject = field("subject", previous?.subject ?: "")
        if (subject.contains('\r') || subject.contains('\n')) throw EmailFailure("INVALID_HEADER", "Subject cannot contain a header newline")
        return EmailMessage(messageId, field("threadId", previous?.threadId ?: id("thread")),
            subject, from,
            addresses("to", previous?.toRecipients ?: "[]", "toRecipients"),
            addresses("cc", previous?.ccRecipients ?: "[]", "ccRecipients"),
            addresses("bcc", previous?.bccRecipients ?: "[]", "bccRecipients"),
            field("body", previous?.plaintextBody ?: "", "plaintextBody"),
            field("htmlBody", previous?.htmlBody ?: ""), date, JSONArray(currentLabels.distinct().sorted()).toString(),
            revision, field("replyToMessageId", previous?.replyToMessageId ?: ""))
    }

    private suspend fun importPayloadAttachments(messageId: String, payload: JSONObject, revision: Long) {
        val attachments = optionalArray(payload, "attachments")
        var decodedTotal = 0L
        for (index in 0 until attachments.length()) {
            val spec = attachments.getJSONObject(index)
            if (spec.has("id") || spec.has("attachmentId")) throw EmailFailure("INVALID_ARGUMENT", "Attachment payload uses content; use attach_to_draft to reuse an attachment")
            val content = optionalString(spec, "content")
            if (!spec.has("content")) throw EmailFailure("INVALID_ARGUMENT", "Attachment content is required")
            // Native Binder payloads are bounded. SAF remains the 25 MiB attachment path.
            if (content.length > ((MAX_INLINE_DECODED_BYTES + 2) / 3) * 4)
                throw EmailFailure("PAYLOAD_TOO_LARGE", "Decoded attachment input exceeds 256 KiB aggregate; use import_attachment")
            val bytes = try { Base64.getDecoder().decode(content) } catch (_: IllegalArgumentException) {
                throw EmailFailure("INVALID_ARGUMENT", "Attachment content must be base64") }
            decodedTotal += bytes.size
            if (decodedTotal > MAX_INLINE_DECODED_BYTES)
                throw EmailFailure("PAYLOAD_TOO_LARGE", "Decoded attachment input exceeds 256 KiB aggregate; use import_attachment")
            val attachment = storeAttachment(optionalString(spec, "filename").ifEmpty { "attachment.bin" },
                optionalString(spec, "mimeType").ifEmpty { "application/octet-stream" }, bytes)
            if (attachmentSize(messageId) + attachment.size > MAX_ATTACHMENT_BYTES)
                throw EmailFailure("ATTACHMENT_TOO_LARGE", "Message attachments exceed 25 MiB")
            dao.link(EmailAttachmentLink(messageId, attachment.id, boolean(spec, "inline", false)))
        }
    }

    private suspend fun storeAttachment(filename: String, mimeType: String, bytes: ByteArray): EmailAttachment {
        if (filename.isBlank() || filename.contains('\r') || filename.contains('\n')) throw EmailFailure("INVALID_ARGUMENT", "Invalid filename")
        if (!mimeType.matches(Regex("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+"))) throw EmailFailure("UNSUPPORTED_MIME", "Invalid MIME type")
        val attachmentId = id("attachment")
        val fileName = "$attachmentId.bin"
        writePrivateFile(attachmentDirectory, fileName, bytes)
        val attachment = EmailAttachment(attachmentId, filename, mimeType, bytes.size.toLong(), sha256(bytes), fileName)
        dao.attachment(attachment)
        return attachment
    }

    /** DB references commit the local delivery; files are durable before that
     * commit. A crash before commit can leave only an orphan, never a delivered
     * message with a deliberately missing spool. Reconcile on every operation. */
    private suspend fun <T> filesTransaction(reclaimUnlinked: Boolean = true, block: suspend () -> T): T {
        reconcilePrivateFiles(reclaimUnlinked)
        var failure: Throwable? = null
        try {
            return database.withTransaction { block() }
        } catch (problem: Throwable) {
            failure = problem
            throw problem
        } finally {
            try { reconcilePrivateFiles(reclaimUnlinked) }
            catch (cleanup: Throwable) {
                if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
            }
        }
    }

    // Called only while the repository mutex is held and no business transaction
    // is open. Never remove a file merely because a transaction has not committed.
    private suspend fun reconcilePrivateFiles(reclaimUnlinked: Boolean) {
        if (reclaimUnlinked) dao.deleteUnlinkedAttachments()
        retainFiles(attachmentDirectory, dao.attachments().map { it.fileName }.toSet())
        retainFiles(spoolDirectory, dao.deliveries().map { it.fileName }.toSet())
    }

    private fun retainFiles(directory: File, referenced: Set<String>) {
        val files = directory.listFiles() ?: throw EmailFailure("STORAGE_FAILURE", "Unable to inspect private storage")
        for (file in files) if (file.name !in referenced && !file.delete())
            throw EmailFailure("STORAGE_FAILURE", "Unable to reclaim unreferenced private file")
    }

    private fun writePrivateFile(directory: File, name: String, bytes: ByteArray) {
        val target = File(directory, name)
        val temporary = File(directory, "$name.tmp")
        try {
            java.io.FileOutputStream(temporary).use { stream ->
                stream.write(bytes)
                stream.flush()
                stream.fd.sync()
            }
            if (!temporary.renameTo(target)) throw EmailFailure("STORAGE_FAILURE", "Unable to commit private file")
        } finally { temporary.delete() }
    }
    private fun verifyAttachmentFile(attachment: EmailAttachment): File {
        val file = File(attachmentDirectory, attachment.fileName)
        if (!file.isFile || file.length() != attachment.size || sha256(file.readBytes()) != attachment.sha256)
            throw EmailFailure("ATTACHMENT_UNREADABLE", "Attachment bytes failed integrity check")
        return file
    }
    private suspend fun attachmentSize(messageId: String): Long = dao.linksFor(messageId).sumOf {
        dao.attachment(it.attachmentId)?.size ?: throw EmailFailure("ATTACHMENT_MISSING", "Missing linked attachment") }

    /** Caller holds the domain mutex; no ContentResolver/provider callbacks occur here. */
    private suspend fun requireVisibleAttachment(attachmentId: String): EmailAttachment {
        val attachment = dao.attachment(attachmentId) ?: throw EmailFailure("NOT_FOUND", "Attachment is not visible")
        val visible = dao.links().filter { it.attachmentId == attachmentId }.any { link ->
            dao.message(link.messageId)?.let { "TRASH" !in labels(it) } ?: false
        }
        if (!visible) throw EmailFailure("NOT_FOUND", "Attachment is not visible")
        verifyAttachmentFile(attachment)
        return attachment
    }

    private suspend fun searchDocument(message: EmailMessage) = SearchDocument(message.subject, message.fromAddress,
        jsonStrings(message.toRecipients), message.plaintextBody + "\n" + message.htmlBody,
        dao.linksFor(message.id).mapNotNull { dao.attachment(it.attachmentId)?.filename }, labels(message), message.internalDate, recipients(message))

    private suspend fun messageJson(message: EmailMessage): JSONObject = JSONObject()
        .put("id", message.id).put("threadId", message.threadId).put("subject", message.subject).put("from", message.fromAddress)
        .put("toRecipients", JSONArray(message.toRecipients)).put("ccRecipients", JSONArray(message.ccRecipients))
        .put("bccRecipients", JSONArray(message.bccRecipients)).put("plaintextBody", message.plaintextBody).put("htmlBody", message.htmlBody)
        .put("internalDate", message.internalDate).put("labelIds", JSONArray(message.labelIds)).put("resourceVersion", message.resourceVersion)
        .put("replyToMessageId", message.replyToMessageId).put("attachments", jsonArray(dao.linksFor(message.id).map { link ->
            attachmentJson(dao.attachment(link.attachmentId) ?: throw EmailFailure("ATTACHMENT_MISSING", "Missing attachment metadata"), link.inline) }))
    private suspend fun draftJson(draft: EmailDraft): JSONObject = JSONObject().put("id", draft.id).put("message", messageJson(requireMessage(draft.messageId)))
    private fun attachmentJson(attachment: EmailAttachment, inline: Boolean): JSONObject = JSONObject()
        .put("id", attachment.id).put("attachmentId", attachment.id).put("filename", attachment.filename).put("mimeType", attachment.mimeType)
        .put("size", attachment.size).put("sha256", attachment.sha256).put("inline", inline)
        .put("contentUri", "content://${context.packageName}.attachments/${attachment.id}")
    private fun deliveryJson(delivery: EmailDelivery) = JSONObject().put("id", delivery.id).put("messageId", delivery.messageId)
        .put("recipients", JSONArray(delivery.recipients)).put("transport", delivery.transport).put("status", delivery.status)
        .put("rfc822File", delivery.fileName).put("sha256", delivery.sha256).put("timestamp", delivery.timestamp)

    private suspend fun <T> paginate(records: List<T>, args: JSONObject): Pair<List<T>, String?> {
        val count = if (args.has("maxResults")) integer(args, "maxResults") else 100
        if (count !in 1..500) throw EmailFailure("INVALID_ARGUMENT", "maxResults must be in 1..500")
        val state = ensureState()
        val fingerprintArgs = JSONObject(args.toString()).also { it.remove("pageToken") }
        val fingerprint = sha256(canonical(fingerprintArgs).toByteArray())
        val pageToken = optionalString(args, "pageToken")
        val offset = if (pageToken.isEmpty()) 0 else try {
            val token = JSONObject(String(Base64.getUrlDecoder().decode(pageToken), Charsets.UTF_8))
            if (token.getString("epoch") != state.epoch || token.getLong("revision") != state.revision)
                throw EmailFailure("STALE_PAGE_TOKEN", "Application state changed; restart pagination")
            if (token.getString("queryHash") != fingerprint) throw EmailFailure("INVALID_PAGE_TOKEN", "Pagination arguments changed")
            token.getInt("offset").also { if (it < 0 || it > records.size) throw EmailFailure("INVALID_PAGE_TOKEN", "Invalid offset") }
        } catch (failure: EmailFailure) { throw failure }
        catch (_: Exception) { throw EmailFailure("INVALID_PAGE_TOKEN", "Malformed pageToken") }
        val end = minOf(offset + count, records.size)
        val next = if (end < records.size) Base64.getUrlEncoder().withoutPadding().encodeToString(JSONObject()
            .put("epoch", state.epoch).put("revision", state.revision).put("queryHash", fingerprint).put("offset", end).toString().toByteArray()) else null
        return records.subList(offset, end) to next
    }

    private suspend fun ensureState(): EmailState = dao.state() ?: EmailState(account = DEFAULT_ACCOUNT,
        revision = 0, epoch = id("epoch")).also { dao.state(it) }
    private suspend fun nextRevision(): Long { val state = ensureState(); val revision = state.revision + 1; dao.state(state.copy(revision = revision)); return revision }
    private suspend fun requireMessage(id: String) = dao.message(id) ?: throw EmailFailure("NOT_FOUND", "Message not found: $id")
    private suspend fun requireDraft(id: String) = dao.draft(id) ?: throw EmailFailure("NOT_FOUND", "Draft not found: $id")
    private suspend fun resolveReply(message: EmailMessage, arguments: JSONObject, quoteBody: Boolean = true): EmailMessage {
        if (message.replyToMessageId.isEmpty()) return message
        val original = requireMessage(message.replyToMessageId)
        if (!quoteBody) return message.copy(threadId = original.threadId)
        val bodies = EmailReply.bodies(original.plaintextBody, original.htmlBody, original.fromAddress,
            original.internalDate, message.plaintextBody, message.htmlBody)
        return message.copy(threadId = original.threadId, plaintextBody = bodies.first, htmlBody = bodies.second)
    }
    private fun labels(message: EmailMessage) = jsonStrings(message.labelIds).toSet()
    private fun recipients(message: EmailMessage) = jsonStrings(message.toRecipients) + jsonStrings(message.ccRecipients) + jsonStrings(message.bccRecipients)

    private suspend fun guarded(block: suspend () -> JSONObject): JSONObject = withContext(Dispatchers.IO) {
        try { block() } catch (failure: EmailFailure) { error(failure.code, failure.message) }
        catch (failure: SecurityException) { error("ACCESS_DENIED", failure.message ?: "Content URI read permission denied") }
        catch (failure: org.json.JSONException) { error("INVALID_ARGUMENT", failure.message ?: "Malformed JSON") }
        catch (failure: java.io.IOException) { error("STORAGE_FAILURE", failure.message ?: "Storage I/O failed") }
        catch (failure: android.database.sqlite.SQLiteException) { error("DATABASE_FAILURE", "Email database write failed; retry with the same requestId") }
    }

    companion object {
        const val DEFAULT_ACCOUNT = "qmzhu@example.test"
        const val MAX_ATTACHMENT_BYTES = 25L * 1024 * 1024
        const val MAX_INLINE_DECODED_BYTES = 256 * 1024
        private val READ_FUNCTIONS = setOf("list_messages", "get_message", "list_drafts", "get_attachment")
        private val WRITE_FUNCTIONS = setOf("create_draft", "update_draft", "send_draft", "delete_draft", "modify_message", "attach_to_draft", "remove_attachment")
        private val EDITABLE_LABELS = setOf("INBOX", "UNREAD", "TRASH", "STARRED", "SPAM")
        @Volatile private var instance: EmailRepository? = null
        fun get(context: Context): EmailRepository = instance ?: synchronized(this) {
            instance ?: EmailRepository(context.applicationContext).also { instance = it }
        }
        private fun error(code: String, message: String) = JSONObject().put("error", JSONObject().put("code", code).put("message", message))
        private fun id(prefix: String) = "$prefix-${UUID.randomUUID()}"
        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        private fun string(value: JSONObject, name: String): String = optionalString(value, name).also {
            if (it.isEmpty()) throw EmailFailure("INVALID_ARGUMENT", "$name is required") }
        private fun optionalString(value: JSONObject, name: String): String {
            if (!value.has(name)) return ""
            val field = value.get(name)
            if (field !is String) throw EmailFailure("INVALID_ARGUMENT", "$name must be a string")
            return field
        }
        private fun optionalArray(value: JSONObject, name: String): JSONArray {
            if (!value.has(name)) return JSONArray()
            return value.get(name) as? JSONArray ?: throw EmailFailure("INVALID_ARGUMENT", "$name must be an array")
        }
        private fun strings(value: JSONObject, name: String): List<String> {
            val items = optionalArray(value, name)
            return (0 until items.length()).map { index -> items.get(index) as? String
                ?: throw EmailFailure("INVALID_ARGUMENT", "$name must contain strings") }
        }
        private fun jsonStrings(value: String): List<String> { val array = JSONArray(value); return (0 until array.length()).map { array.getString(it) } }
        private fun boolean(value: JSONObject, name: String, default: Boolean): Boolean = if (!value.has(name)) default
            else value.get(name) as? Boolean ?: throw EmailFailure("INVALID_ARGUMENT", "$name must be a boolean")
        private fun long(value: JSONObject, name: String): Long {
            val raw = value.get(name)
            if (raw !is Number || raw.toDouble() != raw.toLong().toDouble()) throw EmailFailure("INVALID_ARGUMENT", "$name must be an integer")
            return raw.toLong()
        }
        private fun integer(value: JSONObject, name: String): Int = long(value, name).also {
            if (it !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) throw EmailFailure("INVALID_ARGUMENT", "$name outside integer range") }.toInt()
        private fun validateAddress(address: String) {
            if (!address.matches(Regex("[^\\s<>@,;]+@[^\\s<>@,;]+\\.[^\\s<>@,;]+")))
                throw EmailFailure("INVALID_EMAIL", "Address must be a bare email address")
        }
        private fun jsonArray(values: List<JSONObject>) = JSONArray().also { array -> values.forEach { array.put(it) } }
        private fun canonical(value: Any?): String = when (value) {
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            null, JSONObject.NULL -> "null"
            else -> value.toString()
        }
    }
}
