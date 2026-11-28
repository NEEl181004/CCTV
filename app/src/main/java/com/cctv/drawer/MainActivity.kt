package com.cctv.drawer

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cctv.drawer.camera.CameraModeActivity
import com.cctv.drawer.common.AppConstants
import com.cctv.drawer.common.AutoUpdater
import com.cctv.drawer.databinding.ActivityMainBinding
import com.cctv.drawer.viewer.ViewerModeActivity
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var autoUpdater: AutoUpdater

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val cameraGranted = permissions[Manifest.permission.CAMERA] ?: false
        val audioGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false

        if (!cameraGranted || !audioGranted) {
            Toast.makeText(this, "Camera and Microphone permissions are required", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        autoUpdater = AutoUpdater(this)
        loadSavedConfig()
        requestAppPermissions()
        setupListeners()
        checkPreviousCrash()
    }

    private fun checkPreviousCrash() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val trace = prefs.getString("last_crash_trace", null)
        if (trace != null) {
            prefs.edit().remove("last_crash_trace").apply()
            android.app.AlertDialog.Builder(this)
                .setTitle("Reported Diagnostic Log")
                .setMessage(trace.take(600) + if (trace.length > 600) "..." else "")
                .setPositiveButton("Dismiss", null)
                .show()
        }
    }

    private fun loadSavedConfig() {
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val savedPairingId = prefs.getString(AppConstants.KEY_PAIRING_ID, "drawer-vault-1")
        binding.etPairingId.setText(savedPairingId)
    }

    private fun savePairingId(): String {
        val id = binding.etPairingId.text.toString().trim()
        val finalId = if (id.isEmpty()) "drawer-vault-1" else id
        val prefs = getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(AppConstants.KEY_PAIRING_ID, finalId).apply()
        return finalId
    }

    private fun setupListeners() {
        binding.btnSelectCamera.setOnClickListener {
            val pairingId = savePairingId()
            val intent = Intent(this, CameraModeActivity::class.java).apply {
                putExtra(AppConstants.KEY_PAIRING_ID, pairingId)
            }
            startActivity(intent)
        }

        binding.btnSelectViewer.setOnClickListener {
            val pairingId = savePairingId()
            val intent = Intent(this, ViewerModeActivity::class.java).apply {
                putExtra(AppConstants.KEY_PAIRING_ID, pairingId)
            }
            startActivity(intent)
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkGitHubUpdate()
        }
    }

    private fun checkGitHubUpdate() {
        Toast.makeText(this, "Checking GitHub Releases for updates...", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val release = autoUpdater.checkForUpdates()
            if (release != null) {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("New Update Available: ${release.tagName}")
                    .setMessage("Changelog:\n${release.changelog}\n\nInstall update now without losing settings?")
                    .setPositiveButton("Update Now") { _, _ ->
                        autoUpdater.downloadAndInstallApk(release.apkDownloadUrl, release.tagName)
                    }
                    .setNegativeButton("Later", null)
                    .show()
            } else {
                Toast.makeText(this@MainActivity, "You are using the latest version (1.0.0)", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun requestAppPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            permissions.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        val needsRequest = permissions.any {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (needsRequest) {
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }
}
