package com.dynamicworld.email.domain

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.dynamicworld.email.data.EmailDatabase
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import java.util.UUID

/** Real Room + filesystem failures under independent DB and directory names.
 * No product Email reset, singleton, public provider, or external mail is used. */
class EmailReliabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val name = "email-reliability-${UUID.randomUUID()}"
        val files = File(targetContext.cacheDir, name).apply { check(mkdirs()) }
        var database = EmailDatabase.open(targetContext, "$name.db")
        var repository = EmailRepository(targetContext, database, files)
        var resultCode = Activity.RESULT_CANCELED
        try {
            runBlocking {
                check(!repository.reset(JSONObject()).has("error"))
                val attachments = File(files, "attachments")
                val spool = File(files, "email_delivery_spool")
                val bytes = "%PDF-1.4\nreliability\n%%EOF".toByteArray()
                val attachment = JSONObject().put("filename", "proof.pdf").put("mimeType", "application/pdf")
                    .put("content", Base64.getEncoder().encodeToString(bytes))
                val invalid = JSONObject().put("filename", "bad").put("mimeType", "invalid").put("content", "YQ==")
                val rejected = repository.execute("create_draft", JSONObject().put("requestId", "bad-batch")
                    .put("attachments", JSONArray().put(attachment).put(invalid)))
                check(rejected.getJSONObject("error").getString("code") == "UNSUPPORTED_MIME")
                check(repository.snapshot().getJSONArray("messages").length() == 0)
                check(attachments.listFiles()!!.isEmpty())
                File(attachments, "interrupted.bin").writeText("orphan")
                File(spool, "interrupted.eml.tmp").writeText("partial")
                check(!repository.execute("list_drafts", JSONObject()).has("error"))
                check(attachments.listFiles()!!.isEmpty() && spool.listFiles()!!.isEmpty())
                val draft = repository.execute("create_draft", JSONObject().put("requestId", "good-draft")
                    .put("to", JSONArray(listOf("alice@example.test"))).put("subject", "local proof")
                    .put("attachments", JSONArray().put(attachment)))
                check(!draft.has("error"))
                val draftId = draft.getString("id")
                val arguments = JSONObject().put("draftId", draftId).put("requestId", "send-recovery")
                val revision = repository.snapshot().getJSONArray("state").getJSONObject(0).getLong("revision")
                database.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_delivery BEFORE INSERT ON deliveries BEGIN SELECT RAISE(ABORT, 'injected_delivery_failure'); END")
                val failed = repository.execute("send_draft", arguments)
                check(failed.getJSONObject("error").getString("code") == "DATABASE_FAILURE")
                database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_delivery")
                val after = repository.snapshot()
                check(after.getJSONArray("state").getJSONObject(0).getLong("revision") == revision)
                check(after.getJSONArray("drafts").length() == 1 && after.getJSONArray("deliveries").length() == 0)
                check(spool.listFiles()!!.isEmpty() && attachments.listFiles()!!.size == 1)
                val backup = File(files, "spool-backup")
                check(spool.renameTo(backup))
                try {
                    spool.writeText("a file blocks the spool directory")
                    val storageFailure = repository.execute("send_draft", arguments)
                    check(storageFailure.getJSONObject("error").getString("code") == "STORAGE_FAILURE")
                } finally { check(spool.delete()); check(backup.renameTo(spool)) }
                check(repository.execute("list_drafts", JSONObject()).getJSONArray("drafts").length() == 1)
                val sent = repository.execute("send_draft", arguments)
                check(!sent.has("error"))
                check(sent.getJSONObject("delivery").getString("transport") == "simulation_local")
                check(spool.listFiles()!!.single().readText().contains(Base64.getEncoder().encodeToString(bytes)))
                val sentId = sent.getString("id")
                database.close()
                database = EmailDatabase.open(targetContext, "$name.db")
                repository = EmailRepository(targetContext, database, files)
                check(repository.execute("send_draft", arguments).getString("id") == sentId)
                check(repository.snapshot().getJSONArray("deliveries").length() == 1)
                check(spool.listFiles()!!.size == 1 && attachments.listFiles()!!.size == 1)
                check(!repository.reset(JSONObject()).has("error"))
                check(spool.listFiles()!!.isEmpty() && attachments.listFiles()!!.isEmpty())
                result.putInt("checks", 12)
            }
            result.putString("email_reliability", "passed")
            resultCode = Activity.RESULT_OK
        } catch (failure: Throwable) {
            result.putString("email_reliability", "failed")
            result.putString("error", failure.stackTraceToString())
        } finally {
            try {
                database.close()
                check(targetContext.deleteDatabase("$name.db"))
                check(files.deleteRecursively())
            } catch (cleanup: Throwable) {
                resultCode = Activity.RESULT_CANCELED
                result.putString("email_reliability", "failed")
                result.putString("cleanup_error", cleanup.stackTraceToString())
            }
        }
        finish(resultCode, result)
    }
}
