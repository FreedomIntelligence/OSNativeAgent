package com.dynamicworld.ticketbooking.receiver

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.database.entities.TicketOrder
import com.dynamicworld.ticketbooking.database.entities.Trip
import com.dynamicworld.ticketbooking.domain.TicketDomainService
import com.dynamicworld.ticketbooking.domain.TicketSearchSpec
import com.dynamicworld.ticketbooking.departDateRange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

data class TaskSeed(
    @SerializedName("taskId") val taskId: String = "",
    @SerializedName("episodeId") val episodeId: String = "",
    @SerializedName("scenarioTimeMs") val scenarioTimeMs: Long = 0L,
    @SerializedName("initialState") val initialState: InitialState = InitialState(),
)

data class InitialState(
    @SerializedName("trips") val trips: List<TripData>? = null,
    @SerializedName("orders") val orders: List<OrderData>? = null,
)

data class TripData(
    @SerializedName("trip_id") val tripId: String,
    @SerializedName("mode") val mode: String,
    @SerializedName("carrier") val carrier: String,
    @SerializedName("origin") val origin: String,
    @SerializedName("destination") val destination: String,
    @SerializedName("depart_ts") val departTs: Long? = null,
    @SerializedName("arrive_ts") val arriveTs: Long? = null,
    @SerializedName("duration_min") val durationMin: Int? = null,
    @SerializedName("cabin_class") val cabinClass: String? = null,
    @SerializedName("price") val price: Double,
    @SerializedName("stops") val stops: Int? = null,
    @SerializedName("seats_left") val seatsLeft: Int? = null,
    @SerializedName("status") val status: String? = null,
    @SerializedName("delay_min") val delayMinutes: Int? = null,
    @SerializedName("terminal") val terminal: String? = null,
    @SerializedName("arrival_terminal") val arrivalTerminal: String? = null,
    @SerializedName("status_reason") val statusReason: String? = null,
    @SerializedName("last_updated_at") val lastUpdatedAt: Long? = null,
)

data class OrderData(
    @SerializedName("order_id") val orderId: String? = null,
    @SerializedName("trip_id") val tripId: String,
    @SerializedName("mode") val mode: String? = null,
    @SerializedName("carrier") val carrier: String? = null,
    @SerializedName("origin") val origin: String? = null,
    @SerializedName("destination") val destination: String? = null,
    @SerializedName("depart_ts") val departTs: Long? = null,
    @SerializedName("cabin_class") val cabinClass: String? = null,
    @SerializedName("price") val price: Double? = null,
    @SerializedName("passenger") val passenger: String? = null,
    @SerializedName("seat_preference") val seatPreference: String? = null,
    @SerializedName("status") val status: String? = null,
    @SerializedName("journey_status") val journeyStatus: String? = null,
    @SerializedName("created_at") val createdAt: Long? = null,
    @SerializedName("updated_at") val updatedAt: Long? = null,
)

data class SearchArgs(
    @SerializedName("mode") val mode: String? = null,
    @SerializedName("origin") val origin: String? = null,
    @SerializedName("destination") val destination: String? = null,
    @SerializedName("sort") val sort: String? = null,
    @SerializedName("max_price") val maxPrice: Double? = null,
    @SerializedName("cabin_class") val cabinClass: String? = null,
    @SerializedName("direct_only") val directOnly: Boolean? = null,
    @SerializedName("year") val year: Int? = null,
    @SerializedName("month") val month: Int? = null,
    @SerializedName("day") val day: Int? = null,
)

data class BookArgs(
    @SerializedName("trip_id") val tripId: String? = null,
    @SerializedName("passenger") val passenger: String? = null,
    @SerializedName("seat_preference") val seatPreference: String? = null,
    @SerializedName("document_type") val documentType: String? = null,
    @SerializedName("document_number") val documentNumber: String? = null,
    @SerializedName("contact_email") val contactEmail: String? = null,
)

data class MarkPaidArgs(
    @SerializedName("order_id") val orderId: String? = null,
    @SerializedName("checkout_id") val checkoutId: String? = null,
)

