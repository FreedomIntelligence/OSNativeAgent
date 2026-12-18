package com.phoneuse.mdidi.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import com.phoneuse.mdidi.data.RidePoint
import com.phoneuse.mdidi.domain.RideSkillDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** API 37 AppFunctions provider for didi-ride-skill@eaaaf96 source-compatible schemas. */
class RideAppFunctionService : AppFunctionService() {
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
                val value = when (request.functionIdentifier) {
                    TAXI_ESTIMATE -> estimate(request.parameters)
                    TAXI_CREATE_ORDER -> domain().createOrder(
                        traceId = request.parameters.requiredString("estimate_trace_id", 200),
                        productCategories = request.parameters.requiredString("product_category", 500),
                        callerPhone = request.parameters.optionalString("caller_car_phone", 100),
                        booking = booking(request.parameters),
                        requestId = request.parameters.optionalString("request_id", 200),
                    )
                    TAXI_QUERY_ORDER -> domain().queryOrder(request.parameters.optionalString("order_id", 100))
                    TAXI_GET_DRIVER_LOCATION -> domain().driverLocation(request.parameters.requiredString("order_id", 100))
                    TAXI_CANCEL_ORDER -> domain().cancelOrder(
                        orderId = request.parameters.requiredString("order_id", 100),
                        reason = request.parameters.optionalString("reason", 500),
                    )
                    TAXI_GENERATE_RIDE_APP_LINK -> rideAppLink(request.parameters)
                    else -> throw FunctionError(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "unknown function")
                }
                if (cancellationSignal.isCanceled) {
                    throw FunctionError(AppFunctionException.ERROR_CANCELLED, "cancelled before response")
                }
                callback.onResult(ExecuteAppFunctionResponse(RideAppFunctionCodec.encode(value, "didi.ride.response.v1")))
            } catch (failure: FunctionError) {
                callback.onError(error(failure.code, failure.message.orEmpty()))
            } catch (failure: IllegalArgumentException) {
                callback.onError(error(AppFunctionException.ERROR_INVALID_ARGUMENT, failure.message.orEmpty()))
            } catch (failure: Exception) {
                callback.onError(error(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, failure.message ?: "ride function failed"))
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun booking(parameters: GenericDocument): com.phoneuse.mdidi.data.RideBooking {
        val zone = parameters.optionalString("time_zone", 100).ifBlank { java.util.TimeZone.getDefault().id }
        return com.phoneuse.mdidi.data.RideBooking(
            kind = parameters.optionalString("service_kind", 40).ifBlank { "immediate" },
            scheduledAt = com.phoneuse.mdidi.data.RideBookingPolicy.parseScheduledAt(parameters.optionalString("scheduled_at", 100), zone),
            timeZone = zone,
            airportTerminal = parameters.optionalString("airport_terminal", 200),
        )
    }

    private fun estimate(parameters: GenericDocument): JSONObject {
        val fromLat = parameters.requiredString("from_lat", 100)
        val fromLng = parameters.requiredString("from_lng", 100)
        val toLat = parameters.requiredString("to_lat", 100)
        val toLng = parameters.requiredString("to_lng", 100)
        return domain().estimate(
            fromName = parameters.requiredString("from_name", 300),
            from = point(fromLat, fromLng, "from"),
            toName = parameters.requiredString("to_name", 300),
            to = point(toLat, toLng, "to"),
        )
    }

    private fun rideAppLink(parameters: GenericDocument): JSONObject {
        val fromLat = parameters.requiredString("from_lat", 100)
        val fromLng = parameters.requiredString("from_lng", 100)
        val toLat = parameters.requiredString("to_lat", 100)
        val toLng = parameters.requiredString("to_lng", 100)
        point(fromLat, fromLng, "from")
        point(toLat, toLng, "to")
        return domain().rideAppLink(
            fromLat = fromLat,
            fromLng = fromLng,
            toLat = toLat,
            toLng = toLng,
            productCategory = parameters.optionalString("product_category", 500),
        )
    }

    private fun point(latitude: String, longitude: String, prefix: String): RidePoint {
        val lat = latitude.toDoubleOrNull() ?: throw IllegalArgumentException("${prefix}_lat is invalid")
        val lng = longitude.toDoubleOrNull() ?: throw IllegalArgumentException("${prefix}_lng is invalid")
        return RidePoint(lat, lng)
    }

    private fun domain() = RideSkillDomainService(applicationContext)

    private fun GenericDocument.requiredString(name: String, maximum: Int): String =
        RideAppFunctionCodec.scalarString(this, name, maximum, required = true)

    private fun GenericDocument.optionalString(name: String, maximum: Int): String =
        RideAppFunctionCodec.scalarString(this, name, maximum, required = false)

    private fun error(code: Int, message: String) = AppFunctionException(code, message.take(1_000))
    private class FunctionError(val code: Int, message: String) : Exception(message)

    private companion object {
        const val TAXI_CANCEL_ORDER = "taxi_cancel_order"
        const val TAXI_CREATE_ORDER = "taxi_create_order"
        const val TAXI_ESTIMATE = "taxi_estimate"
        const val TAXI_GENERATE_RIDE_APP_LINK = "taxi_generate_ride_app_link"
        const val TAXI_GET_DRIVER_LOCATION = "taxi_get_driver_location"
        const val TAXI_QUERY_ORDER = "taxi_query_order"
    }
}
