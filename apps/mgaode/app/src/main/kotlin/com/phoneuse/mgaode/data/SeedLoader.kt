package com.phoneuse.mgaode.data

import android.content.Context

object SeedLoader {
    // DMW C1 adaptation (see ADAPTATION.md): SeedLoader no longer keeps an
    // in-memory cache of assets/seed.json. The baseline is persisted into
    // sqlite (seed_* tables) on first access, and every getter reads from the
    // database so RESET changes are visible to the UI.
    @Volatile
    private var cachedBundle: SeedBundle? = null

    private fun bundledSeed(context: Context): SeedBundle = cachedBundle ?: synchronized(this) {
        cachedBundle ?: context.assets.open("seed.json").use { stream ->
            SeedBaselineCodec.parse(stream.readBytes()).also { cachedBundle = it }
        }
    }

    private fun ensureSeeded(context: Context): GaodeDatabase {
        val db = GaodeDatabase(context)
        val variant = SeedCatalogVariants.fromSource(db.readSeedProvenance()?.source)
        db.ensureBaseline(catalogSeed(context, variant))
        return db
    }

    private fun catalogSeed(context: Context, variant: String?): SeedBundle {
        val base = bundledSeed(context)
        if (variant == null) return base
        return context.assets.open(SeedCatalogVariants.assetPath(variant)).use { stream ->
            SeedCatalogVariants.merge(base, variant, stream.readBytes())
        }
    }

    fun load(context: Context): SeedData = ensureSeeded(context).readSeedData()

    /** RESET entry point used by WorldCommandReceiver: wipe everything and replay the baseline. */
    fun resetToBaseline(context: Context, variant: String? = null): SeedProvenance =
        GaodeDatabase(context).resetToBaseline(catalogSeed(context, variant))

    fun getSeedProvenance(context: Context): SeedProvenance =
        ensureSeeded(context).readSeedProvenance()
            ?: error("seed provenance missing after initialization")

    fun getPOIs(context: Context) = load(context).pois
    fun getHotels(context: Context) = load(context).hotels
    fun getRoutes(context: Context) = load(context).routes

    /** Public route queries see the same persisted changes as route planning. */
    fun getEffectiveRoutes(context: Context): List<RouteSet> {
        val db = ensureSeeded(context)
        return db.readSeedData().routes.map { route ->
            var options = route.options
            for (mode in options.mapNotNull { RouteTrafficPolicy.normalizeMode(it.mode) }.distinct()) {
                val state = db.getRouteLiveState(route.id, mode) ?: continue
                options = RouteTrafficPolicy.effectiveOptions(
                    options, mode, state.etaMinutes, state.trafficLevel, state.incident,
                )
            }
            route.copy(options = options)
        }
    }
    fun getReviews(context: Context) = load(context).reviews
    fun getMessages(context: Context) = load(context).messages

    fun getPOI(context: Context, id: Int) = getPOIs(context).find { it.id == id }
    fun getHotel(context: Context, id: Int) = getHotels(context).find { it.id == id }

    fun getReviewsForPOI(context: Context, poiId: Int) =
        getReviews(context).filter { it.poiId == poiId }

    fun searchPOIs(context: Context, query: String): List<POI> {
        val pois = getPOIs(context)
        val canonical = semanticMatches(pois, query)
        if (canonical.isNotEmpty()) return canonical
        // Offer ranked synonym matches from current rows when the semantic query has no match.
        try {
            val ids = SearchEngine(context).searchIds(query, "poi")
            if (ids.isNotEmpty()) {
                val poiMap = pois.associateBy { it.id }
                return ids.mapNotNull { poiMap[it] }
            }
        } catch (_: Exception) {}
        return emptyList()
    }

    fun searchHotels(context: Context, query: String): List<Hotel> {
        // SearchEngine first, fallback to contains
        try {
            val ids = SearchEngine(context).searchIds(query, "hotel")
            if (ids.isNotEmpty()) {
                val hotelMap = getHotels(context).associateBy { it.id }
                return ids.mapNotNull { hotelMap[it] }
            }
        } catch (_: Exception) {}
        val q = query.lowercase()
        return getHotels(context).filter {
            it.name.lowercase().contains(q) ||
            it.city.lowercase().contains(q) ||
            it.type.lowercase().contains(q)
        }
    }

    fun getPOIsByCategory(context: Context, category: String): List<POI> =
        getPOIs(context).filter { it.category == category }

    fun findRoutes(context: Context, start: String, end: String): RouteSet? {
        val seed = load(context)
        val s = canonicalEndpoint(seed.pois, start).lowercase()
        val e = canonicalEndpoint(seed.pois, end).lowercase()
        return seed.routes.find {
            it.startName.lowercase().contains(s) && it.endName.lowercase().contains(e) ||
            it.startName.lowercase().contains(e) && it.endName.lowercase().contains(s)
        }
    }

    fun searchAll(context: Context, query: String): List<POI> {
        val pois = getPOIs(context)
        val canonical = semanticMatches(pois, query)
        if (canonical.isNotEmpty()) return canonical
        // SearchEngine can keep supplying broad/fuzzy suggestions after exact DB data.
        try {
            val ids = SearchEngine(context).searchIds(query, "poi")
            if (ids.isNotEmpty()) {
                val poiMap = pois.associateBy { it.id }
                return ids.mapNotNull { poiMap[it] }
            }
        } catch (_: Exception) {}
        return emptyList()
    }

    private fun semanticMatches(pois: List<POI>, query: String): List<POI> {
        if (query.isBlank()) return emptyList()
        return MapQueryPolicy.resolvePlace(pois, query, limit = 30).map { it.poi }
    }

    private fun canonicalEndpoint(pois: List<POI>, value: String): String =
        semanticMatches(pois, value).firstOrNull()?.name ?: value.trim()
}
