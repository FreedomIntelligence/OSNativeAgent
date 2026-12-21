package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.VitalReading
import org.junit.Assert.*
import org.junit.Test

class HealthQueryPolicyTest {
    private val now = 10 * 86_400_000L
    private fun reading(id: String, time: Long, source: String = "manual", type: String = "heart_rate") =
        VitalReading(handle = id, type = type, value_json = "{\"value\":72}", timestamp = time, source = source)

    @Test fun windowExcludesFutureAndOldRecordsAndPreservesSources() {
        val readings = listOf(reading("old", 1), reading("future", now + 1),
            reading("manual", now), reading("sync", now - 1, "wearable_sync"),
            reading("wearable", now - 2, "wearable"), reading("weight", now, type = "weight"))
        assertEquals(listOf("sync", "wearable"), HealthQueryPolicy.select(readings, "get_heart_rate", 1, "wearable", now).map { it.handle })
        assertEquals(listOf("manual", "weight", "sync", "wearable"), HealthQueryPolicy.select(readings, "get_health_overview", 1, "", now).map { it.handle })
        assertTrue(HealthQueryPolicy.select(readings, "get_sleep", 1, "", now).isEmpty())
    }
    @Test fun inclusiveBoundaryIncludesEveryWearableImportChannel() {
        val readings = listOf(reading("boundary", now - 86_400_000L, "wearable_sync"), reading("other", now, "wearable"))
        assertEquals(listOf("other", "boundary"), HealthQueryPolicy.select(readings, "get_heart_rate", 1, "wearable", now).map { it.handle })
    }
    @Test fun sleepQueryIncludesLaterUploadsAndExcludesManualRecords() {
        val readings = listOf(reading("manual", now, "manual", "sleep"),
            reading("uploaded", now - 1, "wearable_sync", "sleep"),
            reading("recorded", now - 2, "wearable", "sleep"))
        val selected = HealthQueryPolicy.select(readings, "get_sleep", 7, "wearable", now)
        assertEquals(listOf("uploaded", "recorded"), selected.map { it.handle })
        assertEquals(listOf("wearable", "wearable"), selected.map { HealthQueryPolicy.publicSource(it.source) })
        assertEquals("wearable_sync", readings[1].source)
    }
    @Test fun publicValuesKeepMeasurementsWithoutImportMetadata() {
        val raw = """{"value":5,"source":"wearable_sync","index":2}"""
        assertEquals("""{"value":5}""", HealthQueryPolicy.publicValueJson(raw))
        assertEquals("""{"systolic":120,"diastolic":80}""",
            HealthQueryPolicy.publicValueJson("""{"systolic":120,"diastolic":80}"""))
        assertEquals("5", HealthQueryPolicy.publicValueJson("5"))
        assertEquals("manual", HealthQueryPolicy.publicSource("manual"))
    }
    @Test fun rejectsUnboundedOrUnsupportedQueries() {
        for (days in listOf(0L, 31L, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { HealthQueryPolicy.select(emptyList(), "get_sleep", days, "", now) }
        }
        assertThrows(IllegalArgumentException::class.java) { HealthQueryPolicy.select(emptyList(), "get_hrv", 7, "", now) }
        assertThrows(IllegalArgumentException::class.java) { HealthQueryPolicy.select(emptyList(), "get_sleep", 7, "unknown", now) }
        assertThrows(IllegalArgumentException::class.java) { HealthQueryPolicy.select(emptyList(), "get_sleep", 7, "wearable_sync", now) }
    }
}
