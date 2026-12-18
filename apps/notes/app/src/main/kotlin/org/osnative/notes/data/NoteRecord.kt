package org.osnative.notes.data

import org.json.JSONArray
import org.json.JSONObject

data class NoteRecord(
    val entityId: String,
    val title: String,
    val content: String,
    val tags: List<String>,
    val pinned: Boolean,
    val deleted: Boolean,
    val resourceVersion: Int,
    val createdDate: Long,
    val modifiedDate: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("entityName", "Note")
        .put("entityId", entityId)
        .put("title", title)
        .put("content", content)
        .put("tags", JSONArray(tags))
        .put("pinned", pinned)
        .put("deleted", deleted)
        .put("resourceVersion", resourceVersion)
        .put("createdDate", createdDate)
        .put("modifiedDate", modifiedDate)
}

data class NoteOperation(
    val operationId: String,
    val operationType: String,
    val fingerprint: String,
    val resultJson: String,
    val actor: String,
    val committedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("operation_id", operationId)
        .put("found", true)
        .put("operation_type", operationType)
        .put("actor", actor)
        .put("committed_at", committedAt)
        .put("result", JSONObject(resultJson))
}
