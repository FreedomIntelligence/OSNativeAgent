package com.dynamicworld.email.domain

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Base64

/** Only the isolated Email data is reset; no benchmark/profile/subject data is touched. */
class EmailRepositoryInstrumentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository = EmailRepository.get(context)
    @Before fun resetEmail() = runBlocking {
        assertFalse(repository.reset(JSONObject().put("account", "qmzhu@example.test")).has("error"))
    }
    @Test fun sendConsumesDraftHasNewMessageAndIdempotentRealLocalReceipt() = runBlocking {
        val pdf = "%PDF-1.4\nfixture\n%%EOF".toByteArray()
        val created = repository.execute("create_draft", JSONObject().put("to", JSONArray(listOf("qmzhu@example.test")))
            .put("subject", "budget").put("body", "hello")
            .put("attachments", JSONArray().put(JSONObject().put("filename", "预算.pdf").put("mimeType", "application/pdf")
                .put("content", Base64.getEncoder().encodeToString(pdf)))))
        assertFalse(created.toString(), created.has("error"))
        val draftId = created.getString("id")
        val draftMessageId = created.getJSONObject("message").getString("id")
        val sendArgs = JSONObject().put("draftId", draftId).put("requestId", "send-1")
        val sent = repository.execute("send_draft", sendArgs)
        assertFalse(sent.toString(), sent.has("error"))
        assertNotEquals(draftMessageId, sent.getString("id"))
        assertEquals("simulation_local", sent.getJSONObject("delivery").getString("transport"))
        assertEquals(0, repository.execute("list_drafts", JSONObject()).getJSONArray("drafts").length())
        assertEquals(sent.toString(), repository.execute("send_draft", sendArgs).toString())
        val eml = File(context.filesDir, "email_delivery_spool/" + sent.getJSONObject("delivery").getString("rfc822File"))
        assertTrue(eml.readText().contains(Base64.getEncoder().encodeToString(pdf)))
        val attachment = sent.getJSONArray("attachments").getJSONObject(0)
        assertArrayEquals(pdf, repository.publicAttachmentFile(attachment.getString("id"))!!.readBytes())
        assertEquals("NOT_FOUND", repository.execute("get_message", JSONObject().put("messageId", draftMessageId))
            .getJSONObject("error").getString("code"))
        assertEquals(1, repository.snapshot().getJSONArray("deliveries").length())
    }
    @Test fun rolledBackAttachmentBatchAndResetReclaimUnreferencedFiles() = runBlocking {
        val attachments = File(context.filesDir, "attachments")
        val spool = File(context.filesDir, "email_delivery_spool")
        val valid = JSONObject().put("filename", "valid.txt").put("mimeType", "text/plain")
            .put("content", Base64.getEncoder().encodeToString("bytes".toByteArray()))
        val invalid = JSONObject().put("filename", "bad.txt").put("mimeType", "invalid")
            .put("content", Base64.getEncoder().encodeToString("bad".toByteArray()))
        val rejected = repository.execute("create_draft", JSONObject().put("requestId", "rollback-files")
            .put("attachments", JSONArray().put(valid).put(invalid)))
        assertEquals("UNSUPPORTED_MIME", rejected.getJSONObject("error").getString("code"))
        assertEquals(0, repository.snapshot().getJSONArray("messages").length())
        assertEquals(0, attachments.listFiles()!!.size)
        File(attachments, "interrupted.bin").writeText("orphan from interrupted process")
        File(spool, "interrupted.eml.tmp").writeText("partial MIME")
        assertFalse(repository.execute("list_drafts", JSONObject()).has("error"))
        assertEquals(0, attachments.listFiles()!!.size)
        assertEquals(0, spool.listFiles()!!.size)
        val draft = repository.execute("create_draft", JSONObject().put("to", JSONArray(listOf("alice@example.test")))
            .put("subject", "cleanup").put("attachments", JSONArray().put(valid)))
        val sent = repository.execute("send_draft", JSONObject().put("draftId", draft.getString("id")).put("requestId", "send-cleanup"))
        assertFalse(sent.toString(), sent.has("error"))
        assertEquals(1, attachments.listFiles()!!.size)
        assertEquals(1, spool.listFiles()!!.size)
        assertFalse(repository.reset(JSONObject()).has("error"))
        assertEquals(0, attachments.listFiles()!!.size)
        assertEquals(0, spool.listFiles()!!.size)
    }

    @Test fun currentSearchTracksWorldUpdateDeleteAndReadIsPure() = runBlocking {
        val event = JSONObject().put("eventId", "receive-1").put("type", "receive_message").put("message", JSONObject()
            .put("id", "msg-one").put("from", "alice@example.test").put("to", JSONArray(listOf("qmzhu@example.test")))
            .put("subject", "评审").put("body", "budget"))
        assertTrue(repository.applyEvent(event).has("notification"))
        val duplicate = repository.applyEvent(event)
        assertTrue(duplicate.getBoolean("replayed")); assertFalse(duplicate.has("notification"))
        assertEquals(1, repository.execute("list_messages", JSONObject().put("q", "alice budget")).getJSONArray("messages").length())
        val beforeRead = repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision")
        repository.execute("get_message", JSONObject().put("messageId", "msg-one"))
        assertEquals(beforeRead, repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision"))
        assertTrue(repository.execute("get_message", JSONObject().put("messageId", "msg-one")).getJSONArray("labelIds").toString().contains("UNREAD"))
        repository.applyEvent(JSONObject().put("eventId", "update-1").put("type", "upsert_message")
            .put("message", JSONObject().put("id", "msg-one").put("body", "changed")))
        assertEquals(0, repository.execute("list_messages", JSONObject().put("q", "budget")).getJSONArray("messages").length())
        assertEquals(1, repository.execute("list_messages", JSONObject().put("q", "changed")).getJSONArray("messages").length())
        repository.applyEvent(JSONObject().put("eventId", "delete-1").put("type", "delete_message").put("messageId", "msg-one"))
        assertEquals(0, repository.execute("list_messages", JSONObject()).getJSONArray("messages").length())
        assertEquals(0, repository.snapshot().getJSONArray("messages").length())
        assertEquals(3, repository.snapshot().getJSONArray("world_events").length())
    }
    @Test fun conflictingRetriesAndStalePageTokensReject() = runBlocking {
        repeat(3) { index -> repository.applyEvent(JSONObject().put("eventId", "e-$index").put("type", "receive_message")
            .put("message", JSONObject().put("id", "m-$index").put("from", "sender@example.test").put("subject", "message $index"))) }
        val first = repository.execute("list_messages", JSONObject().put("maxResults", 1))
        val token = first.getString("nextPageToken")
        repository.execute("modify_message", JSONObject().put("messageId", "m-0").put("removeLabelIds", JSONArray(listOf("UNREAD"))))
        val page = repository.execute("list_messages", JSONObject().put("maxResults", 1).put("pageToken", token))
        assertEquals("STALE_PAGE_TOKEN", page.getJSONObject("error").getString("code"))
        val firstDraft = JSONObject().put("requestId", "draft-request").put("subject", "first")
        assertFalse(repository.execute("create_draft", firstDraft).has("error"))
        assertEquals("IDEMPOTENCY_CONFLICT", repository.execute("create_draft", JSONObject().put("requestId", "draft-request").put("subject", "different"))
            .getJSONObject("error").getString("code"))
    }
    @Test fun editingQuotedGuiDraftPreservesExactBodyAcrossSaveReopenAndSend() = runBlocking {
        repository.applyEvent(JSONObject().put("eventId", "reply-original").put("type", "receive_message")
            .put("payload", JSONObject().put("id", "reply-original").put("from", "team@example.test")
                .put("subject", "Original").put("body", "Original body").put("internalDate", 1792057548000L)))
        val created = repository.execute("create_draft", JSONObject().put("to", JSONArray().put("team@example.test"))
            .put("subject", "Re: Original").put("replyToMessageId", "reply-original").put("body", ""))
        assertFalse(created.toString(), created.has("error"))
        val edited = "My answer first\nEdited quotation below\n> Original body"
        val draftId = created.getString("id")
        repeat(2) {
            val saved = repository.saveDraftFields(draftId, JSONObject().put("body", edited))
            assertEquals(edited, saved.getJSONObject("message").getString("plaintextBody"))
            assertEquals("reply-original", saved.getJSONObject("message").getString("replyToMessageId"))
        }
        val sent = repository.execute("send_draft", JSONObject().put("draftId", draftId))
        assertEquals(edited, sent.getString("plaintextBody"))
        val spool = File(context.filesDir, "email_delivery_spool/" + sent.getJSONObject("delivery").getString("rfc822File"))
        assertTrue(spool.isFile)
    }
    @Test fun replacingDraftChangesMessageIdentityAndGuiSavePreservesBytes() = runBlocking {
        val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/lZsAAAAASUVORK5CYII=")
        val created = repository.execute("create_draft", JSONObject().put("subject", "first")
            .put("attachments", JSONArray().put(JSONObject().put("mimeType", "image/png")
                .put("content", Base64.getEncoder().encodeToString(png)))))
        val draftId = created.getString("id")
        val oldMessageId = created.getJSONObject("message").getString("id")
        val attachmentId = created.getJSONObject("message").getJSONArray("attachments").getJSONObject(0).getString("id")
        val saved = repository.saveDraftFields(draftId, JSONObject().put("subject", "gui changed"))
        assertEquals(draftId, saved.getString("id"))
        assertNotEquals(oldMessageId, saved.getJSONObject("message").getString("id"))
        assertEquals(attachmentId, saved.getJSONObject("message").getJSONArray("attachments").getJSONObject(0).getString("id"))
        assertArrayEquals(png, repository.publicAttachmentFile(attachmentId)!!.readBytes())
        assertEquals(1, repository.execute("list_drafts", JSONObject().put("q", "gui changed")).getJSONArray("drafts").length())
        assertEquals(0, repository.execute("list_drafts", JSONObject().put("q", "nonexistent")).getJSONArray("drafts").length())
        val replaced = repository.execute("update_draft", JSONObject().put("draftId", draftId).put("subject", "public replacement"))
        assertEquals(draftId, replaced.getString("id"))
        assertNotEquals(saved.getJSONObject("message").getString("id"), replaced.getJSONObject("message").getString("id"))
        assertEquals(0, replaced.getJSONObject("message").getJSONArray("attachments").length())
        assertNull(repository.publicAttachmentFile(attachmentId))
    }
    @Test fun rejectsForgedSendLabelsAndMalformedAttachmentsWithoutMutation() = runBlocking {
        repository.applyEvent(JSONObject().put("eventId", "receive-one").put("type", "receive_message")
            .put("message", JSONObject().put("id", "message-one").put("from", "alice@example.test")))
        val before = repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision")
        val labelFailure = repository.execute("modify_message", JSONObject().put("messageId", "message-one")
            .put("addLabelIds", JSONArray(listOf("SENT"))))
        assertEquals("INVALID_ARGUMENT", labelFailure.getJSONObject("error").getString("code"))
        val attachmentFailure = repository.execute("create_draft", JSONObject().put("attachments", JSONArray()
            .put(JSONObject().put("attachmentId", "hidden-id"))))
        assertEquals("INVALID_ARGUMENT", attachmentFailure.getJSONObject("error").getString("code"))
        assertEquals(before, repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision"))
        assertEquals(0, repository.snapshot().getJSONArray("drafts").length())
    }
    @Test fun ownPublicUriImportUsesRealResolverWithoutRecursiveMutexDeadlock() = runBlocking {
        val image = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/lZsAAAAASUVORK5CYII=")
        val source = repository.execute("create_draft", JSONObject().put("attachments", JSONArray()
            .put(JSONObject().put("filename", "image.png").put("mimeType", "image/png")
                .put("content", Base64.getEncoder().encodeToString(image)))))
        val sourceMessage = source.getJSONObject("message")
        val sourceAttachment = sourceMessage.getJSONArray("attachments").getJSONObject(0)
        val visible = repository.execute("get_attachment", JSONObject().put("messageId", sourceMessage.getString("id"))
            .put("attachmentId", sourceAttachment.getString("id")))
        assertFalse(visible.toString(), visible.has("error"))
        val destination = repository.execute("create_draft", JSONObject().put("subject", "import target"))
        val imported = withTimeout(5_000) { repository.execute("import_attachment", JSONObject()
            .put("draftId", destination.getString("id")).put("uri", visible.getString("contentUri")), "appfunction") }
        assertFalse(imported.toString(), imported.has("error"))
        val importedMetadata = imported.getJSONObject("message").getJSONArray("attachments").getJSONObject(0)
        assertNotEquals(sourceAttachment.getString("id"), importedMetadata.getString("id"))
        assertEquals(sourceAttachment.getString("sha256"), importedMetadata.getString("sha256"))
        assertArrayEquals(image, context.contentResolver.openInputStream(Uri.parse(importedMetadata.getString("contentUri")))!!.use { it.readBytes() })
        val operations = repository.snapshot().getJSONArray("operations")
        val importOperations = (0 until operations.length()).map { operations.getJSONObject(it) }
            .filter { it.getString("function") == "import_attachment" }
        assertEquals(1, importOperations.size)
        assertEquals("appfunction", importOperations.single().getString("actor"))
    }
    @Test fun publicAttachmentUriIsReadOnlyAndDoesNotExposePrivatePaths() = runBlocking {
        val bytes = "%PDF-1.4\nprivate import regression\n%%EOF".toByteArray()
        val source = repository.execute("create_draft", JSONObject().put("attachments", JSONArray().put(JSONObject()
            .put("filename", "document.pdf").put("mimeType", "application/pdf").put("content", Base64.getEncoder().encodeToString(bytes)))))
        val attachment = source.getJSONObject("message").getJSONArray("attachments").getJSONObject(0)
        val uri = Uri.parse(attachment.getString("contentUri"))
        var writeRejected = false
        try { context.contentResolver.openFileDescriptor(uri, "w")?.use { fail("Write access must be rejected") } }
        catch (_: IllegalArgumentException) { writeRejected = true }
        catch (_: SecurityException) { writeRejected = true }
        assertTrue("Attachment provider must reject write access", writeRejected)
        assertArrayEquals(bytes, context.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
        val destination = repository.execute("create_draft", JSONObject())
        val invalid = withTimeout(5_000) { repository.execute("import_attachment", JSONObject().put("draftId", destination.getString("id"))
            .put("uri", "content://${context.packageName}.attachments/../email.db")) }
        assertEquals("INVALID_ARGUMENT", invalid.getJSONObject("error").getString("code"))
        val privateFile = repository.execute("import_attachment", JSONObject().put("draftId", destination.getString("id"))
            .put("uri", Uri.fromFile(File(context.filesDir, "attachments/" + attachment.getString("id") + ".bin")).toString()))
        assertEquals("INVALID_ARGUMENT", privateFile.getJSONObject("error").getString("code"))
        assertEquals(0, repository.getDraftForGui(destination.getString("id")).getJSONObject("message").getJSONArray("attachments").length())
    }
    @Test fun deletedAndTrashedSourceVisibilityRejectsOldUriWithoutMutation() = runBlocking {
        suspend fun source(): JSONObject = repository.execute("create_draft", JSONObject().put("to", JSONArray(listOf("qmzhu@example.test")))
            .put("attachments", JSONArray().put(JSONObject().put("content", Base64.getEncoder().encodeToString("private bytes".toByteArray())))))
        val first = source()
        val firstUri = first.getJSONObject("message").getJSONArray("attachments").getJSONObject(0).getString("contentUri")
        val destination = repository.execute("create_draft", JSONObject())
        assertFalse(repository.execute("delete_draft", JSONObject().put("draftId", first.getString("id"))).has("error"))
        val beforeDeletedImport = repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision")
        val deleted = withTimeout(5_000) { repository.execute("import_attachment", JSONObject().put("draftId", destination.getString("id")).put("uri", firstUri)) }
        assertEquals("NOT_FOUND", deleted.getJSONObject("error").getString("code"))
        assertEquals(beforeDeletedImport, repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision"))
        val second = source()
        val sent = repository.execute("send_draft", JSONObject().put("draftId", second.getString("id")))
        val sentUri = sent.getJSONArray("attachments").getJSONObject(0).getString("contentUri")
        assertFalse(repository.execute("modify_message", JSONObject().put("messageId", sent.getString("id"))
            .put("addLabelIds", JSONArray(listOf("TRASH")))).has("error"))
        val beforeTrashedImport = repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision")
        val trashed = withTimeout(5_000) { repository.execute("import_attachment", JSONObject().put("draftId", destination.getString("id")).put("uri", sentUri)) }
        assertEquals("NOT_FOUND", trashed.getJSONObject("error").getString("code"))
        assertEquals(beforeTrashedImport, repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision"))
        assertEquals(0, repository.getDraftForGui(destination.getString("id")).getJSONObject("message").getJSONArray("attachments").length())
    }
}