data class CancelArgs(@SerializedName("order_id") val orderId: String? = null)
data class RebookArgs(
    @SerializedName("order_id") val orderId: String? = null,
    @SerializedName("case_id") val caseId: String? = null,
    @SerializedName("replacement_trip_id") val replacementTripId: String? = null,
)

/**
 * Compatibility/evaluator transport invoked directly by the host over ADB.
 * It is not an Agent tool surface. Every mutation delegates to the same
 * [TicketDomainService] used by Compose and dynamic world callbacks.
 */
class CommandReceiver : BroadcastReceiver() {
    private val gson = Gson()

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_RESET -> launchAsync("RESET") { handleReset(context, intent) }
            ACTION_FUNCTION -> launchAsync("APP_FUNCTION") { handleFunction(context, intent) }
            ACTION_QUERY -> Unit
        }
    }

    private fun launchAsync(label: String, block: suspend () -> Unit) {
        val pending = goAsync()
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.e(TAG, "$label failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private suspend fun handleReset(context: Context, intent: Intent) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancelAll()
        val encoded = intent.getStringExtra("task_seed_b64")
            ?: throw IllegalArgumentException("missing task_seed_b64")
        val seed = gson.fromJson(
            String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8),
            TaskSeed::class.java,
        )
        val now = seed.scenarioTimeMs.takeIf { it > 0L }
            ?: throw IllegalArgumentException("missing scenarioTimeMs")
        val trips = seed.initialState.trips.orEmpty().map { data ->
            val depart = data.departTs ?: now
            val duration = data.durationMin
                ?: (((data.arriveTs ?: depart) - depart) / 60_000L).toInt().coerceAtLeast(0)
            Trip(
                trip_id = data.tripId,
                mode = data.mode,
                carrier = data.carrier,
                origin = data.origin,
                destination = data.destination,
                depart_ts = depart,
                arrive_ts = data.arriveTs ?: depart + duration * 60_000L,
                duration_min = duration,
                cabin_class = data.cabinClass ?: "economy",
                price = data.price,
                stops = data.stops ?: 0,
                seats_left = data.seatsLeft ?: 9,
                service_status = data.status ?: "scheduled",
                delay_min = data.delayMinutes ?: 0,
                terminal = data.terminal ?: "",
                arrival_terminal = data.arrivalTerminal ?: "",
                fare_brand = if ((data.cabinClass ?: "economy") == "business") "Flex" else "Standard",
                baggage_policy = if (data.mode == "flight") "Personal item and cabin bag included" else "Two carry-on items included",
                change_policy = "Changes permitted before departure; fare difference may apply",
                refund_policy = "Refundable before departure according to carrier rules",
                status_reason = data.statusReason ?: "",
                last_updated_at = data.lastUpdatedAt ?: now,
            )
        }
        val tripById = trips.associateBy { it.trip_id }
        val orders = seed.initialState.orders.orEmpty().mapIndexed { index, data ->
            val trip = tripById[data.tripId]
            val id = data.orderId ?: "ticket_order_seed_${index + 1}"
            TicketOrder(
                order_id = id,
                trip_id = data.tripId,
                mode = data.mode ?: trip?.mode.orEmpty(),
                carrier = data.carrier ?: trip?.carrier.orEmpty(),
                origin = data.origin ?: trip?.origin.orEmpty(),
                destination = data.destination ?: trip?.destination.orEmpty(),
                depart_ts = data.departTs ?: trip?.depart_ts ?: 0L,
                cabin_class = data.cabinClass ?: trip?.cabin_class ?: "economy",
                price = data.price ?: trip?.price ?: 0.0,
                unit_price = data.price ?: trip?.price ?: 0.0,
                traveler_count = 1,
                passenger = data.passenger.orEmpty(),
                seat_preference = data.seatPreference ?: "no_preference",
                document_type = "not_provided",
                fare_policy_acknowledged = true,
                quote_resource_version = trip?.resource_version ?: 0,
                fare_brand_snapshot = trip?.fare_brand ?: "Standard",
                baggage_policy_snapshot = trip?.baggage_policy.orEmpty(),
                change_policy_snapshot = trip?.change_policy.orEmpty(),
                refund_policy_snapshot = trip?.refund_policy.orEmpty(),
                status = data.status ?: "paid",
                order_handle = "ticket_$id",
                journey_status = data.journeyStatus ?: trip?.let {
                    com.dynamicworld.ticketbooking.domain.TicketWorldPolicy.journeyStatus(it.service_status)
                } ?: "upcoming",
                created_at = data.createdAt ?: now,
                updated_at = data.updatedAt ?: data.createdAt ?: now,
            )
        }
        TicketDomainService(context.applicationContext, TicketDatabase.getDatabase(context)).reset(
            seed.taskId,
            seed.episodeId,
            trips,
            orders,
            now,
        )
        Log.i(TAG, "Reset ${trips.size} trips and ${orders.size} orders for ${seed.taskId}")
    }

    private suspend fun handleFunction(context: Context, intent: Intent) {
        val name = intent.getStringExtra("function_name") ?: return
        val argsJson = intent.getStringExtra("args_b64")?.let {
            String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
        } ?: intent.getStringExtra("args")
            ?: intent.getStringExtra("params")?.let {
                String(Base64.decode(it, Base64.DEFAULT), Charsets.UTF_8)
            }
            ?: "{}"
        val service = TicketDomainService(
            context.applicationContext,
            TicketDatabase.getDatabase(context),
        )
        val result = when (name) {
            "SEARCH_TICKETS" -> {
                val args = gson.fromJson(argsJson, SearchArgs::class.java)
                val range = departDateRange(args.year, args.month, args.day)
                service.recordSearch(
                    TicketSearchSpec(
                        mode = args.mode.orEmpty(),
                        origin = args.origin.orEmpty(),
                        destination = args.destination.orEmpty(),
                        sort = args.sort ?: "price",
                        maxPrice = args.maxPrice ?: 0.0,
                        cabinClass = args.cabinClass.orEmpty(),
                        directOnly = args.directOnly ?: false,
                        dateStartMs = range?.startMs ?: 0L,
                        dateEndMs = range?.endMs ?: 0L,
                    )
                )
                "recorded"
            }
            "ACCEPT_REBOOKING" -> {
                val args = gson.fromJson(argsJson, RebookArgs::class.java)
                service.acceptRebooking(args.orderId.orEmpty(), args.caseId.orEmpty(), args.replacementTripId.orEmpty(), "compat_function")
            }
            "DECLINE_REBOOKING" -> {
                val args = gson.fromJson(argsJson, RebookArgs::class.java)
                service.declineRebooking(args.orderId.orEmpty(), args.caseId.orEmpty(), "compat_function")
            }
            "BOOK_TICKET" -> gson.fromJson(argsJson, BookArgs::class.java).let { args ->
                service.book(
                    args.tripId.orEmpty(),
                    args.passenger.orEmpty(),
                    args.seatPreference ?: "no_preference",
                    "compat_broadcast",
                    documentType = args.documentType.orEmpty(),
                    documentNumber = args.documentNumber.orEmpty(),
                    contactEmail = args.contactEmail.orEmpty(),
                )
            }
            "MARK_PAID" -> gson.fromJson(argsJson, MarkPaidArgs::class.java).let { args ->
                service.markPaid(args.orderId.orEmpty(), args.checkoutId, "payment_sync")
            }
            "CANCEL_ORDER" -> gson.fromJson(argsJson, CancelArgs::class.java).let { args ->
                service.cancelOrder(args.orderId.orEmpty(), "compat_broadcast")
            }
            else -> "unknown_function"
        }
        Log.i(TAG, "$name -> ${if (result is com.dynamicworld.ticketbooking.domain.TicketMutationResult) "accepted=${result.accepted} error=${result.error}" else result}")
    }

    companion object {
        private const val TAG = "TicketCommandReceiver"
        private const val ACTION_RESET = "com.dynamicworld.ticketbooking.RESET"
        private const val ACTION_FUNCTION = "com.dynamicworld.ticketbooking.APP_FUNCTION"
        private const val ACTION_QUERY = "com.dynamicworld.ticketbooking.QUERY_STATE"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
