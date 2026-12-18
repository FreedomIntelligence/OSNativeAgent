package org.osnative.agent.systemtools

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.storage.SharedStorageAccess
import java.io.File
import java.nio.file.Files
import java.text.Normalizer

/** Reads only what the calling App can access. SAF grants remain Android-owned. */
class DocumentFileAccess(private val context: Context) {
    fun search(query: String): JSONObject {
        val needle = normalize(query)
        val items = linkedMapOf<String, JSONObject>()
        val sources = JSONArray()
        val issues = JSONArray()
        val shared = SharedStorageAccess(context)
        val sharedGranted = shared.granted
        val sharedRoots = JSONArray()
        val grants = context.contentResolver.persistedUriPermissions.filter { it.isReadPermission }
        // Reserve work for every authorized source; a large MediaStore must not
        // consume the entire scan budget before granted documents are queried.
        val sourceScanLimit = maxOf(1, MAX_SCANNED / (grants.size + 1))
        var inspected = 0
        var truncated = false
        fun accept(item: JSONObject) {
            if (needle.isNotEmpty() && listOf("fileName", "path", "mimeType", "suffix")
                    .none { normalize(item.optString(it)).contains(needle) }) return
            val uri = Uri.parse(item.getString("uri"))
            val key = if (item.optString("source") == "document_provider") runCatching {
                "document:${uri.authority}:${DocumentsContract.getDocumentId(uri)}"
            }.getOrDefault(uri.toString()) else uri.toString()
            if (items.size < MAX_RESULTS || key in items) items[key] = item else truncated = true
        }
        fun failure(source: String, error: Exception) {
            issues.put(JSONObject().put("source", source).put("reason",
                if (error is SecurityException) "access_unavailable" else "provider_query_failed"))
        }
        if (sharedGranted) {
            sources.put("mounted_shared_storage")
            try {
                val paths = shared.paths()
                val queue = ArrayDeque<File>()
                paths.roots.forEach { root -> sharedRoots.put(root.path); queue.add(root) }
                val visited = hashSetOf<String>()
                while (queue.isNotEmpty()) {
                    if (inspected >= sourceScanLimit || items.size >= MAX_RESULTS) { truncated = true; break }
                    val parent = queue.removeFirst().canonicalFile
                    if (!visited.add(parent.path)) continue
                    try {
                        Files.newDirectoryStream(parent.toPath()).use { children ->
                            for (child in children) {
                                if (inspected++ >= sourceScanLimit || items.size >= MAX_RESULTS) { truncated = true; break }
                                val file = child.toFile().canonicalFile
                                if (!paths.contains(file)) continue
                                if (file.isDirectory) queue.add(file)
                                else if (file.isFile) {
                                    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                                        file.extension.lowercase(java.util.Locale.ROOT)) ?: "application/octet-stream"
                                    accept(metadata(Uri.fromFile(file), file.name, mime, file.length(), file.lastModified(),
                                        "shared_storage_filesystem", file.path))
                                }
                            }
                        }
                    } catch (error: Exception) { failure("mounted_shared_storage", error) }
                }
            } catch (error: Exception) { failure("mounted_shared_storage", error) }
        } else {
        val media = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
        sources.put("app_visible_mediastore")
        try {
            val columns = arrayOf("_id", "_display_name", "mime_type", "_size", "date_added", "date_modified", "relative_path")
            context.contentResolver.query(media, columns, null, null, "date_modified DESC")?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (inspected++ >= sourceScanLimit || items.size >= MAX_RESULTS) { truncated = true; break }
                    val name = cursor.getString(1).orEmpty()
                    val mime = cursor.getString(2).orEmpty()
                    if (mime.isBlank()) continue // MediaStore also indexes directories.
                    val uri = ContentUris.withAppendedId(media, cursor.getLong(0))
                    accept(metadata(uri, name, mime, cursor.getLong(3), cursor.getLong(5) * 1000,
                        "mediastore", cursor.getString(6).orEmpty() + name)
                        .put("entityId", cursor.getLong(0).toString()).put("createdAt", cursor.getLong(4) * 1000))
                }
            } ?: throw IllegalStateException("null MediaStore cursor")
        } catch (error: Exception) { failure("app_visible_mediastore", error) }
        }

        for (grant in grants) {
            inspected = 0
            val root = grant.uri
            val source = if (DocumentsContract.isTreeUri(root)) "granted_document_tree" else "granted_document"
            sources.put(source)
            if (items.size >= MAX_RESULTS) { truncated = true; break }
            try {
                if (!DocumentsContract.isTreeUri(root)) {
                    context.contentResolver.query(root, DOCUMENT_COLUMNS, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) { inspected++; accept(document(cursor, root)) }
                    } ?: throw IllegalStateException("null document cursor")
                    continue
                }
                val queue = ArrayDeque<String>()
                val visited = hashSetOf<String>()
                queue.add(DocumentsContract.getTreeDocumentId(root))
                while (queue.isNotEmpty()) {
                    if (items.size >= MAX_RESULTS || inspected >= sourceScanLimit) { truncated = true; break }
                    val parent = queue.removeFirst()
                    if (!visited.add(parent)) continue
                    val children = DocumentsContract.buildChildDocumentsUriUsingTree(root, parent)
                    context.contentResolver.query(children, DOCUMENT_COLUMNS, null, null, null)?.use { cursor ->
                        while (cursor.moveToNext()) {
                            if (inspected++ >= sourceScanLimit || items.size >= MAX_RESULTS) { truncated = true; break }
                            val id = cursor.getString(0)
                            if (cursor.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                                queue.add(id)
                            } else {
                                accept(document(cursor, DocumentsContract.buildDocumentUriUsingTree(root, id)))
                            }
                        }
                    } ?: throw IllegalStateException("null child cursor")
                }
            } catch (error: Exception) { failure(source, error) }
        }
        return JSONObject().put("count", items.size).put("items", JSONArray(items.values.toList()))
            .put("coverage", JSONObject().put("sources", sources).put("device_wide", false)
                .put("complete_within_scope", !truncated && issues.length() == 0)
                .put("truncated", truncated).put("issues", issues)
                .put("shared_roots", sharedRoots)
                .put("excluded", JSONArray(listOf("app_private_storage", "Android/data", "Android/obb", "ungranted_document_providers")))
                .put("query_semantics", "Case-insensitive text match on filename, path, MIME type or suffix; no structured query operators.")
                .put("persisted_read_grants", grants.size))
            .put("access", JSONObject().put("state", if (sharedGranted) "shared_storage" else "scoped")
                .put("all_files_access", sharedGranted)
                .put("description", if (sharedGranted)
                    "Searched actual mounted shared files and user-granted documents. App-private storage remains excluded. Reads recheck Android permission. Permission does not authorize unrelated use or disclosure."
                    else "Only App-visible MediaStore and user-granted documents were searched. An empty result does not establish absence elsewhere. For shared-file management, the user can enable Files access in Agent permissions / Android All files access settings; individual document selection remains available."))
    }

    private fun document(cursor: Cursor, uri: Uri): JSONObject = metadata(
        uri, cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty(),
        if (cursor.isNull(3)) -1 else cursor.getLong(3),
        if (cursor.isNull(4)) 0 else cursor.getLong(4), "document_provider", "",
    ).put("provider_flags", cursor.getLong(5))

    private fun metadata(uri: Uri, name: String, mime: String, size: Long, modified: Long, source: String, path: String) =
        JSONObject().put("entityName", "DeviceFile").put("entityId", uri.toString())
            .put("fileName", name).put("uri", uri.toString()).put("url", uri.toString())
            .put("path", path).put("type", mime.substringBefore('/')).put("mimeType", mime)
            .put("suffix", name.substringAfterLast('.', "")).put("size", if (size < 0) JSONObject.NULL else size)
            .put("modifiedAt", if (modified == 0L) JSONObject.NULL else modified).put("source", source)
            .put("access", JSONObject().put("metadata", "visible").put("content_read", "not_checked")
                .put("authorization_source", if (source == "shared_storage_filesystem") "shared_storage" else source)
                .put("description", "Read using this observed URI; byte access is checked at use time. Shared file URIs require Android All files access; provider URIs require the applicable provider permission or document grant."))
            .put("summary", "Visible metadata; byte access is checked when the file is read")

    private fun normalize(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).trim().lowercase(java.util.Locale.ROOT)

    companion object {
        private const val MAX_RESULTS = 200
        private const val MAX_SCANNED = 4000
        private val DOCUMENT_COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_FLAGS,
        )
    }
}
