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

    fun stopRecording(): File? {
        if (!isRecording) return null

        try {
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
            captureSession?.close()
            captureSession = null

            mediaRecorder?.stop()
            mediaRecorder?.reset()
            mediaRecorder?.release()
            mediaRecorder = null

            cameraDevice?.close()
            cameraDevice = null

            isRecording = false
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

            // Optimized for Samsung Galaxy A7 (Exynos 7580)
            setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            setVideoEncodingBitRate(2_500_000) // 2.5 Mbps (good quality & low thermal impact)
            setVideoFrameRate(24)
            setVideoSize(1280, 720) // 720p HD is ideal for low power & high fidelity
            setAudioEncodingBitRate(96_000)
            setAudioSamplingRate(44100)

            prepare()
        }
    }

    private fun getBackFacingCameraId(cameraManager: CameraManager): String? {
        for (id in cameraManager.cameraIdList) {
            val characteristics = cameraManager.getCameraCharacteristics(id)
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return cameraManager.cameraIdList.firstOrNull()
    }

    private fun createOutputFile(): File {
        val moviesDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: context.filesDir
        val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(moviesDir, "DRAWER_EVENT_$timeStamp.mp4")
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
