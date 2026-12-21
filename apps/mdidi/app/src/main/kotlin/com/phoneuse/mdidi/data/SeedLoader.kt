package com.phoneuse.mdidi.data

import android.content.Context
import com.google.gson.Gson

data class SeedData(
    val services: List<ServiceItem> = emptyList(),
    val vehicle_types: List<VehicleType> = emptyList(),
    val locations: List<Location> = emptyList(),
    val orders: List<Order> = emptyList(),
    val coupons: List<Coupon> = emptyList(),
    val messages: List<Message> = emptyList(),
    val cities: List<City> = emptyList(),
    val bus_routes: List<BusRoute> = emptyList(),
    val saved_addresses: List<SavedAddress> = emptyList()
    // settings is now a JSON object (not array), parsed directly by SettingsScreen via JSONObject
)

object SeedLoader {
    // DMW C2 adaptation (see ADAPTATION.md): SeedLoader no longer keeps an
    // in-memory cache of assets/seed.json. The baseline is persisted into
    // sqlite (seed_* tables) on first access, and every getter reads from the
    // database so RESET/INJECT changes are visible to the UI.
    private fun ensureSeeded(context: Context): AppDatabase {
        val db = AppDatabase(context)
        if (!db.isSeeded()) {
            val json = context.assets.open("seed.json").bufferedReader().readText()
            val seed = Gson().fromJson(json, SeedData::class.java)
            db.insertBaseline(seed)
        }
        return db
    }

    fun load(context: Context): SeedData = ensureSeeded(context).readSeedData()

    /** RESET entry point used by WorldCommandReceiver: wipe everything and replay the baseline. */
    fun resetToBaseline(context: Context) {
        val db = AppDatabase(context)
        db.clearAllData()
        val json = context.assets.open("seed.json").bufferedReader().readText()
        db.insertBaseline(Gson().fromJson(json, SeedData::class.java))
    }

    fun getServices(context: Context) = load(context).services
    fun getVehicleTypes(context: Context) = load(context).vehicle_types
    fun getLocations(context: Context) = load(context).locations
    fun getLocation(context: Context, id: Int) = getLocations(context).find { it.id == id }
    fun getOrders(context: Context) = load(context).orders
    fun getOrder(context: Context, id: Int) = getOrders(context).find { it.id == id }
    fun getCoupons(context: Context) = load(context).coupons
    fun getMessages(context: Context) = load(context).messages
    fun getCities(context: Context) = load(context).cities
    fun getBusRoutes(context: Context) = load(context).bus_routes
    fun getSavedAddresses(context: Context) = load(context).saved_addresses

    fun searchLocations(context: Context, query: String): List<Location> {
        // Rank current database rows, then fall back to simple substring matching.
        try {
            val engine = SearchEngine(context)
            val ids = engine.searchIds(query, "location")
            if (ids.isNotEmpty()) {
                val allLocations = getLocations(context)
                val locMap = allLocations.associateBy { it.id }
                return ids.mapNotNull { locMap[it] }
            }
        } catch (_: Exception) { /* ranked search unavailable, fallback */ }
        val q = query.lowercase()
        return getLocations(context).filter {
            it.name.lowercase().contains(q) || it.address.lowercase().contains(q)
        }
    }

    fun getLocationsByCity(context: Context, city: String): List<Location> {
        return getLocations(context).filter { it.city == city }
    }

    fun getCouponsByService(context: Context, serviceType: String): List<Coupon> {
        return getCoupons(context).filter {
            !it.isUsed && (it.serviceType == serviceType || it.serviceType == "通用")
        }
    }

    fun getOrdersByType(context: Context, serviceType: String): List<Order> {
        return getOrders(context).filter { it.serviceType == serviceType }
    }

}
