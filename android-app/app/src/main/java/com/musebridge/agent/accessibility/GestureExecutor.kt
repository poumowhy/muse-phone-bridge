package com.musebridge.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Outcome of [GestureExecutor.tapElement].
 */
data class TapElementResult(
    val clicked: Boolean,
    val method: String,
    val bounds: List<Int>? = null,
)

/**
 * Dispatches bounded touch gestures, element clicks, and text input via [AccessibilityService].
 */
object GestureExecutor {
    const val MIN_SWIPE_DURATION_MS = 100L
    const val MAX_SWIPE_DURATION_MS = 2000L
    const val MIN_TAP_DURATION_MS = 1L
    const val MAX_TAP_DURATION_MS = 2000L
    const val DEFAULT_TAP_DURATION_MS = 60L
    const val DEFAULT_SWIPE_DURATION_MS = 320L
    const val MAX_CLICKABLE_ANCESTOR_DEPTH = 4

    /**
     * Clamps swipe duration into `100..2000` milliseconds.
     */
    fun clampSwipeDuration(durationMs: Long): Long =
        durationMs.coerceIn(MIN_SWIPE_DURATION_MS, MAX_SWIPE_DURATION_MS)

    /**
     * Returns `true` when `(x, y)` is finite and lies within `[0, screenWidth) x [0, screenHeight)`.
     */
    fun isWithinBounds(x: Float, y: Float, screenWidth: Int, screenHeight: Int): Boolean {
        if (screenWidth <= 0 || screenHeight <= 0) {
            return false
        }
        if (!x.isFinite() || !y.isFinite()) {
            return false
        }
        return x >= 0f && x < screenWidth.toFloat() && y >= 0f && y < screenHeight.toFloat()
    }

