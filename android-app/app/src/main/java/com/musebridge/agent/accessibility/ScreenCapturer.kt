package com.musebridge.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException

/**
 * Encoded JPEG screenshot payload matching the fields expected by `gateway/src/mcpServer.ts`.
 */
@Serializable
data class ScreenshotResult(
    val mimeType: String,
    val data: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val scaleX: Double,
    val scaleY: Double,
)

/**
 * Single JPEG encoding pass output from a [CapturedFrame].
 */
data class EncodedJpeg(
    val base64Data: String,
    val imageWidth: Int,
    val imageHeight: Int,
)

/**
 * Captured frame handle that can be re-encoded at lower width/quality without taking a
 * second screenshot. Always released via [close].
 */
interface CapturedFrame {
    val width: Int
    val height: Int
    fun encodeJpeg(maxWidth: Int, quality: Int): EncodedJpeg
    fun close()
}

/**
 * Injectable frame acquisition seam so throttling and size-cap logic remain pure-JVM testable.
 */
fun interface FrameSource {
    suspend fun capture(): CapturedFrame
}

/**
 * Thrown when a screenshot still exceeds [ScreenCapturer]'s configured base64 limit after
 * stepping down width and JPEG quality.
 */
class ScreenshotTooLargeException(message: String) : IllegalStateException(message)

/**
 * Serialized, rate-limited screenshot capturer enforcing a minimum capture interval and a
 * strict base64 payload ceiling.
 */
