package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle

/** Exercises the public search implementation against actual SQLite mutations, without resetting user data. */
abstract class LiveSearchInstrumentation : Instrumentation() {
    data class Case(val table: String, val field: String, val type: String)
    abstract fun database(): SQLiteDatabase
    abstract fun cases(): List<Case>
    abstract fun search(query: String, type: String): List<Int>

    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val result = Bundle()
        try {
            verifyLiveSearch(database(), cases(), ::search)
            result.putString("search_visibility", "passed")
            result.putInt("entity_types_checked", cases().size)
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("search_visibility", "failed")
            result.putString("error", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}

fun verifyLiveSearch(
    db: SQLiteDatabase, cases: List<LiveSearchInstrumentation.Case>, search: (String, String) -> List<Int>,
) {
    cases.forEach { case ->
        val row = ContentValues()
        db.rawQuery("SELECT * FROM ${case.table} LIMIT 1", null).use { cursor ->
            check(cursor.moveToFirst()) { "No baseline row in ${case.table}" }
            cursor.columnNames.forEachIndexed { i, column ->
                when (cursor.getType(i)) {
                    Cursor.FIELD_TYPE_NULL -> row.putNull(column)
                    Cursor.FIELD_TYPE_INTEGER -> row.put(column, cursor.getLong(i))
                    Cursor.FIELD_TYPE_FLOAT -> row.put(column, cursor.getDouble(i))
                    Cursor.FIELD_TYPE_BLOB -> row.put(column, cursor.getBlob(i))
                    else -> row.put(column, cursor.getString(i))
                }
            }
        }
        val id = db.rawQuery("SELECT COALESCE(MAX(id), 0) + 1 FROM ${case.table}", null).use { it.moveToFirst(); it.getInt(0) }
        val first = "zzSearchInsertAlpha314159"
        val second = "zzSearchUpdateBeta271828"
        check(search(first, case.type).isEmpty())
        row.put("id", id)
        row.put(case.field, first)
        try {
            db.insertOrThrow(case.table, null, row)
            check(search(first, case.type).firstOrNull() == id) { "New ${case.type} not searchable" }
            db.update(case.table, ContentValues().apply { put(case.field, second) }, "id=?", arrayOf(id.toString()))
            check(id !in search(first, case.type)) { "Stale ${case.type} still matches" }
            check(search(second, case.type).firstOrNull() == id) { "Updated ${case.type} not searchable" }
        } finally {
            db.delete(case.table, "id=?", arrayOf(id.toString()))
        }
        check(id !in search(second, case.type)) { "Deleted ${case.type} still matches" }
    }
}
