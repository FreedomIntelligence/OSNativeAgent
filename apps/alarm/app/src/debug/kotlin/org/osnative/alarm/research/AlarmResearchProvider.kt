package org.osnative.alarm.research

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Process
import android.os.Bundle
import org.json.JSONObject
import org.osnative.alarm.domain.AlarmDomainService
import org.osnative.alarm.ringing.AlarmRingingService

/** Debug/evaluator-only reset, readback and deterministic trigger surface. */
class AlarmResearchProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    private val domain by lazy { AlarmDomainService(requireNotNull(context).applicationContext) }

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
        "reschedule" -> response(domain.rescheduleAll())
        "trigger" -> {
            val entityId = arg ?: extras?.getString("entity_id") ?: throw IllegalArgumentException("entity_id is required")
            val record = domain.onTriggered(entityId, extras?.getBoolean("is_snooze", false) == true)
                ?: throw IllegalArgumentException("enabled alarm not found")
            val session = domain.ringingSession(entityId)
                ?.takeIf { it.resourceVersion == record.resourceVersion + 1 }
                ?: throw IllegalArgumentException("alarm ringing window has ended")
            requireNotNull(context).startForegroundService(
                AlarmRingingService.intent(requireNotNull(context), AlarmRingingService.ACTION_START, record.entityId, session.id),
            )
            response(JSONObject().put("triggered", record.entityId))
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
