package com.phoneuse.mgaode.data

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.phoneuse.mgaode.receiver.WorldCommandReceiver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SeedResetInstrumentedTest {
    @Suppress("DEPRECATION")
    @Test
    fun orderedResetBroadcastRebuildsDatabaseAndReturnsProvenance() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val initial = SeedLoader.resetToBaseline(context)
        val db = GaodeDatabase(context)
        db.addFavorite(36, "中关村软件园", "办公")
        db.addSearchHistory("临时查询")
        db.setSetting("temporary", "must_be_reset")
        val injected = db.applyRouteUpdateEvent(
            eventId = "instrumentation-route-11",
            routeId = 11,
            requestedMode = "driving",
            etaMinutes = 50,
            requestedTrafficLevel = RouteTrafficPolicy.SLOW,
            incident = "测试缓行",
            logicalTs = 1_000L,
            payload = """{"event_type":"route_update","event_id":"instrumentation-route-11","route_id":11,"logical_ts":1000,"mode":"driving","eta_minutes":50,"traffic_level":"slow","incident":"测试缓行"}""",
        )
        assertEquals("accepted", injected.outcome)
        val eventMarker = db.readableDatabase.rawQuery("SELECT COALESCE(MAX(id), 0) FROM event_log", null)
            .use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

        val packageMarker = context.getSharedPreferences("reset_contract_test", Context.MODE_PRIVATE)
        packageMarker.edit().putString("marker", "package_data_survives").commit()

        val completed = CountDownLatch(1)
        var resultCode: Int? = null
        var resultData: String? = null
        val finalReceiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                resultCode = getResultCode()
                resultData = getResultData()
                completed.countDown()
            }
        }
        val reset = Intent(WorldCommandReceiver.ACTION_RESET)
            .setClass(context, WorldCommandReceiver::class.java)
        context.sendOrderedBroadcast(
            reset,
            null,
            finalReceiver,
            Handler(Looper.getMainLooper()),
            Activity.RESULT_CANCELED,
            null,
            null,
        )

        assertTrue("RESET broadcast timed out", completed.await(10, TimeUnit.SECONDS))
        assertEquals(Activity.RESULT_OK, resultCode)
        val receipt = JSONObject(resultData.orEmpty())
        assertEquals("accepted", receipt.getString("outcome"))
        assertEquals("mgaode_seed_v2", receipt.getString("seed_version"))
        assertEquals(1, receipt.getInt("seed_schema_version"))
        assertEquals(GaodeDatabase.DB_VERSION, receipt.getInt("database_schema_version"))
        assertEquals(initial.resetGeneration + 1L, receipt.getLong("reset_generation"))
        assertEquals(11, receipt.getInt("route_count"))

        val provenance = SeedLoader.getSeedProvenance(context)
        assertEquals(receipt.getString("seed_sha256"), provenance.seedSha256)
        assertEquals(receipt.getLong("reset_generation"), provenance.resetGeneration)
        assertTrue(db.getFavorites().isEmpty())
        assertTrue(db.getSearchHistory().isEmpty())
        assertEquals("", db.getSetting("temporary"))
        assertNull(db.getRouteLiveState(11, "driving"))
        assertEquals("package_data_survives", packageMarker.getString("marker", null))

        val route = SeedLoader.findRoutes(context, "三里屯太古里", "公司")
        assertEquals(11, route?.id)
        assertEquals("35分钟", route?.options?.single()?.duration)
        val company = SeedLoader.searchAll(context, "公司")
        assertFalse(company.isEmpty())
        assertEquals(36, company.first().id)
        val databaseSeed = SeedLoader.load(context)
        val appFunctionPathEstimate = MapQueryPolicy.estimateRoute(
            from = GeoPoint(39.934, 116.454),
            to = GeoPoint(40.05, 116.284),
            requestedMode = "driving",
            pois = databaseSeed.pois,
            routes = databaseSeed.routes,
        )
        assertEquals(MapQueryPolicy.ROUTE_METHOD_SEED_MATRIX, appFunctionPathEstimate.method)
        assertEquals(35, appFunctionPathEstimate.estimatedDurationMinutes)
        val guiPathPlan = RoutePlanningPolicy.fromCurrentLocation(
            location = MapLocation(
                point = GeoPoint(39.934, 116.454),
                origin = LocationOrigin.FRAMEWORK,
                provider = "gps",
            ),
            destination = GeoPoint(40.05, 116.284),
            destinationLabel = "40.05,116.284",
            requestedMode = "驾车",
            pois = databaseSeed.pois,
            routes = databaseSeed.routes,
        )
        assertEquals(11, guiPathPlan.route.id)
        assertEquals("35分钟", guiPathPlan.route.options.single().duration)
        assertEquals("中关村软件园", guiPathPlan.route.endName)
        assertEquals(
            "路线来源：系统定位 · 已匹配离线路线 · 不含实时路况",
            guiPathPlan.sourceText,
        )

        val resetEvents = db.readableDatabase.rawQuery(
            "SELECT id, result FROM event_log WHERE event_type='world_reset'",
            null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(cursor.getInt(0) to cursor.getString(1))
            }
        }
        assertEquals(1, resetEvents.size)
        assertTrue(resetEvents.single().first > eventMarker)
        assertEquals("accepted", resetEvents.single().second)
        packageMarker.edit().clear().commit()
    }
}
