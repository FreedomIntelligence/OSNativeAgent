package org.osnative.notes.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray

/** The only durable Notes state. UI, AppFunctions and the system binding all use it. */
class NoteStore internal constructor(context: Context, databaseName: String = "os-notes.db") : SQLiteOpenHelper(context, databaseName, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE notes(
              entity_id TEXT PRIMARY KEY,
              title TEXT NOT NULL,
              content TEXT NOT NULL,
              tags_json TEXT NOT NULL,
              pinned INTEGER NOT NULL,
              deleted INTEGER NOT NULL,
              resource_version INTEGER NOT NULL,
              created_date INTEGER NOT NULL,
              modified_date INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX notes_visible_order ON notes(deleted, pinned DESC, modified_date DESC)")
        db.execSQL(
            """
            CREATE TABLE operations(
              operation_id TEXT PRIMARY KEY,
              operation_type TEXT NOT NULL,
              fingerprint TEXT NOT NULL,
              result_json TEXT NOT NULL,
              actor TEXT NOT NULL,
              committed_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** Commit an entity change and its recovery receipt together. */
    @Synchronized
    fun <T> transaction(block: () -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun insert(record: NoteRecord) {
        writableDatabase.insertOrThrow("notes", null, values(record))
    }

    @Synchronized
    fun update(record: NoteRecord): Boolean = writableDatabase.update(
        "notes", values(record), "entity_id=?", arrayOf(record.entityId),
    ) == 1

    fun get(entityId: String): NoteRecord? = readableDatabase.query(
        "notes", PROJECTION, "entity_id=?", arrayOf(entityId), null, null, null, "1",
    ).use { cursor -> if (cursor.moveToFirst()) cursor.record() else null }

    fun list(includeDeleted: Boolean = false): List<NoteRecord> = readableDatabase.query(
        "notes",
        PROJECTION,
        if (includeDeleted) null else "deleted=0",
        null,
        null,
        null,
        "pinned DESC, modified_date DESC, entity_id ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.record()) } }

    @Synchronized
    fun delete(entityId: String): Boolean = writableDatabase.delete(
        "notes", "entity_id=?", arrayOf(entityId),
    ) == 1

    fun operation(operationId: String): NoteOperation? = readableDatabase.query(
        "operations",
        arrayOf("operation_id", "operation_type", "fingerprint", "result_json", "actor", "committed_at"),
        "operation_id=?", arrayOf(operationId), null, null, null, "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else NoteOperation(
            cursor.getString(0), cursor.getString(1), cursor.getString(2),
            cursor.getString(3), cursor.getString(4), cursor.getLong(5),
        )
    }

    @Synchronized
    fun putOperation(operation: NoteOperation) {
        writableDatabase.insertOrThrow("operations", null, ContentValues().apply {
            put("operation_id", operation.operationId)
            put("operation_type", operation.operationType)
            put("fingerprint", operation.fingerprint)
            put("result_json", operation.resultJson)
            put("actor", operation.actor)
            put("committed_at", operation.committedAt)
        })
    }

    @Synchronized
    fun clear() {
        writableDatabase.beginTransaction()
        try {
            writableDatabase.delete("notes", null, null)
            writableDatabase.delete("operations", null, null)
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    private fun values(record: NoteRecord): ContentValues = ContentValues().apply {
        put("entity_id", record.entityId)
        put("title", record.title)
        put("content", record.content)
        put("tags_json", JSONArray(record.tags).toString())
        put("pinned", if (record.pinned) 1 else 0)
        put("deleted", if (record.deleted) 1 else 0)
        put("resource_version", record.resourceVersion)
        put("created_date", record.createdDate)
        put("modified_date", record.modifiedDate)
    }

    private fun Cursor.record(): NoteRecord = NoteRecord(
        entityId = getString(0),
        title = getString(1),
        content = getString(2),
        tags = JSONArray(getString(3)).let { array -> List(array.length()) { array.getString(it) } },
        pinned = getInt(4) == 1,
        deleted = getInt(5) == 1,
        resourceVersion = getInt(6),
        createdDate = getLong(7),
        modifiedDate = getLong(8),
    )

    companion object {
        private val PROJECTION = arrayOf(
            "entity_id", "title", "content", "tags_json", "pinned", "deleted",
            "resource_version", "created_date", "modified_date",
        )

        @Volatile private var instance: NoteStore? = null

        fun get(context: Context): NoteStore = instance ?: synchronized(this) {
            instance ?: NoteStore(context.applicationContext).also { instance = it }
        }
    }
}
