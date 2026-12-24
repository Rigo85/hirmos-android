package org.hirmos.android.downloads

import android.app.*
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.*
import android.os.Build
import android.os.PersistableBundle
import org.hirmos.android.HirmosApplication
import org.hirmos.android.MainActivity
import org.hirmos.android.R

private const val ID = 4162
private const val CHANNEL = "originals"
private const val RUN = "run"
private val Context.controller get() = (applicationContext as HirmosApplication).downloads

internal object TransferHost {
    fun schedule(context: Context, token: String): Boolean {
        if (Build.VERSION.SDK_INT < 34) {
            return context.startForegroundService(Intent(context, OriginalService::class.java)
                .putExtra(RUN, token)) != null
        }
        val job = JobInfo.Builder(ID, ComponentName(context, OriginalJob::class.java))
            .setExtras(PersistableBundle().apply { putString(RUN, token) })
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setUserInitiated(true).build()
        return context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS
    }

    fun cancel(context: Context) {
        if (Build.VERSION.SDK_INT >= 34) context.getSystemService(JobScheduler::class.java).cancel(ID)
        else context.stopService(Intent(context, OriginalService::class.java))
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun Context.notification(token: String, progress: TransferProgress? = null): Notification {
    getSystemService(NotificationManager::class.java).createNotificationChannel(
        NotificationChannel(CHANNEL, "Descargas", NotificationManager.IMPORTANCE_LOW))
    val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val pause = PendingIntent.getBroadcast(this, ID,
        Intent(this, PauseTransfer::class.java).setAction(token), flags)
    val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), flags)
    val total = progress?.total
    val percent = if (total == null || total <= 0) 0 else (100.0 * progress.bytes / total).toInt().coerceIn(0, 100)
    return Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.hirmos_mark)
        .setContentTitle("Descargando originales").setContentText(progress?.title ?: "Preparando descarga…")
        .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setProgress(100, percent, total == null)
        .addAction(Notification.Action.Builder(null, "Pausar", pause).build()).build()
}

class PauseTransfer : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        intent.action?.let { context.controller.pause(it) }
    }
}

class OriginalJob : JobService() {
    private var current: JobParameters? = null
    override fun onStartJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < 34) return false
        val token = params.extras.getString(RUN) ?: return false
        current = params
        setNotification(params, ID, notification(token), JOB_END_NOTIFICATION_POLICY_REMOVE)
        val started = controller.execute(token, { progress ->
            if (current === params) setNotification(params, ID, notification(token, progress), JOB_END_NOTIFICATION_POLICY_REMOVE)
        }, {
            if (current === params) {
                current = null
                jobFinished(params, false)
            }
        })
        if (!started) current = null
        return started
    }
    override fun onStopJob(params: JobParameters): Boolean {
        val token = params.extras.getString(RUN) ?: return false
        if (current?.extras?.getString(RUN) == token) {
            current = null
            controller.pause(token)
        }
        return false
    }
}

/** Android 10–13. No boot receiver and no automatic restarts. */
class OriginalService : Service() {
    private var current: String? = null
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getStringExtra(RUN)
        if (token == null) { stopSelf(startId); return START_NOT_STICKY }
        current = token
        startForeground(ID, notification(token))
        val started = controller.execute(token, { progress ->
            if (current == token) startForeground(ID, notification(token, progress))
        }, {
            if (current == token) { current = null; stopSelf(startId) }
        })
        if (!started) { current = null; stopSelf(startId) }
        return START_NOT_STICKY
    }
    override fun onDestroy() {
        current?.let { controller.pause(it) }
        super.onDestroy()
    }
}
