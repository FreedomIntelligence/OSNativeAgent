package org.osnative.agent.storage

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.security.SecureSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

data class ArtifactRecord(
    val handle: String,
    val sessionId: String,
    val kind: String,
    val mime: String,
    val locator: String,
    val purpose: String,
    val expiresAt: Long,
    val leaseBootId: String,
    val leaseExpiresElapsed: Long,
    val leaseTtlMs: Long,
)

class ArtifactStore(
    private val context: Context,
    private val secure: SecureSettings,
) {
    private val preferences = context.getSharedPreferences("osnative-artifacts", Context.MODE_PRIVATE)
    private val root = File(context.filesDir, "artifacts").apply { mkdirs() }
    private val infraClock = InfraClock(context)

    fun registerUri(sessionId: String, uri: Uri, mime: String, purpose: String, ttlMs: Long = DEFAULT_TTL): ArtifactRecord {
        val record = ArtifactRecord(
            handle = "img_${UUID.randomUUID()}", sessionId = sessionId, kind = "uri", mime = mime,
            locator = uri.toString(), purpose = purpose.take(500), expiresAt = System.currentTimeMillis() + ttlMs,
            leaseBootId = infraClock.bootId, leaseExpiresElapsed = infraClock.nowElapsed() + ttlMs, leaseTtlMs = ttlMs,
        )
        persist(record)
        return record
    }

    fun write(sessionId: String, name: String, mime: String, bytes: ByteArray, purpose: String = "sandbox", ttlMs: Long = DEFAULT_TTL): ArtifactRecord {
        require(bytes.size <= MAX_BYTES) { "artifact exceeds size limit" }
        val handle = "art_${UUID.randomUUID()}"
        val file = File(root, handle)
        file.outputStream().use { it.write(bytes) }
        val record = ArtifactRecord(
            handle, sessionId, "file", mime.take(120), file.name, purpose.take(500), System.currentTimeMillis() + ttlMs,
            infraClock.bootId, infraClock.nowElapsed() + ttlMs, ttlMs,
        )
        persist(record.copy(locator = file.name))
        return record
    }

    fun resolve(sessionId: String, handle: String): ArtifactRecord {
        val encoded = preferences.getString(handle, null) ?: throw IllegalArgumentException("unknown artifact handle")
        val value = JSONObject(secure.decrypt(encoded))
        var record = recordFromValue(value)
        require(record.sessionId == sessionId) { "artifact belongs to another Session" }
        if (record.leaseBootId != infraClock.bootId) {
            val ttl = record.leaseTtlMs.coerceIn(1_000L, MAX_TTL)
            record = record.copy(
                expiresAt = System.currentTimeMillis() + ttl,
                leaseBootId = infraClock.bootId,
                leaseExpiresElapsed = infraClock.nowElapsed() + ttl,
                leaseTtlMs = ttl,
            )
            persist(record)
        }
        if (record.leaseExpiresElapsed <= infraClock.nowElapsed()) {
            dispose(sessionId, handle)
            throw IllegalArgumentException("artifact handle expired")
        }
        val remaining = (record.leaseExpiresElapsed - infraClock.nowElapsed()).coerceAtLeast(0L)
        return record.copy(expiresAt = System.currentTimeMillis() + remaining)
    }

    fun read(sessionId: String, handle: String, maxBytes: Int = MAX_BYTES): ByteArray {
        val record = resolve(sessionId, handle)
        val bytes = when (record.kind) {
            "uri" -> {
                val uri = Uri.parse(record.locator)
                val stream = if (uri.scheme == "file") SharedStorageAccess(context).requireFile(uri).inputStream()
                    else context.contentResolver.openInputStream(uri)
                stream?.use { it.readNBytes(maxBytes + 1) }
                    ?: throw IllegalStateException("selected content is unavailable")
            }
            "file" -> File(root, record.locator).inputStream().use { it.readNBytes(maxBytes + 1) }
            else -> throw IllegalStateException("unknown artifact kind")
        }
        require(bytes.size <= maxBytes) { "artifact exceeds read limit" }
        return bytes
    }

    fun image(sessionId: String, handle: String, maxDimension: Int, regions: List<Rect> = emptyList()): JSONObject {
        val source = read(sessionId, handle, MAX_IMAGE_SOURCE_BYTES)
        var bitmap = BitmapFactory.decodeByteArray(source, 0, source.size)?.copy(Bitmap.Config.ARGB_8888, true)
            ?: throw IllegalArgumentException("artifact is not a supported raster image")
        if (regions.isNotEmpty()) {
            val canvas = Canvas(bitmap)
            val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
            regions.forEach { canvas.drawRect(it, paint) }
        }
        val bound = maxDimension.coerceIn(256, 1_600)
        if (bitmap.width > bound || bitmap.height > bound) {
            val scale = minOf(bound.toFloat() / bitmap.width, bound.toFloat() / bitmap.height)
            bitmap = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt(), (bitmap.height * scale).toInt(), true)
        }
        var quality = 82
        var encoded: ByteArray
        do {
            encoded = ByteArrayOutputStream().use { output -> bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output); output.toByteArray() }
            quality -= 10
        } while (encoded.size > 280 * 1024 && quality >= 42)
        require(encoded.size <= 300 * 1024) { "image exceeds model attachment limit" }
        return JSONObject()
            .put("masked_regions", regions.size)
            .put("_osa_image", JSONObject()
                .put("media_type", "image/jpeg")
                .put("data_base64", Base64.encodeToString(encoded, Base64.NO_WRAP))
                .put("sha256", JsonSupport.sha256(encoded))
                .put("width", bitmap.width)
                .put("height", bitmap.height))
    }

    fun list(sessionId: String): JSONArray = JSONArray().apply {
        for ((handle, encrypted) in preferences.all) {
            val raw = encrypted as? String ?: continue
            runCatching { JSONObject(secure.decrypt(raw)) }.getOrNull()?.let { value ->
                if (value.optString("session_id") == sessionId) runCatching { resolve(sessionId, handle) }.getOrNull()?.let { record ->
                    put(JSONObject()
                        .put("artifact_handle", handle)
                        .put("mime", record.mime)
                        .put("purpose", record.purpose)
                        .put("expires_at", record.expiresAt))
                }
            }
        }
    }

    fun dispose(sessionId: String, handle: String): Boolean {
        val record = runCatching { resolveWithoutExpiry(sessionId, handle) }.getOrNull() ?: return false
        if (record.kind == "file") File(root, record.locator).delete()
        preferences.edit().remove(handle).commit()
        return true
    }

    fun disposeAll(sessionId: String) {
        val handles = list(sessionId).let { array -> (0 until array.length()).map { array.getJSONObject(it).getString("artifact_handle") } }
        handles.forEach { dispose(sessionId, it) }
    }

    fun clearAll() {
        root.listFiles().orEmpty().forEach { file -> if (file.isFile) file.delete() }
        preferences.edit().clear().commit()
    }

    private fun persist(record: ArtifactRecord) {
        val value = JSONObject()
            .put("handle", record.handle).put("session_id", record.sessionId).put("kind", record.kind)
            .put("mime", record.mime).put("locator", record.locator).put("purpose", record.purpose).put("expires_at", record.expiresAt)
            .put("lease_boot_id", record.leaseBootId).put("lease_expires_elapsed", record.leaseExpiresElapsed)
            .put("lease_ttl_ms", record.leaseTtlMs)
        preferences.edit().putString(record.handle, secure.encrypt(value.toString())).commit()
    }

    private fun resolveWithoutExpiry(sessionId: String, handle: String): ArtifactRecord {
        val value = JSONObject(secure.decrypt(preferences.getString(handle, null) ?: throw IllegalArgumentException("unknown handle")))
        require(value.getString("session_id") == sessionId) { "artifact belongs to another Session" }
        return recordFromValue(value)
    }

    private fun recordFromValue(value: JSONObject): ArtifactRecord {
        val ttl = value.optLong("lease_ttl_ms", DEFAULT_TTL).coerceIn(1_000L, MAX_TTL)
        return ArtifactRecord(
            value.getString("handle"), value.getString("session_id"), value.getString("kind"),
            value.getString("mime"), value.getString("locator"), value.getString("purpose"), value.getLong("expires_at"),
            value.optString("lease_boot_id", infraClock.bootId),
            value.optLong("lease_expires_elapsed", infraClock.nowElapsed() + ttl),
            ttl,
        )
    }

    companion object {
        private const val MAX_BYTES = 512 * 1024
        private const val MAX_IMAGE_SOURCE_BYTES = 12 * 1024 * 1024
        private const val DEFAULT_TTL = 30 * 60 * 1000L
        private const val MAX_TTL = 24 * 60 * 60_000L
    }
}
