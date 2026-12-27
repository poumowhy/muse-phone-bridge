package com.musebridge.agent

import com.musebridge.agent.accessibility.CapturedFrame
import com.musebridge.agent.accessibility.EncodedJpeg
import com.musebridge.agent.accessibility.FrameSource
import com.musebridge.agent.accessibility.GestureExecutor
import com.musebridge.agent.accessibility.RawUiNode
import com.musebridge.agent.accessibility.ScreenCapturer
import com.musebridge.agent.accessibility.ScreenshotTooLargeException
import com.musebridge.agent.accessibility.UiTreeExtractor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AccessibilityComponentsTest {

    private class FakeFrame(
        override val width: Int = 1080,
        override val height: Int = 2400,
        private val encoder: (maxWidth: Int, quality: Int) -> EncodedJpeg,
    ) : CapturedFrame {
        val encodeCalls = mutableListOf<Pair<Int, Int>>()
        var closeCount: Int = 0
            private set

        override fun encodeJpeg(maxWidth: Int, quality: Int): EncodedJpeg {
            encodeCalls.add(maxWidth to quality)
            return encoder(maxWidth, quality)
        }

        override fun close() {
            closeCount++
        }
    }

    private fun node(
        text: String? = null,
        desc: String? = null,
        resourceId: String? = null,
        className: String? = "android.view.View",
        bounds: List<Int> = listOf(0, 0, 100, 100),
        clickable: Boolean = false,
        editable: Boolean = false,
        scrollable: Boolean = false,
        visibleToUser: Boolean = true,
        children: List<RawUiNode> = emptyList(),
    ): RawUiNode = RawUiNode(
        text = text,
        desc = desc,
        resourceId = resourceId,
        className = className,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        scrollable = scrollable,
        visibleToUser = visibleToUser,
        children = children,
    )

    @Test
    fun uiTreeExtractorEnforcesMaxDepth18AndClampsBounds() {
        var current = node(text = "depth-24", bounds = listOf(0, 0, 100, 50))
        for (depth in 23 downTo 0) {
            current = node(
                text = "depth-$depth",
                bounds = listOf(0, 0, 100, 50),
                children = listOf(current),
            )
        }

        val extracted = UiTreeExtractor.extract(current)
        assertEquals(19, extracted.size)
        assertEquals("depth-0", extracted.first().text)
        assertEquals("depth-18", extracted.last().text)
        assertEquals("n0", extracted.first().nodeId)
        assertEquals("n18", extracted.last().nodeId)

        val minClamped = UiTreeExtractor.extract(current, maxDepth = 0)
        assertEquals(listOf("depth-0", "depth-1"), minClamped.map { it.text })

        var deep = node(text = "d-35", bounds = listOf(0, 0, 100, 50))
        for (depth in 34 downTo 0) {
            deep = node(text = "d-$depth", bounds = listOf(0, 0, 100, 50), children = listOf(deep))
        }
        val maxClamped = UiTreeExtractor.extract(deep, maxDepth = 99)
        assertEquals(31, maxClamped.size)
        assertEquals("d-30", maxClamped.last().text)
    }

    @Test
    fun uiTreeExtractorEnforcesMaxNodes220AndClampsLimits() {
        val children = (0 until 450).map { i ->
            node(text = "item-$i", bounds = listOf(0, i * 10, 200, i * 10 + 10), clickable = true)
        }
        val root = node(bounds = listOf(0, 0, 1080, 5000), children = children)

        val defaultCap = UiTreeExtractor.extract(root)
        assertEquals(220, defaultCap.size)
        assertEquals("n0", defaultCap.first().nodeId)
        assertEquals("item-0", defaultCap.first().text)
        assertEquals("n219", defaultCap.last().nodeId)
        assertEquals("item-219", defaultCap.last().text)

        val minCap = UiTreeExtractor.extract(root, maxNodes = 1)
        assertEquals(10, minCap.size)

        val maxCap = UiTreeExtractor.extract(root, maxNodes = 999)
        assertEquals(400, maxCap.size)
        assertEquals("n399", maxCap.last().nodeId)
    }

    @Test
    fun uiTreeExtractorPrunesInvisibleZeroBoundsAndEmptyContainersWhileAssigningCenters() {
        val root = node(
            bounds = listOf(0, 0, 1080, 2400),
            children = listOf(
                node(
                    visibleToUser = false,
                    text = "hidden",
                    clickable = true,
                    bounds = listOf(0, 0, 100, 100),
                    children = listOf(node(text = "hidden-child", bounds = listOf(0, 0, 100, 100))),
                ),
                node(
                    text = "zero-width",
                    clickable = true,
                    bounds = listOf(50, 10, 50, 80),
                ),
                node(
                    text = "negative-height",
                    clickable = true,
                    bounds = listOf(10, 90, 80, 20),
                ),
                node(
                    text = "bad-bounds-len",
                    clickable = true,
                    bounds = listOf(10, 20, 30),
                ),
                node(
                    text = "   ",
                    desc = "",
                    resourceId = "   ",
                    className = "android.widget.FrameLayout",
                    bounds = listOf(0, 100, 1080, 500),
                    children = listOf(
                        node(
                            desc = "Back",
                            clickable = true,
                            bounds = listOf(20, 120, 120, 200),
                        ),
                        node(
                            editable = true,
                            resourceId = "com.example:id/query",
                            bounds = listOf(140, 120, 940, 200),
                        ),
                        node(
                            scrollable = true,
                            bounds = listOf(0, 220, 1080, 500),
                            children = listOf(
                                node(
                                    text = "Play",
                                    bounds = listOf(100, 250, 300, 350),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )

        val filtered = UiTreeExtractor.extract(root, onlyInteractiveOrText = true)
        assertEquals(4, filtered.size)

        assertEquals("n0", filtered[0].nodeId)
        assertNull(filtered[0].text)
        assertEquals("Back", filtered[0].desc)
        assertEquals(listOf(20, 120, 120, 200), filtered[0].bounds)
        assertEquals(listOf(70, 160), filtered[0].center)
        assertTrue(filtered[0].clickable)

        assertEquals("n1", filtered[1].nodeId)
        assertEquals("com.example:id/query", filtered[1].resourceId)
        assertEquals(listOf(540, 160), filtered[1].center)
        assertTrue(filtered[1].editable)

        assertEquals("n2", filtered[2].nodeId)
        assertTrue(filtered[2].scrollable)
        assertEquals(listOf(540, 360), filtered[2].center)

        assertEquals("n3", filtered[3].nodeId)
        assertEquals("Play", filtered[3].text)
        assertEquals(listOf(200, 300), filtered[3].center)

        val includeContainers = UiTreeExtractor.extract(root, onlyInteractiveOrText = false)
        assertEquals(6, includeContainers.size)
        assertEquals("n0", includeContainers[0].nodeId)
        assertEquals(listOf(0, 0, 1080, 2400), includeContainers[0].bounds)
        assertNull(includeContainers[1].text)
        assertNull(includeContainers[1].desc)
        assertNull(includeContainers[1].resourceId)
        assertTrue(UiTreeExtractor.extract(null).isEmpty())
    }

    @Test
    fun screenCapturerThrottlesCallsCloserThan700MsAndSerializesConcurrentRequests() = runTest {
        val recordedDelays = mutableListOf<Long>()
        val activeCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val createdFrames = mutableListOf<FakeFrame>()
        var callNumber = 0

        val capturer = ScreenCapturer(
            frameSource = FrameSource {
                val active = activeCount.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, active) }
                callNumber++
                if (callNumber == 1) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                }
                val frame = FakeFrame { maxWidth, _ ->
                    EncodedJpeg("ok", maxWidth, 1600)
                }
                createdFrames.add(frame)
                activeCount.decrementAndGet()
                frame
            },
            minIntervalMs = 700L,
            maxBase64Bytes = 240 * 1024,
            clockMs = { testScheduler.currentTime },
            delayFn = { ms ->
                recordedDelays.add(ms)
                delay(ms)
            },
        )

        val first = async { capturer.captureJpegBase64() }
        firstEntered.await()
        val second = async { capturer.captureJpegBase64() }
        delay(200L)
        releaseFirst.complete(Unit)

        first.await()
        second.await()

        assertEquals(1, maxConcurrent.get())
        assertEquals(listOf(700L), recordedDelays)
        assertEquals(900L, testScheduler.currentTime)

        delay(250L)
        capturer.captureJpegBase64()
        assertEquals(listOf(700L, 450L), recordedDelays)

        delay(800L)
        capturer.captureJpegBase64()
        assertEquals(listOf(700L, 450L), recordedDelays)

        assertTrue(createdFrames.all { it.closeCount == 1 })
    }

    @Test
    fun screenCapturerStepsDownOnceWhenPayloadExceeds240KbAndClosesFrame() = runTest {
        val maxBytes = 240 * 1024
        val oversized = "A".repeat(maxBytes + 1)
        val fitted = "B".repeat(maxBytes)
        val frame = FakeFrame(width = 1080, height = 2400) { maxWidth, quality ->
            val data = if (maxWidth == 720 && quality == 65) oversized else fitted
            EncodedJpeg(base64Data = data, imageWidth = maxWidth, imageHeight = 1200)
        }

        val capturer = ScreenCapturer(
            frameSource = FrameSource { frame },
            minIntervalMs = 700L,
            maxBase64Bytes = maxBytes,
            clockMs = { testScheduler.currentTime },
            delayFn = { delay(it) },
        )

        val result = capturer.captureJpegBase64(maxWidth = 720, quality = 65)
        assertEquals(listOf(720 to 65, 540 to 45), frame.encodeCalls)
        assertEquals("image/jpeg", result.mimeType)
        assertEquals(maxBytes, result.data.length)
        assertEquals(1080, result.screenWidth)
        assertEquals(2400, result.screenHeight)
        assertEquals(540, result.imageWidth)
        assertEquals(1200, result.imageHeight)
        assertEquals(2.0, result.scaleX, 0.0001)
        assertEquals(2.0, result.scaleY, 0.0001)
        assertEquals(1, frame.closeCount)
    }

    @Test
    fun screenCapturerClampsParamsDoesNotUpscaleOnStepDownAndRejectsIrreduciblePayload() = runTest {
        val maxBytes = 240 * 1024
        var smallAttempts = 0
        val smallFrame = FakeFrame(width = 1080, height = 1920) { maxWidth, _ ->
            smallAttempts++
            val data = if (smallAttempts == 1) "A".repeat(maxBytes + 5) else "C".repeat(128)
            EncodedJpeg(base64Data = data, imageWidth = maxWidth, imageHeight = 426)
        }
        val smallCapturer = ScreenCapturer(
            frameSource = FrameSource { smallFrame },
            clockMs = { testScheduler.currentTime },
            delayFn = { delay(it) },
        )
        smallCapturer.captureJpegBase64(maxWidth = 100, quality = 5)
        assertEquals(listOf(240 to 20, 240 to 20), smallFrame.encodeCalls)
        assertEquals(1, smallFrame.closeCount)

        val irreducibleFrame = FakeFrame(width = 1440, height = 3200) { maxWidth, _ ->
            EncodedJpeg(base64Data = "X".repeat(maxBytes + 100), imageWidth = maxWidth, imageHeight = 1600)
        }
        val irreducibleCapturer = ScreenCapturer(
            frameSource = FrameSource { irreducibleFrame },
            clockMs = { testScheduler.currentTime },
            delayFn = { delay(it) },
        )
        try {
            irreducibleCapturer.captureJpegBase64(maxWidth = 2000, quality = 100)
            fail("Expected ScreenshotTooLargeException")
        } catch (expected: ScreenshotTooLargeException) {
            assertTrue(expected.message!!.contains(maxBytes.toString()))
        }
        assertEquals(listOf(1440 to 95, 1080 to 45), irreducibleFrame.encodeCalls)
        assertEquals(1, irreducibleFrame.closeCount)
    }

    @Test
    fun gestureExecutorClampsSwipeDurationAndValidatesBounds() {
        assertEquals(100L, GestureExecutor.clampSwipeDuration(50L))
        assertEquals(100L, GestureExecutor.clampSwipeDuration(100L))
        assertEquals(320L, GestureExecutor.clampSwipeDuration(320L))
        assertEquals(2000L, GestureExecutor.clampSwipeDuration(2000L))
        assertEquals(2000L, GestureExecutor.clampSwipeDuration(5000L))

        assertTrue(GestureExecutor.isWithinBounds(0f, 0f, 1080, 2400))
        assertTrue(GestureExecutor.isWithinBounds(540f, 1200f, 1080, 2400))
        assertTrue(GestureExecutor.isWithinBounds(1079.9f, 2399.9f, 1080, 2400))

        assertFalse(GestureExecutor.isWithinBounds(-1f, 100f, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(100f, -0.1f, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(Float.NaN, 100f, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(100f, Float.NaN, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(Float.POSITIVE_INFINITY, 100f, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(100f, Float.NEGATIVE_INFINITY, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(1080f, 100f, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(100f, 2400f, 1080, 2400))
        assertFalse(GestureExecutor.isWithinBounds(10f, 10f, 0, 2400))
        assertFalse(GestureExecutor.isWithinBounds(10f, 10f, 1080, -1))
    }
}
