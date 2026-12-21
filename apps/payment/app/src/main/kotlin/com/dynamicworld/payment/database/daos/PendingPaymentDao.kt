package com.dynamicworld.payment.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.dynamicworld.payment.database.entities.PendingPayment

@Dao
interface PendingPaymentDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(p: PendingPayment): Long

    @Query("SELECT * FROM pending_payments ORDER BY created_at ASC")
    fun getAll(): List<PendingPayment>

    @Query("SELECT * FROM pending_payments WHERE checkout_id = :checkoutId LIMIT 1")
    fun getByCheckoutId(checkoutId: String): PendingPayment?

    @Query("SELECT * FROM pending_payments WHERE idempotency_key = :idempotencyKey LIMIT 1")
    fun getByIdempotencyKey(idempotencyKey: String): PendingPayment?

    @Query("SELECT * FROM pending_payments WHERE order_handle = :orderHandle ORDER BY created_at DESC LIMIT 1")
    fun getByOrderHandle(orderHandle: String): PendingPayment?

    @Query("SELECT * FROM pending_payments WHERE source_app = :sourceApp AND order_handle = :orderHandle ORDER BY created_at DESC")
    fun getForSourceOrder(sourceApp: String, orderHandle: String): List<PendingPayment>

    @Update
    fun update(payment: PendingPayment)

    @Query("""
        UPDATE pending_payments
        SET status = 'paid', version = version + 1, updated_at = :updatedAt
        WHERE checkout_id = :checkoutId AND status = 'pending' AND version = :expectedVersion
    """)
    fun markPaidIfPending(checkoutId: String, expectedVersion: Long, updatedAt: Long): Int

    @Query("DELETE FROM pending_payments")
    fun deleteAll()
}
