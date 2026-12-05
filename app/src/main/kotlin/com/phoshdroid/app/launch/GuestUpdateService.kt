package com.phoshdroid.app.launch

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.phoshdroid.app.LauncherActivity
import com.phoshdroid.app.PhoshdroidApp
import com.phoshdroid.app.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.UUID

/** Retains network access while the launcher stages a signed desktop update. */
class GuestUpdateService : Service() {
    private var lease: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private var notification: NotificationCompat.Builder? = null
    private var lastStage: GuestUpdateProgress.Stage? = null
    private var lastNotifiedAt = 0L
    private val refreshProgress = object : Runnable {
        override fun run() {
            if (lease == null || activeLease != lease) return
            val stage = GuestRuntimeAccess.progress.snapshot?.stage
            val now = SystemClock.elapsedRealtime()
            if (stage != null && (stage != lastStage || now - lastNotifiedAt >= 5000)) {
                notification?.setContentText(guestUpdateProgressText())?.build()?.let {
                    startForeground(NOTIFICATION_ID, it, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                }
                lastStage = stage
                lastNotifiedAt = now
            }
            handler.postDelayed(this, 1000)
        }
    }
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            handler.removeCallbacks(refreshProgress)
            activeLease = null
            GuestRuntimeAccess.cancelMigration()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val token = intent.getStringExtra(EXTRA_LEASE) ?: run { stopSelf(); return START_NOT_STICKY }
        val open = PendingIntent.getActivity(this, 0, Intent(this, LauncherActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 0, Intent(this, GuestUpdateService::class.java)
            .setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(this, PhoshdroidApp.CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.updating_desktop))
            .setContentText(getString(R.string.guest_update_notification))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setProgress(0, 0, true)
            .addAction(0, getString(android.R.string.cancel), cancel)
        notification = builder
        startForeground(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        lease = token
        activeLease = token
        lastStage = null
        lastNotifiedAt = 0L
        handler.removeCallbacks(refreshProgress)
        handler.post(refreshProgress)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handler.removeCallbacks(refreshProgress)
        activeLease = null
        GuestRuntimeAccess.cancelMigration()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(refreshProgress)
        notification = null
        if (activeLease == lease) activeLease = null
        GuestRuntimeAccess.cancelMigration()
        super.onDestroy()
    }

    companion object {
        private const val NOTIFICATION_ID = 3
        private const val ACTION_START = "com.phoshdroid.app.UPDATE_GUEST"
        private const val ACTION_CANCEL = "com.phoshdroid.app.CANCEL_GUEST_UPDATE"
        private const val EXTRA_LEASE = "lease"
        @Volatile private var activeLease: String? = null

        fun isActive(): Boolean = activeLease != null

        /** Called from a visible launcher; never from a boot receiver. */
        suspend fun start(context: Context) {
            val token = UUID.randomUUID().toString()
            context.startForegroundService(Intent(context, GuestUpdateService::class.java)
                .setAction(ACTION_START).putExtra(EXTRA_LEASE, token))
            withTimeout(10_000) { while (activeLease != token) delay(25) }
        }

        fun stop(context: Context) { context.stopService(Intent(context, GuestUpdateService::class.java)) }
    }
}
