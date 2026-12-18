package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.database.entities.Hotel
import com.dynamicworld.hotelbooking.domain.matchesKeywordSearch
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
  val db = AppDatabase.getDatabase(targetContext)
  val rowId = 800000000L + System.nanoTime() % 10000000
  val row = Hotel(rowId, "$id Riverside", "Shanghai", 4.0, 90.0, "[]", 2)
  suspend fun found(query: String) = db.hotelDao().getAll().any { it.hotel_id == rowId && it.matchesKeywordSearch(query) }
  try {
   check(!found("上海 $id")); db.hotelDao().insert(row); check(found("上海 $id"))
   db.hotelDao().update(row.copy(location = "Beijing")); check(!found("上海 $id")); check(found("北京 $id"))
   db.openHelper.writableDatabase.execSQL("DELETE FROM hotels WHERE hotel_id = ?", arrayOf(rowId)); check(!found("北京 $id"))
  } finally { db.openHelper.writableDatabase.execSQL("DELETE FROM hotels WHERE hotel_id = ?", arrayOf(rowId)) }
 }
}
