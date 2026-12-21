package com.phoneuse.mgaode.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import com.phoneuse.mgaode.data.GeoPoint
import com.phoneuse.mgaode.data.MapQueryPolicy
import com.phoneuse.mgaode.data.RankedPlace
import com.phoneuse.mgaode.data.SeedLoader
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** API 37 read-only map capabilities backed by the same POI data and policy as the GUI. */
class MapAppFunctionService : AppFunctionService() {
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
                if (cancellationSignal.isCanceled) {
                    throw FunctionError(AppFunctionException.ERROR_CANCELLED, "cancelled before query")
                }
                val result = when (request.functionIdentifier) {
                    RESOLVE_PLACE -> resolvePlace(request.parameters)
                    SEARCH_NEARBY -> searchNearby(request.parameters)
                    ESTIMATE_ROUTE -> estimateRoute(request.parameters)
                    MAPS_DIRECTION_BICYCLING -> sourceRoute(request.parameters, "cycling")
                    MAPS_DIRECTION_DRIVING -> sourceRoute(request.parameters, "driving")
                    MAPS_DIRECTION_TRANSIT -> sourceRoute(request.parameters, "transit")
                    MAPS_DIRECTION_WALKING -> sourceRoute(request.parameters, "walking")
                    MAPS_PLACE_AROUND -> sourcePlaceAround(request.parameters)
                    MAPS_REGEOCODE -> sourceRegeocode(request.parameters)
                    MAPS_TEXTSEARCH -> sourceTextSearch(request.parameters)
                    else -> throw FunctionError(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "unknown function")
                }
                callback.onResult(ExecuteAppFunctionResponse(result))
            } catch (failure: FunctionError) {
                callback.onError(error(failure.code, failure.message.orEmpty()))
            } catch (failure: IllegalArgumentException) {
                callback.onError(error(AppFunctionException.ERROR_INVALID_ARGUMENT, failure.message.orEmpty()))
            } catch (failure: Exception) {
                callback.onError(error(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, failure.message ?: "map query failed"))
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun resolvePlace(parameters: GenericDocument): GenericDocument {
        val query = parameters.requiredString("query", 300)
        val limit = parameters.optionalLong("limit")?.toInt() ?: 10
        val origin = parameters.optionalPoint("latitude", "longitude")
        val places = MapQueryPolicy.resolvePlace(
            pois = SeedLoader.getPOIs(applicationContext),
            query = query,
            origin = origin,
            limit = limit,
        )
        return placeResult("osnative.maps.resolve_place_result.v1", query, places).build()
    }

    private fun searchNearby(parameters: GenericDocument): GenericDocument {
        val origin = GeoPoint(
            latitude = parameters.requiredDouble("latitude"),
            longitude = parameters.requiredDouble("longitude"),
        )
        val query = parameters.optionalString("query", 300)
        val category = parameters.optionalString("category", 120)
        val radiusMeters = parameters.optionalDouble("radius_m") ?: 10_000.0
        val limit = parameters.optionalLong("limit")?.toInt() ?: 20
        val places = MapQueryPolicy.nearby(
            pois = SeedLoader.getPOIs(applicationContext),
            origin = origin,
            query = query,
            category = category,
            radiusMeters = radiusMeters,
            limit = limit,
        )
        return placeResult("osnative.maps.search_nearby_result.v1", query, places)
            .setPropertyDouble("origin_latitude", origin.latitude)
            .setPropertyDouble("origin_longitude", origin.longitude)
            .setPropertyDouble("radius_m", radiusMeters)
            .build()
    }

    private fun estimateRoute(parameters: GenericDocument): GenericDocument {
        val from = GeoPoint(
            latitude = parameters.requiredDouble("origin_latitude"),
            longitude = parameters.requiredDouble("origin_longitude"),
        )
        val to = GeoPoint(
            latitude = parameters.requiredDouble("destination_latitude"),
            longitude = parameters.requiredDouble("destination_longitude"),
        )
        val seed = SeedLoader.load(applicationContext)
        val estimate = MapQueryPolicy.estimateRoute(
            from = from,
            to = to,
            requestedMode = parameters.optionalString("mode", 40),
            pois = seed.pois,
            routes = SeedLoader.getEffectiveRoutes(applicationContext),
        )
        return result("osnative.maps.route_estimate.v1")
            .setPropertyString("mode", estimate.mode)
            .setPropertyDouble("straight_line_m", estimate.straightLineMeters)
            .setPropertyDouble("estimated_distance_m", estimate.estimatedDistanceMeters)
            .setPropertyLong("estimated_duration_minutes", estimate.estimatedDurationMinutes.toLong())
            .setPropertyString("method", estimate.method)
            .setPropertyBoolean("live_traffic_included", false)
            .build()
    }

    /** DiDi Skill-compatible map route schema. Coordinates remain `lng,lat` strings at the boundary. */
    private fun sourceRoute(parameters: GenericDocument, mode: String): GenericDocument {
        val origin = parseLngLat(parameters.requiredString("origin", 100), "origin")
        val destination = parseLngLat(parameters.requiredString("destination", 100), "destination")
        if (mode == "transit") {
            parameters.requiredString("city", 80)
        }
        val needGeometry = if (mode == "transit") false else parameters.optionalBoolean("need_geo") ?: true
        val seed = SeedLoader.load(applicationContext)
        val estimate = MapQueryPolicy.estimateRoute(
            from = origin,
            to = destination,
            requestedMode = mode,
            pois = seed.pois,
            routes = SeedLoader.getEffectiveRoutes(applicationContext),
        )
        val content = buildString {
            append(routeModeLabel(mode))
            append("路线：距离")
            append(MapQueryPolicy.formatDistance(estimate.estimatedDistanceMeters))
            append("，预计")
            append(estimate.estimatedDurationMinutes)
            append("分钟；数据来源=")
            append(estimate.method)
            append("，含本地已发生的路线更新，非在线路况")
            if (needGeometry) {
                append("；途经点序列=")
                append(formatLngLat(origin))
                append(" -> ")
                append(formatLngLat(destination))
            }
        }
        return sourceContentResult("didi.maps.direction.local_response_v1", content)
    }

    private fun sourcePlaceAround(parameters: GenericDocument): GenericDocument {
        val keywords = parameters.requiredString("keywords", 300)
        val origin = parseLngLat(parameters.requiredString("location", 100), "location")
        val radius = MapQueryPolicy.parseSearchRadius(parameters.optionalString("max_distance", 40))
        val places = MapQueryPolicy.nearby(
            pois = SeedLoader.getPOIs(applicationContext),
            origin = origin,
            query = keywords,
            radiusMeters = radius,
            limit = 20,
        )
        return sourceContentResult(
            "didi.maps.place_around.local_response_v1",
            formatSourcePlaces("周边搜索“$keywords”", places),
        )
    }

    private fun sourceRegeocode(parameters: GenericDocument): GenericDocument {
        val point = parseLngLat(parameters.requiredString("location", 100), "location")
        val nearest = MapQueryPolicy.rankByDistance(SeedLoader.getPOIs(applicationContext), point).firstOrNull()
        val text = if (nearest == null) {
            "未找到可解析的地址"
        } else {
            val poi = nearest.poi
            "逆地理编码：${poi.address}；附近地点=${poi.name}；城市=${poi.city}；区县=${poi.district}；坐标=${formatLngLat(GeoPoint(poi.latitude, poi.longitude))}；距离=${MapQueryPolicy.formatDistance(nearest.distanceMeters)}"
        }
        return sourceContentResult("didi.maps.regeocode.local_response_v1", text)
    }

    private fun sourceTextSearch(parameters: GenericDocument): GenericDocument {
        val city = parameters.requiredString("city", 80)
        val keywords = parameters.requiredString("keywords", 300)
        val origin = parameters.optionalString("location", 100).takeIf(String::isNotBlank)?.let {
            parseLngLat(it, "location")
        }
        val candidates = SeedLoader.getPOIs(applicationContext).filter { poi ->
            MapQueryPolicy.cityMatches(poi.city, city)
        }
        val places = MapQueryPolicy.resolvePlace(
            pois = candidates,
            query = keywords,
            origin = origin,
            limit = 20,
        )
        return sourceContentResult(
            "didi.maps.textsearch.local_response_v1",
            formatSourcePlaces("${city}地点搜索“$keywords”", places),
        )
    }

    private fun sourceContentResult(schema: String, text: String): GenericDocument = result(schema)
        .setPropertyDocument(
            "content",
            GenericDocument.Builder<GenericDocument.Builder<*>>(
                "mcp",
                "content-0",
                "mcp.content.text.v1",
            )
                .setPropertyString("type", "text")
                .setPropertyString("text", text)
                .build(),
        )
        .build()

    private fun formatSourcePlaces(title: String, places: List<RankedPlace>): String = buildString {
        append(title)
        append("：共")
        append(places.size)
        append("条")
        places.forEachIndexed { index, ranked ->
            val poi = ranked.poi
            append("\n")
            append(index + 1)
            append(". ")
            append(poi.name)
            append("；地址=")
            append(poi.address)
            append("；类型=")
            append(poi.category)
            append("/")
            append(poi.subCategory)
            append("；坐标=")
            append(formatLngLat(GeoPoint(poi.latitude, poi.longitude)))
            if (ranked.distanceMeters >= 0.0 && ranked.distanceMeters.isFinite()) {
                append("；距离=")
                append(MapQueryPolicy.formatDistance(ranked.distanceMeters))
            }
        }
    }

    private fun parseLngLat(raw: String, name: String): GeoPoint {
        val parts = raw.split(',')
        require(parts.size == 2) { "$name must use lng,lat" }
        val longitude = parts[0].trim().toDoubleOrNull()
        val latitude = parts[1].trim().toDoubleOrNull()
        require(longitude != null && latitude != null) { "$name must use numeric lng,lat" }
        return GeoPoint(latitude = latitude, longitude = longitude)
    }

    private fun formatLngLat(point: GeoPoint): String = String.format(
        Locale.ROOT,
        "%.6f,%.6f",
        point.longitude,
        point.latitude,
    )

    private fun routeModeLabel(mode: String): String = when (mode) {
        "walking" -> "步行"
        "cycling" -> "骑行"
        "transit" -> "公交"
        else -> "驾车"
    }

    private fun placeResult(schema: String, query: String, places: List<RankedPlace>): GenericDocument.Builder<*> =
        result(schema)
            .setPropertyString("query", query)
            .setPropertyLong("count", places.size.toLong())
            .setPropertyDocument("places", *places.map(::placeDocument).toTypedArray())
            .setPropertyString("distance_method", "haversine")

    private fun placeDocument(value: RankedPlace): GenericDocument {
        val poi = value.poi
        return GenericDocument.Builder<GenericDocument.Builder<*>>(
            "maps",
            "poi_${poi.id}",
            "osnative.maps.place.v1",
        )
            .setPropertyLong("poi_id", poi.id.toLong())
            .setPropertyString("name", poi.name)
            .setPropertyString("category", poi.category)
            .setPropertyString("sub_category", poi.subCategory)
            .setPropertyString("address", poi.address)
            .setPropertyString("city", poi.city)
            .setPropertyString("district", poi.district)
            .setPropertyDouble("latitude", poi.latitude)
            .setPropertyDouble("longitude", poi.longitude)
            .setPropertyDouble("rating", poi.rating)
            .setPropertyString("open_time", poi.openTime)
            .apply {
                if (value.distanceMeters.isFinite() && value.distanceMeters >= 0.0) {
                    setPropertyDouble("distance_m", value.distanceMeters)
                    setPropertyString("distance_text", MapQueryPolicy.formatDistance(value.distanceMeters))
                }
            }
            .build()
    }

    private fun result(schema: String): GenericDocument.Builder<*> =
        GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", "result", schema)

    private fun GenericDocument.scalarString(name: String, maximum: Int, required: Boolean): String {
        if (name !in propertyNames) { require(!required) { "missing $name" }; return "" }
        val values = getProperty(name)
        require(values is Array<*> && values.size == 1 && values[0] is String) { "$name must be one string" }
        return (values[0] as String).trim().also {
            require(it.length <= maximum && (!required || it.isNotEmpty())) { "$name is invalid" }
        }
    }

    private fun GenericDocument.requiredString(name: String, maximum: Int) = scalarString(name, maximum, true)
    private fun GenericDocument.optionalString(name: String, maximum: Int) = scalarString(name, maximum, false)

    private fun GenericDocument.requiredDouble(name: String): Double {
        val values = getProperty(name)
        val value = when (values) {
            is DoubleArray -> { require(values.size == 1) { "$name must be one number" }; values[0] }
            is LongArray -> { require(values.size == 1) { "$name must be one number" }; values[0].toDouble() }
            else -> throw IllegalArgumentException("$name must be a number")
        }
        require(value.isFinite()) { "$name must be finite" }
        return value
    }

    private fun GenericDocument.optionalDouble(name: String): Double? = if (name in propertyNames) requiredDouble(name) else null

    private fun GenericDocument.optionalLong(name: String): Long? = if (name in propertyNames) {
        val values = getProperty(name)
        require(values is LongArray && values.size == 1) { "$name must be one integer" }
        values[0]
    } else null

    private fun GenericDocument.optionalBoolean(name: String): Boolean? = if (name in propertyNames) {
        val values = getProperty(name)
        require(values is BooleanArray && values.size == 1) { "$name must be one boolean" }
        values[0]
    } else null

    private fun GenericDocument.optionalPoint(latitudeName: String, longitudeName: String): GeoPoint? {
        val hasLatitude = latitudeName in propertyNames
        val hasLongitude = longitudeName in propertyNames
        require(hasLatitude == hasLongitude) { "$latitudeName and $longitudeName must be supplied together" }
        return if (!hasLatitude) null else GeoPoint(requiredDouble(latitudeName), requiredDouble(longitudeName))
    }

    private fun error(code: Int, message: String) = AppFunctionException(code, message.take(1_000))
    private class FunctionError(val code: Int, message: String) : Exception(message)

    private companion object {
        const val RESOLVE_PLACE = "osnative.maps.resolve_place.v1"
        const val SEARCH_NEARBY = "osnative.maps.search_nearby.v1"
        const val ESTIMATE_ROUTE = "osnative.maps.estimate_route.v1"
        const val MAPS_DIRECTION_BICYCLING = "maps_direction_bicycling"
        const val MAPS_DIRECTION_DRIVING = "maps_direction_driving"
        const val MAPS_DIRECTION_TRANSIT = "maps_direction_transit"
        const val MAPS_DIRECTION_WALKING = "maps_direction_walking"
        const val MAPS_PLACE_AROUND = "maps_place_around"
        const val MAPS_REGEOCODE = "maps_regeocode"
        const val MAPS_TEXTSEARCH = "maps_textsearch"
    }
}
