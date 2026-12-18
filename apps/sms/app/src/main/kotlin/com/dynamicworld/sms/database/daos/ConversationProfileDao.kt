package com.dynamicworld.sms.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.dynamicworld.sms.database.entities.ConversationProfile
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationProfileDao {
    @Query("SELECT * FROM conversation_profiles ORDER BY updated_at DESC, thread_id ASC")
    fun getAllFlow(): Flow<List<ConversationProfile>>

    @Query("SELECT * FROM conversation_profiles ORDER BY updated_at DESC, thread_id ASC")
    suspend fun getAll(): List<ConversationProfile>

    @Query("SELECT * FROM conversation_profiles WHERE thread_id = :threadId LIMIT 1")
    fun getByThreadFlow(threadId: String): Flow<ConversationProfile?>

    @Query("SELECT * FROM conversation_profiles WHERE thread_id = :threadId LIMIT 1")
    suspend fun getByThread(threadId: String): ConversationProfile?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(profile: ConversationProfile)

    @Update
    suspend fun update(profile: ConversationProfile)

    @Query("DELETE FROM conversation_profiles")
    suspend fun deleteAll()
}
