package com.phoneuse.mdidi.data

/** Ordinary ride updates, independent of any passenger's reminder threshold. */
object PickupEtaNotice {
    fun content(orderId: Int, status: String, previousMinutes: Int?, minutes: Int): String? {
        if (RideStatePolicy.normalize(status) != RideStatePolicy.ACCEPTED || minutes < 0) return null
        if (previousMinutes != null && minutes <= previousMinutes) return null
        val update = if (previousMinutes == null) "接驾时间更新" else "接驾时间延长"
        return "订单 #$orderId：$update，司机预计还需${minutes}分钟到达上车点"
    }
}
