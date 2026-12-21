package org.osnative.collections.data

import org.json.JSONObject

data class CollectionRecord(
    val itemId: String,
    val dataType: String,
    val content: String,
    val uri: String,
    val title: String,
    val description: String,
    val label: String,
    val linkTitle: String,
    val linkUrl: String,
    val sourceAppBundleName: String,
    val resourceVersion: Int,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("itemId", itemId)
        .put("dataType", dataType)
        .put("content", content)
        .put("uri", uri)
        .put("title", title)
        .put("description", description)
        .put("label", label)
        .put("linkTitle", linkTitle)
        .put("linkUrl", linkUrl)
        .put("sourceAppBundleName", sourceAppBundleName)
        .put("resourceVersion", resourceVersion)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
}

data class CollectionOperation(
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
