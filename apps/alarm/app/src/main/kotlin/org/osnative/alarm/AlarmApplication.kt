package org.osnative.alarm

import android.app.Application
import android.util.Log
import org.osnative.alarm.domain.AlarmDomainService
import org.osnative.alarm.scheduling.AlarmRecoveryService

/** Recover only already committed requests; launching an App does not invent new alarms. */
class AlarmApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Thread {
            runCatching {
                AlarmRecoveryService.ensureRetry(this)
                AlarmDomainService(this).recoverPendingSchedules()
            }
                .onFailure { Log.e("OSAlarm", "Cannot recover committed alarm schedules", it) }
        }.start()
    }
}
