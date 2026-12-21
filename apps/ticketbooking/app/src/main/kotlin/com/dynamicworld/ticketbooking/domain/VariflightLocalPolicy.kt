package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.Trip
import org.json.JSONArray
import org.json.JSONObject
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

/**
 * Deterministic local projection of the ten endpoints published by the supplied
 * variflight-skill. It never calls the commercial API or claims live data.
 */
object VariflightLocalPolicy {
    const val RESPONSE_SCHEMA = "local_response_v1"
    // Ticket's search, booking UI and Payment handoff all use dollar amounts.
    const val PRICE_CURRENCY = "USD"

    fun execute(
        endpoint: String,
        args: Map<String, String>,
        trips: List<Trip>,
        logicalNowMs: Long,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): JSONObject = when (endpoint) {
        "flights" -> routeTrips(
            endpoint,
            trips,
            mode = "flight",
            origin = args["depcity"].orEmpty().ifBlank { args.required("dep") },
            destination = args["arrcity"].orEmpty().ifBlank { args.required("arr") },
            date = args.required("date"),
            zoneId = zoneId,
        )
        "flight" -> flightByNumber(args, trips, zoneId, endpoint)
        "transfer" -> routeTrips(
            endpoint,
            trips,
            mode = "flight",
            origin = args.required("depcity"),
            destination = args.required("arrcity"),
            date = args.required("depdate"),
            zoneId = zoneId,
            transferProjection = true,
        )
        "happiness" -> happiness(args, trips, zoneId)
        "realtimeLocation" -> realtimeLocation(args.required("anum"), trips, logicalNowMs)
        "futureAirportWeather" -> airportWeather(
            args.required("code"),
            args["type"].orEmpty().ifBlank { "1" },
            logicalNowMs,
            zoneId,
        )
        "searchFlightItineraries" -> routeTrips(
            endpoint,
            trips,
            mode = "flight",
            origin = args.required("depCityCode"),
            destination = args.required("arrCityCode"),
            date = args.required("depDate"),
            zoneId = zoneId,
        )
        "trainStanTicket" -> routeTrips(
            endpoint,
            trips,
            mode = "train",
            origin = args.required("cdep"),
            destination = args.required("carr"),
            date = args.required("date"),
            zoneId = zoneId,
        )
        "searchTrainStations" -> trainStations(args.required("query"), trips)
        "getFlightPriceByCities" -> flightPrices(args, trips, zoneId)
        else -> throw IllegalArgumentException("unknown endpoint: $endpoint")
    }

    private fun routeTrips(
        endpoint: String,
        trips: List<Trip>,
        mode: String,
        origin: String,
        destination: String,
        date: String,
        zoneId: ZoneId,
        transferProjection: Boolean = false,
    ): JSONObject = response(
        endpoint,
        matchingRouteTrips(trips, mode, origin, destination, date, zoneId, transferProjection)
            .map { tripJson(it, zoneId, transferProjection) },
    )

    internal fun matchingRouteTrips(
        trips: List<Trip>,
        mode: String,
        origin: String,
        destination: String,
        date: String,
        zoneId: ZoneId,
        transferProjection: Boolean = false,
    ): List<Trip> {
        val requestedDate = parseDate(date)
        // Train inventory stores cities. Every code/name returned by station
        // search must resolve through the same catalog to that city.
        val stations = if (mode == "train") trainStationCatalog(trips) else emptyList()
        fun city(value: String): String = stations.firstOrNull { it.matches(value) }?.city ?: value
        val originCity = city(origin)
        val destinationCity = city(destination)
        return trips.asSequence()
            .filter { it.mode == mode }
            .filter { samePlace(city(it.origin), originCity) && samePlace(city(it.destination), destinationCity) }
            .filter { localDate(it.depart_ts, zoneId) == requestedDate }
            .sortedWith(compareBy<Trip> { if (transferProjection) -it.stops else 0 }.thenBy(Trip::depart_ts))
            .toList()
    }

