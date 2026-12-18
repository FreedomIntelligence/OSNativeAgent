package com.dynamicworld.sms.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.sms.database.entities.SmsInjectionRecord

@Dao
interface SmsInjectionDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(record: SmsInjectionRecord)

    @Query("SELECT * FROM sms_injections WHERE event_id = :eventId LIMIT 1")
    suspend fun get(eventId: String): SmsInjectionRecord?

    @Query("SELECT * FROM sms_injections WHERE status = 'pending' ORDER BY event_time ASC LIMIT :limit")
    suspend fun pending(limit: Int = 100): List<SmsInjectionRecord>

    @Query("UPDATE sms_injections SET status = 'delivered', attempts = attempts + 1, last_error = '', delivered_at = :deliveredAt WHERE event_id = :eventId")
    suspend fun markDelivered(eventId: String, deliveredAt: Long): Int

    @Query("UPDATE sms_injections SET attempts = attempts + 1, last_error = :error WHERE event_id = :eventId")
    suspend fun markFailed(eventId: String, error: String): Int

    @Query(
        """UPDATE sms_injections
           SET replay_count = replay_count + 1,
               last_attempt_status = 'duplicate',
               last_attempt_error = '',
               last_attempt_fingerprint = :requestFingerprint
           WHERE event_id = :eventId"""
    )
    suspend fun markReplay(eventId: String, requestFingerprint: String): Int

    @Query(
        """UPDATE sms_injections
           SET replay_count = replay_count + 1,
               rejected_count = rejected_count + 1,
               last_attempt_status = 'rejected',
               last_attempt_error = :error,
               last_attempt_fingerprint = :requestFingerprint
           WHERE event_id = :eventId"""
    )
    suspend fun markRejectedReplay(eventId: String, requestFingerprint: String, error: String): Int

    @Query("DELETE FROM sms_injections")
    suspend fun deleteAll()
}
