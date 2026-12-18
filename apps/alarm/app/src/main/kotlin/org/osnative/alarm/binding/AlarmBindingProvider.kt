package org.osnative.alarm.binding

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.alarm.AlarmContract
import org.osnative.alarm.domain.AlarmCapabilityException
import org.osnative.alarm.domain.AlarmContractError
import org.osnative.alarm.domain.AlarmDomainService
import java.util.UUID

/** Exact frozen-system-schema binding; it never exposes the Alarm database. */
class AlarmBindingProvider : ContentProvider() {
    private val domain by lazy { AlarmDomainService(requireNotNull(context).applicationContext) }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (method !in AlarmContract.BINDING_METHODS) {
            return failure(AlarmContract.STATUS_UNAVAILABLE, "UNKNOWN_ALARM_METHOD", "Unsupported method $method")
        }
        val arguments = runCatching {
            JSONObject(extras?.getString(AlarmContract.ARGUMENTS_JSON) ?: "{}")
        }.getOrElse {
            return failure(AlarmContract.STATUS_FAILED, "INVALID_ARGUMENTS_JSON", "arguments_json must be an object")
        }
        val operationId = extras?.getString(AlarmContract.ACTION_ID)
            ?.takeIf { it.length in 8..200 }
            ?: arg?.takeIf { it.length in 8..200 }
            ?: "binding_${UUID.randomUUID()}"
        val actor = callingPackage?.take(200) ?: "uid:${Binder.getCallingUid()}"
        return try {
            val result = when (method) {
                AlarmContract.CREATE_ALARM -> domain.create(arguments, operationId, actor)
                AlarmContract.SEARCH_ALARM -> domain.search(arguments)
                    ?: return Bundle().apply { putString(AlarmContract.STATUS, AlarmContract.STATUS_NO_DATA) }
                AlarmContract.MODIFY_ALARM -> domain.modify(arguments, operationId, actor)
                    ?: return Bundle().apply { putString(AlarmContract.STATUS, AlarmContract.STATUS_NO_DATA) }
                AlarmContract.DELETE_ALARM -> domain.delete(parseEntityIds(arguments.get("items")), operationId, actor)
                else -> error("unreachable")
            }
            Bundle().apply {
                putString(AlarmContract.STATUS, AlarmContract.STATUS_OK)
                putString(AlarmContract.RESULT_JSON, result.toString())
                putString("provider_package", requireNotNull(context).packageName)
                putString("caller_package", actor)
            }
        } catch (error: AlarmCapabilityException) {
            val status = when (error.kind) {
                AlarmContractError.USER_ACTION_REQUIRED -> AlarmContract.STATUS_USER_ACTION_REQUIRED
                AlarmContractError.UNAVAILABLE -> AlarmContract.STATUS_UNAVAILABLE
                AlarmContractError.FAILED -> AlarmContract.STATUS_FAILED
            }
            failure(status, error.code, error.message)
        } catch (error: IllegalArgumentException) {
            failure(AlarmContract.STATUS_FAILED, "INVALID_ARGUMENT", error.message ?: "invalid alarm arguments")
        } catch (error: SecurityException) {
            failure(AlarmContract.STATUS_FAILED, "ANDROID_PERMISSION_DENIED", error.message ?: "permission denied")
        } catch (error: Exception) {
            failure(AlarmContract.STATUS_FAILED, "ALARM_APP_FAILURE", error.message ?: error.javaClass.simpleName)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = throw UnsupportedOperationException("Use ContentResolver.call with a frozen Alarm method")

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("Use ContentResolver.call")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Use ContentResolver.call")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException("Use ContentResolver.call")

    private fun failure(status: String, code: String, message: String): Bundle = Bundle().apply {
        putString(AlarmContract.STATUS, status)
        putString(AlarmContract.ERROR_CODE, code)
        putString(AlarmContract.ERROR_MESSAGE, message.take(500))
    }

    companion object {
        fun parseEntityIds(raw: Any): List<String> {
            val array = when (raw) {
                is JSONArray -> raw
                is String -> runCatching { JSONArray(raw) }.getOrElse {
                    throw IllegalArgumentException("items must be an array or array JSON string")
                }
                else -> throw IllegalArgumentException("items must be an array or array JSON string")
            }
            val ids = List(array.length()) { index ->
                when (val item = array.get(index)) {
                    is JSONObject -> item.get("entityId").toString()
                    else -> item.toString()
                }.trim().also { require(it.matches(Regex("[0-9]{1,18}"))) { "entityId is invalid" } }
            }.distinct()
            require(ids.isNotEmpty()) { "items must not be empty" }
            return ids
        }
    }
}
