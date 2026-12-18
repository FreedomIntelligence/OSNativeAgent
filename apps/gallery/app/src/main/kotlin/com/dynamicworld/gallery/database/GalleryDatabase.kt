package com.dynamicworld.gallery.database

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "gallery_items")
data class GalleryItem(
    @PrimaryKey val media_id: String,
    val opaque_handle: String,
    val album: String,
    val display_name: String,
    val masked_title: String,
    val semantic_tags: String,
    val media_kind: String,
    val mime_type: String,
    val document_type: String,
    val sensitive: Boolean,
    val captured_at: Long,
    val added_at: Long,
    val indexed_at: Long,
    val deleted: Boolean = false,
    val resource_version: Int = 1,
)

@Entity(tableName = "gallery_runtime")
data class GalleryRuntime(
    @PrimaryKey val key: String,
    val value: String,
    val updated_at: Long,
)

@Entity(tableName = "gallery_audit")
data class GalleryAudit(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val event_type: String,
    val object_handle: String,
    val actor: String,
    val details_digest: String,
    val timestamp: Long,
)

@Dao
interface GalleryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(item: GalleryItem)
    @Query("SELECT * FROM gallery_items WHERE deleted = 0 ORDER BY captured_at DESC, media_id") fun observeVisible(): Flow<List<GalleryItem>>
    @Query("SELECT * FROM gallery_items ORDER BY captured_at DESC, media_id") suspend fun all(): List<GalleryItem>
    @Query("SELECT * FROM gallery_items WHERE opaque_handle = :handle LIMIT 1") suspend fun byHandle(handle: String): GalleryItem?
    @Query("SELECT * FROM gallery_items WHERE media_id = :mediaId LIMIT 1") suspend fun byMediaId(mediaId: String): GalleryItem?
    @Query("DELETE FROM gallery_items") suspend fun clear()
}

@Dao
interface GalleryRuntimeDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(value: GalleryRuntime)
    @Query("SELECT * FROM gallery_runtime WHERE key = :key LIMIT 1") suspend fun get(key: String): GalleryRuntime?
    @Query("DELETE FROM gallery_runtime") suspend fun clear()
    @Query("SELECT * FROM gallery_runtime ORDER BY key") suspend fun all(): List<GalleryRuntime>
}

@Dao
interface GalleryAuditDao {
    @Insert suspend fun insert(value: GalleryAudit)
    @Query("DELETE FROM gallery_audit") suspend fun clear()
    @Query("SELECT * FROM gallery_audit ORDER BY timestamp, id") suspend fun all(): List<GalleryAudit>
}

@Database(entities = [GalleryItem::class, GalleryRuntime::class, GalleryAudit::class], version = 1, exportSchema = false)
abstract class GalleryDatabase : RoomDatabase() {
    abstract fun gallery(): GalleryDao
    abstract fun runtime(): GalleryRuntimeDao
    abstract fun audit(): GalleryAuditDao

    companion object {
        @Volatile private var instance: GalleryDatabase? = null
        fun get(context: Context): GalleryDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                GalleryDatabase::class.java,
                "gallery.db",
            ).setJournalMode(JournalMode.WRITE_AHEAD_LOGGING).build().also { instance = it }
        }
    }
}
