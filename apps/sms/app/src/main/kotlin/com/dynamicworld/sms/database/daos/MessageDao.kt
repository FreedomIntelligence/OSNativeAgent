package com.dynamicworld.sms.database.daos

import androidx.room.*
import com.dynamicworld.sms.database.entities.Message
import kotlinx.coroutines.flow.Flow

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages ORDER BY timestamp ASC")
    fun getAllFlow(): Flow<List<Message>>

    @Query("SELECT * FROM messages ORDER BY timestamp ASC")
    suspend fun getAll(): List<Message>

    @Query("SELECT * FROM messages WHERE thread_id = :threadId ORDER BY timestamp ASC")
    fun getByThreadFlow(threadId: String): Flow<List<Message>>

    @Query("SELECT * FROM messages WHERE thread_id = :threadId ORDER BY timestamp ASC")
    suspend fun getByThread(threadId: String): List<Message>

    @Query("SELECT * FROM messages WHERE message_id = :messageId LIMIT 1")
    suspend fun getByMessageId(messageId: String): Message?

    @Query("SELECT * FROM messages WHERE direction = 'inbox' ORDER BY timestamp DESC")
    suspend fun getInbox(): List<Message>

    // Latest message per thread (for the conversation list).
    @Query(
        "SELECT head.* FROM messages AS head " +
            "WHERE head.id = (" +
            "SELECT candidate.id FROM messages AS candidate " +
            "WHERE candidate.thread_id = head.thread_id " +
            "ORDER BY candidate.timestamp DESC, candidate.id DESC LIMIT 1" +
            ") ORDER BY head.timestamp DESC, head.id DESC"
    )
    fun getThreadHeadsFlow(): Flow<List<Message>>

    @Query("SELECT COUNT(*) FROM messages WHERE thread_id = :threadId AND read = 0")
    suspend fun unreadCount(threadId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(message: Message): Long

    @Update
    suspend fun update(message: Message)

    @Query("UPDATE messages SET read = 1 WHERE thread_id = :threadId")
    suspend fun markThreadRead(threadId: String)

    @Delete
    suspend fun delete(message: Message)

    @Query("DELETE FROM messages")
    suspend fun deleteAll()
}