    /**
     * Dispatches a single tap gesture at `(x, y)`.
     *
     * Validates bounds against `[screenWidth] x [screenHeight]` when both are supplied.
     */
    suspend fun tap(
        service: AccessibilityService,
        x: Float,
        y: Float,
        durationMs: Long = DEFAULT_TAP_DURATION_MS,
        screenWidth: Int? = null,
        screenHeight: Int? = null,
    ): Boolean {
        if (!x.isFinite() || !y.isFinite() || x < 0f || y < 0f) {
            return false
        }
        if (screenWidth != null && screenHeight != null && !isWithinBounds(x, y, screenWidth, screenHeight)) {
            return false
        }

        val clampedDuration = durationMs.coerceIn(MIN_TAP_DURATION_MS, MAX_TAP_DURATION_MS)
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, clampedDuration))
            .build()
        return dispatchGestureSuspend(service, gesture)
    }

    /**
     * Dispatches a linear swipe gesture between `(startX, startY)` and `(endX, endY)`.
     *
     * Clamps [durationMs] to `100..2000` milliseconds and validates endpoints when screen
     * dimensions are supplied.
     */
    suspend fun swipe(
        service: AccessibilityService,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = DEFAULT_SWIPE_DURATION_MS,
        screenWidth: Int? = null,
        screenHeight: Int? = null,
    ): Boolean {
        if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()) {
            return false
        }
        if (startX < 0f || startY < 0f || endX < 0f || endY < 0f) {
            return false
        }
        if (screenWidth != null && screenHeight != null) {
            val startValid = isWithinBounds(startX, startY, screenWidth, screenHeight)
            val endValid = isWithinBounds(endX, endY, screenWidth, screenHeight)
            if (!startValid || !endValid) {
                return false
            }
        }

        val clampedDuration = clampSwipeDuration(durationMs)
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, clampedDuration))
            .build()
        return dispatchGestureSuspend(service, gesture)
    }

    /**
     * Finds the [index]-th visible node matching all provided non-blank selectors and tries
     * `ACTION_CLICK` (on the node or up to 4 clickable ancestors), falling back to a gesture
     * tap at the node's center coordinates.
     *
     * Obtained child and parent nodes are recycled safely. Caller-supplied [root] is never recycled.
     */
    suspend fun tapElement(
        service: AccessibilityService,
        root: AccessibilityNodeInfo?,
        text: String?,
        desc: String?,
        resourceId: String?,
        index: Int = 0,
    ): TapElementResult {
        val targetText = text?.trim()?.takeIf { it.isNotEmpty() }
        val targetDesc = desc?.trim()?.takeIf { it.isNotEmpty() }
        val targetResId = resourceId?.trim()?.takeIf { it.isNotEmpty() }
        if (root == null || index < 0 || (targetText == null && targetDesc == null && targetResId == null)) {
            return TapElementResult(clicked = false, method = "not_found", bounds = null)
        }

        val target = findMatchingNode(root, targetText, targetDesc, targetResId, index, exactOnly = true)
            ?: findMatchingNode(root, targetText, targetDesc, targetResId, index, exactOnly = false)
            ?: return TapElementResult(clicked = false, method = "not_found", bounds = null)

        try {
            val rect = Rect()
            val gotBounds = try {
                target.node.getBoundsInScreen(rect)
                rect.right > rect.left && rect.bottom > rect.top
            } catch (ignored: RuntimeException) {
                false
            }
            if (!gotBounds) {
                return TapElementResult(clicked = false, method = "not_found", bounds = null)
            }
            val bounds = listOf(rect.left, rect.top, rect.right, rect.bottom)

            val isClickable = try {
                target.node.isClickable
            } catch (ignored: RuntimeException) {
                false
            }
            if (isClickable && performActionSafe(target.node, AccessibilityNodeInfo.ACTION_CLICK)) {
                return TapElementResult(clicked = true, method = "action_click", bounds = bounds)
            }

            if (tryClickAncestor(target.node)) {
                return TapElementResult(clicked = true, method = "action_click_ancestor", bounds = bounds)
            }

            val centerX = (rect.left + rect.right) / 2f
            val centerY = (rect.top + rect.bottom) / 2f
            val tapped = tap(service, centerX, centerY)
            return TapElementResult(clicked = tapped, method = "gesture_tap", bounds = bounds)
        } finally {
            if (target.recycle) {
                safeRecycle(target.node)
            }
        }
    }

    /**
     * Enters [text] into the editable node matching [resourceId], else the currently focused
     * input node, else the first visible editable node under [root].
     *
     * Obtained child/focus nodes are recycled safely. Caller-supplied [root] is never recycled.
     */
    fun inputText(
        root: AccessibilityNodeInfo?,
        text: String,
        resourceId: String? = null,
        clearFirst: Boolean = false,
    ): Boolean {
        if (root == null) {
            return false
        }
        val targetResId = resourceId?.trim()?.takeIf { it.isNotEmpty() }
        val target = if (targetResId != null) {
            findEditableNode(root, targetResId)
        } else {
            findFocusedEditableNode(root) ?: findEditableNode(root, targetResId = null)
        } ?: return false

        try {
            if (clearFirst) {
                val clearArgs = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                }
                performActionSafe(target.node, AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
            }
            val setArgs = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            return performActionSafe(target.node, AccessibilityNodeInfo.ACTION_SET_TEXT, setArgs)
        } finally {
            if (target.recycle) {
                safeRecycle(target.node)
            }
        }
    }

    private data class OwnedNode(
        val node: AccessibilityNodeInfo,
        val recycle: Boolean,
    )

    private class MatchCounter {
        var seen: Int = 0
    }

    private suspend fun dispatchGestureSuspend(
        service: AccessibilityService,
        gesture: GestureDescription,
    ): Boolean = suspendCancellableCoroutine { cont ->
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) {
                    cont.resume(true)
                }
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) {
                    cont.resume(false)
                }
            }
        }

        val dispatched = try {
            service.dispatchGesture(gesture, callback, null)
        } catch (ignored: RuntimeException) {
            false
        }
        if (!dispatched && cont.isActive) {
            cont.resume(false)
        }
    }

    private fun tryClickAncestor(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo = node
        var currentIsTemp = false
        try {
            var depth = 0
            while (depth < MAX_CLICKABLE_ANCESTOR_DEPTH) {
                val parent = try {
                    current.parent
                } catch (ignoredErr: RuntimeException) {
                    null
                } ?: break
                if (currentIsTemp) {
                    safeRecycle(current)
                }
                current = parent
                currentIsTemp = true
                val parentClickable = try {
                    parent.isClickable
                } catch (ignored: RuntimeException) {
                    false
                }
                if (parentClickable && performActionSafe(parent, AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                depth++
            }
            return false
        } finally {
            if (currentIsTemp) {
                safeRecycle(current)
            }
        }
    }

    private fun findMatchingNode(
        root: AccessibilityNodeInfo,
        targetText: String?,
        targetDesc: String?,
        targetResId: String?,
        targetIndex: Int,
        exactOnly: Boolean,
    ): OwnedNode? = dfsFindMatch(
        node = root,
        isRoot = true,
        targetText = targetText,
        targetDesc = targetDesc,
        targetResId = targetResId,
        targetIndex = targetIndex,
        exactOnly = exactOnly,
        counter = MatchCounter(),
    )

    private fun dfsFindMatch(
        node: AccessibilityNodeInfo,
        isRoot: Boolean,
        targetText: String?,
        targetDesc: String?,
        targetResId: String?,
        targetIndex: Int,
        exactOnly: Boolean,
        counter: MatchCounter,
    ): OwnedNode? {
        val visible = try {
            node.isVisibleToUser
        } catch (ignored: RuntimeException) {
            return null
        }
        if (!visible) {
            return null
        }

        val rect = Rect()
        val hasBounds = try {
            node.getBoundsInScreen(rect)
            rect.right > rect.left && rect.bottom > rect.top
        } catch (ignored: RuntimeException) {
            false
        }

        if (hasBounds && matchesCriteria(node, targetText, targetDesc, targetResId, exactOnly)) {
            if (counter.seen == targetIndex) {
                return OwnedNode(node = node, recycle = !isRoot)
            }
            counter.seen++
        }

        val childCount = try {
            node.childCount
        } catch (ignored: RuntimeException) {
            0
        }
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (ignored: RuntimeException) {
                null
            } ?: continue
            var found: OwnedNode? = null
            try {
                found = dfsFindMatch(
                    node = child,
                    isRoot = false,
                    targetText = targetText,
                    targetDesc = targetDesc,
                    targetResId = targetResId,
                    targetIndex = targetIndex,
                    exactOnly = exactOnly,
                    counter = counter,
                )
                if (found != null) {
                    return found
                }
            } finally {
                if (found == null || found.node !== child) {
                    safeRecycle(child)
                }
            }
        }
        return null
    }

    private fun matchesCriteria(
        node: AccessibilityNodeInfo,
        targetText: String?,
        targetDesc: String?,
        targetResId: String?,
        exactOnly: Boolean,
    ): Boolean = try {
        var matched = true
        if (targetText != null) {
            val nodeText = node.text?.toString()
            matched = nodeText != null && if (exactOnly) {
                nodeText.equals(targetText, ignoreCase = true)
            } else {
                nodeText.contains(targetText, ignoreCase = true)
            }
        }
        if (matched && targetDesc != null) {
            val nodeDesc = node.contentDescription?.toString()
            matched = nodeDesc != null && if (exactOnly) {
                nodeDesc.equals(targetDesc, ignoreCase = true)
            } else {
                nodeDesc.contains(targetDesc, ignoreCase = true)
            }
        }
        if (matched && targetResId != null) {
            matched = node.viewIdResourceName == targetResId
        }
        matched
    } catch (ignored: RuntimeException) {
        false
    }

    private fun findFocusedEditableNode(root: AccessibilityNodeInfo): OwnedNode? {
        val focused = try {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (ignored: RuntimeException) {
            null
        } ?: return null

        val isUsable = try {
            focused.isVisibleToUser && focused.isEditable
        } catch (ignored: RuntimeException) {
            false
        }
        if (isUsable) {
            return OwnedNode(node = focused, recycle = focused !== root)
        }
        if (focused !== root) {
            safeRecycle(focused)
        }
        return null
    }

    private fun findEditableNode(
        root: AccessibilityNodeInfo,
        targetResId: String?,
    ): OwnedNode? = dfsFindEditable(root, isRoot = true, targetResId = targetResId)

    private fun dfsFindEditable(
        node: AccessibilityNodeInfo,
        isRoot: Boolean,
        targetResId: String?,
    ): OwnedNode? {
        val visible = try {
            node.isVisibleToUser
        } catch (ignored: RuntimeException) {
            return null
        }
        if (!visible) {
            return null
        }

        val isEditableMatch = try {
            node.isEditable && (targetResId == null || node.viewIdResourceName == targetResId)
        } catch (ignored: RuntimeException) {
            return null
        }
        if (isEditableMatch) {
            return OwnedNode(node = node, recycle = !isRoot)
        }

        val childCount = try {
            node.childCount
        } catch (ignored: RuntimeException) {
            0
        }
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (ignored: RuntimeException) {
                null
            } ?: continue
            var found: OwnedNode? = null
            try {
                found = dfsFindEditable(child, isRoot = false, targetResId = targetResId)
                if (found != null) {
                    return found
                }
            } finally {
                if (found == null || found.node !== child) {
                    safeRecycle(child)
                }
            }
        }
        return null
    }

    private fun performActionSafe(
        node: AccessibilityNodeInfo,
        action: Int,
        args: Bundle? = null,
    ): Boolean = try {
        if (args != null) {
            node.performAction(action, args)
        } else {
            node.performAction(action)
        }
    } catch (ignored: RuntimeException) {
        false
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        try {
            node.recycle()
        } catch (ignored: RuntimeException) {
            // Node already recycled or detached during window transition.
        }
    }
}
