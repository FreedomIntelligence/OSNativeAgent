package com.dynamicworld.payment.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.dynamicworld.payment.database.entities.Payment

@Dao
interface PaymentDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(payment: Payment): Long

    @Query("SELECT * FROM payments ORDER BY created_at DESC")
    fun getAll(): List<Payment>

    @Query("SELECT * FROM payments WHERE checkout_id = :checkoutId LIMIT 1")
    fun getForCheckout(checkoutId: String): Payment?

    @Query("SELECT * FROM payments WHERE payment_id = :paymentId LIMIT 1")
    fun getByPaymentId(paymentId: String): Payment?

    @Query("SELECT * FROM payments WHERE order_handle = :orderHandle ORDER BY created_at DESC LIMIT 1")
    fun getForOrderHandle(orderHandle: String): Payment?

    @Update
    fun update(payment: Payment)

    @Query("DELETE FROM payments")
    fun deleteAll()
}
