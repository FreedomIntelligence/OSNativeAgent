package org.osnative.alarm.scheduling

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import org.osnative.alarm.data.AlarmStore
import org.osnative.alarm.domain.AlarmDomainService

/** One Android-owned retry job for committed projections, never a model worker. */
class AlarmRecoveryService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            val store = AlarmStore.get(this)
            synchronized(store) {
                // Finish under the same lock used to enqueue the next command,
                // so finishing an old job cannot discard its replacement.
                val remaining = runCatching {
                    AlarmDomainService(this, store).recoverPendingSchedules().getInt("pending")
                }.getOrDefault(1)
                jobFinished(params, remaining > 0)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true

    companion object {
        private const val JOB_ID = 0x4f53414c

        /**
         * Register before the DB commit while the caller holds AlarmStore's monitor.
         * onStartJob uses that same monitor through jobFinished, so it cannot
         * observe an empty pre-commit queue and finish ahead of the commit.
         */
        fun ensureRetry(context: Context) {
            val scheduler = requireNotNull(context.getSystemService(JobScheduler::class.java))
            // Always replace: getPendingJob can still expose an old job whose
            // asynchronous jobFinished has not yet reached JobScheduler.
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, AlarmRecoveryService::class.java))
                .setPersisted(true)
                .setMinimumLatency(1_000L)
                .setBackoffCriteria(30_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build()
            check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) { "cannot register alarm scheduling recovery" }
        }
    }
}
