package com.phoneuse.mweibo.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Local posts store epoch milliseconds; imported human-readable labels remain labels. */
fun formatPostTime(value: String, zone: TimeZone = TimeZone.getDefault()): String {
    if (value.isBlank()) return "时间未知"
    val timestamp = value.toLongOrNull() ?: return value
    if (timestamp <= 0) return "时间未知"
    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).apply { timeZone = zone }.format(Date(timestamp))
}
