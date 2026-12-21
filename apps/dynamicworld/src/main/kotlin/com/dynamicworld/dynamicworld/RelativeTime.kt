package com.dynamicworld.dynamicworld

import kotlin.math.absoluteValue

object RelativeTime {
    fun label(timestamp: Long, now: Long = System.currentTimeMillis()): String {
        if (timestamp <= 0L) return "never"
        val seconds = ((now - timestamp) / 1_000L).absoluteValue
        val suffix = if (timestamp <= now) "ago" else "from now"
        return when {
            seconds < 10L -> "just now"
            seconds < 60L -> "$seconds sec $suffix"
            seconds < 3_600L -> "${seconds / 60L} min $suffix"
            seconds < 86_400L -> "${seconds / 3_600L} hr $suffix"
            else -> "${seconds / 86_400L} d $suffix"
        }
    }
}
