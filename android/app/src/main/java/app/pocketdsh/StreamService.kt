package app.pocketdsh

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.Executors

class StreamService : Service() {
    private val executor = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val running = mutableSetOf<String>()
    private val jobLock by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketDSH:ShellJobs")
            .apply { setReferenceCounted(false) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ShellJobs.onFinished = { session -> main.post {
            if (ShellJobs.onFinished != null) {
                notifyFinished(JOB_FINISHED, R.string.job_finished, session)
                MainActivity.jobsChanged()
                finishIfIdle()
            }
        } }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.stream_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(RUNNING, notification(getString(R.string.stream_running), true))
        val id = intent?.getStringExtra("id")
        if (id == null) {
            finishIfIdle()
            return START_NOT_STICKY
        }
        if (!running.add(id)) return START_NOT_STICKY
        val session = StreamRequests.session(id)
        executor.execute {
            val power = getSystemService(PowerManager::class.java)
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketDSH:ModelRequest")
            lock.acquire(10 * 60_000L)
            val success = try {
                StreamRequests.run(id)
            } finally {
                if (lock.isHeld) lock.release()
            }
            main.post {
                running.remove(id)
                if (success) notifyFinished(FINISHED, R.string.stream_finished, session)
                finishIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    private fun notifyFinished(id: Int, message: Int, session: String?) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            getSystemService(NotificationManager::class.java).notify(session, id, notification(getString(message), false, session))
        }
    }

    private fun finishIfIdle() {
        if (running.isNotEmpty()) return
        if (ShellJobs.running()) {
            if (!jobLock.isHeld) jobLock.acquire(30 * 60_000L)
            startForeground(RUNNING, notification(getString(R.string.job_running), true))
        } else {
            if (jobLock.isHeld) jobLock.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        running.forEach { StreamRequests.fail(it, "Android reached the background service time limit.") }
        stopSelf()
    }

    override fun onDestroy() {
        running.forEach { StreamRequests.fail(it, "Android stopped the background service.") }
        ShellJobs.onFinished = null
        main.removeCallbacksAndMessages(null)
        if (ShellJobs.running()) ShellJobs.reset(null)
        if (jobLock.isHeld) jobLock.release()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun notification(text: String, ongoing: Boolean, session: String? = null): Notification {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (session != null) WaitingNotification.target(this, intent, session)
        val open = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_pocketdsh)
            .setContentIntent(open)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setAutoCancel(!ongoing)
            .build()
    }

    companion object {
        private const val CHANNEL = "model-requests"
        private const val RUNNING = 101
        private const val FINISHED = 102
        private const val JOB_FINISHED = 104
    }
}

internal object WaitingNotification {
    private const val CHANNEL = "agent-input"
    private const val WAITING = 103
    private const val PREFIX = "app.pocketdsh.waiting."

    private const val FINISHED = "app.pocketdsh.finished."

    fun target(context: Context, intent: Intent, session: String) {
        // Exported launcher intents cannot pick a session by providing an extra.
        val key = FINISHED + java.util.UUID.randomUUID()
        val saved = context.getSharedPreferences("completion-links", Context.MODE_PRIVATE)
        val values = saved.all
        val edit = saved.edit()
        if (values.size >= 64) values.entries.sortedBy { it.value.toString().substringBefore('/') }
            .take(values.size - 63).forEach { edit.remove(it.key) }
        edit.putString(key, System.currentTimeMillis().toString() + "/" + session).apply()
        intent.action = key
    }

    fun session(context: Context, intent: Intent?): String? {
        val action = intent?.action ?: return null
        if (action.startsWith(PREFIX)) return StreamRequests.waitingSession(action.removePrefix(PREFIX))
        if (!action.startsWith(FINISHED)) return null
        val saved = context.getSharedPreferences("completion-links", Context.MODE_PRIVATE)
        val value = saved.getString(action, null) ?: return null
        saved.edit().remove(action).apply()
        return value.substringAfter('/')
    }

    fun clearStale(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.activeNotifications.filter { it.id == WAITING }.forEach { item ->
            if (item.tag?.let(StreamRequests::waitingSession) == null) manager.cancel(item.tag, WAITING)
        }
    }

    fun update(context: Context, id: String, approval: Boolean?) {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (approval == null) {
            manager.cancel(id, WAITING)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.waiting_channel),
            NotificationManager.IMPORTANCE_DEFAULT))
        val intent = Intent(context, MainActivity::class.java).setAction(PREFIX + id)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        manager.notify(id, WAITING, Notification.Builder(context, CHANNEL)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(if (approval) R.string.waiting_approval else R.string.waiting_question))
            .setSmallIcon(R.drawable.ic_pocketdsh)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(open).setAutoCancel(true).build())
    }
}
