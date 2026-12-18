package org.osnative.notes.domain

import com.dynamicworld.search.KeywordSearch

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.notes.NoteContract
import org.osnative.notes.data.NoteOperation
import org.osnative.notes.data.NoteRecord
import org.osnative.notes.data.NoteStore
import java.security.MessageDigest
import java.util.UUID

/** UI, AppFunctions and the frozen system-tool binding share this mutation path. */
class NoteDomainService(
    context: Context,
    private val store: NoteStore = NoteStore.get(context),
) {
    private val appContext = context.applicationContext

    fun list(query: String = ""): List<NoteRecord> {
        return store.list().filter { note ->
            KeywordSearch.matches(query, listOf(note.title, note.content, note.tags.joinToString(" ")), compactCompatibility = true)
        }
    }

    fun get(entityId: String): NoteRecord? = store.get(entityId)?.takeUnless(NoteRecord::deleted)

    fun create(arguments: JSONObject, operationId: String, actor: String): JSONObject = mutate {
        val fingerprint = fingerprint(NoteContract.CREATE_NOTE, arguments)
        replay(operationId, fingerprint)?.let { return@mutate it }
        val now = System.currentTimeMillis()
        val note = NoteRecord(
            entityId = "n_" + UUID.randomUUID().toString().replace("-", ""),
            title = arguments.getString("title").take(MAX_TITLE),
            content = arguments.getString("content").take(MAX_CONTENT),
            tags = parseTags(arguments.opt("tags")),
            pinned = arguments.optBoolean("pinned", false),
            deleted = false,
            resourceVersion = 1,
            createdDate = now,
            modifiedDate = now,
        )
        store.insert(note)
        val result = note.toJson()
        commit(operationId, NoteContract.CREATE_NOTE, fingerprint, result, actor)
        result
    }

    fun search(arguments: JSONObject): JSONObject? {
        val notes = list(arguments.getString("query"))
        return if (notes.isEmpty()) null else JSONObject()
            .put("count", notes.size)
            .put("items", JSONArray(notes.map(NoteRecord::toJson)))
    }

    /** Frozen modify_note semantics append text; it never silently replaces content. */
    fun append(arguments: JSONObject, operationId: String, actor: String): JSONObject? = mutate {
        val fingerprint = fingerprint(NoteContract.MODIFY_NOTE, arguments)
        replay(operationId, fingerprint)?.let { return@mutate it }
        val entityId = arguments.getString("entityId").take(200)
        val original = store.get(entityId)?.takeUnless(NoteRecord::deleted) ?: return@mutate null
        val text = arguments.getString("text").take(MAX_CONTENT)
        val combined = if (original.content.isEmpty()) text else original.content + "\n" + text
        require(combined.length <= MAX_CONTENT) { "appended note content exceeds $MAX_CONTENT characters" }
        val updated = original.copy(
            content = combined,
            resourceVersion = original.resourceVersion + 1,
            modifiedDate = System.currentTimeMillis(),
        )
        check(store.update(updated)) { "note disappeared during append" }
        val result = updated.toJson()
        commit(operationId, NoteContract.MODIFY_NOTE, fingerprint, result, actor)
        result
    }

    fun updateFromUi(
        entityId: String,
        title: String,
        content: String,
        tags: List<String>,
        pinned: Boolean,
        operationId: String,
        expectedVersion: Int,
    ): NoteRecord? = mutate {
        val arguments = JSONObject()
            .put("entityId", entityId)
            .put("title", title)
            .put("content", content)
            .put("tags", JSONArray(tags))
            .put("pinned", pinned)
            .put("expectedVersion", expectedVersion)
        val fingerprint = fingerprint(UI_UPDATE, arguments)
        replay(operationId, fingerprint)?.let { return@mutate fromJson(it) }
        val original = store.get(entityId)?.takeUnless(NoteRecord::deleted) ?: return@mutate null
        check(original.resourceVersion == expectedVersion) {
            "This note changed while you were editing. Your draft is still here. Copy your changes, then reopen the latest note before saving."
        }
        val updated = original.copy(
            title = title.take(MAX_TITLE),
            content = content.take(MAX_CONTENT),
            tags = cleanTags(tags),
            pinned = pinned,
            resourceVersion = original.resourceVersion + 1,
            modifiedDate = System.currentTimeMillis(),
        )
        check(store.update(updated)) { "note disappeared during update" }
        commit(operationId, UI_UPDATE, fingerprint, updated.toJson(), "ui")
        updated
    }

    fun setPinned(entityId: String, pinned: Boolean, operationId: String): NoteRecord? = mutate {
        val arguments = JSONObject().put("entityId", entityId).put("pinned", pinned)
        val fingerprint = fingerprint(UI_PIN, arguments)
        replay(operationId, fingerprint)?.let { return@mutate fromJson(it) }
        val current = store.get(entityId)?.takeUnless(NoteRecord::deleted) ?: return@mutate null
        val updated = if (current.pinned == pinned) current else current.copy(
            pinned = pinned,
            resourceVersion = current.resourceVersion + 1,
            modifiedDate = System.currentTimeMillis(),
        )
        if (updated != current) check(store.update(updated)) { "note disappeared during pin" }
        commit(operationId, UI_PIN, fingerprint, updated.toJson(), "ui")
        updated
    }

    fun deleteFromUi(entityId: String, operationId: String): Boolean = mutate {
        val arguments = JSONObject().put("entityId", entityId)
        val fingerprint = fingerprint(UI_DELETE, arguments)
        replay(operationId, fingerprint)?.let { return@mutate it.optBoolean("deleted") }
        if (!store.delete(entityId)) return@mutate false
        val result = JSONObject().put("entityId", entityId).put("deleted", true)
        commit(operationId, UI_DELETE, fingerprint, result, "ui")
        true
    }

    fun operation(operationId: String): JSONObject = store.operation(operationId)?.toJson()
        ?: JSONObject().put("operation_id", operationId).put("found", false)

    fun reset() = mutate {
        store.clear()
    }

    fun readback(): JSONObject {
        val notes = store.list(includeDeleted = true)
        return JSONObject().put("count", notes.size).put("notes", JSONArray(notes.map(NoteRecord::toJson)))
    }

    fun newUiOperationId(prefix: String): String = "ui_" + prefix + "_" + UUID.randomUUID()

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
        store.putOperation(NoteOperation(
            operationId = operationId,
            operationType = operationType,
            fingerprint = fingerprint,
            resultJson = result.toString(),
            actor = actor.take(200),
            committedAt = System.currentTimeMillis(),
        ))
    }

    private fun parseTags(raw: Any?): List<String> = when (raw) {
        null, JSONObject.NULL -> emptyList()
        is JSONArray -> List(raw.length()) { raw.get(it).toString() }
        is String -> runCatching { JSONArray(raw) }.getOrNull()?.let { array ->
            List(array.length()) { array.get(it).toString() }
        } ?: raw.split(',')
        else -> listOf(raw.toString())
    }.let(::cleanTags)

    private fun cleanTags(tags: List<String>): List<String> = tags
        .map(String::trim)
        .filter(String::isNotBlank)
        .map { it.take(40) }
        .distinct()
        .take(20)

    private fun fromJson(value: JSONObject): NoteRecord = NoteRecord(
        entityId = value.getString("entityId"),
        title = value.getString("title"),
        content = value.getString("content"),
        tags = value.getJSONArray("tags").let { array -> List(array.length()) { array.getString(it) } },
        pinned = value.getBoolean("pinned"),
        deleted = value.getBoolean("deleted"),
        resourceVersion = value.getInt("resourceVersion"),
        createdDate = value.getLong("createdDate"),
        modifiedDate = value.getLong("modifiedDate"),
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

    private fun notifyChanged() = appContext.contentResolver.notifyChange(NoteContract.STATE_URI, null)

    companion object {
        private const val MAX_TITLE = 500
        private const val MAX_CONTENT = 64_000
        private const val UI_UPDATE = "ui_update_note"
        private const val UI_PIN = "ui_pin_note"
        private const val UI_DELETE = "ui_delete_note"
    }
}
