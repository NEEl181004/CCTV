package com.cctv.drawer.camera

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.SeekBar
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cctv.drawer.R
import com.cctv.drawer.cloud.TelegramCloudUploader
import com.cctv.drawer.common.AppConstants
import com.cctv.drawer.databinding.ActivityCameraBinding
import kotlinx.coroutines.launch

class CameraModeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCameraBinding
    private var isArmed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadSettings()
        setupListeners()
    }

    private fun loadSettings() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val sensitivity = prefs.getInt(AppConstants.KEY_SENSITIVITY, 15)
        binding.seekSensitivity.progress = sensitivity
        updateSensitivityLabel(sensitivity)

        binding.etTelegramBotToken.setText(prefs.getString(AppConstants.KEY_TELEGRAM_BOT_TOKEN, ""))
        binding.etTelegramChatId.setText(prefs.getString(AppConstants.KEY_TELEGRAM_CHAT_ID, ""))
        binding.cbAutoDeleteLocal.isChecked = prefs.getBoolean(AppConstants.KEY_AUTO_DELETE_LOCAL, true)
    }

    private fun setupListeners() {
        binding.btnSaveAndTestTelegram.setOnClickListener {
            saveTelegramConfig()
            testTelegramConnection()
        }

        binding.cbAutoDeleteLocal.setOnCheckedChangeListener { _, isChecked ->
            val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putBoolean(AppConstants.KEY_AUTO_DELETE_LOCAL, isChecked).apply()
        }
        binding.seekSensitivity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                updateSensitivityLabel(progress)
                val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit().putInt(AppConstants.KEY_SENSITIVITY, progress).apply()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        binding.btnDisableBatteryOpt.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }

        binding.btnKillBackgroundApps.setOnClickListener {
            cleanBackgroundProcesses()
        }

        binding.btnToggleArm.setOnClickListener {
            toggleArmState()
        }

        binding.btnBlackScreen.setOnClickListener {
            // Screen to true black covert overlay
            enterBlackScreenMode()
        }
    }

    private fun saveTelegramConfig() {
        val token = binding.etTelegramBotToken.text.toString().trim()
        val chatId = binding.etTelegramChatId.text.toString().trim()
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(AppConstants.KEY_TELEGRAM_BOT_TOKEN, token)
            .putString(AppConstants.KEY_TELEGRAM_CHAT_ID, chatId)
            .apply()
    }

    private fun testTelegramConnection() {
        Toast.makeText(this, "Testing Telegram connection...", Toast.LENGTH_SHORT).show()
        val uploader = TelegramCloudUploader(this)
        lifecycleScope.launch {
            val result = uploader.sendTestMessage()
            if (result.first) {
                Toast.makeText(this@CameraModeActivity, "✅ ${result.second}", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this@CameraModeActivity, "❌ ${result.second}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateSensitivityLabel(progress: Int) {
        val threshold = 0.5f + (progress / 10.0f)
        val levelName = when {
            progress < 10 -> "High Sensitivity"
            progress < 20 -> "Medium Sensitivity"
            else -> "Low Sensitivity"
        }
        binding.tvSensitivityLabel.text = "Drawer Slide Sensitivity: $levelName (${String.format("%.1f", threshold)} m/s²)"
    }

    private fun toggleArmState() {
        if (!isArmed) {
            val intent = Intent(this, DrawerMonitorService::class.java)
            ContextCompat.startForegroundService(this, intent)
            isArmed = true
            binding.tvMonitorStatus.text = "Status: 🛡️ ARMED & MONITORING (Screen can be OFF)"
            binding.tvMonitorStatus.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            binding.btnToggleArm.text = "Disarm Drawer Monitor"
            binding.btnToggleArm.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_red)
            Toast.makeText(this, "Drawer CCTV Armed! Put phone in drawer and turn screen off.", Toast.LENGTH_LONG).show()
        } else {
            val intent = Intent(this, DrawerMonitorService::class.java)
            stopService(intent)
            isArmed = false
            binding.tvMonitorStatus.text = "Status: IDLE / UNARMED"
            binding.tvMonitorStatus.setTextColor(ContextCompat.getColor(this, R.color.accent))
            binding.btnToggleArm.text = "🛡️ Arm Drawer & Start Monitor"
            binding.btnToggleArm.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_green)
        }
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "Battery optimizations already disabled for Drawer CCTV", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun cleanBackgroundProcesses() {
        try {
            val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val runningApps = activityManager.runningAppProcesses
            var killedCount = 0
            if (runningApps != null) {
                for (proc in runningApps) {
                    if (proc.processName != packageName && !proc.processName.startsWith("com.android.")) {
                        activityManager.killBackgroundProcesses(proc.processName)
                        killedCount++
                    }
                }
            }
            Toast.makeText(this, "Cleaned $killedCount background processes for ultra-power saving", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Memory cleanup completed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun enterBlackScreenMode() {
        // True black screen for AMOLED Samsung A7 (0 pixels emit light)
        val window = window
        val params = window.attributes
        params.screenBrightness = 0.01f
        window.attributes = params
        binding.root.setBackgroundColor(0xFF000000.toInt())
        Toast.makeText(this, "Entered Covert Black Mode. Press Back to exit.", Toast.LENGTH_SHORT).show()
    }
}
