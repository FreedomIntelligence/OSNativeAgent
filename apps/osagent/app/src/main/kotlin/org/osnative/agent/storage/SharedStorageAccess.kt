package org.osnative.agent.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import java.io.FileNotFoundException

class SharedStorageAccessException(val code: String, message: String) : SecurityException(message)

/** Uses the App UID and Android's real special-access grant. Never uses shell/root. */
class SharedStorageAccess(private val context: Context) {
    val granted: Boolean get() = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()
    fun paths(): SharedStoragePaths = SharedStoragePaths(
        if (Build.VERSION.SDK_INT >= 30) context.getSystemService(StorageManager::class.java).storageVolumes
            .filter { it.state in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY) }
            .mapNotNull { it.directory }
        else emptyList(),
    )

    fun requireFile(uri: Uri): File {
        if (!granted) throw SharedStorageAccessException("SHARED_STORAGE_ACCESS_REQUIRED",
            "Shared-file access is disabled. The user can enable Files access in Agent permissions / Android All files access settings, or select a document through system.file.pick. Do not retry a direct-file read until access changes.")
        if (uri.scheme != "file" || !uri.authority.isNullOrEmpty() || uri.query != null || uri.fragment != null)
            throw IllegalArgumentException("expected a local file URI returned by shared-file search")
        val file = File(requireNotNull(uri.path) { "file path is missing" }).canonicalFile
        if (!paths().contains(file)) throw SharedStorageAccessException("OUTSIDE_SHARED_STORAGE",
            "Direct file access is limited to mounted shared storage; App-private storage and Android/data or Android/obb are excluded.")
        if (!file.isFile) throw FileNotFoundException("shared file no longer exists or is not a regular file")
        return file
    }
}
