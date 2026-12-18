package com.dynamicworld.payment.database.daos

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.dynamicworld.payment.database.entities.ScopedHandle

@Dao
interface ScopedHandleDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insert(handle: ScopedHandle)

    @Query("SELECT * FROM scoped_handles")
    fun getAll(): List<ScopedHandle>

    @Query("DELETE FROM scoped_handles")
    fun deleteAll()
}
