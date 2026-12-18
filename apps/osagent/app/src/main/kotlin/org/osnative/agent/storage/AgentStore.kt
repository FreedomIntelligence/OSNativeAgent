package org.osnative.agent.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.security.SecureSettings
import java.util.UUID

data class MonitorRecord(
    val id: String,
    val sessionId: String,
    val source: String,
    val eventType: String,
    val packageName: String?,
    val filter: JSONObject,
    val enabled: Boolean,
    val oneShot: Boolean,
    val createdAt: Long,
    val expiresAt: Long?,
    val lastHitAt: Long?,
)

class AgentStore(context: Context, private val secure: SecureSettings) : SQLiteOpenHelper(
    context,
    "osnative-agent.db",
    null,
    4,
) {
    private val infraClock = InfraClock(context)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE sessions(session_id TEXT PRIMARY KEY, title TEXT NOT NULL, last_activity INTEGER NOT NULL, last_event_seq INTEGER NOT NULL DEFAULT -1)")
        db.execSQL("""
            CREATE TABLE monitors(
              monitor_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, source TEXT NOT NULL,
              event_type TEXT NOT NULL, package_name TEXT, filter_json TEXT NOT NULL,
              enabled INTEGER NOT NULL, one_shot INTEGER NOT NULL DEFAULT 0,
              created_at INTEGER NOT NULL, expires_at INTEGER, last_hit_at INTEGER
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX monitors_match ON monitors(enabled, source, event_type, package_name)")
        db.execSQL("""
            CREATE TABLE pending(
              message_id TEXT PRIMARY KEY, type TEXT NOT NULL, session_id TEXT,
              encrypted_payload TEXT NOT NULL, created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL,
              lease_boot_id TEXT, lease_expires_elapsed INTEGER, lease_ttl_ms INTEGER
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE audit(
              seq INTEGER PRIMARY KEY AUTOINCREMENT, audit_id TEXT UNIQUE NOT NULL, time INTEGER NOT NULL,
              session_id TEXT, call_id TEXT, capability_id TEXT, backend TEXT NOT NULL, decision TEXT NOT NULL,
              request_digest TEXT NOT NULL, result_digest TEXT NOT NULL, redaction_json TEXT NOT NULL,
              previous_hash TEXT NOT NULL, chain_hash TEXT NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE grants(
              grant_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, scope TEXT NOT NULL,
              capabilities_json TEXT NOT NULL, data_classes_json TEXT NOT NULL, purpose TEXT NOT NULL,
              created_at INTEGER NOT NULL, expires_at INTEGER, revoked_at INTEGER
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE sessions ADD COLUMN last_event_seq INTEGER NOT NULL DEFAULT -1")
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE pending ADD COLUMN lease_boot_id TEXT")
            db.execSQL("ALTER TABLE pending ADD COLUMN lease_expires_elapsed INTEGER")
            db.execSQL("ALTER TABLE pending ADD COLUMN lease_ttl_ms INTEGER")
        }
        if (oldVersion < 4) db.execSQL("ALTER TABLE monitors ADD COLUMN one_shot INTEGER NOT NULL DEFAULT 0")
    }

    fun upsertSession(sessionId: String, title: String? = null) {
        val db = writableDatabase
        db.insertWithOnConflict("sessions", null, ContentValues().apply {
            put("session_id", sessionId)
            put("title", title?.take(200) ?: "Agent session")
            put("last_activity", System.currentTimeMillis())
            put("last_event_seq", -1)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        db.update("sessions", ContentValues().apply {
            if (title != null) put("title", title.take(200))
            put("last_activity", System.currentTimeMillis())
        }, "session_id=?", arrayOf(sessionId))
    }

    fun hasSession(sessionId: String): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM sessions WHERE session_id=? LIMIT 1",
        arrayOf(sessionId),
    ).use { it.moveToFirst() }

    fun sessions(): JSONArray = JSONArray().apply {
        readableDatabase.rawQuery(
            "SELECT session_id,title,last_activity FROM sessions ORDER BY last_activity DESC LIMIT 100",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) put(JSONObject()
                .put("session_id", cursor.getString(0))
                .put("title", cursor.getString(1))
                .put("last_activity", cursor.getLong(2)))
        }
    }

    fun latestSessionId(): String? = readableDatabase.rawQuery(
        "SELECT session_id FROM sessions ORDER BY last_activity DESC LIMIT 1",
        null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    fun updateSessionCursor(sessionId: String, eventSeq: Long) {
        if (eventSeq < 0) return
        writableDatabase.execSQL(
            "UPDATE sessions SET last_event_seq=MAX(last_event_seq, ?), last_activity=? WHERE session_id=?",
            arrayOf(eventSeq, System.currentTimeMillis(), sessionId),
        )
    }

    fun sessionCursors(): JSONObject = JSONObject().apply {
        readableDatabase.rawQuery("SELECT session_id,last_event_seq FROM sessions", null).use { cursor ->
            while (cursor.moveToNext()) put(cursor.getString(0), cursor.getLong(1))
        }
    }

    /** Ordered durable references used to rehydrate the runtime after reconnect. */
    fun sessionReferences(): JSONArray = JSONArray().apply {
        readableDatabase.rawQuery(
            "SELECT session_id,last_event_seq,last_activity FROM sessions ORDER BY last_activity DESC LIMIT 100",
            null,
        ).use { cursor ->
            while (cursor.moveToNext()) put(JSONObject()
                .put("session_id", cursor.getString(0))
                .put("last_event_seq", cursor.getLong(1))
                .put("last_activity", cursor.getLong(2)))
        }
    }

    fun registerMonitor(
        sessionId: String,
        source: String,
        eventType: String,
        packageName: String?,
        filter: JSONObject,
        expiresAt: Long?,
        oneShot: Boolean,
    ): MonitorRecord {
        val record = MonitorRecord(
            id = "mon_${UUID.randomUUID()}",
            sessionId = sessionId,
            source = source,
            eventType = eventType,
            packageName = packageName,
            filter = filter,
            enabled = true,
            oneShot = oneShot,
            createdAt = System.currentTimeMillis(),
            expiresAt = expiresAt,
            lastHitAt = null,
        )
        writableDatabase.insertOrThrow("monitors", null, ContentValues().apply {
            put("monitor_id", record.id)
            put("session_id", record.sessionId)
            put("source", record.source)
            put("event_type", record.eventType)
            put("package_name", record.packageName)
            put("filter_json", record.filter.toString())
            put("enabled", 1)
            put("one_shot", if (record.oneShot) 1 else 0)
            put("created_at", record.createdAt)
            if (record.expiresAt == null) putNull("expires_at") else put("expires_at", record.expiresAt)
        })
        return record
    }

    fun removeMonitor(sessionId: String, monitorId: String): Boolean = writableDatabase.delete(
        "monitors",
        "session_id=? AND monitor_id=?",
        arrayOf(sessionId, monitorId),
    ) == 1

    fun removeMonitors(sessionId: String): Int = writableDatabase.delete(
        "monitors",
        "session_id=?",
        arrayOf(sessionId),
    )

    fun removeAllMonitors(): Int = writableDatabase.delete("monitors", null, null)

    fun monitors(sessionId: String? = null): List<MonitorRecord> {
        val now = System.currentTimeMillis()
        val where = if (sessionId == null) "enabled=1 AND (expires_at IS NULL OR expires_at>?)" else
            "session_id=? AND enabled=1 AND (expires_at IS NULL OR expires_at>?)"
        val args = if (sessionId == null) arrayOf(now.toString()) else arrayOf(sessionId, now.toString())
        return readableDatabase.query(
            "monitors",
            arrayOf("monitor_id", "session_id", "source", "event_type", "package_name", "filter_json", "enabled", "one_shot", "created_at", "expires_at", "last_hit_at"),
            where,
            args,
            null,
            null,
            "created_at ASC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(MonitorRecord(
                    id = cursor.getString(0),
                    sessionId = cursor.getString(1),
                    source = cursor.getString(2),
                    eventType = cursor.getString(3),
                    packageName = cursor.getString(4),
                    filter = runCatching { JSONObject(cursor.getString(5)) }.getOrDefault(JSONObject()),
                    enabled = cursor.getInt(6) == 1,
                    oneShot = cursor.getInt(7) == 1,
                    createdAt = cursor.getLong(8),
                    expiresAt = if (cursor.isNull(9)) null else cursor.getLong(9),
                    lastHitAt = if (cursor.isNull(10)) null else cursor.getLong(10),
                ))
            }
        }
    }

    fun enqueue(messageId: String, type: String, sessionId: String?, body: JSONObject, ttlMs: Long) {
        val boundedTtl = ttlMs.coerceIn(1_000L, MAX_PENDING_TTL_MS)
        val nowWall = System.currentTimeMillis()
        val nowElapsed = infraClock.nowElapsed()
        enqueuePending(writableDatabase, messageId, type, sessionId, body, boundedTtl, nowWall, nowElapsed)
    }

    /** Atomically retain a monitor wakeup before consuming one-shot monitors. */
    fun commitMonitorEvent(
        messageId: String,
        sessionId: String,
        body: JSONObject,
        monitorIds: List<String>,
        oneShotMonitorIds: List<String>,
        occurredAt: Long,
        ttlMs: Long,
    ) {
        val boundedTtl = ttlMs.coerceIn(1_000L, MAX_PENDING_TTL_MS)
        val nowElapsed = infraClock.nowElapsed()
        val db = writableDatabase
        db.beginTransaction()
        try {
            enqueuePending(db, messageId, "session.event", sessionId, body, boundedTtl, occurredAt, nowElapsed)
            for (monitorId in monitorIds.distinct()) {
                db.update(
                    "monitors",
                    ContentValues().apply { put("last_hit_at", occurredAt) },
                    "session_id=? AND monitor_id=?",
                    arrayOf(sessionId, monitorId),
                )
            }
            for (monitorId in oneShotMonitorIds.distinct()) {
                db.delete("monitors", "session_id=? AND monitor_id=?", arrayOf(sessionId, monitorId))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun enqueuePending(
        db: SQLiteDatabase,
        messageId: String,
        type: String,
        sessionId: String?,
        body: JSONObject,
        boundedTtl: Long,
        nowWall: Long,
        nowElapsed: Long,
    ) {
        db.insertWithOnConflict("pending", null, ContentValues().apply {
            put("message_id", messageId)
            put("type", type)
            put("session_id", sessionId)
            put("encrypted_payload", secure.encrypt(body.toString()))
            put("created_at", nowWall)
            put("expires_at", nowWall + boundedTtl)
            put("lease_boot_id", infraClock.bootId)
            put("lease_expires_elapsed", nowElapsed + boundedTtl)
            put("lease_ttl_ms", boundedTtl)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /** Already-created deliveries only; future monitors and tasks are not work. */
    fun pendingDeliveryCount(): Long = readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM pending WHERE type IN ('query', 'session.event')",
        null,
    ).use { cursor ->
        check(cursor.moveToFirst())
        cursor.getLong(0)
    }

    fun pending(): List<Triple<String, String, JSONObject>> {
        return readableDatabase.rawQuery(
            "SELECT message_id,type,encrypted_payload,lease_boot_id,lease_expires_elapsed,lease_ttl_ms FROM pending ORDER BY rowid ASC LIMIT 500",
            null,
        ).use { cursor -> buildList {
            val nowElapsed = infraClock.nowElapsed()
            while (cursor.moveToNext()) {
                val messageId = cursor.getString(0)
                val rowBoot = if (cursor.isNull(3)) null else cursor.getString(3)
                val rowExpiry = if (cursor.isNull(4)) null else cursor.getLong(4)
                val rowTtl = if (cursor.isNull(5)) DEFAULT_PENDING_TTL_MS else cursor.getLong(5)
                    .coerceIn(1_000L, MAX_PENDING_TTL_MS)
                // User requests and task wakeups are durable work. Expiring one
                // after its one-shot monitor was consumed loses the task's
                // only continuation during a multi-day disconnect.
                if (PendingDeliveryPolicy.shouldExpire(cursor.getString(1), rowBoot == infraClock.bootId, rowExpiry, nowElapsed)) {
                    writableDatabase.delete("pending", "message_id=?", arrayOf(messageId))
                    continue
                }
                if (rowBoot != infraClock.bootId || rowExpiry == null) {
                    writableDatabase.update("pending", ContentValues().apply {
                        put("lease_boot_id", infraClock.bootId)
                        put("lease_expires_elapsed", nowElapsed + rowTtl)
                        put("lease_ttl_ms", rowTtl)
                    }, "message_id=?", arrayOf(messageId))
                }
                runCatching { JSONObject(secure.decrypt(cursor.getString(2))) }.getOrNull()?.let {
                    add(Triple(messageId, cursor.getString(1), it))
                }
            }
        } }
    }

    fun acknowledgePending(messageId: String) {
        writableDatabase.delete("pending", "message_id=?", arrayOf(messageId))
    }

    /** Clear volatile Agent run state while preserving pairing and Android permissions. */
    fun clearRunState() {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("monitors", null, null)
            writableDatabase.delete("pending", null, null)
            writableDatabase.delete("grants", null, null)
            writableDatabase.delete("sessions", null, null)
            writableDatabase.delete("audit", null, null)
            writableDatabase.delete("sqlite_sequence", "name=?", arrayOf("audit"))
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    @Synchronized
    fun audit(
        sessionId: String?,
        callId: String?,
        capabilityId: String?,
        backend: String,
        decision: String,
        request: JSONObject,
        result: JSONObject,
        redaction: JSONObject = JSONObject(),
    ): JSONObject {
        val db = writableDatabase
        val previous = db.rawQuery("SELECT chain_hash FROM audit ORDER BY seq DESC LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0) else "0".repeat(64) }
        val auditId = "aud_${UUID.randomUUID()}"
        val now = System.currentTimeMillis()
        val row = JSONObject()
            .put("audit_id", auditId)
            .put("time", now)
            .put("session_id", sessionId ?: JSONObject.NULL)
            .put("call_id", callId ?: JSONObject.NULL)
            .put("capability_id", capabilityId ?: JSONObject.NULL)
            .put("backend", backend)
            .put("decision", decision)
            .put("request_digest", JsonSupport.sha256(JsonSupport.canonical(request)))
            .put("result_digest", JsonSupport.sha256(JsonSupport.canonical(result)))
            .put("redaction", redaction)
            .put("previous_hash", previous)
        val chain = JsonSupport.sha256(previous + JsonSupport.canonical(row))
        db.insertOrThrow("audit", null, ContentValues().apply {
            put("audit_id", auditId)
            put("time", now)
            put("session_id", sessionId)
            put("call_id", callId)
            put("capability_id", capabilityId)
            put("backend", backend)
            put("decision", decision)
            put("request_digest", row.getString("request_digest"))
            put("result_digest", row.getString("result_digest"))
            put("redaction_json", redaction.toString())
            put("previous_hash", previous)
            put("chain_hash", chain)
        })
        return row.put("chain_hash", chain)
    }

    fun auditQuery(sessionId: String?, limit: Int = 100): JSONArray = JSONArray().apply {
        val where = if (sessionId == null) null else "session_id=?"
        val args = if (sessionId == null) null else arrayOf(sessionId)
        readableDatabase.query(
            "audit",
            arrayOf("seq", "audit_id", "time", "capability_id", "backend", "decision", "request_digest", "result_digest", "redaction_json", "previous_hash", "chain_hash"),
            where,
            args,
            null,
            null,
            "seq DESC",
            limit.coerceIn(1, 500).toString(),
        ).use { cursor -> while (cursor.moveToNext()) put(JSONObject()
            .put("seq", cursor.getLong(0))
            .put("audit_id", cursor.getString(1))
            .put("time", cursor.getLong(2))
            .put("capability_id", cursor.getString(3))
            .put("backend", cursor.getString(4))
            .put("decision", cursor.getString(5))
            .put("request_digest", cursor.getString(6))
            .put("result_digest", cursor.getString(7))
            .put("redaction", JSONObject(cursor.getString(8)))
            .put("previous_hash", cursor.getString(9))
            .put("chain_hash", cursor.getString(10))) }
    }

    fun addGrant(sessionId: String, scope: String, capabilities: JSONArray, dataClasses: JSONArray, purpose: String, expiresAt: Long?): String {
        val id = "grant_${UUID.randomUUID()}"
        writableDatabase.insertOrThrow("grants", null, ContentValues().apply {
            put("grant_id", id)
            put("session_id", sessionId)
            put("scope", scope)
            put("capabilities_json", capabilities.toString())
            put("data_classes_json", dataClasses.toString())
            put("purpose", purpose.take(1_000))
            put("created_at", System.currentTimeMillis())
            if (expiresAt == null) putNull("expires_at") else put("expires_at", expiresAt)
        })
        return id
    }

    fun grants(sessionId: String): JSONArray = JSONArray().apply {
        readableDatabase.rawQuery(
            "SELECT grant_id,scope,capabilities_json,data_classes_json,purpose,created_at,expires_at FROM grants WHERE session_id=? AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at>?)",
            arrayOf(sessionId, System.currentTimeMillis().toString()),
        ).use { cursor -> while (cursor.moveToNext()) put(JSONObject()
            .put("grant_id", cursor.getString(0))
            .put("scope", cursor.getString(1))
            .put("capabilities", JSONArray(cursor.getString(2)))
            .put("data_classes", JSONArray(cursor.getString(3)))
            .put("purpose", cursor.getString(4))
            .put("created_at", cursor.getLong(5))
            .put("expires_at", if (cursor.isNull(6)) JSONObject.NULL else cursor.getLong(6))) }
    }

    fun revokeGrant(sessionId: String, grantId: String): Boolean = writableDatabase.update(
        "grants",
        ContentValues().apply { put("revoked_at", System.currentTimeMillis()) },
        "session_id=? AND grant_id=? AND revoked_at IS NULL",
        arrayOf(sessionId, grantId),
    ) == 1

    companion object {
        private const val DEFAULT_PENDING_TTL_MS = 24 * 60 * 60_000L
        private const val MAX_PENDING_TTL_MS = 7 * 24 * 60 * 60_000L
    }
}
