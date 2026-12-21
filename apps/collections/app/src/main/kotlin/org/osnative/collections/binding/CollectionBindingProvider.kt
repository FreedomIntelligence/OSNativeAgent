package org.osnative.collections.binding

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.collections.CollectionContract
import org.osnative.collections.domain.CollectionDomainService
import java.util.UUID

/** Allowlisted frozen system-tool methods only; the Collections tables are never exposed. */
class CollectionBindingProvider : ContentProvider() {
    private val domain by lazy { CollectionDomainService(requireNotNull(context).applicationContext) }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method !in CollectionContract.BINDING_METHODS) {
            return failure(CollectionContract.STATUS_UNAVAILABLE, "UNKNOWN_COLLECTION_METHOD", "Unsupported method $method")
        }
        val arguments = runCatching {
            JSONObject(extras?.getString(CollectionContract.ARGUMENTS_JSON) ?: "{}")
        }.getOrElse {
            return failure(CollectionContract.STATUS_FAILED, "INVALID_ARGUMENTS_JSON", "arguments_json must be an object")
        }
        val operationId = extras?.getString(CollectionContract.ACTION_ID)
            ?.takeIf { it.length in 8..200 }
            ?: arg?.takeIf { it.length in 8..200 }
            ?: "binding_" + UUID.randomUUID()
        val actor = callingPackage?.take(200) ?: "uid:" + Binder.getCallingUid()
        return try {
            val result = when (method) {
                CollectionContract.ADD_COLLECTION -> domain.add(arguments, operationId, actor)
                CollectionContract.QUERY_COLLECTION -> domain.query(arguments)
                    ?: return Bundle().apply { putString(CollectionContract.STATUS, CollectionContract.STATUS_NO_DATA) }
                CollectionContract.DELETE_COLLECTION -> domain.delete(parseItemIds(arguments.get("itemIds")), operationId, actor)
                    ?: return Bundle().apply { putString(CollectionContract.STATUS, CollectionContract.STATUS_NO_DATA) }
                else -> error("unreachable")
            }
            Bundle().apply {
                putString(CollectionContract.STATUS, CollectionContract.STATUS_OK)
                putString(CollectionContract.RESULT_JSON, result.toString())
                putString("provider_package", requireNotNull(context).packageName)
                putString("caller_package", actor)
            }
        } catch (error: IllegalArgumentException) {
            failure(CollectionContract.STATUS_FAILED, "INVALID_ARGUMENT", error.message ?: "invalid collection arguments")
        } catch (error: SecurityException) {
            failure(CollectionContract.STATUS_FAILED, "ANDROID_PERMISSION_DENIED", error.message ?: "permission denied")
        } catch (error: Exception) {
            failure(CollectionContract.STATUS_FAILED, "COLLECTIONS_APP_FAILURE", error.message ?: error.javaClass.simpleName)
        }
    }

    private fun failure(status: String, code: String, message: String): Bundle = Bundle().apply {
        putString(CollectionContract.STATUS, status)
        putString(CollectionContract.ERROR_CODE, code)
        putString(CollectionContract.ERROR_MESSAGE, message.take(500))
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? =
        throw UnsupportedOperationException("Use ContentResolver.call with a frozen Collections method")
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use ContentResolver.call")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Use ContentResolver.call")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Use ContentResolver.call")

    companion object {
        fun parseItemIds(raw: Any): List<String> {
            val array = when (raw) {
                is JSONArray -> raw
                is String -> runCatching { JSONArray(raw) }.getOrNull()
                    ?: JSONArray(raw.split(Regex("[,\\s]+"), limit = 100).filter(String::isNotBlank))
                else -> JSONArray().put(raw)
            }
            return List(array.length()) { index -> array.get(index).toString().trim().take(200) }
                .filter(String::isNotBlank)
                .distinct()
                .also { require(it.isNotEmpty()) { "itemIds must not be empty" } }
        }
    }
}
