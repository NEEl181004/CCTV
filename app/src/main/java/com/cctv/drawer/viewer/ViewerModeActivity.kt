package com.cctv.drawer.viewer

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.cctv.drawer.R
import com.cctv.drawer.common.AppConstants
import com.cctv.drawer.databinding.ActivityViewerBinding
import com.cctv.drawer.signaling.SignalingClient
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

class ViewerModeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityViewerBinding
    private lateinit var authManager: BiometricAuthManager
    private lateinit var historyManager: HistoryManager
    private var signalingClient: SignalingClient? = null

    private val eventLogs = ArrayList<String>()
    private lateinit var logAdapter: ArrayAdapter<String>

    private var isLiveStreamActive = false
    private var isAuthorized = false
    private var isCameraArmed = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        historyManager = HistoryManager(this)
        setupLogList()
        setupListeners()

        // Hide UI until biometric/PIN verification succeeds
        binding.root.visibility = View.INVISIBLE

        authManager = BiometricAuthManager(
            activity = this,
            onAuthSuccess = {
                isAuthorized = true
                binding.root.visibility = View.VISIBLE
                initSignaling()
                startBackgroundViewerService()
            },
            onAuthFailed = { error ->
                Toast.makeText(this, "Authentication failed: $error", Toast.LENGTH_SHORT).show()
                finish()
            }
        )

        authManager.authenticate()
    }

    override fun onResume() {
        super.onResume()
        if (isAuthorized && ::logAdapter.isInitialized) {
            refreshLogs()
        }
    }

    private fun startBackgroundViewerService() {
        try {
            val serviceIntent = Intent(this, ViewerNotificationService::class.java)
            ContextCompat.startForegroundService(this, serviceIntent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun setupLogList() {
        eventLogs.clear()
        eventLogs.addAll(historyManager.getHistory())
        logAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, eventLogs)
        binding.listEvents.adapter = logAdapter
    }

    private fun refreshLogs() {
        eventLogs.clear()
        eventLogs.addAll(historyManager.getHistory())
        logAdapter.notifyDataSetChanged()
    }

    private fun setupListeners() {
        binding.btnToggleLiveFeed.setOnClickListener {
            toggleLiveFeed()
        }

        binding.btnToggleArmRemote.setOnClickListener {
            toggleRemoteArm()
        }

        binding.btnClearLog.setOnClickListener {
            historyManager.clearHistory()
            eventLogs.clear()
            logAdapter.notifyDataSetChanged()
        }
    }

    private fun toggleRemoteArm() {
        if (isCameraArmed) {
            signalingClient?.sendDisarmCommand()
            isCameraArmed = false
            binding.btnToggleArmRemote.text = "🛡️ Arm"
            binding.btnToggleArmRemote.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_green)
            binding.tvDrawerLiveBadge.text = "🛑 CAMERA DISARMED"
            binding.tvDrawerLiveBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            addLogEntry("🛑 Sent DISARM command to camera (Monitoring stopped)")
            Toast.makeText(this, "Sent DISARM command to camera", Toast.LENGTH_SHORT).show()
        } else {
            signalingClient?.sendArmCommand()
            isCameraArmed = true
            binding.btnToggleArmRemote.text = "🛑 Disarm"
            binding.btnToggleArmRemote.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_red)
            binding.tvDrawerLiveBadge.text = "🔒 DRAWER CLOSED"
            binding.tvDrawerLiveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            addLogEntry("🛡️ Sent ARM command to camera (Monitoring resumed)")
            Toast.makeText(this, "Sent ARM command to camera", Toast.LENGTH_SHORT).show()
        }
    }

    private fun initSignaling() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val pairingId = prefs.getString(AppConstants.KEY_PAIRING_ID, "default-drawer") ?: "default-drawer"

        signalingClient = SignalingClient(pairingId, isCamera = false) { topic, json ->
            runOnUiThread {
                handleRemoteStatus(json)
            }
        }
        signalingClient?.onFrameReceived = { frameBytes ->
            handleLiveFrame(frameBytes)
        }
        signalingClient?.connect {
            runOnUiThread {
                addLogEntry("📡 Connected to Drawer Network ($pairingId)")
            }
        }
    }

    private val decodeScope = CoroutineScope(Dispatchers.Default)
    private val isDecoding = AtomicBoolean(false)

    private fun handleLiveFrame(frameBytes: ByteArray) {
        if (!isLiveStreamActive) return
        // Drop incoming frame if previous is still decoding to keep video perfectly fluid in real time
        if (!isDecoding.compareAndSet(false, true)) return

        decodeScope.launch {
            try {
                val bitmap = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
                if (bitmap != null && isLiveStreamActive) {
                    runOnUiThread {
                        binding.ivLiveFrame.setImageBitmap(bitmap)
                        if (binding.ivLiveFrame.visibility != View.VISIBLE) {
                            binding.ivLiveFrame.visibility = View.VISIBLE
                            binding.layoutStreamPlaceholder.visibility = View.GONE
                        }
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                isDecoding.set(false)
            }
        }
    }

    private fun handleRemoteStatus(json: JsonObject) {
        val event = json.get("event")?.asString ?: return
        val timestamp = json.get("timestamp")?.asLong ?: System.currentTimeMillis()
        val timeStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(timestamp))

        when (event) {
            "opened" -> {
                binding.tvDrawerLiveBadge.text = "🚨 DRAWER OPENED!"
                binding.tvDrawerLiveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                addLogEntry("🚨 [$timeStr] Drawer was OPENED")
                triggerAlarmNotice()
            }
            "closed" -> {
                val duration = json.get("duration")?.asLong ?: 0
                binding.tvDrawerLiveBadge.text = "🔒 DRAWER CLOSED"
                binding.tvDrawerLiveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                addLogEntry("🔒 [$timeStr] Drawer CLOSED (Open duration: ${duration}s)")
            }
            "disarmed" -> {
                isCameraArmed = false
                binding.btnToggleArmRemote.text = "🛡️ Arm"
                binding.btnToggleArmRemote.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_green)
                binding.tvDrawerLiveBadge.text = "🛑 CAMERA DISARMED"
                binding.tvDrawerLiveBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
                addLogEntry("🛑 [$timeStr] Camera was DISARMED")
            }
            "armed" -> {
                isCameraArmed = true
                binding.btnToggleArmRemote.text = "🛑 Disarm"
                binding.btnToggleArmRemote.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_red)
                binding.tvDrawerLiveBadge.text = "🔒 DRAWER CLOSED"
                binding.tvDrawerLiveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
                addLogEntry("🛡️ [$timeStr] Camera was ARMED")
            }
            "monitoring_stopped" -> {
                val reason = json.get("reason")?.asString ?: "Unknown reason"
                binding.tvDrawerLiveBadge.text = "⚠️ MONITORING STOPPED"
                binding.tvDrawerLiveBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                addLogEntry("⚠️ [$timeStr] Camera MONITORING STOPPED: $reason")
                triggerAlarmNotice()
            }
        }
    }

    private fun toggleLiveFeed() {
        if (!isLiveStreamActive) {
            isLiveStreamActive = true
            binding.btnToggleLiveFeed.text = "⏹️ Stop Live Feed"
            binding.btnToggleLiveFeed.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_red)
            binding.ivLiveFrame.visibility = View.GONE
            binding.layoutStreamPlaceholder.visibility = View.VISIBLE
            binding.tvLivePlaceholder.text = "Waking camera and receiving live stream..."
            signalingClient?.requestLiveFeed(true)
            addLogEntry("👁️ Requested live feed from drawer camera")
        } else {
            isLiveStreamActive = false
            binding.btnToggleLiveFeed.text = "👁️ Wake & View Live Feed"
            binding.btnToggleLiveFeed.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent)
            binding.ivLiveFrame.visibility = View.GONE
            binding.ivLiveFrame.setImageBitmap(null)
            binding.layoutStreamPlaceholder.visibility = View.VISIBLE
            binding.tvLivePlaceholder.text = "Camera is in Ultra-Low Power Standby"
            signalingClient?.requestLiveFeed(false)
            addLogEntry("⏹️ Stopped live feed. Camera returned to ultra-low power standby.")
        }
    }

    private fun triggerAlarmNotice() {
        try {
            // Vibrate
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(500, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(500)
            }

            // Notification sound
            val notificationUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(this, notificationUri)
            ringtone?.play()
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun addLogEntry(entry: String) {
        historyManager.addEvent(entry)
        eventLogs.add(0, entry)
        logAdapter.notifyDataSetChanged()
    }

    override fun onDestroy() {
        if (isLiveStreamActive) {
            signalingClient?.requestLiveFeed(false)
        }
        signalingClient?.disconnect()
        super.onDestroy()
    }
}
