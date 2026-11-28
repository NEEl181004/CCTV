package com.cctv.drawer.common

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

/**
 * Handles seamless in-app auto-updates from GitHub Releases.
 * Uses direct OkHttp streaming with 302 redirect support to prevent corrupted/0-byte downloads.
 */
class AutoUpdater(private val context: Context) {

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    data class ReleaseInfo(
        val tagName: String,
        val apkDownloadUrl: String,
        val changelog: String
    )

    suspend fun checkForUpdates(): ReleaseInfo? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(AppConstants.GITHUB_API_URL)
                .header("Accept", "application/vnd.github.v3+json")
                .header("User-Agent", "DrawerCCTV-Android")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) return@withContext null

            val jsonString = response.body?.string() ?: return@withContext null
            val root = JsonParser.parseString(jsonString).asJsonObject

            val tagName = root.get("tag_name")?.asString ?: return@withContext null
            val body = root.get("body")?.asString ?: "Bug fixes and performance improvements"

            // Locate the .apk asset
            var apkUrl: String? = null
            val assets = root.getAsJsonArray("assets")
            if (assets != null) {
                for (element in assets) {
                    val asset = element.asJsonObject
                    val name = asset.get("name")?.asString ?: ""
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.get("browser_download_url")?.asString
                        break
                    }
                }
            }

            if (apkUrl != null) {
                return@withContext ReleaseInfo(tagName, apkUrl, body)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return@withContext null
    }

    fun downloadAndInstallApk(apkUrl: String, tagName: String) {
        Toast.makeText(context, "Downloading update in background... Please wait.", Toast.LENGTH_SHORT).show()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                // Use cacheDir which is mapped to <cache-path> in file_paths.xml
                val destinationFile = File(context.cacheDir, "DrawerCCTV-$tagName.apk")
                if (destinationFile.exists()) {
                    destinationFile.delete()
                }

                val request = Request.Builder()
                    .url(apkUrl)
                    .header("User-Agent", "DrawerCCTV-Android")
                    .build()

                val response = httpClient.newCall(request).execute()
                if (!response.isSuccessful) {
                    showToast("Download failed: HTTP ${response.code}")
                    return@launch
                }

                val body = response.body
                if (body == null) {
                    showToast("Download failed: empty response body")
                    return@launch
                }

                // Stream directly to file
                body.byteStream().use { input ->
                    FileOutputStream(destinationFile).use { output ->
                        val buffer = ByteArray(16384)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                        }
                        output.flush()
                    }
                }

                val fileSize = destinationFile.length()
                // Valid APK must be larger than 1MB (corrupt/HTML redirects are < 10KB)
                if (fileSize < 1_000_000) {
                    showToast("Downloaded APK corrupted or incomplete ($fileSize bytes)")
                    destinationFile.delete()
                    return@launch
                }

                showToast("Download complete (${String.format("%.1f", fileSize / (1024.0 * 1024.0))} MB). Opening installer...")
                mainHandler.post {
                    launchInstaller(destinationFile)
                }

            } catch (e: Exception) {
                e.printStackTrace()
                showToast("Update error: ${e.message}")
            }
        }
    }

    private fun launchInstaller(apkFile: File) {
        try {
            val apkUri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            context.startActivity(installIntent)
        } catch (e: Exception) {
            e.printStackTrace()
            showToast("Failed to launch package installer: ${e.message}")
        }
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }
}
