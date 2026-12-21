package com.dynamicworld.hotelbooking.domain

import android.content.Context
import androidx.room.withTransaction
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.pricealerts.*
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.math.roundToLong

fun hotelPriceAlerts(context: Context) = PriceAlerts(context, HotelAlertSource(context))
class HotelAlertSource(private val context: Context, private val db: AppDatabase = AppDatabase.getDatabase(context)): AlertSource {
    override val kind = "hotel"
    override suspend fun savedKeys() = db.savedHotelStateDao().getAll().filter { it.saved }.map { it.hotel_id.toString() }.toSet()
    override suspend fun setSaved(key: String, saved: Boolean) {
        val id = key.toLongOrNull() ?: return
        db.withTransaction {
            val before = db.savedHotelStateDao().getByHotelId(id)
            if (before?.saved == saved) return@withTransaction
            val now = System.currentTimeMillis()
            db.savedHotelStateDao().upsert(com.dynamicworld.hotelbooking.database.entities.SavedHotelState(id, saved, (before?.resource_version ?: 0) + 1, now))
            db.auditEventDao().insert(com.dynamicworld.hotelbooking.database.entities.AuditEvent(event_type = "hotel_saved_changed", details = "hotel_id=$id saved=$saved actor=app_favorites", timestamp = now))
        }
    }
    override suspend fun offers(): List<AlertOffer> {
        val hotels = db.hotelDao().getAll().associateBy { it.hotel_id }
        return db.roomOfferDao().getAll().mapNotNull { r -> hotels[r.hotel_id]?.let {
            AlertOffer(r.room_id, "${it.name} · ${r.name} · ${r.bed_config}", "USD", favoriteId = it.hotel_id.toString(),
                favoriteTitle = it.name, subtitle = "${it.location} · ${it.rating}", priceMinor = (r.price_per_night * 100).roundToLong(),
                available = it.is_available && r.available_units > 0)
        } }
    }
    override suspend fun snapshot(spec: JSONObject): OfferSnapshot {
        val start = LocalDate.parse(spec.getString("start_date")); val end = LocalDate.parse(spec.getString("end_date"))
        require(ChronoUnit.DAYS.between(start, end) in 1..90) { "Stay must be 1..90 nights" }
        val room = db.roomOfferDao().getById(spec.getString("offer_id")) ?: return OfferSnapshot(null, false, "Room removed")
        val hotel = db.hotelDao().getById(room.hotel_id) ?: return OfferSnapshot(null, false, "Hotel removed")
        val rooms = spec.getInt("quantity"); val guests = spec.getInt("guests")
        require(guests <= rooms * room.max_guests) { "Guest count exceeds room capacity" }
        val stay = HotelBookingDomainService(context, db).roomStayProjections(room.hotel_id, start.toString(), end.toString()).firstOrNull { it.roomId == room.room_id }
            ?: return OfferSnapshot(null, false, "Stay inventory unavailable")
        return OfferSnapshot((stay.totalPerRoom * rooms * 100).roundToLong(), hotel.is_available && stay.availableUnits >= rooms,
            "$rooms room(s), $guests guest(s); ${stay.availableUnits} rooms available; total for entire stay")
    }
}
