package com.cctv.drawer.camera

import android.app.*
import android.content.Context
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.cctv.drawer.MainActivity
import com.cctv.drawer.R
import com.cctv.drawer.cloud.TelegramCloudUploader
import com.cctv.drawer.common.AppConstants
import com.cctv.drawer.signaling.SignalingClient
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.sqrt

/**
 * Ultra-Low-Power Drawer Monitor Foreground Service:
 * Stays alive with screen OFF via PARTIAL_WAKE_LOCK while drawing only 2-5mA.
 * Listens to linear acceleration along the drawer axis.
 * Immediately notifies the Viewer and records when the drawer opens;
 * saves clip and notifies when closed.
 * Also handles on-demand live feed wake commands when the drawer is closed.
 */
class DrawerMonitorService : Service(), SensorEventListener {

    private val tag = "DrawerMonitorService"

    private lateinit var sensorManager: SensorManager
    private var accelSensor: Sensor? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var signalingClient: SignalingClient? = null
    private var cameraRecorder: SilentCameraRecorder? = null
    private var liveBroadcaster: LiveStreamBroadcaster? = null
    private lateinit var telegramUploader: TelegramCloudUploader
    private val serviceScope = CoroutineScope(Dispatchers.IO)

    // Drawer State Tracking
    private var isDrawerOpen = false
    private var drawerOpenTime: Long = 0
    private var lastMovementTime: Long = 0
    private var segmentStartTime: Long = 0
    private var currentRecordingFile: File? = null

    // Dynamic Sensitivity (m/s²)
    private var triggerThreshold = 1.5f

    // Live Stream state
    private var isLiveStreamActive = false

    override fun onCreate() {
        super.onCreate()
        try {
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            cameraRecorder = SilentCameraRecorder(this)
            telegramUploader = TelegramCloudUploader(this)
            liveBroadcaster = LiveStreamBroadcaster(this) { jpegBytes ->
                signalingClient?.sendStreamFrame(jpegBytes)
            }

            // Acquire partial wake lock to allow sensor processing while screen is OFF
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DrawerCCTV:MonitorWakeLock").apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L) // 24 hours safe timeout
            }

            setupNotificationChannel()
            startForeground(1001, buildNotification("Drawer CCTV Armed - Ultra-Low Power Active"))

            loadPreferences()
            initSignaling()
            initSensors()
        } catch (e: Exception) {
            Log.e(tag, "Fatal error initializing DrawerMonitorService: ${e.message}", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            setupNotificationChannel()
            startForeground(1001, buildNotification("Drawer CCTV Armed - Ultra-Low Power Active"))
        } catch (e: Exception) {
            Log.e(tag, "Error in onStartCommand: ${e.message}", e)
        }
        return START_STICKY
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val sensitivityProgress = prefs.getInt(AppConstants.KEY_SENSITIVITY, 15)
        // Maps 1..30 slider to 0.5f .. 3.5f threshold
        triggerThreshold = 0.5f + (sensitivityProgress / 10.0f)
    }

    private fun initSignaling() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val pairingId = prefs.getString(AppConstants.KEY_PAIRING_ID, "default-drawer") ?: "default-drawer"

