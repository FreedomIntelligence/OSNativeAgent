package com.dynamicworld.healthmanager.domain

import androidx.room.withTransaction
import com.dynamicworld.healthmanager.database.HealthDatabase
import com.dynamicworld.healthmanager.database.HealthSummary
import com.dynamicworld.healthmanager.database.ScopedHandle
import com.google.gson.Gson

object HealthSummarySnapshotService {
    suspend fun create(db: HealthDatabase, summary: HealthSummary): HealthSummary = db.withTransaction {
        require(summary.handle.isNotBlank()) { "Summary handle is required" }
        require(db.healthSummaryDao().getByHandle(summary.handle) == null) { "Summary already exists" }
        val fields = Gson().fromJson(summary.fields_json, Array<String>::class.java).toSet()
        val body = HealthSummaryBody.render(fields, summary.date_range, summary.created_at,
            db.vitalReadingDao().getAll(), db.medicationDao().getAll(), db.healthProfileDao().latest())
        val snapshot = summary.copy(body_text = body)
        val summaryId = db.healthSummaryDao().insert(snapshot)
        db.scopedHandleDao().insert(ScopedHandle(summary.handle, "health_summary", summaryId))
        snapshot.copy(summary_id = summaryId)
    }

    fun bodyForSharing(summary: HealthSummary): String {
        require(summary.body_text.isNotBlank()) { "Legacy summary has no saved body; generate a new summary" }
        return summary.body_text
    }
}
