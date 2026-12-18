package org.osnative.collections.domain

import com.dynamicworld.search.KeywordSearch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.collections.CollectionContract
import org.osnative.collections.data.CollectionOperation
import org.osnative.collections.data.CollectionRecord
import org.osnative.collections.data.CollectionStore
import java.security.MessageDigest
import java.util.UUID

/** UI, AppFunctions and the frozen system-tool binding share this mutation path. */
class CollectionDomainService(
    context: Context,
    private val store: CollectionStore = CollectionStore.get(context),
) {
    private val appContext = context.applicationContext

    fun list(query: String = "", type: String? = null): List<CollectionRecord> {
        val wantedType = type?.uppercase()?.takeIf(String::isNotBlank)
        return store.list().filter { item ->
            (wantedType == null || item.dataType == wantedType) &&
                KeywordSearch.matches(query, searchable(item), compactCompatibility = true)
        }
    }

    fun get(itemId: String): CollectionRecord? = store.get(itemId)

    fun add(arguments: JSONObject, operationId: String, actor: String): JSONObject = mutate {
        val fingerprint = fingerprint(CollectionContract.ADD_COLLECTION, arguments)
        replay(operationId, fingerprint)?.let { return@mutate it }
        val now = System.currentTimeMillis()
        val dataType = arguments.getString("dataType").trim().uppercase().take(MAX_TYPE)
        require(dataType.isNotBlank()) { "dataType must not be blank" }
        val content = arguments.optString("content").take(MAX_CONTENT)
        val uri = arguments.optString("uri").take(MAX_URI)
        validatePayload(dataType, content, uri)
        val itemId = "col_" + UUID.randomUUID().toString().replace("-", "")
        val title = arguments.optString("title").take(MAX_TITLE)
        val linkUrl = when {
            dataType == "HYPER_LINK" -> content
            uri.isNotBlank() -> uri
            else -> "collection://$itemId"
        }
        val record = CollectionRecord(
            itemId = itemId,
            dataType = dataType,
            content = content,
            uri = uri,
            title = title,
            description = arguments.optString("description").take(2_000),
            label = arguments.optString("label").take(500),
            linkTitle = title,
            linkUrl = linkUrl,
            sourceAppBundleName = arguments.optString("sourceAppBundleName", "OS").take(300),
            resourceVersion = 1,
            createdAt = now,
            updatedAt = now,
        )
        store.insert(record)
        val result = addResult(record)
        commit(operationId, CollectionContract.ADD_COLLECTION, fingerprint, result, actor)
        result
    }

    fun query(arguments: JSONObject): JSONObject? {
        val queryAll = arguments.optString("queryAll").equals("true", ignoreCase = true)
        val query = if (queryAll) "" else arguments.optString("query")
        val items = list(query)
        return if (items.isEmpty()) null else JSONObject()
            .put("count", items.size)
            .put("items", JSONArray(items.map(CollectionRecord::toJson)))
    }

    fun delete(itemIds: List<String>, operationId: String, actor: String): JSONObject? = mutate {
        val cleanIds = itemIds.map(String::trim).filter(String::isNotBlank).map { it.take(200) }.distinct()
        require(cleanIds.isNotEmpty()) { "itemIds must not be empty" }
        val arguments = JSONObject().put("itemIds", JSONArray(cleanIds))
        val fingerprint = fingerprint(CollectionContract.DELETE_COLLECTION, arguments)
        replay(operationId, fingerprint)?.let { return@mutate it }
        val deleted = store.delete(cleanIds)
        if (deleted == 0) return@mutate null
        val result = JSONObject()
            .put("message", "DeleteCollection ")
            .put("result", JSONObject()
                .put("resCode", 0)
                .put("succNum", deleted)
                .put("itemIds", JSONArray(cleanIds)))
        commit(operationId, CollectionContract.DELETE_COLLECTION, fingerprint, result, actor)
        result
    }

    fun updateFromUi(
        itemId: String,
        dataType: String,
        title: String,
        content: String,
        uri: String,
        sourcePackage: String,
        operationId: String,
        expectedVersion: Int,
    ): CollectionRecord? = mutate {
        val normalizedType = dataType.trim().uppercase().take(MAX_TYPE)
        val cleanContent = content.take(MAX_CONTENT)
        val cleanUri = uri.take(MAX_URI)
        validatePayload(normalizedType, cleanContent, cleanUri)
        val arguments = JSONObject()
            .put("itemId", itemId)
            .put("dataType", normalizedType)
            .put("title", title)
            .put("content", cleanContent)
            .put("uri", cleanUri)
            .put("sourceAppBundleName", sourcePackage)
            .put("expectedVersion", expectedVersion)
        val fingerprint = fingerprint(UI_UPDATE, arguments)
        replay(operationId, fingerprint)?.let { return@mutate fromJson(it) }
        val original = store.get(itemId) ?: return@mutate null
        require(original.resourceVersion == expectedVersion) {
            "This saved item changed while you were editing. Your draft is still here. Copy your changes, then reopen the latest item before saving."
        }
        val cleanTitle = title.take(MAX_TITLE)
        val updated = original.copy(
            dataType = normalizedType,
            content = cleanContent,
            uri = cleanUri,
            title = cleanTitle,
            linkTitle = cleanTitle,
            linkUrl = when {
                normalizedType == "HYPER_LINK" -> cleanContent
                cleanUri.isNotBlank() -> cleanUri
                else -> "collection://$itemId"
            },
            sourceAppBundleName = sourcePackage.ifBlank { "OS" }.take(300),
            resourceVersion = original.resourceVersion + 1,
            updatedAt = System.currentTimeMillis(),
        )
        check(store.update(updated)) { "collection disappeared during update" }
        commit(operationId, UI_UPDATE, fingerprint, updated.toJson(), "ui")
        updated
    }

    fun deleteFromUi(itemId: String, operationId: String): Boolean = mutate {
        val arguments = JSONObject().put("itemId", itemId)
        val fingerprint = fingerprint(UI_DELETE, arguments)
        replay(operationId, fingerprint)?.let { return@mutate it.optBoolean("deleted") }
        if (store.delete(listOf(itemId)) == 0) return@mutate false
        val result = JSONObject().put("itemId", itemId).put("deleted", true)
        commit(operationId, UI_DELETE, fingerprint, result, "ui")
        true
    }

    fun operation(operationId: String): JSONObject = store.operation(operationId)?.toJson()
        ?: JSONObject().put("operation_id", operationId).put("found", false)

    fun reset() = mutate {
        store.clear()
    }

    fun readback(): JSONObject {
        val items = store.list()
        return JSONObject().put("count", items.size).put("collections", JSONArray(items.map(CollectionRecord::toJson)))
    }

    fun newUiOperationId(prefix: String): String = "ui_" + prefix + "_" + UUID.randomUUID()

    private fun addResult(record: CollectionRecord): JSONObject = JSONObject()
        .put("message", "AddCollection ")
        .put("result", JSONObject()
            .put("itemResponse", JSONObject()
                .put("appErr", "")
                .put("cloudErr", "not_used")
                .put("succNum", 1))
            .put("message", "")
            .put("resCode", 0)
            .put("itemId", record.itemId)
            .put("item", record.toJson()))

    private fun validatePayload(dataType: String, content: String, uri: String) {
        require(dataType in setOf("TEXT", "HYPER_LINK", "IMAGE", "FILE")) {
            "unsupported collection dataType: $dataType"
        }
        if (dataType in setOf("HYPER_LINK", "TEXT")) require(content.isNotBlank()) { "content is required for $dataType" }
        if (dataType == "HYPER_LINK") require(CollectionLinkPolicy.isWebLink(content)) {
            "Enter a valid web link beginning with http:// or https://"
        }
        if (dataType in setOf("IMAGE", "FILE")) require(uri.isNotBlank()) { "uri is required for $dataType" }
    }

    private fun searchable(item: CollectionRecord): List<String> = listOf(
        item.itemId, item.content, item.uri, item.title, item.description, item.label,
        item.linkTitle, item.linkUrl, item.sourceAppBundleName, item.dataType,
    )

    /** Publish only after the durable entity and operation transaction commits. */
    private fun <T> mutate(block: () -> T): T = store.transaction(block).also { notifyChanged() }

    private fun replay(operationId: String, expectedFingerprint: String): JSONObject? {
        val prior = store.operation(operationId) ?: return null
        require(prior.fingerprint == expectedFingerprint) { "operation id was reused with different arguments" }
        return JSONObject(prior.resultJson)
    }

    private fun commit(
        operationId: String,
        operationType: String,
        fingerprint: String,
        result: JSONObject,
        actor: String,
    ) {
        require(operationId.length in 8..200) { "operation id must contain 8..200 characters" }
        store.putOperation(CollectionOperation(
            operationId = operationId,
            operationType = operationType,
            fingerprint = fingerprint,
            resultJson = result.toString(),
            actor = actor.take(200),
            committedAt = System.currentTimeMillis(),
        ))
    }

    private fun fromJson(value: JSONObject): CollectionRecord = CollectionRecord(
        itemId = value.getString("itemId"),
        dataType = value.getString("dataType"),
        content = value.getString("content"),
        uri = value.getString("uri"),
        title = value.getString("title"),
        description = value.getString("description"),
        label = value.getString("label"),
        linkTitle = value.getString("linkTitle"),
        linkUrl = value.getString("linkUrl"),
        sourceAppBundleName = value.getString("sourceAppBundleName"),
        resourceVersion = value.getInt("resourceVersion"),
        createdAt = value.getLong("createdAt"),
        updatedAt = value.getLong("updatedAt"),
    )

    private fun fingerprint(method: String, arguments: JSONObject): String = MessageDigest.getInstance("SHA-256")
        .digest((method + "\u0000" + canonical(arguments)).toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .joinToString(prefix = "{", postfix = "}") { key -> JSONObject.quote(key) + ":" + canonical(value.get(key)) }
        is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun notifyChanged() = appContext.contentResolver.notifyChange(CollectionContract.STATE_URI, null)

    companion object {
        private const val MAX_TYPE = 40
        private const val MAX_TITLE = 500
        private const val MAX_CONTENT = 32_000
        private const val MAX_URI = 4_000
        private const val UI_UPDATE = "ui_update_collection"
        private const val UI_DELETE = "ui_delete_collection"
    }
}
