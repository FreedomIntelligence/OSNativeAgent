package com.dynamicworld.fooddelivery.database.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "delivery_assignments",
    foreignKeys = [
        ForeignKey(
            entity = Order::class,
            parentColumns = ["order_id"],
            childColumns = ["order_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = DeliveryCourier::class,
            parentColumns = ["courier_id"],
            childColumns = ["courier_id"],
            onDelete = ForeignKey.RESTRICT,
        ),
    ],
    indices = [
        Index(value = ["order_id"], unique = true),
        Index("courier_id"),
        Index(value = ["route_id"], unique = true),
    ],
)
data class DeliveryAssignment(
    @PrimaryKey val assignment_id: String,
    val order_id: Long,
    val courier_id: String,
    val route_id: String,
    val status: String,
    val assigned_at: Long,
    @ColumnInfo(defaultValue = "0") val picked_up_at: Long = 0L,
    @ColumnInfo(defaultValue = "0") val completed_at: Long = 0L,
    @ColumnInfo(defaultValue = "1") val resource_version: Int = 1,
    val updated_at: Long,
)
