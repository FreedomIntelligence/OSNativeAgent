package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.sms.domain.MessagingDomainService
import com.dynamicworld.sms.domain.matchesKeywordSearch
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
  val db = SmsDatabase.getDatabase(targetContext)
  val service = MessagingDomainService(targetContext, db)
  val row = Message(message_id = id, thread_id = id, address = "probe", body = "$id RoomAlpha", sender_name = "ProbeSender")
  suspend fun found(query: String): Boolean {
   val gui = db.messageDao().getAll().any { it.message_id == id && it.matchesKeywordSearch(query) }
   val api = service.searchMessages(query, id, "", 50).getInt("count") > 0
   check(gui == api); return gui
  }
  try {
   check(!found("ProbeSender $id RoomAlpha")); val pk = db.messageDao().insert(row); check(found("ProbeSender $id RoomAlpha"))
   db.messageDao().update(row.copy(id = pk, body = "$id RoomBeta")); check(!found("ProbeSender $id RoomAlpha")); check(found("ProbeSender $id RoomBeta"))
   db.openHelper.writableDatabase.execSQL("DELETE FROM messages WHERE message_id = ?", arrayOf(id)); check(!found("ProbeSender $id RoomBeta"))
  } finally { db.openHelper.writableDatabase.execSQL("DELETE FROM messages WHERE message_id = ?", arrayOf(id)) }
 }
}
