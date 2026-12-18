package com.dynamicworld.shopping.domain

import android.app.Activity
import android.app.Instrumentation
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.dynamicworld.shopping.MainActivity
import com.dynamicworld.shopping.database.DeliveryOption
import com.dynamicworld.shopping.database.Product
import com.dynamicworld.shopping.database.SearchPreference
import com.dynamicworld.shopping.database.ShoppingDatabase
import java.io.File
import kotlinx.coroutines.runBlocking

/** Temporary public records, real DAO/domain reads and Compose UI; no RESET or model calls. */
class SearchVisibilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val result = Bundle()
        try {
            uiAutomation.serviceInfo = uiAutomation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
            runBlocking { verify() }
            result.putString("search_visibility", "passed")
            result.putInt("entity_types_checked", 2)
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("search_visibility", "failed")
            result.putString("error", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private suspend fun verify() {
        val db = ShoppingDatabase.get(targetContext)
        val domain = ShoppingDomainService(targetContext, db)
        val beforeProducts = db.productDao().getAll()
        val beforeDelivery = db.deliveryOptionDao().getAll()
        val beforePreference = db.searchPreferenceDao().getCurrent()
        val id = "searchprobe${System.nanoTime()}"
        val product = Product(id, title = "$id USB-C to USB-C 100W cable 2m", brand = "Probe", category = "Electronics",
            seller = "Verification", description = "USB-C to USB-C cable", price_minor = 600, stock_count = 3, delivery_days = 2)
        var activity: Activity? = null
        fun deleteProbe() = db.openHelper.writableDatabase.execSQL("DELETE FROM products WHERE sku = ?", arrayOf(id))
        suspend fun verifySearch(query: String, expected: Boolean) {
            val visible = db.productDao().getAll().filter { it.matchesSearch(query) }.map { it.sku }
            val registered = domain.search(query, "", null, false, 1000).getJSONArray("products")
            val ids = (0 until registered.length()).map { registered.getJSONObject(it).getString("sku") }
            check(visible.toSet() == ids.toSet()) { "GUI and AppFunctions disagree: $query" }
            check((id in ids) == expected) { "Unexpected current results: $query" }
        }
        try {
            verifySearch("$id 2米 数据线", false)
            db.productDao().insert(product)
            verifySearch("$id USB C to USB C 100 W 2 米 数据线", true)
            verifySearch("$id USB-A to USB-C cable", false)
            verifySearch("$id PD cable", false)
            db.productDao().update(product.copy(title = "$id USB-C to USB-C 100W cable 1m"))
            verifySearch("$id 2米 数据线", false)
            verifySearch("$id 1米 数据线", true)
            deleteProbe()
            verifySearch("$id 1米 数据线", false)

            db.productDao().insert(product)
            beforeDelivery.forEach { db.deliveryOptionDao().insert(it.copy(is_selected = false)) }
            val delivery = DeliveryOption(id, "Standard", "Test delivery", 500, 2, is_selected = true)
            db.deliveryOptionDao().insert(delivery)
            db.searchPreferenceDao().insert(SearchPreference(query = id, results_open = true))
            activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            val node = awaitNode { it.viewIdResourceName == "product_row_$id" }
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isClickable) target = target.parent
            check(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) { "Cannot open live product" }
            awaitText("Standard · Delivery $5.00 per order")
            check(domain.cart().getLong("delivery_fee_minor") == 500L)
            saveScreenshot("shopping-delivery-fee.png")
            db.deliveryOptionDao().insert(delivery.copy(fee_minor = 725))
            awaitText("Standard · Delivery $7.25 per order")
            check(domain.cart().getLong("delivery_fee_minor") == 725L)
            saveScreenshot("shopping-delivery-updated.png")
            db.deliveryOptionDao().insert(delivery.copy(fee_minor = 0))
            awaitText("Standard · Free delivery")
            db.deliveryOptionDao().insert(delivery.copy(available = false))
            awaitText("Choose a delivery option at checkout to see the fee")
        } finally {
            activity?.let { current -> runOnMainSync { current.finish() } }
            deleteProbe()
            db.openHelper.writableDatabase.execSQL("DELETE FROM delivery_options WHERE option_id = ?", arrayOf(id))
            beforeDelivery.forEach { db.deliveryOptionDao().insert(it) }
            if (beforePreference != null) db.searchPreferenceDao().insert(beforePreference)
            else db.openHelper.writableDatabase.execSQL("DELETE FROM search_preferences WHERE preference_id = 'current'")
            check(db.productDao().getAll() == beforeProducts) { "Products not restored" }
            check(db.deliveryOptionDao().getAll() == beforeDelivery) { "Delivery not restored" }
            check(db.searchPreferenceDao().getCurrent() == beforePreference) { "Search preferences not restored" }
        }
    }

    private fun nodes(node: AccessibilityNodeInfo?): List<AccessibilityNodeInfo> =
        if (node == null) emptyList() else listOf(node) + (0 until node.childCount).flatMap { nodes(node.getChild(it)) }

    private fun awaitText(text: String) = awaitNode { it.text?.toString()?.contains(text) == true }

    private fun awaitNode(predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
        repeat(75) {
            val all = nodes(uiAutomation.rootInActiveWindow)
            all.firstOrNull(predicate)?.let { return it }
            if (it > 0 && it % 15 == 0) all.firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            Thread.sleep(200)
        }
        saveScreenshot("shopping-ui-test-failure.png")
        val dump = nodes(uiAutomation.rootInActiveWindow).joinToString("\n") { "${it.viewIdResourceName}: ${it.text}" }
        error("Visible node did not update:\n$dump")
    }

    private fun saveScreenshot(name: String) {
        File(targetContext.cacheDir, name).outputStream().use { stream ->
            check(uiAutomation.takeScreenshot()?.compress(Bitmap.CompressFormat.PNG, 100, stream) == true)
        }
    }
}
