package com.dynamicworld.email.world

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Base64
import com.dynamicworld.email.domain.EmailRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Evaluator control surface. It is not an AppFunction or a model-visible tool. */
class EmailWorldProvider : ContentProvider() {
    override fun onCreate() = true
    private fun authorize() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) throw SecurityException("world control requires shell or app UID")
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorize()
        val ctx = requireNotNull(context)
        val value = extras?.getString("payload_b64")?.let { JSONObject(String(Base64.decode(it, Base64.NO_WRAP), Charsets.UTF_8)) } ?: JSONObject()
        val result = runBlocking(Dispatchers.IO) {
            val repository = EmailRepository.get(ctx)
            when (method) {
                "snapshot" -> repository.snapshot()
                "reset" -> { val receipt = repository.reset(value); if (!receipt.has("error") && receipt.optBoolean("ok", true)) { ctx.getSystemService(android.app.NotificationManager::class.java).cancelAll(); repository.snapshot() } else receipt }
                "apply_event" -> { val receipt = repository.applyEvent(value); if (!receipt.has("error") && receipt.optBoolean("ok", true)) { EmailNotifications.handle(ctx, value, receipt); repository.snapshot().put("mutationReceipt", receipt) } else receipt }
                "test_execute" -> repository.execute(value.getString("function"), value.optJSONObject("args") ?: JSONObject(), "acceptance")
                else -> throw IllegalArgumentException("unknown world method")
            }
        }
        return Bundle().apply { putString("json", result.toString()) }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        authorize()
        require(uri.path == "/snapshot") { "only /snapshot is supported" }
        val json = runBlocking(Dispatchers.IO) { EmailRepository.get(requireNotNull(context)).snapshot().toString() }
        return MatrixCursor(arrayOf("json")).apply { addRow(arrayOf(json)) }
    }
    override fun getType(uri: Uri): String { authorize(); return "application/json" }
    override fun insert(uri: Uri, values: ContentValues?): Uri? { authorize(); throw UnsupportedOperationException("use call") }
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int { authorize(); throw UnsupportedOperationException("use call") }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int { authorize(); throw UnsupportedOperationException("use call") }
}
