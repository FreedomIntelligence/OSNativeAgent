package org.osnative.collections.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** The only durable global Collections state. */
class CollectionStore internal constructor(context: Context, databaseName: String = "os-collections.db") : SQLiteOpenHelper(context, databaseName, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE collections(
              item_id TEXT PRIMARY KEY,
              data_type TEXT NOT NULL,
              content TEXT NOT NULL,
              uri TEXT NOT NULL,
              title TEXT NOT NULL,
              description TEXT NOT NULL,
              label TEXT NOT NULL,
              link_title TEXT NOT NULL,
              link_url TEXT NOT NULL,
              source_package TEXT NOT NULL,
              resource_version INTEGER NOT NULL,
              created_at INTEGER NOT NULL,
              updated_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX collections_order ON collections(updated_at DESC, item_id ASC)")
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
    fun insert(record: CollectionRecord) {
        writableDatabase.insertOrThrow("collections", null, values(record))
    }

    @Synchronized
    fun update(record: CollectionRecord): Boolean = writableDatabase.update(
        "collections", values(record), "item_id=?", arrayOf(record.itemId),
    ) == 1

    fun get(itemId: String): CollectionRecord? = readableDatabase.query(
        "collections", PROJECTION, "item_id=?", arrayOf(itemId), null, null, null, "1",
    ).use { cursor -> if (cursor.moveToFirst()) cursor.record() else null }

    fun list(): List<CollectionRecord> = readableDatabase.query(
        "collections", PROJECTION, null, null, null, null, "updated_at DESC, item_id ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.record()) } }

    @Synchronized
    fun delete(itemIds: Collection<String>): Int {
        var deleted = 0
        writableDatabase.beginTransaction()
        try {
            itemIds.distinct().forEach { itemId ->
                deleted += writableDatabase.delete("collections", "item_id=?", arrayOf(itemId))
            }
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
        return deleted
    }

    fun operation(operationId: String): CollectionOperation? = readableDatabase.query(
        "operations",
        arrayOf("operation_id", "operation_type", "fingerprint", "result_json", "actor", "committed_at"),
        "operation_id=?", arrayOf(operationId), null, null, null, "1",
    ).use { cursor ->
        if (!cursor.moveToFirst()) null else CollectionOperation(
            cursor.getString(0), cursor.getString(1), cursor.getString(2),
            cursor.getString(3), cursor.getString(4), cursor.getLong(5),
        )
    }

    @Synchronized
    fun putOperation(operation: CollectionOperation) {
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
            writableDatabase.delete("collections", null, null)
            writableDatabase.delete("operations", null, null)
            writableDatabase.setTransactionSuccessful()
        } finally {
            writableDatabase.endTransaction()
        }
    }

    private fun values(record: CollectionRecord): ContentValues = ContentValues().apply {
        put("item_id", record.itemId)
        put("data_type", record.dataType)
        put("content", record.content)
        put("uri", record.uri)
        put("title", record.title)
        put("description", record.description)
        put("label", record.label)
        put("link_title", record.linkTitle)
        put("link_url", record.linkUrl)
        put("source_package", record.sourceAppBundleName)
        put("resource_version", record.resourceVersion)
        put("created_at", record.createdAt)
        put("updated_at", record.updatedAt)
    }

    private fun Cursor.record(): CollectionRecord = CollectionRecord(
        itemId = getString(0),
        dataType = getString(1),
        content = getString(2),
        uri = getString(3),
        title = getString(4),
        description = getString(5),
        label = getString(6),
        linkTitle = getString(7),
        linkUrl = getString(8),
        sourceAppBundleName = getString(9),
        resourceVersion = getInt(10),
        createdAt = getLong(11),
        updatedAt = getLong(12),
    )

    companion object {
        private val PROJECTION = arrayOf(
            "item_id", "data_type", "content", "uri", "title", "description", "label",
            "link_title", "link_url", "source_package", "resource_version", "created_at", "updated_at",
        )

        @Volatile private var instance: CollectionStore? = null

        fun get(context: Context): CollectionStore = instance ?: synchronized(this) {
            instance ?: CollectionStore(context.applicationContext).also { instance = it }
        }
    }
}
