package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.osnative.notes.data.NoteStore
import org.osnative.notes.data.NoteRecord
import org.osnative.notes.domain.NoteDomainService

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
  val store = NoteStore.get(targetContext)
  val service = NoteDomainService(targetContext, store)
  val row = NoteRecord(id, "$id 采购账", "待支付", emptyList(), false, false, 1, 1, 1)
  fun found(query: String) = service.list(query).any { it.entityId == id }
  try {
   check(!found("待支付 $id")); store.insert(row); check(found("待支付 $id"))
   store.update(row.copy(content = "已取消")); check(!found("待支付 $id")); check(found("已取消 $id"))
   store.writableDatabase.delete("notes", "entity_id=?", arrayOf(id)); check(!found("已取消 $id"))
  } finally { store.writableDatabase.delete("notes", "entity_id=?", arrayOf(id)) }
 }
}
