package com.dynamicworld.payment.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.dynamicworld.payment.database.entities.OperationReceipt

@Dao
interface OperationReceiptDao {
    @Insert
    fun insert(receipt: OperationReceipt)

    @Query("SELECT * FROM operation_receipts ORDER BY created_at DESC")
    fun getAll(): List<OperationReceipt>

    @Query("DELETE FROM operation_receipts")
    fun deleteAll()
}
