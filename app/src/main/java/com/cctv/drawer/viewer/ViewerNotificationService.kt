package com.cctv.drawer.viewer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.cctv.drawer.MainActivity
import com.cctv.drawer.R
import com.cctv.drawer.common.AppConstants
import com.cctv.drawer.signaling.SignalingClient
import com.google.gson.JsonObject
import java.text.SimpleDateFormat
import java.util.*

/**
 * Background Push Service for Viewer Phone:
 * Keeps the MQTT connection alive in the background so that heads-up notifications
 * (like Snapchat/WhatsApp) pop up with sound and vibration even when the Viewer app is closed!
 */
class ViewerNotificationService : Service() {

    private val tag = "ViewerNotifService"
    private var signalingClient: SignalingClient? = null
    private lateinit var historyManager: HistoryManager

    companion object {
        const val CHANNEL_ALERT = "drawer_heads_up_alerts"
        const val CHANNEL_SERVICE = "viewer_service_channel"
        const val ACTION_START = "com.cctv.drawer.ACTION_START_VIEWER_SERVICE"
        const val ACTION_STOP = "com.cctv.drawer.ACTION_STOP_VIEWER_SERVICE"
        const val ACTION_DISARM_REMOTE = "com.cctv.drawer.ACTION_DISARM_REMOTE"

        var isRunning = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISARM_REMOTE) {
            signalingClient?.sendDisarmCommand()
            historyManager.addEvent("🛑 Sent DISARM command from Notification")
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        historyManager = HistoryManager(this)
        setupNotificationChannels()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(2001, buildServiceNotification(), android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(2001, buildServiceNotification())
        }
        isRunning = true
        initSignaling()
    }

    private fun initSignaling() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val pairingId = prefs.getString(AppConstants.KEY_PAIRING_ID, "default-drawer") ?: "default-drawer"

        signalingClient = SignalingClient(pairingId, isCamera = false) { topic, json ->
            handleIncomingAlert(json)
        }
        signalingClient?.connect()
    }

    private fun handleIncomingAlert(json: JsonObject) {
        val event = json.get("event")?.asString ?: return
        val timestamp = json.get("timestamp")?.asLong ?: System.currentTimeMillis()
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

        when (event) {
            "opened" -> {
                val title = "🚨 Drawer Opened!"
                val text = "Cabinet drawer was opened at $timeStr"
                historyManager.addEvent("🚨 [$timeStr] Drawer was OPENED")
                showHeadsUpNotification(101, title, text)
            }
            "closed" -> {
                val duration = json.get("duration")?.asLong ?: 0
                val title = "🔒 Drawer Closed"
                val text = "Drawer closed at $timeStr (Open for ${duration}s)"
                historyManager.addEvent("🔒 [$timeStr] Drawer CLOSED (Open duration: ${duration}s)")
                showHeadsUpNotification(102, title, text)
            }
            "monitoring_stopped" -> {
                val reason = json.get("reason")?.asString ?: "Unknown reason"
                val title = "⚠️ Monitoring STOPPED!"
                val text = "Drawer camera monitoring stopped ($reason)"
                historyManager.addEvent("⚠️ [$timeStr] Monitoring STOPPED: $reason")
                showHeadsUpNotification(103, title, text)
            }
        }
    }

    private fun showHeadsUpNotification(id: Int, title: String, message: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, id, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        val disarmIntent = Intent(this, ViewerNotificationService::class.java).apply {
            action = ACTION_DISARM_REMOTE
        }
        val disarmPending = PendingIntent.getService(
            this, 999, disarmIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_cctv_lock)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSound(soundUri)
            .setVibrate(longArrayOf(0, 300, 200, 300))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_cctv_lock, "🛑 Disarm Camera", disarmPending)
            .build()

        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(id, notification)
    }

    private fun setupNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val alertChannel = NotificationChannel(
                CHANNEL_ALERT,
                "Drawer CCTV Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Heads-up alerts when drawer opens, closes, or monitoring stops"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 300, 200, 300)
            }

            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "Viewer Background Monitor",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps the viewer alert listener running in background"
                setShowBadge(false)
            }

            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(alertChannel)
            manager.createNotificationChannel(serviceChannel)
        }
    }

    private fun buildServiceNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        return NotificationCompat.Builder(this, CHANNEL_SERVICE)
            .setContentTitle("Drawer CCTV Viewer Active")
            .setContentText("Listening for drawer alerts in background")
            .setSmallIcon(R.drawable.ic_cctv_lock)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    override fun onDestroy() {
        signalingClient?.disconnect()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
