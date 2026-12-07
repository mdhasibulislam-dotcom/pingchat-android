package com.mdhasibulislam.pingchat.data

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.mdhasibulislam.pingchat.MainActivity

/**
 * M9 (v3.2.8): foreground service for calls. The FOREGROUND_SERVICE /
 * FOREGROUND_SERVICE_MICROPHONE / FOREGROUND_SERVICE_CAMERA permissions
 * have existed in the manifest since 2026-12-05, but there was NO
 * service behind them — a call could still die when the app was
 * backgrounded (Android kills background mic/camera work). This service
 * holds a microphone|camera foreground service type while a call runs,
 * with an ongoing "tap to return to the call" notification.
 *
 * Started by CallManager when a call starts (outgoing) or is accepted
 * (incoming), stopped when the call ends (endCallInternal) — including
 * when the other side hangs up. START_NOT_STICKY: if the system kills
 * the service, the call is dead anyway, so it must NOT restart alone.
 *
 * NOTE: on Android 14+ a microphone/camera foreground service may only
 * start while the matching runtime permission is granted — CallManager
 * only starts it after RECORD_AUDIO (+ CAMERA for video) is granted
 * for the call. The USE_FULL_SCREEN_INTENT Play Console declaration
 * (for ringing over the lock screen) is a separate owner step in Play
 * Console, not code — APKPure distribution does not need it.
 */
class CallForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.mdhasibulislam.pingchat.action.CALL_START"
        const val ACTION_STOP = "com.mdhasibulislam.pingchat.action.CALL_STOP"
        const val EXTRA_PEER_NAME = "peer_name"
        const val EXTRA_KIND = "kind"
        private const val CHANNEL_ID = "ongoing_call"
        private const val NOTIFICATION_ID = 1001
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: "PingChat call"
                val kind = intent.getStringExtra(EXTRA_KIND) ?: "audio"
                startForeground(NOTIFICATION_ID, buildNotification(peerName, kind))
                return START_NOT_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun buildNotification(peerName: String, kind: String): Notification {
        createChannel()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_call)
            .setContentTitle(
                if (kind == "video") "Video call with $peerName"
                else "Voice call with $peerName"
            )
            .setContentText("Tap to return to the call")
            .setContentIntent(pending)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Ongoing calls",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows while a call is in progress"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}
