package com.cctv.drawer.camera

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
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
 * Accurately detects drawer opening and closing using sensor fusion (accelerometer + ambient light).
 * Records continuous footage while the drawer is open, segmenting long events into 5-minute clips.
 */
class DrawerMonitorService : Service(), SensorEventListener {

    private val tag = "DrawerMonitorService"

    private lateinit var sensorManager: SensorManager
    private var accelSensor: Sensor? = null
    private var lightSensor: Sensor? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var signalingClient: SignalingClient? = null
    private var cameraRecorder: SilentCameraRecorder? = null
    private var liveBroadcaster: LiveStreamBroadcaster? = null
    private lateinit var telegramUploader: TelegramCloudUploader
    private val serviceScope = CoroutineScope(Dispatchers.IO)

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    enum class DrawerState {
        IDLE,
        OPEN_RECORDING,
        BUFFER_CLOSING,
        DISARMED
    }

    private var currentState = DrawerState.IDLE
    private var drawerOpenTime: Long = 0
    private var segmentStartTime: Long = 0
    private var currentRecordingFile: File? = null

    // Motion Detection Thresholds
    private var triggerThreshold = 1.15f
    private val STILLNESS_THRESHOLD = 0.35f
    private val CLOSING_MOTION_THRESHOLD = 0.95f
    private val REQUIRED_MOTION_SAMPLES = 2

    // Timing & Segmentation
    private val SEGMENT_DURATION_MS = 300_000L // 5-minute segments for long openings
    private val MIN_OPEN_STABILIZE_MS = 3_000L // 3s opening grace period
    private val CLOSE_STILLNESS_DURATION_MS = 2_500L // 2.5s stillness AFTER closing motion
    private val MIN_RECORDING_DURATION_MS = 8_000L // Minimum 8 seconds total clip duration

    // Closing detection tracking
    private var hasClosingMotionStarted = false
    private var closingMotionTime: Long = 0

    // Ambient Light Sensor Tracking
    private var maxLuxObserved = 0f

    // Live Stream state
    private var isLiveStreamActive = false
    private var isArmed = true

    // Dynamic Gravity Filter
    private val gravity = FloatArray(3)
    private var isGravityInitialized = false
    private var consecutiveMotionSamples = 0

