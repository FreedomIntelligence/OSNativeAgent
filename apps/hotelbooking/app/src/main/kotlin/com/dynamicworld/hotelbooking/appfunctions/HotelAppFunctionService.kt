package com.dynamicworld.hotelbooking.appfunctions

import com.dynamicworld.hotelbooking.domain.matchesKeywordSearch

import android.app.appfunctions.*
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import com.dynamicworld.hotelbooking.database.AppDatabase
import com.dynamicworld.hotelbooking.domain.HotelAlertService
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

/** Public hotel catalogue and alert preferences, shared with the Stay UI. */
class HotelAppFunctionService : AppFunctionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onExecuteFunction(request: ExecuteAppFunctionRequest, callingPackage: String,
        callingPackageSigningInfo: SigningInfo, cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>) {
        scope.launch {
            try {
                if (request.functionIdentifier in com.dynamicworld.pricealerts.PriceAlerts.functions) {
                    val result = com.dynamicworld.hotelbooking.domain.hotelPriceAlerts(applicationContext).execute(request.functionIdentifier, request.parameters)
                    callback.onResult(ExecuteAppFunctionResponse(GenericDocument.Builder<GenericDocument.Builder<*>>("price.alerts", "result", "price.alerts.v1").setPropertyString("result_json", result.toString()).build()))
                    return@launch
                }
                if (cancellationSignal.isCanceled) {
                    callback.onError(AppFunctionException(AppFunctionException.ERROR_CANCELLED, "Cancelled before dispatch"))
                    return@launch
                }
                val endpoint = request.functionIdentifier
                require(endpoint in setOf("searchHotels", "subscribeHotel", "unsubscribeHotel", "listHotelWatches")) { "Unknown function" }
                val database = AppDatabase.getDatabase(applicationContext)
                if (endpoint == "subscribeHotel" || endpoint == "unsubscribeHotel") {
                    require("hotel_id" in request.parameters.propertyNames) { "hotel_id is required" }
                    val id = request.parameters.getPropertyLong("hotel_id")
                    require(id > 0) { "hotel_id must be positive" }
                    HotelAlertService(applicationContext, database).setEnabled(id, endpoint == "subscribeHotel", "appfunction")
                }
                val watches = database.hotelAlertSubscriptionDao().getAll().filter { it.enabled }.map { it.hotel_id }.toSet()
                val query = request.parameters.getPropertyString("query").orEmpty().trim()
                require(query.length <= 300) { "query is too long" }
                val hotels = database.hotelDao().getAll().filter {
                    if (endpoint == "searchHotels") it.matchesKeywordSearch(query)
                    else it.hotel_id in watches
                }
                val items = JSONArray()
                hotels.forEach { hotel -> items.put(JSONObject()
                    .put("hotel_id", hotel.hotel_id).put("name", hotel.name).put("location", hotel.location)
                    .put("price_per_night", hotel.price_per_night).put("available_rooms", hotel.available_rooms)
                    .put("is_available", hotel.is_available).put("subscribed", hotel.hotel_id in watches)
                    .put("scope", "property")) }
                val value = JSONObject().put("count", items.length()).put("items", items)
                callback.onResult(ExecuteAppFunctionResponse(document(value, "hotel.watches.v1")))
            } catch (e: IllegalArgumentException) {
                callback.onError(AppFunctionException(AppFunctionException.ERROR_INVALID_ARGUMENT, e.message.orEmpty()))
            } catch (e: Exception) {
                callback.onError(AppFunctionException(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, e.message.orEmpty()))
            }
        }
    }
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun document(value: JSONObject, schema: String, id: String = "result", depth: Int = 0): GenericDocument {
        require(depth <= 6) { "result nesting is too deep" }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>("hotel", id.take(200), schema.take(200))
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

}
