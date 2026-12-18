package com.dynamicworld.ticketbooking

import android.app.Instrumentation
import android.app.Activity
import android.app.NotificationManager
import android.os.Bundle
import androidx.room.Room
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.database.entities.*
import com.dynamicworld.ticketbooking.domain.TicketDomainService
import com.dynamicworld.ticketbooking.domain.TicketWorldEvent
import kotlinx.coroutines.runBlocking

/** Real Room, domain and NotificationManager checks, isolated from product rows. */
class FlightWatchInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val db = Room.inMemoryDatabaseBuilder(targetContext, TicketDatabase::class.java).build()
        val notifications = targetContext.getSystemService(NotificationManager::class.java)
        val id = "WATCH-PROBE-20260918"
        val notificationId = "trip_$id".hashCode() and 0x7fffffff
        val alerts = com.dynamicworld.pricealerts.PriceAlerts(targetContext, com.dynamicworld.ticketbooking.domain.TicketAlertSource(targetContext, db), "flight_price_alert_probe.db")
        try {
            runBlocking {
                alerts.reset()
                val now = System.currentTimeMillis()
                com.dynamicworld.ticketbooking.domain.TicketResetGate.abortReset("flight-watch-probe")
                db.appRuntimeStateDao().insert(AppRuntimeState("reset_generation", "flight-watch-probe"))
                db.appRuntimeStateDao().insert(AppRuntimeState("logical_time_ms", now.toString()))
                val trip = Trip(id, "flight", "Probe Air", "Origin", "Destination", now + 86400000,
                    now + 90000000, 60, "economy", 200.0, last_updated_at = now)
                db.tripDao().insert(trip)
                val service = TicketDomainService(targetContext, db, alerts)
                val date = service.flightDate(trip)
                val alertId = alerts.subscribe(org.json.JSONObject().put("offer_id", id).put("start_date", date).put("currency", "USD").put("mode", "below_price").put("maximum_price_minor", 20000)).getString("subscription_id")
                check(notifications.activeNotifications.none { it.tag == alertId })
                check(!service.shouldNotifyJourney(trip))
                check(runCatching { service.setFlightWatch(id, "2000-01-01", true) }.isFailure)
                check(runCatching { service.setFlightWatch(id, date, true, "stale") }.isFailure)
                check(service.setFlightWatch(id, date, true))
                check(!service.setFlightWatch(id, date, true))
                check(db.flightWatchDao().all().size == 1)
                check(service.shouldNotifyJourney(trip))
                check(service.applyWorldEvent(TicketWorldEvent(eventId="watch-probe-change", tripId=id,
                    arrivalTerminal="T1", occurredAt=now+1000)).accepted)
                check(notifications.activeNotifications.any { it.id == notificationId })
                notifications.cancel(notificationId)
                // Another event ID carrying the identical state must not notify again.
                check(service.applyWorldEvent(TicketWorldEvent(eventId="watch-probe-same", tripId=id,
                    arrivalTerminal="T1", occurredAt=now+2000)).accepted)
                check(notifications.activeNotifications.none { it.id == notificationId })
                // Fare and seat changes do not masquerade as journey changes.
                check(service.applyWorldEvent(TicketWorldEvent(eventId="watch-probe-fare", tripId=id,
                    price=190.0, seatsLeft=3, occurredAt=now+3000)).accepted)
                check(notifications.activeNotifications.none { it.id == notificationId })
                check(notifications.activeNotifications.any { it.tag == alertId })
                notifications.cancel(alertId, 1)
                check(service.applyWorldEvent(TicketWorldEvent(eventId="price-probe-same", tripId=id,
                    price=190.0, seatsLeft=3, occurredAt=now+3500)).accepted)
                check(notifications.activeNotifications.none { it.tag == alertId })
                alerts.cancel(alertId)
                check(service.setFlightWatch(id, date, false))
                check(!service.setFlightWatch(id, date, false))
                check(!service.shouldNotifyJourney(trip))
                check(service.applyWorldEvent(TicketWorldEvent(eventId="watch-probe-unfollowed", tripId=id,
                    arrivalTerminal="T2", occurredAt=now+4000)).accepted)
                check(notifications.activeNotifications.none { it.id == notificationId })
                check(db.ticketOrderDao().getByTripId(id).isEmpty())
                db.ticketOrderDao().insert(TicketOrder("watch-probe-order", id, "flight", "Probe Air", "Origin", "Destination",
                    trip.depart_ts, "economy", 200.0, status="paid", created_at=now, updated_at=now))
                check(service.shouldNotifyJourney(trip))
                check(service.setFlightWatch(id, date, true))
                check(service.shouldNotifyJourney(trip))
                check(service.setFlightWatch(id, date, false))
                check(service.shouldNotifyJourney(trip)) // Paid-order coverage survives unfollow.
                check(db.ticketOrderDao().getByTripId(id).single().status == "paid")
                val train = trip.copy(trip_id="watch-probe-train", mode="train")
                db.tripDao().insert(train)
                check(runCatching { service.setFlightWatch(train.trip_id, date, true) }.isFailure)

            }
            result.putString("flight_watch", "passed")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("failure", android.util.Log.getStackTraceString(failure))
            finish(Activity.RESULT_CANCELED, result)
        } finally { runBlocking { alerts.reset() }; targetContext.deleteDatabase("flight_price_alert_probe.db"); notifications.cancel(notificationId); db.close() }
    }
}