    private fun flightByNumber(
        args: Map<String, String>,
        trips: List<Trip>,
        zoneId: ZoneId,
        endpoint: String,
    ): JSONObject {
        val fnum = args.required("fnum")
        val date = parseDate(args.required("date"))
        val dep = args["dep"].orEmpty()
        val arr = args["arr"].orEmpty()
        val matches = trips.asSequence()
            .filter { it.mode == "flight" && it.trip_id.equals(fnum, ignoreCase = true) }
            .filter { localDate(it.depart_ts, zoneId) == date }
            .filter { dep.isBlank() || samePlace(it.origin, dep) }
            .filter { arr.isBlank() || samePlace(it.destination, arr) }
            .map { tripJson(it, zoneId) }
            .toList()
        return response(endpoint, matches)
    }

    private fun happiness(args: Map<String, String>, trips: List<Trip>, zoneId: ZoneId): JSONObject {
        val lookup = flightByNumber(args, trips, zoneId, "flight")
        val source = lookup.getJSONObject("data").optJSONArray("items")
        if (source == null || source.length() == 0) return response("happiness", emptyList())
        val trip = source.getJSONObject(0)
        val delay = trip.getInt("delay_min")
        val stops = trip.getInt("stops")
        val duration = trip.getInt("duration_min")
        val score = (92 - delay.coerceAtMost(30) - stops * 12 - (duration / 180).coerceAtMost(8)).coerceIn(35, 96)
        return response(
            "happiness",
            listOf(
                JSONObject()
                    .put("flightNumber", trip.getString("trip_id"))
                    .put("date", args.required("date"))
                    .put("score", score)
                    .put("comfortLevel", when {
                        score >= 85 -> "comfortable"
                        score >= 70 -> "standard"
                        else -> "limited"
                    })
                    .put("basis", "local deterministic projection from duration, stops, delay and cabin"),
            ),
        )
    }

    private fun realtimeLocation(anum: String, trips: List<Trip>, nowMs: Long): JSONObject {
        val trip = trips.firstOrNull { it.mode == "flight" && it.trip_id.equals(anum, ignoreCase = true) }
            ?: return response("realtimeLocation", emptyList())
        val origin = cityCoordinate(trip.origin)
        val destination = cityCoordinate(trip.destination)
        val fraction = when {
            nowMs <= trip.depart_ts -> 0.0
            nowMs >= trip.arrive_ts -> 1.0
            else -> (nowMs - trip.depart_ts).toDouble() / (trip.arrive_ts - trip.depart_ts).coerceAtLeast(1L)
        }
        val phase = when {
            fraction <= 0.0 -> "scheduled"
            fraction >= 1.0 -> "arrived"
            else -> "en_route"
        }
        return response(
            "realtimeLocation",
            listOf(
                JSONObject()
                    .put("aircraftNumber", anum)
                    .put("flightNumber", trip.trip_id)
                    .put("latitude", origin.first + (destination.first - origin.first) * fraction)
                    .put("longitude", origin.second + (destination.second - origin.second) * fraction)
                    .put("progressPercent", (fraction * 100).roundToInt())
                    .put("phase", phase)
                    .put("observedAt", nowMs)
                    .put("basis", "local route interpolation; not live telemetry"),
            ),
        )
    }

    private fun airportWeather(code: String, type: String, nowMs: Long, zoneId: ZoneId): JSONObject {
        val normalized = code.trim().uppercase()
        require(normalized.matches(Regex("[A-Z]{3}"))) { "code must be a three-letter airport code" }
        val seed = normalized.fold(17) { acc, char -> acc * 31 + char.code }
        val conditions = listOf("clear", "partly_cloudy", "overcast", "light_rain")
        val date = localDate(nowMs, zoneId).plusDays(type.toLongOrNull()?.coerceIn(0L, 7L) ?: 1L)
        val low = 12 + floorMod(seed, 12)
        return response(
            "futureAirportWeather",
            listOf(
                JSONObject()
                    .put("airportCode", normalized)
                    .put("forecastDate", date.toString())
                    .put("forecastType", type)
                    .put("condition", conditions[floorMod(seed / 7, conditions.size)])
                    .put("temperatureLowC", low)
                    .put("temperatureHighC", low + 7)
                    .put("windLevel", 2 + floorMod(seed / 13, 4))
                    .put("basis", "local deterministic weather fixture; not a live forecast"),
            ),
        )
    }

