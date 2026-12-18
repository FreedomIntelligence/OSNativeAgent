package com.dynamicworld.shopping.domain

import android.content.Context
import com.dynamicworld.shopping.database.ShoppingDatabase
import com.dynamicworld.pricealerts.*
import org.json.JSONObject

fun shoppingPriceAlerts(context: Context) = PriceAlerts(context, ShoppingAlertSource(context))
class ShoppingAlertSource(private val context: Context, private val db: ShoppingDatabase = ShoppingDatabase.get(context)): AlertSource {
    override val kind = "product"
    override suspend fun savedKeys() = db.savedProductDao().getAll().map { it.product_id }.toSet()
    override suspend fun setSaved(key: String, saved: Boolean) {
        if (saved) {
            if (key !in savedKeys()) db.savedProductDao().insert(com.dynamicworld.shopping.database.SavedProduct(key, System.currentTimeMillis()))
        } else db.savedProductDao().delete(key)
    }
    override suspend fun offers() = db.productDao().getAll().map {
        AlertOffer(it.sku, listOf(it.title, it.variant_label, it.seller).filter { part -> part.isNotBlank() }.joinToString(" · "), it.currency,
            favoriteId = it.product_id.ifBlank { it.sku }, favoriteTitle = it.title, subtitle = it.seller,
            priceMinor = it.price_minor, available = it.available && it.stock_count > 0)
    }
    override suspend fun snapshot(spec: JSONObject): OfferSnapshot {
        require(spec.optString("start_date").isEmpty() && spec.optString("end_date").isEmpty()) { "Products do not use travel dates" }
        val item = db.productDao().get(spec.getString("offer_id")) ?: return OfferSnapshot(null, false, "Product removed")
        if (item.currency != spec.getString("currency")) return OfferSnapshot(null, false, "Product currency changed; recreate alert")
        val qty = spec.getInt("quantity")
        return OfferSnapshot(Math.multiplyExact(item.price_minor, qty.toLong()), item.available && item.stock_count >= qty,
            "$qty item(s); stock ${item.stock_count}; seller ${item.seller}; variant ${item.variant_label}; delivery ${item.delivery_days} days; item subtotal, delivery excluded")
    }
}
