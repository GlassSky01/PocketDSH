package app.pocketdsh

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.io.File
import kotlin.concurrent.thread

/** Device alarms only persist pending turns. They never start an Activity,
 * foreground service, or model request from a background broadcast. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(ACTION, Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED)) return
        val pending = goAsync()
        thread(name = "PocketDSH-schedule", isDaemon = true) {
            try {
                runCatching { store(context.applicationContext).refresh() }
            } finally { pending.finish() }
        }
    }

    companion object {
        private const val ACTION = "app.pocketdsh.SCHEDULE_DUE"
        private const val CHANNEL = "scheduled-messages"
        private const val ALERT = 7803
        private val main = Handler(Looper.getMainLooper())

        internal fun store(context: Context): ScheduleStore {
            val app = context.applicationContext
            return ScheduleStore(File(app.noBackupFilesDir, "scheduled-messages.json"), System::currentTimeMillis,
                { time ->
                    // The calendar has already been committed. A device that denies
                    // alarms must not make the caller retry the same creation.
                    runCatching { arm(app, time) }.onFailure {
                        android.util.Log.w("PocketDSH", "Schedule alarm unavailable. Rechecking on foreground.")
                    }
                }, { sessions -> main.post {
                    MainActivity.pendingTurnsChanged()
                    if (sessions.isEmpty()) runCatching { clearAlert(app) }
                    else if (!MainActivity.inForeground()) runCatching { notify(app, sessions.last()) }
                } })
        }

        private fun arm(app: Context, time: Long?) {
            val intent = Intent(app, ScheduleReceiver::class.java).setAction(ACTION)
            val flags = PendingIntent.FLAG_IMMUTABLE or
                if (time == null) PendingIntent.FLAG_NO_CREATE else PendingIntent.FLAG_UPDATE_CURRENT
            val alarm = PendingIntent.getBroadcast(app, ALERT, intent, flags) ?: return
            val manager = app.getSystemService(AlarmManager::class.java)
            if (time == null) manager.cancel(alarm)
            else manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, alarm)
        }

        @android.annotation.SuppressLint("MissingPermission")
        private fun notify(app: Context, session: String) {
            val manager = app.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            manager.createNotificationChannel(NotificationChannel(CHANNEL, app.getString(R.string.schedules),
                NotificationManager.IMPORTANCE_DEFAULT))
            val intent = Intent(app, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            WaitingNotification.target(app, intent, session)
            val open = PendingIntent.getActivity(app, ALERT, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            manager.notify(ALERT, Notification.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_pocketdsh)
                .setContentTitle(app.getString(R.string.app_name)).setContentText(app.getString(R.string.schedule_pending))
                .setContentIntent(open).setAutoCancel(true).setVisibility(Notification.VISIBILITY_PRIVATE).build())
        }

        internal fun notifyChanges() { main.post { MainActivity.pendingTurnsChanged() } }

        internal fun clearAlert(context: Context) {
            context.getSystemService(NotificationManager::class.java).cancel(ALERT)
        }
    }
}
