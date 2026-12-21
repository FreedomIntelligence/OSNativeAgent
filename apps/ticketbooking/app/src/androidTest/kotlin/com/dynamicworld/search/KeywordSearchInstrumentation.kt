package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.database.entities.Trip
import com.dynamicworld.ticketbooking.domain.matchesKeywordSearch
import com.dynamicworld.ticketbooking.domain.matchesPlaceSearch

class KeywordSearchInstrumentation : Instrumentation() {
 override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
 override fun onStart() {
  val result = Bundle()
  try {
   verify()
   result.putString("search_visibility", "passed")
   result.putInt("entity_types_checked", 1)
   finish(Activity.RESULT_OK, result)
  } catch (error: Throwable) {
   result.putString("search_visibility", "failed")
   result.putString("error", error.stackTraceToString())
   finish(Activity.RESULT_CANCELED, result)
  }
 }
 private fun verify() {
  val id = "keywordprobe" + System.nanoTime()
  val db = TicketDatabase.getDatabase(targetContext)
  val row = Trip(id, "flight", "Probe", "Shanghai", "Beijing", 1, 2, 1, "economy", 100.0, last_updated_at = 1)
  fun found(query: String) = db.tripDao().getAll().any { it.trip_id == id && it.matchesKeywordSearch(query) }
  try {
   check(matchesPlaceSearch("Shanghai", "上海")); check(matchesPlaceSearch("Shanghai", "SHA"))
   check(!found("北京 $id")); db.tripDao().insert(row); check(found("北京 $id"))
   db.tripDao().update(row.copy(destination = "Chengdu")); check(!found("北京 $id")); check(found("成都 $id"))
   db.openHelper.writableDatabase.execSQL("DELETE FROM trips WHERE trip_id = ?", arrayOf(id)); check(!found("成都 $id"))
  } finally { db.openHelper.writableDatabase.execSQL("DELETE FROM trips WHERE trip_id = ?", arrayOf(id)) }
 }
}
