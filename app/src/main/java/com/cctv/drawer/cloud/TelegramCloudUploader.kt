package com.cctv.drawer.cloud

import android.content.Context
import android.os.Environment
import android.util.Log
import com.cctv.drawer.common.AppConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * Unlimited Free Cloud Uploader via Telegram Bot API:
 * Uploads up to 2GB videos per clip without subscription or credit card.
 * Automatically purges the video from the 16GB phone after successful upload
 * so internal storage never fills up!
 */
class TelegramCloudUploader(private val context: Context) {

    private val tag = "TelegramCloud"

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    fun isConfigured(): Boolean {
        val prefs = context.getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString(AppConstants.KEY_TELEGRAM_BOT_TOKEN, "") ?: ""
        val chatId = prefs.getString(AppConstants.KEY_TELEGRAM_CHAT_ID, "") ?: ""
        return token.isNotBlank() && chatId.isNotBlank()
    }

    suspend fun sendTestMessage(): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString(AppConstants.KEY_TELEGRAM_BOT_TOKEN, "") ?: ""
        val chatId = prefs.getString(AppConstants.KEY_TELEGRAM_CHAT_ID, "") ?: ""

        if (token.isBlank() || chatId.isBlank()) {
            return@withContext Pair(false, "Bot Token or Chat ID is empty")
        }

        try {
            val url = "https://api.telegram.org/bot$token/sendMessage"
            val formBody = FormBody.Builder()
                .add("chat_id", chatId)
                .add("text", "✅ Drawer CCTV Cloud Connected!\nYour camera phone (Samsung A7) is linked to this Telegram channel for unlimited free video storage.")
                .build()

            val request = Request.Builder().url(url).post(formBody).build()
            val response = httpClient.newCall(request).execute()

            if (response.isSuccessful) {
                Pair(true, "Test message sent successfully!")
            } else {
                Pair(false, "Telegram API Error: ${response.code} ${response.message}")
            }
        } catch (e: Exception) {
            Pair(false, "Network error: ${e.message}")
        }
    }

    suspend fun uploadVideo(
        videoFile: File,
        durationSeconds: Long,
        autoDeleteLocal: Boolean = true
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(AppConstants.PREFS_NAME, Context.MODE_PRIVATE)
        val token = prefs.getString(AppConstants.KEY_TELEGRAM_BOT_TOKEN, "") ?: ""
        val chatId = prefs.getString(AppConstants.KEY_TELEGRAM_CHAT_ID, "") ?: ""

        if (token.isBlank() || chatId.isBlank()) {
            return@withContext Pair(false, "Telegram credentials not configured")
        }

        if (!videoFile.exists() || videoFile.length() == 0L) {
            return@withContext Pair(false, "Video file is missing or empty")
        }

        try {
            val url = "https://api.telegram.org/bot$token/sendVideo"
            val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
            val caption = "🚨 <b>DRAWER CCTV EVENT</b>\n📅 <b>Time:</b> $timeStr\n⏱️ <b>Open Duration:</b> ${durationSeconds}s\n📁 <b>Size:</b> ${String.format("%.1f", videoFile.length() / (1024.0 * 1024.0))} MB"

            val mediaType = "video/mp4".toMediaTypeOrNull()
            val fileBody = RequestBody.create(mediaType, videoFile)

            val requestBody = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("chat_id", chatId)
                .addFormDataPart("caption", caption)
                .addFormDataPart("parse_mode", "HTML")
                .addFormDataPart("supports_streaming", "true")
                .addFormDataPart("video", videoFile.name, fileBody)
                .build()

            val request = Request.Builder()
                .url(url)
                .post(requestBody)
                .build()

            Log.d(tag, "Uploading ${videoFile.name} (${videoFile.length() / 1024} KB) to Telegram Cloud...")
            val response = httpClient.newCall(request).execute()

            if (response.isSuccessful) {
                Log.i(tag, "Successfully uploaded ${videoFile.name} to Telegram Cloud!")

                // Auto-delete locally to preserve 16GB disk space
                if (autoDeleteLocal) {
                    val deleted = videoFile.delete()
                    Log.i(tag, "Auto-deleted local video file from phone storage: $deleted")
                }

                Pair(true, "Uploaded to cloud & freed phone storage")
            } else {
                val errorMsg = response.body?.string() ?: response.message
                Log.e(tag, "Telegram upload failed: $errorMsg")
                Pair(false, "Upload failed: $errorMsg")
            }
        } catch (e: Exception) {
            Log.e(tag, "Exception uploading video: ${e.message}")
            Pair(false, "Upload exception: ${e.message}")
        }
    }

    suspend fun drainOfflinePool(autoDeleteLocal: Boolean = true): Int = withContext(Dispatchers.IO) {
        val moviesDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
        val pendingFiles = moviesDir.listFiles { file ->
            file.isFile && file.name.startsWith("DRAWER_EVENT_") && file.name.endsWith(".mp4")
        }?.sortedBy { it.lastModified() } ?: return@withContext 0

        var uploadedCount = 0
        for (file in pendingFiles) {
            Log.d(tag, "Wi-Fi reconnected: Uploading pooled video ${file.name} to Telegram...")
            val result = uploadVideo(file, durationSeconds = 15, autoDeleteLocal = autoDeleteLocal)
            if (result.first) {
                uploadedCount++
            } else {
                // Stop draining if network failed again
                break
            }
        }
        uploadedCount
    }
}
