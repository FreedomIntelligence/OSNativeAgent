package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.dynamicworld.calendar.database.CalendarDatabase
import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.calendar.domain.matchesKeywordSearch
import kotlinx.coroutines.runBlocking

class KeywordSearchInstrumentation : Instrumentation() {
 override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
 override fun onStart() {
  val result = Bundle()
  try {
   runBlocking { verify() }
   result.putString("search_visibility", "passed")
   result.putInt("entity_types_checked", 1)
   finish(Activity.RESULT_OK, result)
  } catch (error: Throwable) {
   result.putString("search_visibility", "failed")
   result.putString("error", error.stackTraceToString())
   finish(Activity.RESULT_CANCELED, result)
  }
 }
 private suspend fun verify() {
  val id = "keywordprobe" + System.nanoTime()
  val db = CalendarDatabase.getDatabase(targetContext)
  val row = Event(event_id = id, title = "$id Meeting", start_time = 1, end_time = 2, location = "RoomAlpha", created_at = 1, updated_at = 1)
  suspend fun found(query: String) = db.eventDao().getAll().any { it.event_id == id && it.matchesKeywordSearch(query) }
  try {
   check(!found("RoomAlpha $id")); val pk = db.eventDao().insert(row); check(found("RoomAlpha $id"))
   db.eventDao().update(row.copy(id = pk, location = "RoomBeta")); check(!found("RoomAlpha $id")); check(found("RoomBeta $id"))
   db.openHelper.writableDatabase.execSQL("DELETE FROM events WHERE event_id = ?", arrayOf(id)); check(!found("RoomBeta $id"))
  } finally { db.openHelper.writableDatabase.execSQL("DELETE FROM events WHERE event_id = ?", arrayOf(id)) }
 }
}
