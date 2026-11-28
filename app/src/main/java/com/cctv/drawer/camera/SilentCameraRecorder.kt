package com.cctv.drawer.camera

import android.content.Context
import android.hardware.camera2.*
import android.media.CamcorderProfile
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

/**
 * Headless Camera2 & MediaRecorder Engine:
 * Operates completely in the background without needing a preview window, UI surface, or screen display.
 * Emits zero shutter sounds and keeps the flash/torch off for covert surveillance.
 */
class SilentCameraRecorder(private val context: Context) {

    private val tag = "SilentCameraRecorder"
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var mediaRecorder: MediaRecorder? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var isRecording = false
    val isCurrentlyRecording: Boolean get() = isRecording
    private var currentOutputFile: File? = null

    fun startRecording(onStarted: (File) -> Unit, onError: (String) -> Unit) {
        if (isRecording) return

        startBackgroundThread()
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

        try {
            val cameraId = getBackFacingCameraId(cameraManager) ?: run {
                onError("No back-facing camera found")
                return
            }

            val outputFile = createOutputFile()
            currentOutputFile = outputFile

            initMediaRecorder(outputFile)

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startRecordingSession(camera, onStarted, onError)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    onError("Camera2 error code: $error")
                }
            }, backgroundHandler)

        } catch (e: SecurityException) {
            onError("Camera permission denied: ${e.message}")
        } catch (e: Exception) {
            onError("Recording initialization error: ${e.message}")
        }
    }

    private fun startRecordingSession(
        camera: CameraDevice,
        onStarted: (File) -> Unit,
        onError: (String) -> Unit
    ) {
        try {
            val recorderSurface = mediaRecorder?.surface ?: run {
                onError("MediaRecorder surface is null")
                return
            }

            val surfaces = listOf(recorderSurface)
            val captureRequestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                addTarget(recorderSurface)
                // Ensure flash is strictly off for covert operation
                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)

                // Enforce Ultra-Wide Angle lens and widest field of view
                try {
                    val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val characteristics = cameraManager.getCameraCharacteristics(camera.id)
                    val focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    if (focalLengths != null && focalLengths.isNotEmpty()) {
                        set(CaptureRequest.LENS_FOCAL_LENGTH, focalLengths.minOrNull() ?: focalLengths[0])
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val zoomRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                        if (zoomRange != null) {
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRange.lower)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Failed to apply ultra-wide settings: ${e.message}")
                }
            }

            camera.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        session.setRepeatingRequest(captureRequestBuilder.build(), null, backgroundHandler)
                        mediaRecorder?.start()
                        isRecording = true
                        currentOutputFile?.let { onStarted(it) }
                        Log.d(tag, "Silent recording started: ${currentOutputFile?.absolutePath}")
                    } catch (e: Exception) {
                        onError("Failed to start MediaRecorder: ${e.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onError("Capture session configuration failed")
                }
            }, backgroundHandler)

        } catch (e: Exception) {
            onError("Error configuring capture session: ${e.message}")
        }
    }

    @Synchronized
    fun stopRecording(): File? {
        if (!isRecording) return null
        isRecording = false

        try {
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
            captureSession?.close()
            captureSession = null

            try {
                mediaRecorder?.stop()
            } catch (e: Exception) {
                Log.w(tag, "MediaRecorder stop warning: ${e.message}")
            }
            mediaRecorder?.reset()
            mediaRecorder?.release()
            mediaRecorder = null

            cameraDevice?.close()
            cameraDevice = null

            stopBackgroundThread()

            Log.d(tag, "Silent recording saved: ${currentOutputFile?.absolutePath}")
            return currentOutputFile
        } catch (e: Exception) {
            Log.e(tag, "Error stopping recording: ${e.message}")
            return currentOutputFile
        }
    }

    private fun initMediaRecorder(outputFile: File) {
        mediaRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setVideoSource(MediaRecorder.VideoSource.SURFACE)
            setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            setOutputFile(outputFile.absolutePath)

            // Optimized Compressed H.264: ~7MB per min, ~35MB per 5-min segment
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setVideoEncodingBitRate(950_000) // 950 Kbps (50%+ bandwidth & storage reduction)
            setVideoFrameRate(24)
            setVideoSize(1280, 720) // 720p HD
            setAudioEncodingBitRate(48_000)
            setAudioSamplingRate(22050)

            prepare()
        }
    }

    private fun getBackFacingCameraId(cameraManager: CameraManager): String? {
        var widestCameraId: String? = null
        var minFocalLength = Float.MAX_VALUE

        for (id in cameraManager.cameraIdList) {
            try {
                val characteristics = cameraManager.getCameraCharacteristics(id)
                val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    val focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    val minFocal = focalLengths?.minOrNull() ?: Float.MAX_VALUE
                    if (minFocal < minFocalLength) {
                        minFocalLength = minFocal
                        widestCameraId = id
                    }
                }
            } catch (e: Exception) {
                Log.w(tag, "Error inspecting camera $id: ${e.message}")
            }
        }
        return widestCameraId ?: cameraManager.cameraIdList.firstOrNull()
    }

    private fun createOutputFile(): File {
        // Prefer external MicroSD card if inserted, fallback to internal storage
        val dirs = context.getExternalFilesDirs(Environment.DIRECTORY_MOVIES)
        val targetDir = (if (dirs.size > 1 && dirs[1] != null && dirs[1].canWrite()) dirs[1] else dirs[0])
            ?: context.filesDir

        if (!targetDir.exists()) {
            targetDir.mkdirs()
        }

        // Enforce Circular FIFO Storage: Never let 16GB phone run out of disk space
        ensureStorageSpace(targetDir)

        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(targetDir, "DRAWER_EVENT_$timeStamp.mp4")
    }

    /**
     * Circular FIFO Storage Manager:
     * If free space drops below 500MB or CCTV recordings exceed 2.5GB,
     * deletes the oldest video clips so the phone never fills up or crashes.
     */
    private fun ensureStorageSpace(directory: File) {
        try {
            val usableSpace = directory.usableSpace // bytes
            val minFreeSpaceBytes = 500L * 1024 * 1024 // Keep at least 500 MB free
            val maxCctvPoolBytes = 2500L * 1024 * 1024 // Cap CCTV recordings pool at 2.5 GB

            val videoFiles = directory.listFiles { file ->
                file.isFile && file.name.startsWith("DRAWER_EVENT_") && file.name.endsWith(".mp4")
            }?.sortedBy { it.lastModified() }?.toMutableList() ?: return

            var totalPoolSize = videoFiles.sumOf { it.length() }

            while (videoFiles.isNotEmpty() && (usableSpace < minFreeSpaceBytes || totalPoolSize > maxCctvPoolBytes)) {
                val oldestFile = videoFiles.removeAt(0)
                val fileSize = oldestFile.length()
                if (oldestFile.delete()) {
                    totalPoolSize -= fileSize
                    Log.i(tag, "Auto-cleaned oldest CCTV clip to preserve space: ${oldestFile.name}")
                }
            }
        } catch (e: Exception) {
            Log.e(tag, "Error managing storage space: ${e.message}")
        }
    }

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("SilentCameraThread").apply { start() }
        backgroundHandler = Handler(backgroundThread!!.looper)
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join()
            backgroundThread = null
            backgroundHandler = null
        } catch (e: InterruptedException) {
            e.printStackTrace()
        }
    }
}
