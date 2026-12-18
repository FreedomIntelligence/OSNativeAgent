package com.dynamicworld.hotelbooking.domain

import android.content.Context
import androidx.room.withTransaction
import com.dynamicworld.hotelbooking.EffectEmitter
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.database.entities.AuditEvent
import com.dynamicworld.hotelbooking.database.entities.Hotel
import com.dynamicworld.hotelbooking.database.entities.HotelAlertSubscription
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class HotelAlertService(private val context: Context, private val database: AppDatabase) {
    suspend fun setEnabled(hotelId: Long, enabled: Boolean, actor: String = "user_ui") = deliveryLock.withLock {
        database.withTransaction {
            require(database.hotelDao().getById(hotelId) != null) { "Unknown hotel" }
            val previous = database.hotelAlertSubscriptionDao().getByHotelId(hotelId)
            if (previous?.enabled == enabled) return@withTransaction
            val now = System.currentTimeMillis()
            val row = HotelAlertSubscription(hotelId, enabled, (previous?.resource_version ?: 0) + 1, now)
            database.hotelAlertSubscriptionDao().upsert(row)
            database.auditEventDao().insert(AuditEvent(
                event_type = "hotel_alert_preference_changed",
                details = "hotel_id=$hotelId enabled=$enabled actor=$actor version=${row.resource_version}",
                timestamp = now,
            ))
        }
        if (!enabled) EffectEmitter.cancelHotelAlert(context, hotelId)
    }

    /** Called after the catalogue transaction commits. Only product data reaches Android. */
    suspend fun onCatalogChanged(before: Hotel, after: Hotel, occurredAt: Long) = deliveryLock.withLock {
        val enabled = database.hotelAlertSubscriptionDao().getByHotelId(after.hotel_id)?.enabled == true
        val summary = HotelAlertPolicy.summary(before, after, enabled) ?: return@withLock
        EffectEmitter.emit(context, context.packageName, "hotel_market_changed",
            "hotel_alert_${after.hotel_id}", summary, "market_update", occurredAt)
    }

    companion object {
        // Closing an alert waits for any current dispatch, then removes that notification.
        private val deliveryLock = Mutex()
    }
}