    private fun trainStations(query: String, trips: List<Trip>): JSONObject = response(
        "searchTrainStations",
        matchingTrainStations(query, trips).map { station ->
            JSONObject().put("stationCode", station.code).put("stationName", station.name).put("city", station.city)
        },
    )

    internal fun matchingTrainStations(query: String, trips: List<Trip>): List<Station> {
        val q = normalize(query)
        return trainStationCatalog(trips).filter { station ->
            q in normalize(station.name) || q in normalize(station.city) || q in normalize(station.code)
        }
    }

    private fun trainStationCatalog(trips: List<Trip>): List<Station> {
        val canonical = linkedSetOf(
            Station("BJP", "北京站", "Beijing"),
            Station("VNP", "北京南站", "Beijing"),
            Station("BXP", "北京西站", "Beijing"),
            Station("SHH", "上海站", "Shanghai"),
            Station("AOH", "上海虹桥站", "Shanghai"),
            Station("HFH", "合肥站", "Hefei"),
            Station("ENH", "合肥南站", "Hefei"),
            Station("HZH", "杭州站", "Hangzhou"),
            Station("HGH", "杭州东站", "Hangzhou"),
        )
        trips.filter { it.mode == "train" }.flatMap { listOf(it.origin, it.destination) }.forEach { city ->
            if (canonical.none { it.matches(city) || samePlace(it.city, city) }) {
                // A discovered city's code must survive inventory reordering
                // and the appearance of other routes between two queries.
                canonical += Station("LOCAL_${canonicalPlace(city)}", "$city Station", city)
            }
        }
        return canonical.toList()
    }

    private fun flightPrices(args: Map<String, String>, trips: List<Trip>, zoneId: ZoneId): JSONObject {
        val origin = args.required("dep_city")
        val destination = args.required("arr_city")
        val date = parseDate(args.required("dep_date"))
        val candidates = trips.filter {
            it.mode == "flight" && samePlace(it.origin, origin) && samePlace(it.destination, destination) &&
                localDate(it.depart_ts, zoneId) == date
        }
        if (candidates.isEmpty()) return response("getFlightPriceByCities", emptyList())
        return response(
            "getFlightPriceByCities",
            listOf(
                JSONObject()
                    .put("origin", canonicalPlace(origin))
                    .put("destination", canonicalPlace(destination))
                    .put("date", date.toString())
                    .put("currency", PRICE_CURRENCY)
                    .put("candidateCount", candidates.size)
                    .put("minimumPrice", candidates.minOf(Trip::price))
                    .put("maximumPrice", candidates.maxOf(Trip::price))
                    .put("averagePrice", candidates.map(Trip::price).average()),
            ),
        )
    }

