package org.osnative.collections.research

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.Bundle
import org.json.JSONObject
import org.osnative.collections.domain.CollectionDomainService

/** Debug/evaluator-only state inspection and deterministic reset surface. */
class CollectionResearchProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    private val domain by lazy { CollectionDomainService(requireNotNull(context).applicationContext) }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle = when (method) {
        "state" -> response(domain.readback())
        "reset" -> {
            domain.reset()
            response(domain.readback())
        }
        "add" -> {
            val arguments = JSONObject(extras?.getString("arguments_json") ?: arg ?: "{}")
            response(domain.add(arguments, "research_" + java.util.UUID.randomUUID(), "research"))
        }
        else -> throw IllegalArgumentException("unknown research method $method")
    }

    private fun response(value: JSONObject): Bundle = Bundle().apply { putString("result_json", value.toString()) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        authorizeWorldCaller()
        return queryWorld(uri, projection, selection, selectionArgs, sortOrder)
    }

    private fun queryWorld(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
