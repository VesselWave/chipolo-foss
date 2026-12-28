package me.vwave.onefinder

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import kotlin.time.Duration.Companion.minutes

/**
 * Re-arms the connection while the tracker is away. The Bluetooth controller does the waiting, but
 * it forgets the request when Android kills the app's process, and the system's own presence scan
 * often misses the tracker's slow adverts. Nothing is scheduled while the tracker is connected.
 */
class ReconnectSchedule(private val context: Context) {
    private val jobs = context.getSystemService(JobScheduler::class.java)

    fun start() {
        if (jobs.getPendingJob(JOB_ID) != null) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, ReconnectJob::class.java))
            // Without a window at the end of the period, the first run comes at once and defeats Backoff.
            .setPeriodic(15.minutes.inWholeMilliseconds, 5.minutes.inWholeMilliseconds)
            .build()
        jobs.schedule(job)
    }

    fun stop() = jobs.cancel(JOB_ID)

    private companion object {
        const val JOB_ID = 3
    }
}

class ReconnectJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        trackerController.retryNow()
        return false
    }

    override fun onStopJob(params: JobParameters) = false
}

/** Connects again after a reboot or an app update, which both end the process and its connection. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> context.trackerController.start()
        }
    }
}
