package com.dynamicworld.ticketbooking.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import com.dynamicworld.ticketbooking.database.TicketDatabase
import com.dynamicworld.ticketbooking.domain.VariflightLocalPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** API 37 provider whose function IDs and inputs match the supplied Variflight Skill. */
class VariflightAppFunctionService : AppFunctionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        if (cancellationSignal.isCanceled) {
            callback.onError(error(AppFunctionException.ERROR_CANCELLED, "cancelled before dispatch"))
            return
        }
        scope.launch {
            try {
                if (request.functionIdentifier in com.dynamicworld.pricealerts.PriceAlerts.functions) {
                    val result = com.dynamicworld.ticketbooking.domain.ticketPriceAlerts(applicationContext).execute(request.functionIdentifier, request.parameters)
                    callback.onResult(ExecuteAppFunctionResponse(GenericDocument.Builder<GenericDocument.Builder<*>>("price.alerts", "result", "price.alerts.v1").setPropertyString("result_json", result.toString()).build()))
                    return@launch
                }
                if (request.functionIdentifier in com.dynamicworld.ticketbooking.domain.TicketCommerceFunctions.functions) {
                    val value = com.dynamicworld.ticketbooking.domain.TicketCommerceFunctions(applicationContext, TicketDatabase.getDatabase(applicationContext)).execute(request.functionIdentifier, request.parameters)
                    callback.onResult(ExecuteAppFunctionResponse(GenericDocument.Builder<GenericDocument.Builder<*>>("ticket.commerce", "result", "ticket.commerce.v1").setPropertyString("result_json", value.toString()).build()))
                    return@launch
                }
                require(request.functionIdentifier in endpointParameters) { "unknown function" }
                val database = TicketDatabase.getDatabase(applicationContext)
                val args = endpointParameters.getValue(request.functionIdentifier).associateWith { name ->
                    request.parameters.optionalString(name, 300)
                }
                val logicalNowMs = com.dynamicworld.systemstate.AppClock.now(database.appRuntimeStateDao().get("logical_time_ms")?.value?.toLongOrNull())
                val value = if (request.functionIdentifier in watchEndpoints) executeWatch(database, request.functionIdentifier, args) else VariflightLocalPolicy.execute(
                    endpoint = request.functionIdentifier,
                    args = args,
                    trips = database.tripDao().getAll(),
                    logicalNowMs = logicalNowMs,
                )
                if (cancellationSignal.isCanceled) {
                    callback.onError(error(AppFunctionException.ERROR_CANCELLED, "cancelled before response"))
                } else {
                    callback.onResult(
                        ExecuteAppFunctionResponse(document(value, "variflight.local_response_v1")),
                    )
                }
            } catch (failure: IllegalArgumentException) {
                callback.onError(error(AppFunctionException.ERROR_INVALID_ARGUMENT, failure.message.orEmpty()))
            } catch (failure: Exception) {
                callback.onError(
                    error(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, failure.message ?: "travel query failed"),
                )
            }
        }
    }

    private suspend fun executeWatch(database: TicketDatabase, endpoint: String, args: Map<String, String>): JSONObject {
        val service = com.dynamicworld.ticketbooking.domain.TicketDomainService(applicationContext, database)
        val changed = if (endpoint == "listFlightWatches") false else service.setFlightWatch(
            args.getValue("trip_id"), args.getValue("date"), endpoint == "subscribeFlight"
        )
        val items = JSONArray()
        database.flightWatchDao().all().forEach { watch ->
            val trip = database.tripDao().getById(watch.trip_id)
            items.put(JSONObject().put("trip_id", watch.trip_id).put("date", watch.flight_date)
                .put("current_date", trip?.let(service::flightDate) ?: watch.flight_date)
                .put("available", trip != null).put("origin", trip?.origin.orEmpty())
                .put("destination", trip?.destination.orEmpty()).put("status", trip?.service_status.orEmpty())
                .put("arrival_terminal", trip?.arrival_terminal.orEmpty())
                .put("depart_ts", trip?.let { com.dynamicworld.ticketbooking.domain.TicketWorldPolicy.effectiveDepartAt(it.depart_ts, it.delay_min) } ?: 0L)
                .put("arrive_ts", trip?.let { com.dynamicworld.ticketbooking.domain.TicketWorldPolicy.effectiveArriveAt(it.arrive_ts, it.delay_min) } ?: 0L))
        }
        return JSONObject().put("code", 200).put("message", "Success").put("data",
            JSONObject().put("schema", "flight_watch_v1").put("endpoint", endpoint)
                .put("changed", changed).put("count", items.length()).put("items", items))
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun document(value: JSONObject, schema: String, id: String = "result", depth: Int = 0): GenericDocument {
        require(depth <= 6) { "result nesting is too deep" }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>("variflight", id.take(200), schema.take(200))
        value.keys().forEach { name ->
            when (val item = value.get(name)) {
                JSONObject.NULL -> Unit
                is String -> builder.setPropertyString(name, item.take(16_000))
                is Boolean -> builder.setPropertyBoolean(name, item)
                is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, (item as Number).toLong())
                is Number -> builder.setPropertyDouble(name, item.toDouble())
                is JSONObject -> builder.setPropertyDocument(name, document(item, "$schema.$name", "$id-$name", depth + 1))
                is JSONArray -> setArray(builder, name, item, schema, id, depth)
                else -> throw IllegalArgumentException("unsupported result property $name")
            }
        }
        return builder.build()
    }

    private fun setArray(
        builder: GenericDocument.Builder<*>,
        name: String,
        values: JSONArray,
        schema: String,
        id: String,
        depth: Int,
    ) {
        if (values.length() == 0) return
        when (values.get(0)) {
            is String -> builder.setPropertyString(name, *Array(values.length()) { values.getString(it).take(16_000) })
            is Boolean -> builder.setPropertyBoolean(name, *BooleanArray(values.length()) { values.getBoolean(it) })
            is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, *LongArray(values.length()) { values.getLong(it) })
            is Number -> builder.setPropertyDouble(name, *DoubleArray(values.length()) { values.getDouble(it) })
            is JSONObject -> builder.setPropertyDocument(
                name,
                *Array(values.length()) { document(values.getJSONObject(it), "$schema.$name", "$id-$name-$it", depth + 1) },
            )
            else -> throw IllegalArgumentException("unsupported result array $name")
        }
    }

    private fun GenericDocument.optionalString(name: String, maximum: Int): String =
        if (name !in propertyNames) "" else getPropertyString(name).orEmpty().trim().also {
            require(it.length <= maximum) { "$name is too long" }
        }

    private fun error(code: Int, message: String) = AppFunctionException(code, message.take(1_000))

    private companion object {
        val watchEndpoints = setOf("subscribeFlight", "unsubscribeFlight", "listFlightWatches")
        val endpointParameters = mapOf(
            "subscribeFlight" to listOf("trip_id", "date"),
            "unsubscribeFlight" to listOf("trip_id", "date"),
            "listFlightWatches" to emptyList(),
            "flights" to listOf("dep", "arr", "date", "depcity", "arrcity"),
            "flight" to listOf("fnum", "date", "dep", "arr"),
            "transfer" to listOf("depcity", "arrcity", "depdate"),
            "happiness" to listOf("fnum", "date", "dep", "arr"),
            "realtimeLocation" to listOf("anum"),
            "futureAirportWeather" to listOf("code", "type"),
            "searchFlightItineraries" to listOf("depCityCode", "arrCityCode", "depDate"),
            "trainStanTicket" to listOf("cdep", "carr", "date"),
            "searchTrainStations" to listOf("query"),
            "getFlightPriceByCities" to listOf("dep_city", "arr_city", "dep_date"),
        )
    }
}
