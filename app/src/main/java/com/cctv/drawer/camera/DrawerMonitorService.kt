package com.cctv.drawer.camera

import android.app.*
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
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
 * - High-Sensitivity Dual-Trigger: Catches light entering (>= 4.5 lux) OR gentle drawer slide (> 0.65 m/s²).
 * - Multi-Action Hold: Multiple open & closes keep recording without stopping immediately.
 * - Strict Close Rule: Finalizes recording ONLY when motion stops (< 0.30 m/s²) AND light is minimal (<= 3.5 lux)
 *   for 10 full seconds straight!
 * - Hardware wake-up sensors + high-priority HandlerThread + WifiLock ensure 100% reliability in background sleep.
 */
class DrawerMonitorService : Service(), SensorEventListener {

    private val tag = "DrawerMonitorService"

    private lateinit var sensorManager: SensorManager
    private var accelSensor: Sensor? = null
    private var lightSensor: Sensor? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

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
    private var lastMovementTime: Long = 0
    private var segmentStartTime: Long = 0
    private var currentRecordingFile: File? = null

    // Motion Detection Thresholds (Tuned for smooth, gentle drawer pulls)
    private var triggerThreshold = 0.65f
    private val STILLNESS_THRESHOLD = 0.30f
    private val REQUIRED_MOTION_SAMPLES = 2 // ~40ms sustained pull catches even subtle sliding

    // Light Detection Thresholds
    private val MINIMAL_LIGHT_THRESHOLD = 3.5f // Lux below which is closed inside dark cabinet
    private val OPEN_LIGHT_THRESHOLD = 4.5f // Lux above which light is entering from opening drawer
    private var baselineClosedLux = 0f
    private var currentLux = 0f

    // Timing & Strict 10s Still-Dark Closing Rule
    private val SEGMENT_DURATION_MS = 300_000L // 5-minute clips for extended open events
    private val STILL_DARK_REQUIRED_MS = 10_000L // 10s straight of zero motion AND minimal light
    private val EXTENDED_ABANDONED_TIMEOUT_MS = 300_000L // 5 full minutes stillness safeguard
    private var stillDarkStartTime = 0L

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

