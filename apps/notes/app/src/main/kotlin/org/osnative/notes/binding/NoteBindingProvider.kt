package org.osnative.notes.binding

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.json.JSONObject
import org.osnative.notes.NoteContract
import org.osnative.notes.domain.NoteDomainService
import java.util.UUID

/** Allowlisted frozen system-tool methods only; the Notes tables are never exposed. */
class NoteBindingProvider : ContentProvider() {
    private val domain by lazy { NoteDomainService(requireNotNull(context).applicationContext) }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method !in NoteContract.BINDING_METHODS) {
            return failure(NoteContract.STATUS_UNAVAILABLE, "UNKNOWN_NOTE_METHOD", "Unsupported method $method")
        }
        val arguments = runCatching {
            JSONObject(extras?.getString(NoteContract.ARGUMENTS_JSON) ?: "{}")
        }.getOrElse {
            return failure(NoteContract.STATUS_FAILED, "INVALID_ARGUMENTS_JSON", "arguments_json must be an object")
        }
        val operationId = extras?.getString(NoteContract.ACTION_ID)
            ?.takeIf { it.length in 8..200 }
            ?: arg?.takeIf { it.length in 8..200 }
            ?: "binding_" + UUID.randomUUID()
        val actor = callingPackage?.take(200) ?: "uid:" + Binder.getCallingUid()
        return try {
            val result = when (method) {
                NoteContract.CREATE_NOTE -> domain.create(arguments, operationId, actor)
                NoteContract.SEARCH_NOTES -> domain.search(arguments)
                    ?: return Bundle().apply { putString(NoteContract.STATUS, NoteContract.STATUS_NO_DATA) }
                NoteContract.MODIFY_NOTE -> domain.append(arguments, operationId, actor)
                    ?: return Bundle().apply { putString(NoteContract.STATUS, NoteContract.STATUS_NO_DATA) }
                else -> error("unreachable")
            }
            Bundle().apply {
                putString(NoteContract.STATUS, NoteContract.STATUS_OK)
                putString(NoteContract.RESULT_JSON, result.toString())
                putString("provider_package", requireNotNull(context).packageName)
                putString("caller_package", actor)
            }
        } catch (error: IllegalArgumentException) {
            failure(NoteContract.STATUS_FAILED, "INVALID_ARGUMENT", error.message ?: "invalid note arguments")
        } catch (error: SecurityException) {
            failure(NoteContract.STATUS_FAILED, "ANDROID_PERMISSION_DENIED", error.message ?: "permission denied")
        } catch (error: Exception) {
            failure(NoteContract.STATUS_FAILED, "NOTES_APP_FAILURE", error.message ?: error.javaClass.simpleName)
        }
    }

    private fun failure(status: String, code: String, message: String): Bundle = Bundle().apply {
        putString(NoteContract.STATUS, status)
        putString(NoteContract.ERROR_CODE, code)
        putString(NoteContract.ERROR_MESSAGE, message.take(500))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException("Use ContentResolver.call with a frozen Notes method")
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use ContentResolver.call")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Use ContentResolver.call")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Use ContentResolver.call")
}
