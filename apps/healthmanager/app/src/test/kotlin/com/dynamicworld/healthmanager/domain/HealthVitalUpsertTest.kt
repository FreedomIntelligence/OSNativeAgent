package com.dynamicworld.healthmanager.domain

import com.dynamicworld.healthmanager.database.VitalReading
import com.dynamicworld.healthmanager.database.VitalReadingDao
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class HealthVitalUpsertTest {
    // Exercise the DAO default method without collapsing storage by handle:
    // plain inserts create distinct primary keys, just like the original Room bug.
    private class MemoryDao : VitalReadingDao {
        val rows = linkedMapOf<Long, VitalReading>()
        private var nextId = 1L
        override suspend fun insert(reading: VitalReading): Long {
            val id = reading.reading_id.takeIf { it > 0 } ?: nextId++
            rows[id] = reading.copy(reading_id = id)
            return id
        }
        override suspend fun getAll() = rows.values.sortedByDescending { it.timestamp }
        override suspend fun getByType(type: String) = getAll().filter { it.type == type }
        override suspend fun getByHandle(handle: String) = rows.values.firstOrNull { it.handle == handle }
        override suspend fun update(reading: VitalReading) { rows[reading.reading_id] = reading }
        override suspend fun delete(reading: VitalReading) { rows.remove(reading.reading_id) }
    }

    @Test
    fun repeatedWorldUpdatesKeepOneRowAndTheSamePrimaryKey() = runBlocking {
        val dao = MemoryDao()
        val original = VitalReading(handle = "wearable_steps", type = "steps", value_json = "{\"value\":4100}", timestamp = 100)
        val id = dao.insert(original)
        val other = dao.insert(original.copy(handle = "manual_steps", source = "manual"))
        assertEquals(id, dao.upsertByHandle(original.copy(value_json = "{\"value\":6200}", timestamp = 200)))
        assertEquals(id, dao.upsertByHandle(original.copy(value_json = "{\"value\":7300}", timestamp = 300)))
        assertEquals(2, dao.rows.size)
        assertEquals("{\"value\":7300}", dao.rows[id]?.value_json)
        assertEquals("{\"value\":4100}", dao.rows[other]?.value_json)
        assertEquals(300L, dao.rows[id]?.timestamp)
    }

    @Test
    fun newHandleCreatesOneNewReading() = runBlocking {
        val dao = MemoryDao()
        val reading = VitalReading(handle = "new_reading", type = "steps", value_json = "{\"value\":1}")
        val id = dao.upsertByHandle(reading)
        assertEquals(id, dao.getByHandle("new_reading")?.reading_id)
        assertEquals(1, dao.rows.size)
    }
}
