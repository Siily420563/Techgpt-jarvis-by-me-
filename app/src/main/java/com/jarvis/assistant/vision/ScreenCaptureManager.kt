package com.jarvis.assistant.vision

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Manages background screen capture via Android's MediaProjection API.
 * Streams real-time downscaled JPEG frames to Gemini Live WebSocket
 * and supports on-demand high-resolution screen verification snapshots.
 */
class ScreenCaptureManager private constructor() {

    companion object {
        private const val TAG = "ScreenCaptureManager"

        @Volatile
        private var instance: ScreenCaptureManager? = null

        fun getInstance(): ScreenCaptureManager {
            return instance ?: synchronized(this) {
                instance ?: ScreenCaptureManager().also { instance = it }
            }
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var projectionCallback: MediaProjection.Callback? = null

    private val _isSharing = MutableStateFlow(false)
    val isSharing: StateFlow<Boolean> = _isSharing.asStateFlow()

    private var onFrameCallback: ((ByteArray) -> Unit)? = null
    private var lastFrameTime = 0L
    private var minFrameIntervalMs = 1000L // Steady 1 FPS cadence for Gemini Multimodal Live API
    private val changeBurstMinIntervalMs = 450L // Fast proactive burst when screen changes noticeably
    private val changeDeltaThreshold = 18 // Mean luma delta (0..255) across 16x16 grid
    private var lastLumaGrid: IntArray? = null
    private var framesSent = 0

    @Volatile
    private var latestBitmap: Bitmap? = null
    private val bitmapLock = Any()

    fun isScreenShareActive(): Boolean = _isSharing.value

    @SuppressLint("WrongConstant")
    fun startCapture(
        projection: MediaProjection,
        metrics: DisplayMetrics,
        frameListener: ((ByteArray) -> Unit)? = null
    ) {
        if (_isSharing.value) {
            Log.w(TAG, "Screen capture is already active")
            return
        }

        this.mediaProjection = projection
        this.onFrameCallback = frameListener
        this.framesSent = 0

        val originalWidth = metrics.widthPixels
        val originalHeight = metrics.heightPixels
        val density = metrics.densityDpi

        // Target 768px max dimension (Google's official specification for Gemini Multimodal Live API)
        val maxDimension = 768f
        val scale = (maxDimension / maxOf(originalWidth, originalHeight)).coerceAtMost(1.0f)
        val captureWidth = (originalWidth * scale).toInt() and 1.inv() // must be even
        val captureHeight = (originalHeight * scale).toInt() and 1.inv()

        Log.i(TAG, "Starting screen capture: ${captureWidth}x${captureHeight} (orig: ${originalWidth}x${originalHeight}) at density $density")

        backgroundThread = HandlerThread("JarvisScreenCaptureThread").apply { start() }
        backgroundHandler = Handler(backgroundThread!!.looper)

        // Mandatory on Android 14+ (API 34/35): Must register callback before createVirtualDisplay
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system")
                stopCapture()
            }
        }
        this.projectionCallback = callback
        try {
            mediaProjection?.registerCallback(callback, backgroundHandler)
        } catch (e: Exception) {
            Log.w(TAG, "Failed registering projection callback: ${e.message}")
        }

        imageReader = ImageReader.newInstance(
            captureWidth,
            captureHeight,
            PixelFormat.RGBA_8888,
            2
        )

        imageReader?.setOnImageAvailableListener({ reader ->
            handleImageAvailable(reader, captureWidth, captureHeight)
        }, backgroundHandler)

        try {
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "JarvisScreenMirror",
                captureWidth,
                captureHeight,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                object : VirtualDisplay.Callback() {
                    override fun onPaused() {
                        Log.d(TAG, "VirtualDisplay paused")
                    }
                    override fun onResumed() {
                        Log.d(TAG, "VirtualDisplay resumed")
                    }
                    override fun onStopped() {
                        Log.d(TAG, "VirtualDisplay stopped")
                    }
                },
                backgroundHandler
            )
            _isSharing.value = true
            Log.i(TAG, "Screen capture started successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create VirtualDisplay: ${e.message}", e)
            stopCapture()
            throw e
        }
    }

    private fun handleImageAvailable(reader: ImageReader, width: Int, height: Int) {
        var image: Image? = null
        try {
            image = reader.acquireLatestImage() ?: return
            val planes = image.planes
            if (planes.isEmpty()) return

            val buffer: ByteBuffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * width

            // Create or reuse bitmap
            val bitmap = Bitmap.createBitmap(
                width + rowPadding / pixelStride,
                height,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)

            val cleanBitmap = if (rowPadding == 0) {
                bitmap
            } else {
                Bitmap.createBitmap(bitmap, 0, 0, width, height).also {
                    bitmap.recycle()
                }
            }

            synchronized(bitmapLock) {
                latestBitmap?.recycle()
                latestBitmap = cleanBitmap
            }

            // Continuous proactive streaming: steady 1 FPS cadence PLUS fast ~450ms change-burst dispatch
            // whenever a popup, alert, screen transition, or visual change appears on screen.
            val now = System.currentTimeMillis()
            val elapsed = now - lastFrameTime
            if (elapsed >= changeBurstMinIntervalMs) {
                val shouldDispatch = if (elapsed >= minFrameIntervalMs) {
                    lastLumaGrid = computeLumaGrid(cleanBitmap)
                    true
                } else {
                    val currentGrid = computeLumaGrid(cleanBitmap)
                    val prevGrid = lastLumaGrid
                    val delta = computeMeanLumaDelta(prevGrid, currentGrid)
                    if (delta >= changeDeltaThreshold) {
                        lastLumaGrid = currentGrid
                        true
                    } else {
                        false
                    }
                }

                if (shouldDispatch) {
                    lastFrameTime = now
                    val jpegBytes = compressBitmapToJpeg(cleanBitmap, 70)
                    framesSent++
                    if (framesSent % 10 == 1) {
                        Log.i(TAG, "Streamed frame #$framesSent to Gemini (${jpegBytes.size / 1024} KB, ${cleanBitmap.width}x${cleanBitmap.height})")
                    }
                    onFrameCallback?.invoke(jpegBytes)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error acquiring image frame: ${e.message}")
        } finally {
            image?.close()
        }
    }

    /**
     * Captures a single current snapshot of the screen as JPEG bytes.
     * Ideal for immediate verification after an action was executed.
     */
    fun captureSnapshotJpeg(quality: Int = 70): ByteArray? {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return null
            if (bmp.isRecycled) return null
            lastFrameTime = System.currentTimeMillis()
            return compressBitmapToJpeg(bmp, quality)
        }
    }

    /**
     * Computes a compact perceptual luma signature of the latest captured screen frame
     * for visual delta verification alongside Accessibility tree fingerprinting.
     */
    fun computeCurrentFrameHash(): Long? {
        synchronized(bitmapLock) {
            val bmp = latestBitmap ?: return null
            if (bmp.isRecycled) return null
            val grid = computeLumaGrid(bmp)
            var hash = 1469598103934665603L
            for (v in grid) {
                // Quantize by 8 to ignore minor 1-2px JPEG shimmer or cursor blink
                val q = (v / 8).toLong()
                hash = (hash xor q) * 1099511628211L
            }
            return hash
        }
    }

    private fun compressBitmapToJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
        return stream.toByteArray()
    }

    private fun computeLumaGrid(bitmap: Bitmap): IntArray {
        val grid = IntArray(256) // 16x16 sampled grid
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return grid
        val stepX = (w / 16).coerceAtLeast(1)
        val stepY = (h / 16).coerceAtLeast(1)
        var idx = 0
        for (gy in 0 until 16) {
            val py = (gy * stepY + stepY / 2).coerceIn(0, h - 1)
            for (gx in 0 until 16) {
                val px = (gx * stepX + stepX / 2).coerceIn(0, w - 1)
                val pixel = bitmap.getPixel(px, py)
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                grid[idx++] = (r * 77 + g * 150 + b * 29) shr 8
            }
        }
        return grid
    }

    private fun computeMeanLumaDelta(prev: IntArray?, curr: IntArray): Int {
        if (prev == null || prev.size != curr.size) return 255
        var sum = 0
        for (i in curr.indices) {
            sum += kotlin.math.abs(curr[i] - prev[i])
        }
        return sum / curr.size
    }

    fun setStreamingInterval(intervalMs: Long) {
        this.minFrameIntervalMs = intervalMs.coerceAtLeast(300L)
    }

    fun stopCapture() {
        Log.i(TAG, "Stopping screen capture...")
        _isSharing.value = false
        onFrameCallback = null
        lastLumaGrid = null
        framesSent = 0

        try {
            virtualDisplay?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing virtual display: ${e.message}")
        }
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing image reader: ${e.message}")
        }
        imageReader = null

        try {
            projectionCallback?.let { mediaProjection?.unregisterCallback(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering projection callback: ${e.message}")
        }
        projectionCallback = null

        try {
            mediaProjection?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping media projection: ${e.message}")
        }
        mediaProjection = null

        backgroundThread?.quitSafely()
        backgroundThread = null
        backgroundHandler = null

        synchronized(bitmapLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        Log.i(TAG, "Screen capture stopped cleanly")
    }
}
