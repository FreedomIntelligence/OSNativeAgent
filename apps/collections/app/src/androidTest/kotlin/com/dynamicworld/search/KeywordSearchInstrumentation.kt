package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.osnative.collections.data.CollectionStore
import org.osnative.collections.data.CollectionRecord
import org.osnative.collections.domain.CollectionDomainService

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
  val store = CollectionStore.get(targetContext)
  val service = CollectionDomainService(targetContext, store)
  val row = CollectionRecord(id, "TEXT", "RoomAlpha", "", "$id Meeting", "", "", "", "", "Test", 1, 1, 1)
  fun found(query: String) = service.list(query).any { it.itemId == id }
  try {
   check(!found("RoomAlpha $id")); store.insert(row); check(found("RoomAlpha $id"))
   store.writableDatabase.execSQL("UPDATE collections SET content = ? WHERE item_id = ?", arrayOf("RoomBeta", id))
   check(!found("RoomAlpha $id")); check(found("RoomBeta $id"))
   store.delete(listOf(id)); check(!found("RoomBeta $id"))
  } finally { store.delete(listOf(id)) }
 }
}
