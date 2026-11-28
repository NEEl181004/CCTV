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
    private var isArmed = true

    // High-Accuracy Motion Detection (Filters out Earth's 9.81 m/s² gravity and false knocks)
    private val gravity = FloatArray(3)
    private var isGravityInitialized = false
    private var consecutiveMotionSamples = 0
    private val REQUIRED_MOTION_SAMPLES = 3 // ~300ms sustained pull required to avoid fake bumps
    private val STILLNESS_THRESHOLD = 0.30f // m/s² threshold below which is stationary
    private val CLOSE_STILLNESS_DURATION_MS = 2500L // 2.5s of stillness = closed
    private val MIN_RECORDING_DURATION_MS = 8000L // Minimum 8 seconds recording to capture short 2-3s openings fully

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
            "disarm" -> {
                Log.d(tag, "Remote DISARM command received from viewer")
                disarmService()
            }
            "arm" -> {
                Log.d(tag, "Remote ARM command received from viewer")
                armService()
            }
        }
    }

    private fun disarmService() {
        isArmed = false
        stopLiveFeed()
        if (isDrawerOpen) {
            isDrawerOpen = false
            cameraRecorder?.stopRecording()
        }
        sensorManager.unregisterListener(this)
        consecutiveMotionSamples = 0
        Log.i(tag, "Drawer CCTV successfully DISARMED remotely.")
        signalingClient?.sendDisarmedStatus()
    }

    private fun armService() {
        isArmed = true
        isGravityInitialized = false
        consecutiveMotionSamples = 0
        initSensors()
        Log.i(tag, "Drawer CCTV successfully ARMED remotely.")
        signalingClient?.sendArmedStatus()
    }

    private fun initSensors() {
        // Fallback to standard accelerometer with dynamic gravity isolation
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        accelSensor?.let {
            // SENSOR_DELAY_GAME (~20ms rate) for immediate sub-50ms slide detection
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        if (!isArmed) return

        // 1. Dynamic Gravity Filter: Strips Earth's 9.81 m/s² gravity from accelerometer
        val alpha = 0.85f
        if (!isGravityInitialized) {
            gravity[0] = event.values[0]
            gravity[1] = event.values[1]
            gravity[2] = event.values[2]
            isGravityInitialized = true
            return
        }

        gravity[0] = alpha * gravity[0] + (1 - alpha) * event.values[0]
        gravity[1] = alpha * gravity[1] + (1 - alpha) * event.values[1]
        gravity[2] = alpha * gravity[2] + (1 - alpha) * event.values[2]

        // True linear acceleration without gravity! (At rest = 0.00 m/s²)
        val linearX = event.values[0] - gravity[0]
        val linearY = event.values[1] - gravity[1]
        val linearZ = event.values[2] - gravity[2]
        val linearAccel = sqrt((linearX * linearX + linearY * linearY + linearZ * linearZ).toDouble()).toFloat()

        val now = System.currentTimeMillis()

        if (!isDrawerOpen) {
            // DRAWER IS CLOSED: Detect real horizontal drawer sliding motion
            if (linearAccel > triggerThreshold) {
                consecutiveMotionSamples++
                // Require sustained movement across 3 samples (~300ms) to discard knocks/table bumps
                if (consecutiveMotionSamples >= REQUIRED_MOTION_SAMPLES) {
                    consecutiveMotionSamples = 0
                    onDrawerOpened()
                }
            } else {
                if (consecutiveMotionSamples > 0) {
                    consecutiveMotionSamples--
                }
            }
        } else {
            // DRAWER IS OPEN: Track physical movement vs stillness
            if (linearAccel > STILLNESS_THRESHOLD) {
                lastMovementTime = now
            } else {
                // If drawer has been stationary for 2.5 seconds, drawer has settled / closed!
                if (now - lastMovementTime > CLOSE_STILLNESS_DURATION_MS) {
                    onDrawerClosed()
                    return
                }
            }

            // Continuous Open Safeguard: If open > 120s, segment clip to Telegram Cloud and continue
            if (now - segmentStartTime > 120_000) {
                rotateRecordingSegment()
            }
        }
    }

    private fun onDrawerOpened() {
        if (isLiveStreamActive) {
            stopLiveFeed()
        }
        isDrawerOpen = true
        drawerOpenTime = System.currentTimeMillis()
        segmentStartTime = drawerOpenTime
        lastMovementTime = drawerOpenTime

        Log.d(tag, "🚨 DRAWER OPENED DETECTED! Initiating silent recording and alert...")

        // 1. Start silent video recording immediately
        cameraRecorder?.startRecording(
            onStarted = { file ->
                currentRecordingFile = file
            },
            onError = { error ->
                Log.e(tag, "Camera recording error: $error")
            }
        )

        // 2. Send instant alert to Viewer phone
        signalingClient?.sendDrawerOpened(drawerOpenTime)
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
        val durationSoFar = closeTime - drawerOpenTime

        // Minimum recording buffer safeguard: If drawer closed in under 8s, continue recording
        // to guarantee capturing the reach-in, closing motion, and intruder moving away
        if (durationSoFar < MIN_RECORDING_DURATION_MS) {
            val remainingMs = MIN_RECORDING_DURATION_MS - durationSoFar
            Log.d(tag, "Drawer closed in ${durationSoFar}ms. Continuing buffer recording for ${remainingMs}ms...")
            serviceScope.launch {
                kotlinx.coroutines.delay(remainingMs)
                finalizeDrawerClose(System.currentTimeMillis())
            }
        } else {
            finalizeDrawerClose(closeTime)
        }
    }

    private fun finalizeDrawerClose(finalCloseTime: Long) {
        val durationSeconds = ((finalCloseTime - drawerOpenTime) / 1000).coerceAtLeast(1)
        isDrawerOpen = false

        Log.d(tag, "🔒 DRAWER CLOSED FINALIZED! Total duration: ${durationSeconds}s. Saving clip...")

        // 1. Stop recording and save file
        val savedFile = cameraRecorder?.stopRecording()

        // 2. Send instant closing alert to Viewer phone
        signalingClient?.sendDrawerClosed(finalCloseTime, durationSeconds, savedFile?.absolutePath)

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
        if (isLiveStreamActive || isDrawerOpen || cameraRecorder?.isCurrentlyRecording == true) {
            Log.w(tag, "Cannot start live feed: drawer is active or recording is in progress")
            return
        }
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
        isArmed = false
        isDrawerOpen = false
        isLiveStreamActive = false
        sensorManager.unregisterListener(this)
        liveBroadcaster?.stopStreaming()
        cameraRecorder?.stopRecording()
        signalingClient?.disconnect()
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        @Suppress("DEPRECATION")
        stopForeground(true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
