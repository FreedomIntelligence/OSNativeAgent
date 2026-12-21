package com.dynamicworld.gallery

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import com.dynamicworld.gallery.database.GalleryDatabase

/** Hidden-world truth for the host evaluator; never an Agent capability. */
class GalleryBenchmarkProvider : ContentProvider() {
    private lateinit var database: GalleryDatabase

    override fun onCreate(): Boolean {
        database = GalleryDatabase.get(requireNotNull(context))
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor = runBlocking(Dispatchers.IO) {
        when (MATCHER.match(uri)) {
            ITEMS -> MatrixCursor(arrayOf(
                "media_id", "opaque_handle", "album", "display_name", "masked_title",
                "semantic_tags", "media_kind", "mime_type", "document_type", "sensitive",
                "captured_at", "added_at", "indexed_at", "deleted", "resource_version",
            )).apply {
                database.gallery().all().forEach { row ->
                    addRow(arrayOf<Any?>(
                        row.media_id, row.opaque_handle, row.album, row.display_name,
                        row.masked_title, row.semantic_tags, row.media_kind, row.mime_type,
                        row.document_type, if (row.sensitive) 1 else 0, row.captured_at,
                        row.added_at, row.indexed_at, if (row.deleted) 1 else 0,
                        row.resource_version,
                    ))
                }
            }
            STATE -> MatrixCursor(arrayOf("key", "value", "updated_at")).apply {
                database.runtime().all().forEach { row ->
                    addRow(arrayOf<Any?>(row.key, row.value, row.updated_at))
                }
            }
            AUDIT -> MatrixCursor(arrayOf(
                "id", "event_type", "object_handle", "actor", "details_digest", "timestamp",
            )).apply {
                database.audit().all().forEach { row ->
                    addRow(arrayOf<Any?>(
                        row.id, row.event_type, row.object_handle, row.actor,
                        row.details_digest, row.timestamp,
                    ))
                }
            }
            else -> throw IllegalArgumentException("unsupported Gallery evaluator URI")
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.dir/vnd.dynamicworld.gallery-benchmark"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val AUTHORITY = "com.dynamicworld.gallery.benchmark"
        const val ITEMS = 1
        const val STATE = 2
        const val AUDIT = 3
        val MATCHER = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "items", ITEMS)
            addURI(AUTHORITY, "state", STATE)
            addURI(AUTHORITY, "audit", AUDIT)
        }
    }
}