class ScreenCapturer(
    private val frameSource: FrameSource,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val maxBase64Bytes: Int = DEFAULT_MAX_BASE64_BYTES,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val captureMutex = Mutex()
    private var lastCaptureAtMs: Long? = null

    init {
        require(minIntervalMs >= 0L) { "minIntervalMs must be >= 0" }
        require(maxBase64Bytes > 0) { "maxBase64Bytes must be > 0" }
    }

    /**
     * Captures a JPEG screenshot encoded as base64 without line wraps.
     *
     * Concurrent calls are serialized via a mutex and throttled so consecutive captures stay
     * at least [minIntervalMs] apart. If the encoded base64 output exceeds [maxBase64Bytes],
     * width and JPEG quality are stepped down once; if it still exceeds the limit,
     * [ScreenshotTooLargeException] is thrown.
     */
    suspend fun captureJpegBase64(
        maxWidth: Int = DEFAULT_MAX_WIDTH,
        quality: Int = DEFAULT_QUALITY,
    ): ScreenshotResult = captureMutex.withLock {
        val lastAt = lastCaptureAtMs
        if (lastAt != null) {
            val elapsed = clockMs() - lastAt
            if (elapsed < minIntervalMs) {
                delayFn(minIntervalMs - elapsed)
            }
        }

        val clampedWidth = maxWidth.coerceIn(MIN_MAX_WIDTH, MAX_MAX_WIDTH)
        val clampedQuality = quality.coerceIn(MIN_QUALITY, MAX_QUALITY)
        var frame: CapturedFrame? = null
        try {
            frame = frameSource.capture()
            var encoded = frame.encodeJpeg(clampedWidth, clampedQuality)
            var base64Size = encoded.base64Data.toByteArray(Charsets.UTF_8).size

            if (base64Size > maxBase64Bytes) {
                val fallbackWidth = (clampedWidth * STEP_DOWN_WIDTH_FACTOR)
                    .toInt()
                    .coerceAtLeast(MIN_FALLBACK_WIDTH)
                    .coerceAtMost(clampedWidth)
                val fallbackQuality = minOf(clampedQuality - STEP_DOWN_QUALITY_DELTA, MAX_FALLBACK_QUALITY)
                    .coerceAtLeast(MIN_QUALITY)
                encoded = frame.encodeJpeg(fallbackWidth, fallbackQuality)
                base64Size = encoded.base64Data.toByteArray(Charsets.UTF_8).size
            }

            if (base64Size > maxBase64Bytes) {
                throw ScreenshotTooLargeException(
                    "Encoded screenshot is $base64Size bytes base64, exceeding limit of $maxBase64Bytes bytes",
                )
            }

            val scaleX = if (encoded.imageWidth > 0) {
                frame.width.toDouble() / encoded.imageWidth.toDouble()
            } else {
                1.0
            }
            val scaleY = if (encoded.imageHeight > 0) {
                frame.height.toDouble() / encoded.imageHeight.toDouble()
            } else {
                1.0
            }

            ScreenshotResult(
                mimeType = JPEG_MIME_TYPE,
                data = encoded.base64Data,
                screenWidth = frame.width,
                screenHeight = frame.height,
                imageWidth = encoded.imageWidth,
                imageHeight = encoded.imageHeight,
                scaleX = scaleX,
                scaleY = scaleY,
            )
        } finally {
            lastCaptureAtMs = clockMs()
            frame?.close()
        }
    }

    private class BitmapCapturedFrame(
        private val bitmap: Bitmap,
    ) : CapturedFrame {
        private val closed = AtomicBoolean(false)

        override val width: Int = bitmap.width
        override val height: Int = bitmap.height

        override fun encodeJpeg(maxWidth: Int, quality: Int): EncodedJpeg {
            check(!closed.get() && !bitmap.isRecycled) { "CapturedFrame is already closed" }
            val srcWidth = bitmap.width
            val srcHeight = bitmap.height
            val targetWidth = if (srcWidth > maxWidth) maxWidth else srcWidth
            val targetHeight = if (srcWidth > maxWidth) {
                ((srcHeight.toLong() * targetWidth.toLong()) / srcWidth.toLong())
                    .toInt()
                    .coerceAtLeast(1)
            } else {
                srcHeight
            }

            val scaled = if (targetWidth != srcWidth || targetHeight != srcHeight) {
                Bitmap.createScaledBitmap(bitmap, targetWidth, targetHeight, true)
            } else {
                bitmap
            }
            return try {
                val out = ByteArrayOutputStream()
                val ok = scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(MIN_QUALITY, MAX_QUALITY), out)
                if (!ok) {
                    throw IllegalStateException("Bitmap JPEG compression returned false")
                }
                EncodedJpeg(
                    base64Data = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
                    imageWidth = scaled.width,
                    imageHeight = scaled.height,
                )
            } finally {
                if (scaled !== bitmap && !scaled.isRecycled) {
                    scaled.recycle()
                }
            }
        }

        override fun close() {
            if (closed.compareAndSet(false, true) && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    private class AndroidFrameSource(
        private val service: AccessibilityService,
    ) : FrameSource {
        override suspend fun capture(): CapturedFrame = suspendCancellableCoroutine { cont ->
            try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val hardwareBuffer = screenshot.hardwareBuffer
                            val softwareBitmap: Bitmap = try {
                                val hardwareBitmap = Bitmap.wrapHardwareBuffer(
                                    hardwareBuffer,
                                    screenshot.colorSpace,
                                ) ?: throw IllegalStateException("Failed to wrap screenshot HardwareBuffer")
                                try {
                                    hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                        ?: throw IllegalStateException("Failed to copy screenshot Bitmap")
                                } finally {
                                    if (!hardwareBitmap.isRecycled) {
                                        hardwareBitmap.recycle()
                                    }
                                }
                            } catch (err: Throwable) {
                                if (cont.isActive) {
                                    cont.resumeWithException(err)
                                }
                                return
                            } finally {
                                hardwareBuffer.close()
                            }

                            val captured = BitmapCapturedFrame(softwareBitmap)
                            cont.resume(captured) { _, value, _ ->
                                value.close()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) {
                                cont.resumeWithException(
                                    IllegalStateException("takeScreenshot failed with errorCode=$errorCode"),
                                )
                            }
                        }
                    },
                )
            } catch (err: Throwable) {
                if (cont.isActive) {
                    cont.resumeWithException(err)
                }
            }
        }
    }

    companion object {
        const val JPEG_MIME_TYPE = "image/jpeg"
        const val DEFAULT_MIN_INTERVAL_MS = 700L
        const val DEFAULT_MAX_BASE64_BYTES = 240 * 1024
        const val DEFAULT_MAX_WIDTH = 720
        const val DEFAULT_QUALITY = 65
        const val MIN_MAX_WIDTH = 240
        const val MAX_MAX_WIDTH = 1440
        const val MIN_QUALITY = 20
        const val MAX_QUALITY = 95

        private const val STEP_DOWN_WIDTH_FACTOR = 0.75
        private const val MIN_FALLBACK_WIDTH = 360
        private const val STEP_DOWN_QUALITY_DELTA = 20
        private const val MAX_FALLBACK_QUALITY = 45

        fun forAccessibilityService(
            service: AccessibilityService,
            minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
            maxBase64Bytes: Int = DEFAULT_MAX_BASE64_BYTES,
        ): ScreenCapturer = ScreenCapturer(
            frameSource = AndroidFrameSource(service),
            minIntervalMs = minIntervalMs,
            maxBase64Bytes = maxBase64Bytes,
            clockMs = { SystemClock.elapsedRealtime() },
        )
    }
}
