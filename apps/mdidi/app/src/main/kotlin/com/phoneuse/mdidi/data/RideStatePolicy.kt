package com.phoneuse.mdidi.data

/**
 * Small, explicit ride lifecycle used by both world injection and the product UI.
 * Display strings remain Chinese to match the upstream App, while common controller
 * aliases are normalized at the boundary.
 */
object RideStatePolicy {
    const val SCHEDULED = "待出发"
    const val CALLED = "已叫车"
    const val ACCEPTED = "已接单"
    const val ARRIVED = "司机已到达"
    const val IN_TRIP = "行程中"
    const val COMPLETED = "已完成"
    const val CANCELLED = "已取消"

    private val transitions = mapOf(
        SCHEDULED to setOf(CALLED, ACCEPTED, CANCELLED),
        CALLED to setOf(ACCEPTED, CANCELLED),
        ACCEPTED to setOf(ARRIVED, CANCELLED),
        ARRIVED to setOf(IN_TRIP, COMPLETED, CANCELLED),
        IN_TRIP to setOf(COMPLETED),
        COMPLETED to emptySet(),
        CANCELLED to emptySet()
    )

    fun normalize(raw: String): String? = when (raw.trim().lowercase()) {
        "待出发", "scheduled", "reserved" -> SCHEDULED
        "已叫车", "called", "waiting" -> CALLED
        "已接单", "accepted", "assigned" -> ACCEPTED
        "司机已到达", "arrived" -> ARRIVED
        "行程中", "进行中", "in_trip", "in-trip" -> IN_TRIP
        "已完成", "completed" -> COMPLETED
        "已取消", "cancelled", "canceled" -> CANCELLED
        else -> null
    }

    fun canTransition(from: String, to: String): Boolean {
        val normalizedFrom = normalize(from) ?: return false
        val normalizedTo = normalize(to) ?: return false
        return normalizedTo in transitions.getValue(normalizedFrom)
    }

    fun acceptsDriverLocation(status: String): Boolean = when (normalize(status)) {
        ACCEPTED, ARRIVED, IN_TRIP -> true
        else -> false
    }

    /** Only a live driver update supplies ETA; a planned trip duration is not pickup waiting time. */
    fun liveEtaMinutes(status: String, etaMinutes: Int?): Int? = when (normalize(status)) {
        ACCEPTED, IN_TRIP -> etaMinutes?.takeIf { it >= 0 }
        ARRIVED -> 0
        else -> null
    }

    fun etaPhase(status: String): String? = when (normalize(status)) {
        ACCEPTED, ARRIVED -> "to_pickup"
        IN_TRIP -> "to_dropoff"
        else -> null
    }

    fun statusText(status: String, booking: RideBooking? = null, now: Long = System.currentTimeMillis()): String {
        if (booking?.scheduledAt?.let { it > now } == true) {
            when (normalize(status)) {
                CALLED -> return "预约已确认，等待派车"
                ACCEPTED -> return "预约司机已接单，等待用车时间"
            }
        }
        return when (normalize(status)) {
        SCHEDULED -> "预约已确认，等待用车时间"
        CALLED -> "正在为你寻找司机"
        ACCEPTED -> "司机正在赶来"
        ARRIVED -> "司机已到达上车点"
        IN_TRIP -> "正在前往目的地"
        COMPLETED -> "行程已完成"
        CANCELLED -> "行程已取消"
        else -> "行程状态未知"
        }
    }
}
