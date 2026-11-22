package com.victoragbara.imno_glasses_streamer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Captures world-facing Camera2 YUV_420_888 frames on INMO Air2 smart glasses, encodes them to
 * compact JPEGs (~640x480 @ ~15 FPS), and emits them cleanly with monotonic capture throttling.
 */
class CameraFrameStreamer(
    private val context: Context,
    private val onJpegFrame: (jpegBytes: ByteArray, width: Int, height: Int, captureTimeMs: Long) -> Unit,
    private val onError: (String) -> Unit
) {
    private val isStarted = AtomicBoolean(false)
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null

    @Volatile private var lastEmitTimeMs: Long = 0L
    private var targetWidth = 640
    private var targetHeight = 480
    @Volatile private var minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS
    @Volatile private var jpegQuality: Int = DEFAULT_JPEG_QUALITY
    private var nv21Scratch: ByteArray? = null
    private val jpegOut = ByteArrayOutputStream(48 * 1024)

    /**
     * Part D: Dynamically adjusts JPEG compression quality and capture pacing in response
     * to closed-loop ABR control directives from the phone receiver.
     */
    fun updateStreamProfile(jpegQuality: Int, minIntervalMs: Long) {
        this.jpegQuality = jpegQuality.coerceIn(MIN_JPEG_QUALITY, MAX_JPEG_QUALITY)
        this.minIntervalMs = minIntervalMs.coerceIn(MIN_FRAME_INTERVAL_MS, MAX_FRAME_INTERVAL_MS)
    }

    fun resetStreamProfile() {
        this.jpegQuality = DEFAULT_JPEG_QUALITY
        this.minIntervalMs = DEFAULT_MIN_INTERVAL_MS
    }

    fun currentJpegQuality(): Int = jpegQuality

    fun currentMinIntervalMs(): Long = minIntervalMs

    @SuppressLint("MissingPermission")
    fun start() {
        if (!isStarted.compareAndSet(false, true)) return

        val thread = HandlerThread("GlassesCamera2Thread").apply { start() }
        backgroundThread = thread
        val handler = Handler(thread.looper)
        backgroundHandler = handler

        try {
            val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = selectWorldCamera(manager)
            if (cameraId == null) {
                onError("No camera found on glasses")
                stop()
                return
            }

            val chars = manager.getCameraCharacteristics(cameraId)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val chosenSize = chooseBestSize(map?.getOutputSizes(ImageFormat.YUV_420_888))
            targetWidth = chosenSize.width
            targetHeight = chosenSize.height

            val reader = ImageReader.newInstance(targetWidth, targetHeight, ImageFormat.YUV_420_888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                try {
                    if (!isStarted.get()) return@setOnImageAvailableListener
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastEmitTimeMs < minIntervalMs) return@setOnImageAvailableListener
                    lastEmitTimeMs = nowMs

                    val jpeg = encodeYuvImageToJpeg(img, quality = jpegQuality)
                    if (jpeg.isNotEmpty()) {
                        onJpegFrame(jpeg, img.width, img.height, nowMs)
                    }
                } catch (_: Exception) {
                    // Drop malformed frame without interrupting capture session
                } finally {
                    runCatching { img.close() }
                }
            }, handler)

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!isStarted.get()) {
                        camera.close()
                        return
                    }
                    cameraDevice = camera
                    createSession(camera, reader, handler)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    runCatching { camera.close() }
                    if (cameraDevice === camera) cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    runCatching { camera.close() }
                    if (cameraDevice === camera) cameraDevice = null
                    this@CameraFrameStreamer.onError("Camera2 error code $error")
                }
            }, handler)
        } catch (e: Exception) {
            onError("Failed to start camera: ${e.message}")
            stop()
        }
    }

    fun stop() {
        isStarted.set(false)
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { backgroundThread?.quitSafely() }
        backgroundThread = null
        backgroundHandler = null
    }

    @Suppress("DEPRECATION")
    private fun createSession(camera: CameraDevice, reader: ImageReader, handler: Handler) {
        try {
            val reqBuilder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(reader.surface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            }
            camera.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!isStarted.get()) {
                        session.close()
                        return
                    }
                    captureSession = session
                    runCatching {
                        session.setRepeatingRequest(reqBuilder.build(), null, handler)
                    }.onFailure { err ->
                        onError("Camera repeating request failed: ${err.message}")
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onError("Camera2 session configuration failed")
                }
            }, handler)
        } catch (e: Exception) {
            onError("Camera session error: ${e.message}")
        }
    }

    private fun encodeYuvImageToJpeg(image: Image, quality: Int): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val required = ySize + (ySize / 2)
        val nv21 = nv21Scratch?.takeIf { it.size == required } ?: ByteArray(required).also { nv21Scratch = it }

        val planes = image.planes
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]

        // Copy Y plane cleanly honoring rowStride
        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dst = 0
        for (row in 0 until h) {
            val rowOffset = row * yRowStride
            if (yPixelStride == 1 && yRowStride == w) {
                yBuf.position(rowOffset)
                yBuf.get(nv21, dst, w)
                dst += w
            } else {
                for (col in 0 until w) {
                    nv21[dst++] = yBuf.get(rowOffset + col * yPixelStride)
                }
            }
        }

        // Copy interleaved VU for NV21
        val vBuf = vPlane.buffer
        val uBuf = uPlane.buffer
        val uvRowStride = vPlane.rowStride
        val uvPixelStride = vPlane.pixelStride
        val halfW = w / 2
        val halfH = h / 2
        for (row in 0 until halfH) {
            val vRowOffset = row * uvRowStride
            val uRowOffset = row * uPlane.rowStride
            for (col in 0 until halfW) {
                nv21[dst++] = vBuf.get(vRowOffset + col * uvPixelStride)
                nv21[dst++] = uBuf.get(uRowOffset + col * uPlane.pixelStride)
            }
        }

        jpegOut.reset()
        YuvImage(nv21, ImageFormat.NV21, w, h, null)
            .compressToJpeg(Rect(0, 0, w, h), quality, jpegOut)
        return jpegOut.toByteArray()
    }

    private fun selectWorldCamera(manager: CameraManager): String? {
        val ids = manager.cameraIdList
        if (ids.isEmpty()) return null
        for (id in ids) {
            val facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)
            if (facing == CameraCharacteristics.LENS_FACING_BACK || facing == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                return id
            }
        }
        return ids.first()
    }

    private fun chooseBestSize(sizes: Array<Size>?): Size {
        if (sizes.isNullOrEmpty()) return Size(640, 480)
        sizes.firstOrNull { it.width == 640 && it.height == 480 }?.let { return it }
        return sizes.minByOrNull { abs(it.width - 640) + abs(it.height - 480) } ?: Size(640, 480)
    }

    companion object {
        const val DEFAULT_JPEG_QUALITY = 72
        const val MIN_JPEG_QUALITY = 25
        const val MAX_JPEG_QUALITY = 85
        const val DEFAULT_MIN_INTERVAL_MS = 66L
        const val MIN_FRAME_INTERVAL_MS = 50L
        const val MAX_FRAME_INTERVAL_MS = 250L
    }
}
