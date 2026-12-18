package com.phoneuse.mdidi.domain

import android.content.Context
import com.phoneuse.mdidi.data.AppDatabase
import com.phoneuse.mdidi.data.RideBooking
import com.phoneuse.mdidi.data.RidePoint
import com.phoneuse.mdidi.data.RideProductQuote
import com.phoneuse.mdidi.data.RideQuotePolicy
import com.phoneuse.mdidi.data.RideRouteQuote
import com.phoneuse.mdidi.data.RideStatePolicy
import com.phoneuse.mdidi.data.SeedLoader
import com.phoneuse.mdidi.data.WorldBus
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class PreparedRideQuote(
    val traceId: String,
    val fromName: String,
    val fromAddress: String,
    val from: RidePoint,
    val toName: String,
    val toAddress: String,
    val to: RidePoint,
    val route: RideRouteQuote,
    val products: List<RideProductQuote>,
)

/** Product-domain implementation of the source-compatible DiDi Skill contract. */
class RideSkillDomainService(
    context: Context,
    private val database: AppDatabase = AppDatabase(context.applicationContext),
    private val vehicleTypes: () -> List<com.phoneuse.mdidi.data.VehicleType> = { SeedLoader.getVehicleTypes(context.applicationContext) },
    private val locations: () -> List<com.phoneuse.mdidi.data.Location> = { SeedLoader.getLocations(context.applicationContext) },
) {

    fun estimate(
        fromName: String,
        from: RidePoint,
        toName: String,
        to: RidePoint,
    ): JSONObject {
        val quote = prepareQuote(
            fromName = fromName,
            fromAddress = "${from.longitude},${from.latitude}",
            from = from,
            toName = toName,
            toAddress = "${to.longitude},${to.latitude}",
            to = to,
        )
        persistQuote(quote)
        return response(
            content = buildString {
                append("从")
                append(fromName)
                append("到")
                append(toName)
                append("，约")
                append(quote.route.distanceKm)
                append("公里/")
                append(quote.route.durationMinutes)
                append("分钟。可用车型：")
                append(quote.products.joinToString("；") { "${it.productName} ¥${it.priceText}" })
            },
            structured = JSONObject()
                .put("traceId", quote.traceId)
                .put("items", productsJson(quote.products)),
        )
    }

    /** Build the one canonical quote consumed by both product UI and AppFunctions. */
    fun prepareQuote(
        fromName: String,
        fromAddress: String,
        from: RidePoint,
        toName: String,
        toAddress: String,
        to: RidePoint,
    ): PreparedRideQuote {
        require(fromName.isNotBlank() && fromAddress.isNotBlank()) { "pickup is incomplete" }
        require(toName.isNotBlank() && toAddress.isNotBlank()) { "destination is incomplete" }
        val route = RideQuotePolicy.route(fromName, toName, from, to)
        return PreparedRideQuote(
            traceId = RideQuotePolicy.traceId(fromName, from, toName, to),
            fromName = fromName,
            fromAddress = fromAddress,
            from = from,
            toName = toName,
            toAddress = toAddress,
            to = to,
            route = route,
            products = RideQuotePolicy.products(vehicleTypes(), route),
        )
    }

    fun createOrder(traceId: String, productCategories: String, callerPhone: String,
        booking: RideBooking = RideBooking(), requestId: String = ""): JSONObject {
        val estimate = database.getRideEstimate(traceId)
            ?: throw IllegalArgumentException("estimate_trace_id not found")
        if (booking.kind == "airport_pickup") require(booking.airportTerminal == estimate.fromName) {
            "airport pickup terminal must be the quoted origin"
        }
        if (booking.kind == "airport_dropoff") require(booking.airportTerminal == estimate.toName) {
            "airport dropoff terminal must be the quoted destination"
        }
        if (booking.kind.startsWith("airport_")) {
            val airport = locations().find {
                it.category == "airport" && it.name == booking.airportTerminal
            } ?: throw IllegalArgumentException("airport_terminal is not a supported airport")
            val latitude = if (booking.kind == "airport_pickup") estimate.fromLat else estimate.toLat
            val longitude = if (booking.kind == "airport_pickup") estimate.fromLng else estimate.toLng
            require(airport.latitude?.let { kotlin.math.abs(it - latitude) < 0.00001 } == true &&
                airport.longitude?.let { kotlin.math.abs(it - longitude) < 0.00001 } == true) {
                "quoted airport coordinates do not match airport_terminal"
            }
        }
        val available = JSONArray(estimate.offersJson)
        val requested = productCategories.split(',').map(String::trim).filter(String::isNotEmpty)
        require(requested.isNotEmpty()) { "product_category is required" }
        val selected = requested.map { category ->
            (0 until available.length())
                .map(available::getJSONObject)
                .firstOrNull { it.getString("productCategory") == category }
                ?: throw IllegalArgumentException("unknown product_category: $category")
        }
        val committedProduct = selected.minWithOrNull(
            compareBy<JSONObject> { it.getDouble("price") }
                .thenBy { it.getString("productCategory") },
        ) ?: throw IllegalArgumentException("product_category is required")
        val vehicleName = committedProduct.getString("productName")
        val committedPrice = committedProduct.getDouble("price")
        val orderId = database.callRide(
            serviceType = booking.label(),
            vehicleType = vehicleName,
            fromName = estimate.fromName,
            fromAddress = estimate.fromAddress,
            toName = estimate.toName,
            toAddress = estimate.toAddress,
            price = committedPrice,
            traceId = traceId,
            distanceKm = estimate.distanceKm,
            durationMinutes = estimate.durationMinutes,
            booking = booking,
            requestId = requestId,
            requestSignature = JSONObject().put("traceId", traceId)
                .put("productCategories", requested.distinct().sorted().joinToString(","))
                .put("vehicleType", vehicleName).put("price", committedPrice)
                .put("callerPhone", callerPhone).put("serviceKind", booking.kind)
                .put("scheduledAt", booking.scheduledAt ?: JSONObject.NULL).put("timeZone", booking.timeZone)
                .put("airportTerminal", booking.airportTerminal).put("fromName", estimate.fromName)
                .put("fromAddress", estimate.fromAddress).put("toName", estimate.toName)
                .put("toAddress", estimate.toAddress).toString(),
        )
        WorldBus.bump()
        return response(
            content = "订单已创建：订单号$orderId，车型$vehicleName，预估¥$committedPrice",
            structured = JSONObject()
                .put("orderId", orderId.toString())
                .put("status", "created"),
        )
    }

    fun createOrderFromPreparedQuote(
        quote: PreparedRideQuote,
        productCategories: String,
        callerPhone: String = "",
        booking: RideBooking = RideBooking(),
        requestId: String = "",
    ): JSONObject {
        persistQuote(quote)
        return createOrder(quote.traceId, productCategories, callerPhone, booking, requestId)
    }

    fun createOrderFromVisibleLink(
        fromName: String,
        fromAddress: String,
        from: RidePoint,
        toName: String,
        toAddress: String,
        to: RidePoint,
        productCategory: String,
    ): JSONObject {
        val quote = prepareQuote(fromName, fromAddress, from, toName, toAddress, to)
        return createOrderFromPreparedQuote(
            quote = quote,
            productCategories = productCategory,
            callerPhone = "",
        )
    }

    fun queryOrder(orderId: String): JSONObject {
        val order = if (orderId.isBlank()) {
            database.getCurrentOpenRideOrder()
        } else {
            database.getRideOrder(parseOrderId(orderId))
        } ?: throw IllegalArgumentException("order_id not found")
        val statusCode = RideQuotePolicy.statusCode(order.status)
        val structured = JSONObject()
            .put("orderId", order.id.toString())
            .put("statusCode", statusCode)
            .put("statusText", RideStatePolicy.statusText(order.status, order.booking))
            .put("resourceVersion", order.resourceVersion)
            .put("serviceKind", order.booking.kind)
            .put("hasSchedule", order.booking.scheduledAt != null)
            .put("scheduledAt", order.booking.scheduledAt ?: JSONObject.NULL)
            .put("timeZone", order.booking.timeZone)
            .put("airportTerminal", order.booking.airportTerminal)
            .put("fromName", order.fromName).put("fromAddress", order.fromAddress)
            .put("toName", order.toName).put("toAddress", order.toAddress)
        if (!order.driverName.isNullOrBlank() || !order.carNumber.isNullOrBlank()) {
            structured.put("driver", JSONObject()
                .put("name", order.driverName ?: "")
                .put("phone", "")
                .put("carModel", order.vehicleType)
                .put("carPlate", order.carNumber ?: ""))
        }
        if (order.distanceKm > 0.0 || order.etaMinutes != null) {
            structured.put("map", JSONObject()
                .put("distanceKm", order.distanceKm)
                .put("etaAvailable", RideStatePolicy.liveEtaMinutes(order.status, order.etaMinutes) != null)
                .put("eta", RideStatePolicy.liveEtaMinutes(order.status, order.etaMinutes) ?: JSONObject.NULL)
                .put("phase", RideStatePolicy.etaPhase(order.status) ?: JSONObject.NULL)
                .put("routeProgress", order.routeProgress))
        }
        return response(
            content = "订单${order.id}：${RideStatePolicy.statusText(order.status, order.booking)}，${order.booking.label()}，${order.booking.timeText()}，${order.fromName} → ${order.toName}" +
                (RideStatePolicy.liveEtaMinutes(order.status, order.etaMinutes)?.let { "，预计${it}分钟" } ?: ""),
            structured = structured,
        )
    }

    fun driverLocation(orderId: String): JSONObject {
        val order = database.getRideOrder(parseOrderId(orderId))
            ?: throw IllegalArgumentException("order_id not found")
        val available = order.driverLat != null && order.driverLng != null
        val liveEta = RideStatePolicy.liveEtaMinutes(order.status, order.etaMinutes)
        val structured = JSONObject()
            .put("orderId", order.id.toString())
            .put("available", available)
            .put("etaAvailable", liveEta != null)
            .put("eta", liveEta ?: JSONObject.NULL)
            .put("resourceVersion", order.resourceVersion)
        if (available) {
            structured.put("latitude", order.driverLat)
            structured.put("longitude", order.driverLng)
        }
        return response(
            content = if (available) {
                "司机位置：${order.driverLng},${order.driverLat}" +
                    (liveEta?.let { "，预计${it}分钟到达" } ?: "，当前没有可用的到达时间")
            } else {
                "订单${order.id}当前没有可用的司机位置"
            },
            structured = structured,
        )
    }

    fun cancelOrder(orderId: String, reason: String): JSONObject {
        val order = database.cancelRideOrder(parseOrderId(orderId), reason.ifBlank { "不需要了" })
        WorldBus.bump()
        return response(
            content = "订单${order.id}已取消",
            structured = JSONObject()
                .put("orderId", order.id.toString())
                .put("statusCode", 7)
                .put("statusText", RideStatePolicy.statusText(order.status, order.booking)),
        )
    }

    fun rideAppLink(
        fromLat: String,
        fromLng: String,
        toLat: String,
        toLng: String,
        productCategory: String,
    ): JSONObject {
        val query = linkedMapOf(
            "from_lat" to fromLat,
            "from_lng" to fromLng,
            "to_lat" to toLat,
            "to_lng" to toLng,
        ).apply {
            if (productCategory.isNotBlank()) put("product_category", productCategory)
        }.entries.joinToString("&") { (key, value) ->
            "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8.name())}"
        }
        val link = "mdidi://ride?$query"
        return response(
            content = "打开滴滴出行：$link",
            structured = JSONObject().put("appLink", link),
        )
    }

    private fun productsJson(products: List<RideProductQuote>): JSONArray = JSONArray().apply {
        products.forEach { product ->
            put(JSONObject()
                .put("productName", product.productName)
                .put("productCategory", product.productCategory)
                .put("priceText", product.priceText))
        }
    }

    private fun persistQuote(quote: PreparedRideQuote) {
        database.saveRideEstimate(
            traceId = quote.traceId,
            fromName = quote.fromName,
            fromAddress = quote.fromAddress,
            from = quote.from,
            toName = quote.toName,
            toAddress = quote.toAddress,
            to = quote.to,
            route = quote.route,
            products = quote.products,
        )
    }

    private fun response(content: String, structured: JSONObject): JSONObject = JSONObject()
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", content)))
        .put("structuredContent", structured)

    private fun parseOrderId(value: String): Int = value.trim().toIntOrNull()
        ?.takeIf { it > 0 }
        ?: throw IllegalArgumentException("order_id is invalid")
}
