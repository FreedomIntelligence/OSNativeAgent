package com.dynamicworld.email.attachments

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.dynamicworld.email.domain.EmailRepository
import java.io.FileNotFoundException

/** Private by default; callers need a read grant for the specific attachment URI. */
class PublicAttachmentProvider : ContentProvider() {
    override fun onCreate() = true
    private fun repository() = EmailRepository.get(requireNotNull(context))
    private fun attachmentId(uri: Uri): String {
        require(uri.authority == "com.dynamicworld.email.attachments" && uri.pathSegments.size == 1) { "invalid attachment URI" }
        return uri.pathSegments.single().also { require(Regex("[A-Za-z0-9_-]{1,160}").matches(it)) { "invalid attachment id" } }
    }
    override fun getType(uri: Uri): String? = repository().publicAttachmentMetadata(attachmentId(uri))?.optString("mimeType")
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val metadata = repository().publicAttachmentMetadata(attachmentId(uri)) ?: throw FileNotFoundException("attachment is not available")
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply { addRow(columns.map {
            when (it) { OpenableColumns.DISPLAY_NAME -> metadata.getString("filename"); OpenableColumns.SIZE -> metadata.getLong("size"); else -> null }
        }) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r") { "attachments are read-only" }
        val file = repository().publicAttachmentFile(attachmentId(uri)) ?: throw FileNotFoundException("attachment is not available")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException("read-only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException("read-only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = throw UnsupportedOperationException("read-only")
}