    private fun tripJson(
        trip: Trip,
        zoneId: ZoneId,
        transferProjection: Boolean = false,
    ): JSONObject = JSONObject()
        .put("trip_id", trip.trip_id)
        .put("mode", trip.mode)
        .put("carrier", trip.carrier)
        .put("origin", trip.origin)
        .put("destination", trip.destination)
        .put("depart_ts", trip.depart_ts)
        .put("arrive_ts", trip.arrive_ts)
        .put("depart_local", localDateTime(trip.depart_ts, zoneId))
        .put("arrive_local", localDateTime(trip.arrive_ts, zoneId))
        .put(
            "effective_depart_local",
            localDateTime(TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min), zoneId),
        )
        .put(
            "effective_arrive_local",
            localDateTime(TicketWorldPolicy.effectiveArriveAt(trip.arrive_ts, trip.delay_min), zoneId),
        )
        .put("timezone_id", zoneId.id)
        .put("duration_min", trip.duration_min)
        .put("cabin_class", trip.cabin_class)
        .put("price", trip.price)
        .put("stops", trip.stops)
        .put("seats_left", trip.seats_left)
        .put("service_status", trip.service_status)
        .put("delay_min", trip.delay_min)
        .put("terminal", trip.terminal)
        .put("arrival_terminal", trip.arrival_terminal)
        .put("fare_brand", trip.fare_brand)
        .put("baggage_policy", trip.baggage_policy)
        .put("change_policy", trip.change_policy)
        .put("refund_policy", trip.refund_policy)
        .put("status_reason", trip.status_reason)
        .put("resource_version", trip.resource_version)
        .apply {
            if (transferProjection) put("itineraryType", if (trip.stops > 0) "connection" else "direct")
        }

    private fun response(endpoint: String, items: List<JSONObject>): JSONObject {
        val data = JSONObject()
            .put("schema", RESPONSE_SCHEMA)
            .put("endpoint", endpoint)
            .put("count", items.size)
        if (items.isNotEmpty()) data.put("items", JSONArray(items))
        return JSONObject()
            .put("code", 200)
            .put("message", "Success")
            .put("data", data)
    }

    private fun parseDate(value: String): LocalDate = try {
        LocalDate.parse(value.trim())
    } catch (_: DateTimeException) {
        throw IllegalArgumentException("date must use YYYY-MM-DD")
    }

    private fun localDate(epochMs: Long, zoneId: ZoneId): LocalDate =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate()

    internal fun localDateTime(epochMs: Long, zoneId: ZoneId): String =
        LOCAL_DATE_TIME_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(zoneId))

    internal fun samePlace(left: String, right: String): Boolean = canonicalPlace(left) == canonicalPlace(right)

    private fun canonicalPlace(value: String): String {
        val normalized = normalize(value)
        return placeAliases.entries.firstOrNull { (_, aliases) -> aliases.any { normalize(it) == normalized } }?.key
            ?: normalized
    }

    private fun normalize(value: String): String = value.trim().lowercase()
        .replace("市", "")
        .replace("airport", "")
        .replace("机场", "")
        .replace(" ", "")

    private fun cityCoordinate(value: String): Pair<Double, Double> = when (canonicalPlace(value)) {
        "beijing" -> 39.9042 to 116.4074
        "shanghai" -> 31.2304 to 121.4737
        "guangzhou" -> 23.1291 to 113.2644
        "shenzhen" -> 22.5431 to 114.0579
        "chengdu" -> 30.5728 to 104.0668
        "hangzhou" -> 30.2741 to 120.1551
        "hefei" -> 31.8206 to 117.2272
        "xian" -> 34.3416 to 108.9398
        else -> 35.0 to 105.0
    }

    private fun floorMod(value: Int, divisor: Int): Int = Math.floorMod(value, divisor)

    private fun Map<String, String>.required(name: String): String = get(name).orEmpty().trim().also {
        require(it.isNotEmpty()) { "$name is required" }
    }

    internal data class Station(val code: String, val name: String, val city: String)

    private fun Station.matches(value: String): Boolean =
        normalize(code) == normalize(value) || normalize(name) == normalize(value)

    private val placeAliases = mapOf(
        "beijing" to setOf("Beijing", "北京", "BJS", "PEK", "PKX"),
        "shanghai" to setOf("Shanghai", "上海", "SHA", "PVG"),
        "guangzhou" to setOf("Guangzhou", "广州", "CAN"),
        "shenzhen" to setOf("Shenzhen", "深圳", "SZX"),
        "chengdu" to setOf("Chengdu", "成都", "CTU", "TFU"),
        "hangzhou" to setOf("Hangzhou", "杭州", "HGH"),
        "hefei" to setOf("Hefei", "合肥", "HFE"),
        "xian" to setOf("Xi'an", "Xian", "西安", "XIY"),
    )

    private val LOCAL_DATE_TIME_FORMATTER =
        DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssXXX")
}
