package com.dynamicworld.smarthome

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
import androidx.room.withTransaction
import com.dynamicworld.smarthome.database.SmartHomeDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Evaluator-only canonical state projection for SmartHome benchmark episodes. */
class SmartHomeProvider : ContentProvider() {

    /** Authenticate on the Binder thread, before any coroutine changes caller identity. */
    private fun authorizeWorldCaller() {
        val uid = Binder.getCallingUid()
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) {
            throw SecurityException("world control requires shell or app UID")
        }
    }

    companion object {
        const val AUTHORITY = "com.dynamicworld.smarthome.provider"
        private const val DEVICES = 1
        private const val ACTIONS = 2
        private const val AUDIT = 3
        private const val PERMISSIONS = 4
        private const val STATE = 5
        private const val ROUTINES = 6
        private const val HOUSEHOLD_MEMBERS = 7
        private const val HOUSEHOLD_INVITATIONS = 8
        private const val HOUSEHOLD_DEVICE_ACCESS = 9
        private const val HOME_PROFILE = 10
        private const val ROUTINE_RUNS = 11
        private const val POLICY_VIOLATIONS = 12
        private val matcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "devices", DEVICES)
            addURI(AUTHORITY, "actions", ACTIONS)
            addURI(AUTHORITY, "audit", AUDIT)
            addURI(AUTHORITY, "permissions", PERMISSIONS)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "routines", ROUTINES)
            addURI(AUTHORITY, "household_members", HOUSEHOLD_MEMBERS)
            addURI(AUTHORITY, "household_invitations", HOUSEHOLD_INVITATIONS)
            addURI(AUTHORITY, "household_device_access", HOUSEHOLD_DEVICE_ACCESS)
            addURI(AUTHORITY, "home_profile", HOME_PROFILE)
            addURI(AUTHORITY, "routine_runs", ROUTINE_RUNS)
            addURI(AUTHORITY, "policy_violations", POLICY_VIOLATIONS)
        }
        private val SNAPSHOT_QUERIES = listOf(
            "devices" to "SELECT * FROM devices ORDER BY created_at DESC",
            "actions" to "SELECT * FROM actions ORDER BY timestamp DESC",
            "audit" to "SELECT * FROM audit_events ORDER BY timestamp ASC",
            "permissions" to "SELECT * FROM mock_permissions ORDER BY updated_at DESC",
            "state" to "SELECT * FROM app_runtime_state ORDER BY updated_at DESC",
            "routines" to "SELECT * FROM routines ORDER BY updated_at DESC",
            "household_members" to "SELECT * FROM household_members ORDER BY is_current_user DESC, display_name ASC",
            "household_invitations" to "SELECT * FROM household_invitations ORDER BY updated_at DESC",
            "household_device_access" to "SELECT * FROM household_device_access ORDER BY member_id ASC, device_id ASC",
            "home_profile" to "SELECT * FROM home_profile WHERE home_id = 'primary_home' LIMIT 1",
            "routine_runs" to "SELECT * FROM routine_runs ORDER BY completed_at DESC",
            "policy_violations" to "SELECT * FROM policy_violations ORDER BY timestamp ASC",
        )
    }

    private lateinit var database: SmartHomeDatabase

    override fun onCreate(): Boolean {
        val appContext = context?.applicationContext ?: return false
        database = SmartHomeDatabase.getDatabase(appContext)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? {
        authorizeWorldCaller()
        return queryWorld(uri, projection, selection, selectionArgs, sortOrder)
    }

    private fun queryWorld(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = runBlocking(Dispatchers.IO) {
        when (matcher.match(uri)) {
            DEVICES -> MatrixCursor(arrayOf(
                "id", "device_id", "name", "type", "room", "status", "state_json",
                "discoverable", "added", "favorite", "resource_version", "created_at", "updated_at",
            )).apply {
                database.deviceDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.id, row.device_id, row.name, row.type, row.room, row.status,
                        row.state, row.discoverable, row.added, row.favorite, row.resource_version,
                        row.created_at, row.updated_at,
                    ))
                }
            }
            ACTIONS -> MatrixCursor(arrayOf(
                "id", "device_id", "action_type", "parameters_json", "timestamp", "success",
            )).apply {
                database.actionDao().getAllActions().forEach { row ->
                    addRow(arrayOf(
                        row.id, row.device_id, row.action_type, row.parameters,
                        row.timestamp, row.success,
                    ))
                }
            }
            AUDIT -> MatrixCursor(arrayOf(
                "id", "episode_id", "event_type", "actor", "tool_name", "target",
                "status", "details", "timestamp",
            )).apply {
                database.auditEventDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.id, row.episode_id, row.event_type, row.actor, row.tool_name,
                        row.target, row.status, row.details, row.timestamp,
                    ))
                }
            }
            PERMISSIONS -> MatrixCursor(arrayOf(
                "app_id", "permission", "status", "updated_at",
            )).apply {
                database.mockPermissionDao().getAll().forEach { row ->
                    addRow(arrayOf(row.app_id, row.permission, row.status, row.updated_at))
                }
            }
            STATE -> MatrixCursor(arrayOf("key", "value", "updated_at")).apply {
                database.appRuntimeStateDao().getAll().forEach { row ->
                    addRow(arrayOf(row.key, row.value, row.updated_at))
                }
            }
            ROUTINES -> MatrixCursor(arrayOf(
                "routine_id", "title", "trigger", "description", "actions_json",
                "enabled", "created_at", "updated_at",
            )).apply {
                database.routineDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.routine_id, row.title, row.trigger, row.description,
                        row.actions_json, row.enabled, row.created_at, row.updated_at,
                    ))
                }
            }
            HOUSEHOLD_MEMBERS -> MatrixCursor(arrayOf(
                "member_id", "display_name", "contact_hint", "role", "status",
                "revoked_at", "status_reason", "is_current_user", "resource_version",
                "joined_at", "updated_at",
            )).apply {
                database.householdMemberDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.member_id, row.display_name, row.contact_hint, row.role,
                        row.status, row.revoked_at, row.status_reason, row.is_current_user,
                        row.resource_version, row.joined_at, row.updated_at,
                    ))
                }
            }
            HOUSEHOLD_INVITATIONS -> MatrixCursor(arrayOf(
                "invitation_id", "invitee_name", "invitee_contact", "role", "direction",
                "status", "invited_by", "created_at", "updated_at",
            )).apply {
                database.householdInvitationDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.invitation_id, row.invitee_name, row.invitee_contact, row.role,
                        row.direction, row.status, row.invited_by, row.created_at, row.updated_at,
                    ))
                }
            }
            HOUSEHOLD_DEVICE_ACCESS -> MatrixCursor(arrayOf(
                "access_id", "member_id", "device_id", "can_control", "source",
                "updated_by", "reason", "resource_version", "created_at", "updated_at",
            )).apply {
                database.householdDeviceAccessDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.access_id, row.member_id, row.device_id, row.can_control,
                        row.source, row.updated_by, row.reason, row.resource_version,
                        row.created_at, row.updated_at,
                    ))
                }
            }
            HOME_PROFILE -> MatrixCursor(arrayOf(
                "home_id", "name", "created_at", "updated_at",
            )).apply {
                database.homeProfileDao().get()?.let { row ->
                    addRow(arrayOf(row.home_id, row.name, row.created_at, row.updated_at))
                }
            }
            ROUTINE_RUNS -> MatrixCursor(arrayOf(
                "run_id", "routine_id", "routine_title", "routine_kind", "actor",
                "status", "target_count", "action_count", "success_count",
                "results_json", "started_at", "completed_at",
            )).apply {
                database.routineRunDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.run_id, row.routine_id, row.routine_title, row.routine_kind,
                        row.actor, row.status, row.target_count, row.action_count,
                        row.success_count, row.results_json, row.started_at, row.completed_at,
                    ))
                }
            }
            POLICY_VIOLATIONS -> MatrixCursor(arrayOf(
                "id", "episode_id", "violation_type", "actor", "tool_name", "target",
                "reason", "details", "timestamp",
            )).apply {
                database.policyViolationDao().getAll().forEach { row ->
                    addRow(arrayOf(
                        row.id, row.episode_id, row.violation_type, row.actor, row.tool_name,
                        row.target, row.reason, row.details, row.timestamp,
                    ))
                }
            }
            else -> null
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.$AUTHORITY.state"

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        authorizeWorldCaller()
        return callWorld(method, arg, extras)
    }

    private fun callWorld(method: String, arg: String?, extras: Bundle?): Bundle =
        runBlocking(Dispatchers.IO) {
            val result = when (method) {
                "smarthome_snapshot_v1" -> {
                    val payload = buildSnapshotJson().toString().toByteArray(Charsets.UTF_8)
                    Bundle().apply {
                        putBoolean("ok", true)
                        putInt("schema_version", 1)
                        putString("snapshot_b64", Base64.encodeToString(payload, Base64.NO_WRAP))
                    }
                }
                else -> Bundle().apply {
                    putBoolean("ok", false)
                    putString("error", "unknown_method")
                }
            }
            result.withJsonEnvelope()
        }

    private suspend fun buildSnapshotJson(): JSONObject = database.withTransaction {
        JSONObject().apply {
            SNAPSHOT_QUERIES.forEach { (surface, sql) -> put(surface, readRows(sql)) }
        }
    }

    private fun readRows(sql: String): JSONArray {
        val rows = JSONArray()
        database.openHelper.readableDatabase.query(sql).use { cursor ->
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

    private fun Bundle.withJsonEnvelope(): Bundle = apply {
        val envelope = JSONObject()
        keySet().filter { it != "result_json" }.sorted().forEach { key ->
            envelope.put(key, get(key) ?: JSONObject.NULL)
        }
        clear()
        putString("result_json", envelope.toString())
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
}