    override fun onCreate() {
        super.onCreate()
        try {
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            cameraRecorder = SilentCameraRecorder(this)
            telegramUploader = TelegramCloudUploader(this)
            liveBroadcaster = LiveStreamBroadcaster(this) { jpegBytes ->
                signalingClient?.sendStreamFrame(jpegBytes)
            }

            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DrawerCCTV:MonitorWakeLock").apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L)
            }

            setupNotificationChannel()
            startForegroundServiceCompat()

            loadPreferences()
            initSignaling()
            initSensors()
            initNetworkMonitoring()
        } catch (e: Exception) {
            Log.e(tag, "Fatal error initializing DrawerMonitorService: ${e.message}", e)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            setupNotificationChannel()
            startForegroundServiceCompat()
        } catch (e: Exception) {
            Log.e(tag, "Error in onStartCommand: ${e.message}", e)
        }
        return START_STICKY
    }

    private fun startForegroundServiceCompat() {
        val notification = buildNotification("Drawer CCTV Armed - Ultra-Low Power Active")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                1001,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                1001,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(1001, notification)
        }
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val sensitivityProgress = prefs.getInt(AppConstants.KEY_SENSITIVITY, 15)
        triggerThreshold = 0.40f + (sensitivityProgress / 20.0f)
    }

    private fun initSignaling() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val pairingId = prefs.getString(AppConstants.KEY_PAIRING_ID, "default-drawer") ?: "default-drawer"

        signalingClient = SignalingClient(pairingId, isCamera = true) { topic, json ->
            handleRemoteCommand(json)
        }
        signalingClient?.connect()
    }

    private fun initNetworkMonitoring() {
        try {
            connectivityManager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            networkCallback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(tag, "Internet connection restored! Draining offline video pool to Telegram...")
                    serviceScope.launch {
                        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
                        val autoDelete = prefs.getBoolean(AppConstants.KEY_AUTO_DELETE_LOCAL, true)
                        val drained = telegramUploader.drainOfflinePool(autoDelete)
                        Log.i(tag, "Drained $drained pending offline videos to Telegram Cloud.")
                    }
                }
            }
            connectivityManager?.registerNetworkCallback(request, networkCallback!!)
        } catch (e: Exception) {
            Log.e(tag, "Error registering network callback: ${e.message}")
        }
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
        currentState = DrawerState.DISARMED
        isArmed = false
        stopLiveFeed()
        cameraRecorder?.stopRecording()
        sensorManager.unregisterListener(this)
        consecutiveMotionSamples = 0
        hasClosingMotionStarted = false
        Log.i(tag, "Drawer CCTV successfully DISARMED remotely.")
        signalingClient?.sendDisarmedStatus()
    }

    private fun armService() {
        currentState = DrawerState.IDLE
        isArmed = true
        isGravityInitialized = false
        consecutiveMotionSamples = 0
        hasClosingMotionStarted = false
        maxLuxObserved = 0f
        initSensors()
        Log.i(tag, "Drawer CCTV successfully ARMED remotely.")
        signalingClient?.sendArmedStatus()
    }

    private fun initSensors() {
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        accelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }

        lightSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)
        lightSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        if (!isArmed || currentState == DrawerState.DISARMED) return

        val now = System.currentTimeMillis()

        // Handle Ambient Light Sensor (Multi-Sensor Fusion)
        if (event.sensor.type == Sensor.TYPE_LIGHT) {
            val lux = event.values[0]
            if (currentState == DrawerState.OPEN_RECORDING) {
                if (lux > maxLuxObserved) {
                    maxLuxObserved = lux
                }
                // If drawer opened in a lit room (> 3 lux) and suddenly drops to pitch dark (<= 0.5 lux),
                // drawer was closed into the dark cabinet!
                if (maxLuxObserved >= 3.0f && lux <= 0.5f && (now - drawerOpenTime >= MIN_OPEN_STABILIZE_MS)) {
                    Log.d(tag, "Light sensor detected pitch darkness (drawer shut). Closing event confirmed.")
                    hasClosingMotionStarted = true
                    closingMotionTime = now - (CLOSE_STILLNESS_DURATION_MS - 500)
                }
            }
            return
        }

        // Handle Accelerometer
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

        val linearX = event.values[0] - gravity[0]
        val linearY = event.values[1] - gravity[1]
        val linearZ = event.values[2] - gravity[2]
        val linearAccel = sqrt((linearX * linearX + linearY * linearY + linearZ * linearZ).toDouble()).toFloat()

        when (currentState) {
            DrawerState.IDLE -> {
                // Closed drawer waiting for opening slide
                if (linearAccel > triggerThreshold) {
                    consecutiveMotionSamples++
                    if (consecutiveMotionSamples >= REQUIRED_MOTION_SAMPLES) {
                        consecutiveMotionSamples = 0
                        onDrawerOpened()
                    }
                } else {
                    if (consecutiveMotionSamples > 0) consecutiveMotionSamples--
                }
            }

            DrawerState.OPEN_RECORDING -> {
                // Continuous 5-minute segmentation rollover
                if (now - segmentStartTime >= SEGMENT_DURATION_MS) {
                    rotateRecordingSegment()
                }

                // Grace period: ignore close triggers for first 3 seconds after opening
                if (now - drawerOpenTime < MIN_OPEN_STABILIZE_MS) {
                    return
                }

                // Accurate Closing Detection:
                // Require an actual closing push/slam followed by stillness before closing
                if (!hasClosingMotionStarted) {
                    if (linearAccel > CLOSING_MOTION_THRESHOLD) {
                        hasClosingMotionStarted = true
                        closingMotionTime = now
                        Log.d(tag, "Closing push/bump detected! Waiting for drawer to settle...")
                    }
                } else {
                    if (linearAccel > STILLNESS_THRESHOLD) {
                        // Still vibrating or moving during close
                        closingMotionTime = now
                    } else {
                        // Settled and stationary after the closing push
                        if (now - closingMotionTime >= CLOSE_STILLNESS_DURATION_MS) {
                            onDrawerClosed()
                            return
                        }
                    }
                }
            }

            DrawerState.BUFFER_CLOSING -> {
                // Buffering closing segment; ignore sensor
            }

            DrawerState.DISARMED -> {}
        }
    }

    private fun onDrawerOpened() {
        if (currentState != DrawerState.IDLE) return
        currentState = DrawerState.OPEN_RECORDING

        if (isLiveStreamActive) {
            stopLiveFeed()
        }
        drawerOpenTime = System.currentTimeMillis()
        segmentStartTime = drawerOpenTime
        hasClosingMotionStarted = false
        maxLuxObserved = 0f

        Log.d(tag, "🚨 DRAWER OPENED DETECTED! Initiating ultra-wide silent recording and alert...")

        cameraRecorder?.startRecording(
            onStarted = { file ->
                currentRecordingFile = file
            },
            onError = { error ->
                Log.e(tag, "Camera recording error: $error")
            }
        )

        signalingClient?.sendDrawerOpened(drawerOpenTime)
    }

    private fun rotateRecordingSegment() {
        Log.i(tag, "Drawer kept open >= 5 min. Segmenting 5-min clip and uploading to cloud...")
        segmentStartTime = System.currentTimeMillis()

        val completedSegment = cameraRecorder?.stopRecording()
        if (completedSegment != null) {
            uploadToCloudAsync(completedSegment, SEGMENT_DURATION_MS / 1000)
        }

        // Seamlessly continue recording next 5-minute segment
        cameraRecorder?.startRecording(
            onStarted = { file -> currentRecordingFile = file },
            onError = { err -> Log.e(tag, "Error continuing segment: $err") }
        )
    }

    private fun onDrawerClosed() {
        if (currentState != DrawerState.OPEN_RECORDING) return
        currentState = DrawerState.BUFFER_CLOSING

        val closeTime = System.currentTimeMillis()
        val durationSoFar = closeTime - drawerOpenTime

        if (durationSoFar < MIN_RECORDING_DURATION_MS) {
            val remainingMs = MIN_RECORDING_DURATION_MS - durationSoFar
            Log.d(tag, "Drawer closed quickly (${durationSoFar}ms). Buffering post-close for ${remainingMs}ms...")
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

        Log.d(tag, "🔒 DRAWER CLOSED FINALIZED! Total duration: ${durationSeconds}s. Saving clip...")

        val savedFile = cameraRecorder?.stopRecording()
        signalingClient?.sendDrawerClosed(finalCloseTime, durationSeconds, savedFile?.absolutePath)

        if (savedFile != null) {
            uploadToCloudAsync(savedFile, durationSeconds)
        }

        hasClosingMotionStarted = false
        maxLuxObserved = 0f
        currentState = DrawerState.IDLE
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
        if (isLiveStreamActive || currentState != DrawerState.IDLE || cameraRecorder?.isCurrentlyRecording == true) {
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
        currentState = DrawerState.DISARMED
        isArmed = false
        isLiveStreamActive = false
        sensorManager.unregisterListener(this)
        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (e: Exception) {}

        try {
            signalingClient?.sendMonitoringStopped("Drawer Camera service stopped or monitoring closed")
        } catch (e: Exception) {}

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