        signalingClient = SignalingClient(pairingId, isCamera = true) { topic, json ->
            handleRemoteCommand(json)
        }
        signalingClient?.connect()
    }

    private fun handleRemoteCommand(json: JsonObject) {
        val command = json.get("command")?.asString ?: return
        when (command) {
            "wake_live" -> {
                Log.d(tag, "Remote on-demand live feed requested")
                startLiveFeed()
            }
            "stop_live" -> {
                Log.d(tag, "Remote live feed stopped")
                stopLiveFeed()
            }
        }
    }

    private fun initSensors() {
        // Try linear acceleration (gravity-isolated); fallback to standard accelerometer
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        accelSensor?.let {
            // SENSOR_DELAY_NORMAL (sampling ~5-10Hz) for absolute minimum power draw
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return

        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]

        val magnitude = sqrt((x * x + y * y + z * z).toDouble()).toFloat()

        // If drawer is closed, check for opening jerk / slide
        if (!isDrawerOpen) {
            if (magnitude > triggerThreshold) {
                onDrawerOpened()
            }
        } else {
            val now = System.currentTimeMillis()
            // Drawer is currently open; track stillness to detect when it closes
            if (magnitude > 0.8f) {
                lastMovementTime = now
            } else {
                // If drawer has been stationary for 3.5 seconds, consider it closed
                if (now - lastMovementTime > 3500) {
                    onDrawerClosed()
                    return
                }
            }

            // Continuous Open Safeguard: If open > 120s, chunk segment to Telegram Cloud and continue
            if (now - segmentStartTime > 120_000) {
                rotateRecordingSegment()
            }
        }
    }

    private fun onDrawerOpened() {
        isDrawerOpen = true
        drawerOpenTime = System.currentTimeMillis()
        segmentStartTime = drawerOpenTime
        lastMovementTime = drawerOpenTime

        Log.d(tag, "🚨 DRAWER OPENED DETECTED! Initiating silent recording and alert...")

        // 1. Send instant alert to Viewer phone
        signalingClient?.sendDrawerOpened(drawerOpenTime)

        // 2. Start silent video recording immediately
        cameraRecorder?.startRecording(
            onStarted = { file ->
                currentRecordingFile = file
            },
            onError = { error ->
                Log.e(tag, "Camera recording error: $error")
            }
        )
    }

    private fun rotateRecordingSegment() {
        Log.i(tag, "Drawer kept open > 2 min. Segmenting clip and uploading to cloud...")
        segmentStartTime = System.currentTimeMillis()

        val completedSegment = cameraRecorder?.stopRecording()
        if (completedSegment != null) {
            uploadToCloudAsync(completedSegment, 120)
        }

        // Seamlessly continue recording next segment
        cameraRecorder?.startRecording(
            onStarted = { file -> currentRecordingFile = file },
            onError = { err -> Log.e(tag, "Error continuing segment: $err") }
        )
    }

    private fun onDrawerClosed() {
        val closeTime = System.currentTimeMillis()
        val durationSeconds = (closeTime - drawerOpenTime) / 1000
        isDrawerOpen = false

        Log.d(tag, "🔒 DRAWER CLOSED! Duration: ${durationSeconds}s. Saving clip...")

        // 1. Stop recording and save file
        val savedFile = cameraRecorder?.stopRecording()

        // 2. Send instant closing alert to Viewer phone
        signalingClient?.sendDrawerClosed(closeTime, durationSeconds, savedFile?.absolutePath)

        // 3. Upload to Free Telegram Cloud and auto-delete locally
        if (savedFile != null) {
            uploadToCloudAsync(savedFile, durationSeconds)
        }
    }

    private fun uploadToCloudAsync(file: File, durationSeconds: Long) {
        if (!telegramUploader.isConfigured()) {
            Log.d(tag, "Telegram Cloud not configured; keeping clip locally.")
            return
        }

        serviceScope.launch {
            val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
            val autoDelete = prefs.getBoolean(AppConstants.KEY_AUTO_DELETE_LOCAL, true)
            val result = telegramUploader.uploadVideo(file, durationSeconds, autoDeleteLocal = autoDelete)
            Log.i(tag, "Telegram upload result: ${result.second}")
        }
    }

    private fun startLiveFeed() {
        if (isLiveStreamActive || isDrawerOpen) return
        isLiveStreamActive = true
        Log.i(tag, "Starting live video stream broadcast to viewer...")

        liveBroadcaster?.startStreaming { err ->
            Log.e(tag, "Live stream broadcast error: $err")
            isLiveStreamActive = false
        }
    }

    private fun stopLiveFeed() {
        if (!isLiveStreamActive) return
        isLiveStreamActive = false
        Log.i(tag, "Stopping live video stream broadcast...")
        liveBroadcaster?.stopStreaming()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun setupNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                AppConstants.NOTIFICATION_CHANNEL_MONITOR,
                "Drawer CCTV Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the drawer camera sensor monitoring in ultra-low power"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        return NotificationCompat.Builder(this, AppConstants.NOTIFICATION_CHANNEL_MONITOR)
            .setContentTitle("🔒 Drawer CCTV")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_cctv_lock)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        sensorManager.unregisterListener(this)
        liveBroadcaster?.stopStreaming()
        cameraRecorder?.stopRecording()
        signalingClient?.disconnect()
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