            // 1. Partial WakeLock: Keeps CPU running when screen turns off
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DrawerCCTV:MonitorWakeLock").apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L)
            }

            // 2. High-Performance WifiLock: Prevents Samsung TouchWiz Wi-Fi sleep policy from dropping connection
            try {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wifiLock = wifiManager?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "DrawerCCTV:WifiLock")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                Log.w(tag, "WifiLock warning: ${e.message}")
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
        // Maps 1..30 slider to 0.37 .. 0.95 m/s² (Default 15 -> 0.65 m/s²)
        triggerThreshold = 0.35f + (sensitivityProgress / 50.0f)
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
        sensorManager.unregisterListener(this)
        consecutiveMotionSamples = 0
        stillDarkStartTime = 0L

        if (cameraRecorder?.isCurrentlyRecording == true) {
            val duration = if (drawerOpenTime > 0) ((System.currentTimeMillis() - drawerOpenTime) / 1000).coerceAtLeast(1) else 1
            val file = cameraRecorder?.stopRecording()
            if (file != null) {
                uploadToCloudAsync(file, duration)
                signalingClient?.sendDrawerClosed(System.currentTimeMillis(), duration, file.absolutePath)
            }
        }

        Log.i(tag, "Drawer CCTV successfully DISARMED remotely.")
        signalingClient?.sendDisarmedStatus()
    }

    private fun armService() {
        currentState = DrawerState.IDLE
        isArmed = true
        isGravityInitialized = false
        consecutiveMotionSamples = 0
        stillDarkStartTime = 0L
        initSensors()
        Log.i(tag, "Drawer CCTV successfully ARMED remotely.")
        signalingClient?.sendArmedStatus()
    }

    private fun initSensors() {
        if (sensorThread == null) {
            sensorThread = HandlerThread("DrawerSensorThread", Process.THREAD_PRIORITY_URGENT_AUDIO).apply { start() }
            sensorHandler = Handler(sensorThread!!.looper)
        }

        // Request hardware WAKEUP sensors to guarantee delivery while phone is asleep
        accelSensor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER, true)
                ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        } else {
            sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        }

        lightSensor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT, true)
                ?: sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)
        } else {
            sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT)
        }

        accelSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI, 0, sensorHandler)
        }
        lightSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI, 0, sensorHandler)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        event ?: return
        if (!isArmed || currentState == DrawerState.DISARMED) return

        val now = System.currentTimeMillis()

        // 1. Light Sensor Handling
        if (event.sensor.type == Sensor.TYPE_LIGHT) {
            currentLux = event.values[0]
            if (currentState == DrawerState.IDLE) {
                // In closed drawer, track baseline gap light (only when dim)
                if (currentLux <= MINIMAL_LIGHT_THRESHOLD) {
                    baselineClosedLux = currentLux
                } else if (currentLux >= OPEN_LIGHT_THRESHOLD) {
                    // Light entered the drawer! Catches even the lightest gentle pull
                    Log.d(tag, "Light entered drawer (${currentLux} lux). Triggering open!")
                    onDrawerOpened()
                }
            } else if (currentState == DrawerState.OPEN_RECORDING) {
                // If light enters while open, reset the 10s still-dark timer
                if (currentLux > MINIMAL_LIGHT_THRESHOLD) {
                    stillDarkStartTime = 0L
                }
            }
            return
        }

        // 2. Hardware Accelerometer with Dynamic Gravity Filter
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
                // Gentle slide motion trigger (day or night)
                if (linearAccel > triggerThreshold) {
                    consecutiveMotionSamples++
                    if (consecutiveMotionSamples >= REQUIRED_MOTION_SAMPLES) {
                        consecutiveMotionSamples = 0
                        Log.d(tag, "Drawer motion detected ($linearAccel m/s²). Triggering open!")
                        onDrawerOpened()
                    }
                } else {
                    if (consecutiveMotionSamples > 0) consecutiveMotionSamples--
                }
            }

            DrawerState.OPEN_RECORDING -> {
                // Continuous 5-minute rollover while open
                if (now - segmentStartTime >= SEGMENT_DURATION_MS) {
                    rotateRecordingSegment()
                }

                // Initial 2s stabilization grace period
                if (now - drawerOpenTime < 2_000L) {
                    lastMovementTime = now
                    stillDarkStartTime = 0L
                    return
                }

                val isMotionActive = linearAccel > STILLNESS_THRESHOLD
                val isLightEntering = currentLux > MINIMAL_LIGHT_THRESHOLD

                if (isMotionActive || isLightEntering) {
                    // Drawer is moving or light is entering (someone is interacting or drawer is open)
                    // HOLD FRAME: Keep recording! Reset the 10-second still-dark countdown!
                    stillDarkStartTime = 0L
                    lastMovementTime = now
                } else {
                    // Both MOTION HAS STOPPED (< 0.30 m/s²) AND LIGHT IS MINIMAL (<= 3.5 lux)!
                    // Drawer is inside closed dark cabinet with no movement!
                    if (stillDarkStartTime == 0L) {
                        stillDarkStartTime = now
                        Log.d(tag, "Motion stopped & light minimal. Starting 10s straight countdown to close...")
                    } else {
                        val elapsedStillDark = now - stillDarkStartTime
                        if (elapsedStillDark >= STILL_DARK_REQUIRED_MS) {
                            Log.d(tag, "Motion stopped AND light minimal for 10s straight! Finalizing close.")
                            onDrawerClosed()
                            return
                        }
                    }

                    // Night-time / Extended safeguard: If completely motionless for 5 full minutes, finalize
                    if (now - lastMovementTime >= EXTENDED_ABANDONED_TIMEOUT_MS) {
                        Log.d(tag, "Drawer inactive for 5 minutes. Finalizing segment.")
                        onDrawerClosed()
                        return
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
        val now = System.currentTimeMillis()
        drawerOpenTime = now
        segmentStartTime = now
        lastMovementTime = now
        stillDarkStartTime = 0L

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
        Log.i(tag, "Drawer open >= 5 min. Segmenting 5-min clip and uploading to cloud...")
        segmentStartTime = System.currentTimeMillis()

        val completedSegment = cameraRecorder?.stopRecording()
        if (completedSegment != null) {
            uploadToCloudAsync(completedSegment, SEGMENT_DURATION_MS / 1000)
        }

        cameraRecorder?.startRecording(
            onStarted = { file -> currentRecordingFile = file },
            onError = { err -> Log.e(tag, "Error continuing segment: $err") }
        )
    }

    private fun onDrawerClosed() {
        if (currentState != DrawerState.OPEN_RECORDING) return
        currentState = DrawerState.BUFFER_CLOSING

        val closeTime = System.currentTimeMillis()
        val durationSeconds = ((closeTime - drawerOpenTime) / 1000).coerceAtLeast(1)

        Log.d(tag, "🔒 DRAWER CLOSED FINALIZED! Total duration: ${durationSeconds}s. Saving clip...")

        val savedFile = cameraRecorder?.stopRecording()
        signalingClient?.sendDrawerClosed(closeTime, durationSeconds, savedFile?.absolutePath)

        if (savedFile != null) {
            uploadToCloudAsync(savedFile, durationSeconds)
        }

        stillDarkStartTime = 0L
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
            sensorThread?.quitSafely()
            sensorThread = null
            sensorHandler = null
        } catch (e: Exception) {}

        try {
            networkCallback?.let { connectivityManager?.unregisterNetworkCallback(it) }
        } catch (e: Exception) {}

        try {
            signalingClient?.sendMonitoringStopped("Drawer Camera service stopped or monitoring closed")
        } catch (e: Exception) {}

        liveBroadcaster?.stopStreaming()
        cameraRecorder?.stopRecording()
        signalingClient?.disconnect()

        wifiLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock?.let {
            if (it.isHeld) it.release()
        }

        @Suppress("DEPRECATION")
        stopForeground(true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
