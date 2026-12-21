package org.osnative.agent.storage

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.io.File

/** Infrastructure durations must not follow benchmark-controlled Android wall time. */
internal class InfraClock(context: Context) {
    val bootId: String = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim().takeIf(String::isNotEmpty)
    }.getOrNull() ?: "boot_${Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)}"

    fun nowElapsed(): Long = SystemClock.elapsedRealtime()
}
