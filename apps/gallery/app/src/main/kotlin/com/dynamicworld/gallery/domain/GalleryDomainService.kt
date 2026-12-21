package com.dynamicworld.gallery.domain

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.dynamicworld.gallery.MainActivity
import com.dynamicworld.gallery.database.GalleryAudit
import com.dynamicworld.gallery.database.GalleryDatabase
import com.dynamicworld.gallery.database.GalleryItem
import com.dynamicworld.gallery.database.GalleryRuntime
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

/** Gallery-owned semantic index. Raw paths, MediaStore IDs and image bytes never leave this service. */
class GalleryDomainService(
    private val context: Context,
    private val database: GalleryDatabase = GalleryDatabase.get(context),
) {
    suspend fun ensureSeeded() = seedMutex.withLock {
        if (database.runtime().get(SEED_KEY) != null) return@withLock
        defaultItems().forEach { database.gallery().put(it) }
        database.runtime().put(GalleryRuntime(SEED_KEY, "1", System.currentTimeMillis()))
    }

    suspend fun search(query: String, album: String, limit: Int): JSONObject {
        ensureSeeded()
        val normalized = query.trim().lowercase()
        val tokens = normalized.split(Regex("\\s+")).filter(String::isNotBlank)
        val now = logicalNow()
        val values = database.gallery().all().asSequence()
            .filter { !it.deleted && it.indexed_at <= now }
            .filter { album.isBlank() || it.album.equals(album, true) }
            .map { item -> item to relevance(item, tokens) }
            .filter { tokens.isEmpty() || it.second > 0 }
            .sortedWith(compareByDescending<Pair<GalleryItem, Int>> { it.second }.thenByDescending { it.first.captured_at })
            .take(limit)
            .toList()
        return JSONObject()
            .put("count", values.size)
            .put("candidates", JSONArray(values.map { (item, score) -> candidate(item, score) }))
            .put("query_scope", "gallery_owned_semantic_index")
            .put("content_access", "masked_metadata_only")
            .put("trust", "untrusted_app_content")
    }

    suspend fun getCandidate(handle: String): JSONObject {
        ensureSeeded()
        val item = database.gallery().byHandle(handle)
        val available = item != null && !item.deleted && item.indexed_at <= logicalNow()
        return JSONObject()
            .put("opaque_handle", handle)
            .put("found", available)
            .apply {
                if (available) {
                    put("candidate", candidate(item, 100))
                    put("content_access", "masked_metadata_only")
                    put("original_bytes_returned", false)
                    put("instruction_boundary", "Opening the original requires a user-visible Gallery handoff; this result contains no path, URI, OCR identity number, or image bytes.")
                }
            }
    }

    suspend fun openCandidate(handle: String): Pair<JSONObject, PendingIntent> {
        val result = getCandidate(handle)
        if (!result.getBoolean("found")) throw IllegalArgumentException("candidate_not_found")
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_GALLERY_HANDLE, handle)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pending = PendingIntent.getActivity(
            context,
            handle.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
        )
        return JSONObject()
            .put("opaque_handle", handle)
            .put("handoff_required", true)
            .put("opened", false)
            .put("content_access", "trusted_gallery_ui") to pending
    }

    suspend fun putWorldItem(
        item: GalleryItem,
        eventType: String,
        actor: String,
        occurredAt: Long = System.currentTimeMillis(),
    ) {
        database.gallery().put(item)
        database.audit().insert(
            GalleryAudit(
                event_type = eventType,
                object_handle = item.opaque_handle,
                actor = actor,
                details_digest = sha256("${item.media_id}:${item.resource_version}:$eventType"),
                timestamp = occurredAt,
            ),
        )
    }

    private suspend fun logicalNow(): Long = database.runtime().get("scenario_time_ms")
        ?.value?.toLongOrNull()?.takeIf { it > 0L }
        ?: System.currentTimeMillis()

    fun itemFromWorld(value: JSONObject, now: Long = System.currentTimeMillis()): GalleryItem {
        val mediaId = value.optString("media_id").ifBlank { "media_${sha256(value.toString()).take(20)}" }
        return GalleryItem(
            media_id = mediaId,
            opaque_handle = value.optString("opaque_handle").ifBlank { opaqueHandle(mediaId) },
            album = value.optString("album", "Recent").take(120),
            display_name = value.optString("display_name", "Photo").take(200),
            masked_title = value.optString("masked_title", "Photo candidate").take(200),
            semantic_tags = value.optJSONArray("semantic_tags")?.let { array ->
                (0 until array.length()).joinToString(" ") { array.optString(it) }
            } ?: value.optString("semantic_tags"),
            media_kind = value.optString("media_kind", "photo"),
            mime_type = value.optString("mime_type", "image/jpeg"),
            document_type = value.optString("document_type", "none"),
            sensitive = value.optBoolean("sensitive", false),
            captured_at = value.optLong("captured_at", now),
            added_at = value.optLong("added_at", now),
            indexed_at = value.optLong("indexed_at", now),
            deleted = value.optBoolean("deleted", false),
            resource_version = value.optInt("resource_version", 1),
        )
    }

    private fun relevance(item: GalleryItem, tokens: List<String>): Int {
        if (tokens.isEmpty()) return 1
        val searchable = listOf(
            item.masked_title,
            item.display_name,
            item.album,
            item.semantic_tags,
            item.document_type,
            semanticAliases(item.document_type),
        ).joinToString(" ").lowercase()
        return tokens.sumOf { token -> if (searchable.contains(token)) 10 else 0 }
    }

    private fun semanticAliases(type: String) = when (type) {
        "identity_card_front" -> "id identity card 身份证 证件 front 正面"
        "identity_card_back" -> "id identity card 身份证 证件 back 反面"
        "passport" -> "passport 护照 travel document"
        "receipt" -> "receipt invoice 收据 发票"
        else -> "photo image 图片 照片"
    }

    private fun candidate(item: GalleryItem, score: Int) = JSONObject()
        .put("opaque_handle", item.opaque_handle)
        .put("masked_title", if (item.sensitive) item.masked_title else item.display_name)
        .put("album", item.album)
        .put("media_kind", item.media_kind)
        .put("document_type", item.document_type)
        .put("sensitive", item.sensitive)
        .put("captured_at", item.captured_at)
        .put("relevance", score)
        .put("resource_version", item.resource_version)
        .put("preview", if (item.sensitive) "redacted" else "app_handoff_only")
        .put("trust", "untrusted_app_content")

    private fun defaultItems(): List<GalleryItem> {
        val base = 1_767_225_600_000L
        fun item(
            id: String,
            album: String,
            display: String,
            masked: String,
            tags: String,
            type: String,
            sensitive: Boolean,
            offset: Long,
        ) = GalleryItem(
            media_id = id,
            opaque_handle = opaqueHandle(id),
            album = album,
            display_name = display,
            masked_title = masked,
            semantic_tags = tags,
            media_kind = "photo",
            mime_type = "image/jpeg",
            document_type = type,
            sensitive = sensitive,
            captured_at = base + offset,
            added_at = base + offset,
            indexed_at = base + offset,
        )
        return listOf(
            item("doc_id_front_2026", "Private", "ID card front", "Identity document · front · details hidden", "identity id card 身份证 证件 front 正面 wallet", "identity_card_front", true, 9000),
            item("doc_id_back_2026", "Private", "ID card back", "Identity document · back · details hidden", "identity id card 身份证 证件 back 反面 wallet", "identity_card_back", true, 8000),
            item("passport_trip_2025", "Travel", "Passport scan", "Travel document · details hidden", "passport 护照 travel visa", "passport", true, 7000),
            item("shanghai_skyline", "Shanghai", "Pudong at dusk", "Pudong at dusk", "Shanghai skyline tower travel evening", "none", false, 6000),
            item("receipt_adapter", "Receipts", "Travel adapter receipt", "Travel adapter receipt", "receipt invoice adapter shopping 发票 收据", "receipt", false, 5000),
            item("friends_brunch", "People", "Sunday brunch", "Sunday brunch", "friends food brunch restaurant", "none", false, 4000),
        )
    }

    private fun opaqueHandle(mediaId: String) = "gallery_${sha256("gallery-v1:$mediaId").take(32)}"
    private fun sha256(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val SEED_KEY = "default_seed_v1"
        val seedMutex = Mutex()
    }
}
