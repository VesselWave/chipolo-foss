package me.vwave.onefinder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.text.format.DateFormat
import java.util.Date
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The notifications the app can post, and the delayed job behind the left-behind one. */
class Alerts(private val context: Context) {
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val jobs = context.getSystemService(JobScheduler::class.java)

    init {
        // The system plays the sound on the alarm stream, so the app needs no audio code and
        // no foreground service to be heard while the phone is on silent.
        val alarm = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val findPhone = NotificationChannel(
            FIND_PHONE, context.getString(R.string.channel_find_phone), NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM), alarm)
            enableVibration(true)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        val leftBehind = NotificationChannel(
            LEFT_BEHIND, context.getString(R.string.channel_left_behind), NotificationManager.IMPORTANCE_HIGH,
        )
        val savingPlace = NotificationChannel(
            SAVING_PLACE, context.getString(R.string.place_title), NotificationManager.IMPORTANCE_LOW,
        )
        notifications.createNotificationChannels(listOf(findPhone, leftBehind, savingPlace))
    }

    /** False when notifications, or either of the two channels, are switched off in system settings. */
    val allowed: Boolean
        get() = notifications.areNotificationsEnabled() && listOf(FIND_PHONE, LEFT_BEHIND).none {
            notifications.getNotificationChannel(it)?.importance == NotificationManager.IMPORTANCE_NONE
        }

    fun ringPhone() {
        // A broadcast, unlike opening the app, also works from the lock screen without unlocking.
        val stop = PendingIntent.getBroadcast(
            context, 0, Intent(context, StopRingingReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = builder(FIND_PHONE, R.string.notification_find_phone)
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setTimeoutAfter(1.minutes.inWholeMilliseconds)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.stop_ringing), stop).build())
            .build()
        notification.flags = notification.flags or Notification.FLAG_INSISTENT
        notifications.notify(FIND_PHONE_ID, notification)
    }

    fun stopRingingPhone() = notifications.cancel(FIND_PHONE_ID)

    /** Waits out short dropouts before alerting. [cancelLeftBehind] on reconnect calls it off. */
    fun scheduleLeftBehind() {
        val job = JobInfo.Builder(LEFT_BEHIND_ID, ComponentName(context, LeftBehindJob::class.java))
            .setMinimumLatency(45.seconds.inWholeMilliseconds)
            .setOverrideDeadline(90.seconds.inWholeMilliseconds)
            .build()
        jobs.schedule(job)
    }

    fun cancelLeftBehind() {
        jobs.cancel(LEFT_BEHIND_ID)
        notifications.cancel(LEFT_BEHIND_ID)
    }

    fun showLeftBehind(lastSeen: Long, hasPlace: Boolean) {
        val time = DateFormat.getTimeFormat(context).format(Date(lastSeen))
        val notification = builder(LEFT_BEHIND, R.string.notification_left_behind)
            .setContentText(context.getString(R.string.notification_left_behind_body, time))
        if (hasPlace) {
            notification.addAction(
                Notification.Action.Builder(
                    null, context.getString(R.string.show_place), openApp(MainActivity.ACTION_SHOW_PLACE),
                ).build(),
            )
        }
        notifications.notify(LEFT_BEHIND_ID, notification.build())
    }

    /** Android requires this one for [RememberPlaceService], but shows it only if that takes over ten seconds. */
    fun savingPlace(): Notification = builder(SAVING_PLACE, R.string.notification_saving_place).build()

    private fun builder(channel: String, title: Int) = Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_tracker)
        .setContentTitle(context.getString(title))
        .setContentIntent(openApp())
        .setAutoCancel(true)

    private fun openApp(action: String? = null) = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
    )

    companion object {
        const val SAVING_PLACE_ID = 4
        private const val FIND_PHONE = "find_phone"
        private const val LEFT_BEHIND = "left_behind"
        private const val SAVING_PLACE = "saving_place"
        private const val FIND_PHONE_ID = 1
        private const val LEFT_BEHIND_ID = 2
    }
}

class StopRingingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = context.trackerController.alerts.stopRingingPhone()
}

class LeftBehindJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        trackerController.alertIfLeftBehind { jobFinished(params, false) }
        return true
    }

    override fun onStopJob(params: JobParameters) = true
}
