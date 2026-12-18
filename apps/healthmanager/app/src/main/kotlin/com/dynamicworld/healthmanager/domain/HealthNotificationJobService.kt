package com.dynamicworld.healthmanager.domain

import android.app.job.JobParameters
import android.app.job.JobService
import com.dynamicworld.healthmanager.database.HealthDatabase
import kotlinx.coroutines.*
import java.util.concurrent.ConcurrentHashMap

/** Android schedules recovery; this service never runs an Agent or a model. */
class HealthNotificationJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<Int, Job>()
    override fun onStartJob(params: JobParameters): Boolean {
        jobs[params.jobId] = scope.launch {
            HealthNotificationOutbox.runScheduled(this@HealthNotificationJobService,
                HealthDatabase.getDatabase(this@HealthNotificationJobService)) { retry -> jobFinished(params, retry) }
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { jobs.remove(params.jobId)?.cancel(); return true }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
