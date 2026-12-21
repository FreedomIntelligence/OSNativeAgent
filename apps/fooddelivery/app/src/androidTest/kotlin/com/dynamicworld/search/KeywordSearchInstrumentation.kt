package com.dynamicworld.search

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.database.entities.Restaurant
import com.dynamicworld.fooddelivery.database.entities.MenuItem
import com.dynamicworld.fooddelivery.ui.matchesRestaurantSearch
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
  val db = FoodDeliveryDatabase.getDatabase(targetContext)
  val restaurantId = 800000000L + System.nanoTime() % 10000000
  val restaurant = Restaurant(restaurantId, "Probe Kitchen", "Asian", rating = 4.0, delivery_time_min = 20, delivery_fee = 2.0, min_order = 0.0)
  val item = MenuItem(restaurantId, restaurantId, "$id Chicken", "Prepared fresh", 10.0, "Main")
  suspend fun found(query: String) = db.restaurantDao().getAll().any { it.restaurant_id == restaurantId && it.matchesRestaurantSearch(query, db.menuItemDao().getAll()) }
  try {
   check(!found("$id 鸡肉 Kitchen"))
   db.restaurantDao().insert(restaurant); db.menuItemDao().insert(item)
   check(found("$id 鸡肉 Kitchen"))
   db.menuItemDao().update(item.copy(name = "$id Tofu"))
   check(!found("$id 鸡肉 Kitchen")); check(found("$id 豆腐 Kitchen"))
   db.openHelper.writableDatabase.execSQL("DELETE FROM menu_items WHERE item_id = ?", arrayOf(restaurantId))
   check(!found("$id 豆腐 Kitchen"))
  } finally { db.openHelper.writableDatabase.execSQL("DELETE FROM restaurants WHERE restaurant_id = ?", arrayOf(restaurantId)) }
 }
}
