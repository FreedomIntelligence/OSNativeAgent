package com.dynamicworld.payment.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.dynamicworld.payment.database.entities.PaymentMethod

@Dao
interface PaymentMethodDao {
    @Insert
    fun insert(method: PaymentMethod): Long

    @Query("SELECT * FROM payment_methods ORDER BY id ASC")
    fun getAll(): List<PaymentMethod>

    @Query("SELECT * FROM payment_methods WHERE method_id = :methodId LIMIT 1")
    fun getByMethodId(methodId: String): PaymentMethod?

    @Query("""
        UPDATE payment_methods
        SET is_default = :isDefault, version = version + 1, updated_at = :updatedAt
        WHERE method_id = :methodId AND version = :expectedVersion
    """)
    fun updateDefaultIfVersion(
        methodId: String,
        isDefault: Boolean,
        expectedVersion: Long,
        updatedAt: Long,
    ): Int

    @Query("DELETE FROM payment_methods")
    fun deleteAll()
}
