package com.cctv.drawer.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log

/**
 * Headless Live Video Broadcaster:
 * Captures real-time frames using Camera2 and ImageReader (no screen surface needed).
 * Compresses frames to lightweight JPEGs and streams them over the remote MQTT channel
 * with sub-second latency (~5-8 FPS).
 */
class LiveStreamBroadcaster(
    private val context: Context,
    private val onFrameReady: (ByteArray) -> Unit
) {

    private val tag = "LiveStreamBroadcaster"
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var isStreaming = false
    private var lastFrameTime = 0L
    private val frameIntervalMs = 120L // ~8 FPS fluid streaming

    fun startStreaming(onError: (String) -> Unit) {
        if (isStreaming) return
        isStreaming = true

        startBackgroundThread()
        val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

        try {
            val cameraId = getBackFacingCameraId(cameraManager) ?: run {
                onError("No back camera found")
                stopStreaming()
                return
            }

            // 480x360 JPEG with 35% quality produces ultra-light ~6KB frames (sub-20ms delivery)
            imageReader = ImageReader.newInstance(480, 360, ImageFormat.JPEG, 2)
            imageReader?.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastFrameTime >= frameIntervalMs) {
                    lastFrameTime = now
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        onFrameReady(bytes)
                    } catch (e: Exception) {
                        Log.e(tag, "Error processing frame: ${e.message}")
                    }
                }
                image.close()
            }, backgroundHandler)

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startCaptureSession(camera, onError)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                    isStreaming = false
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    isStreaming = false
                    onError("Camera2 error: $error")
                }
            }, backgroundHandler)

        } catch (e: SecurityException) {
            onError("Camera permission denied")
            stopStreaming()
        } catch (e: Exception) {
            onError("Stream init error: ${e.message}")
            stopStreaming()
        }
    }

    private fun startCaptureSession(camera: CameraDevice, onError: (String) -> Unit) {
        try {
            val readerSurface = imageReader?.surface ?: run {
                onError("ImageReader surface null")
                return
            }

            val requestBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(readerSurface)
                set(CaptureRequest.JPEG_QUALITY, 35.toByte()) // Ultra-fast ISP compression & ~6KB frames
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                // Zero flash for covert streaming
                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)

                // Enforce ultra-wide angle
                try {
                    val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                    val characteristics = cameraManager.getCameraCharacteristics(camera.id)
                    val focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    if (focalLengths != null && focalLengths.isNotEmpty()) {
                        set(CaptureRequest.LENS_FOCAL_LENGTH, focalLengths.minOrNull() ?: focalLengths[0])
                    }
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        val zoomRange = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                        if (zoomRange != null) {
                            set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRange.lower)
                        }
                    }
                } catch (e: Exception) {
                    Log.w(tag, "Failed to apply ultra-wide settings to live stream: ${e.message}")
                }
            }

            camera.createCaptureSession(listOf(readerSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    try {
                        session.setRepeatingRequest(requestBuilder.build(), null, backgroundHandler)
                        Log.i(tag, "Headless live stream capture session active!")
                    } catch (e: Exception) {
                        onError("Failed to start repeating stream: ${e.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onError("Live stream session config failed")
                }
            }, backgroundHandler)

        } catch (e: Exception) {
            onError("Error starting capture session: ${e.message}")
        }
    }

    fun stopStreaming() {
        if (!isStreaming) return
        isStreaming = false

        try {
            captureSession?.stopRepeating()
            captureSession?.abortCaptures()
            captureSession?.close()
            captureSession = null

            imageReader?.close()
            imageReader = null

            cameraDevice?.close()
            cameraDevice = null

            stopBackgroundThread()
            Log.i(tag, "Live stream stopped. Camera released.")
        } catch (e: Exception) {
            Log.e(tag, "Error stopping live stream: ${e.message}")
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

    private fun startBackgroundThread() {
        backgroundThread = HandlerThread("LiveStreamThread").apply { start() }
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
