package com.musebridge.agent.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.musebridge.agent.protocol.UiNodeDto

/**
 * Pure-JVM representation of an Android [AccessibilityNodeInfo] tree node so extraction
 * and pruning logic can be unit-tested without Android framework stubs.
 */
data class RawUiNode(
    val text: String?,
    val desc: String?,
    val resourceId: String?,
    val className: String?,
    val bounds: List<Int>,
    val clickable: Boolean,
    val editable: Boolean,
    val scrollable: Boolean,
    val visibleToUser: Boolean,
    val children: List<RawUiNode> = emptyList(),
)

/**
 * Converts live [AccessibilityNodeInfo] hierarchies into compact, bounded [UiNodeDto] lists.
 */
object UiTreeExtractor {
    const val DEFAULT_MAX_DEPTH = 18
    const val DEFAULT_MAX_NODES = 220
    const val MIN_DEPTH = 1
    const val MAX_DEPTH_LIMIT = 30
    const val MIN_NODES = 10
    const val MAX_NODES_LIMIT = 400

    /**
     * Snapshots [node] and its visible descendants into a [RawUiNode] tree.
     *
     * Obtained child nodes are always recycled in `finally`. The caller-supplied root [node]
     * is never recycled by this function.
     */
    fun fromAccessibilityNodeInfo(
        node: AccessibilityNodeInfo?,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
    ): RawUiNode? {
        if (node == null) {
            return null
        }
        val clampedMaxDepth = maxDepth.coerceIn(MIN_DEPTH, MAX_DEPTH_LIMIT)
        return convertNode(node, depth = 0, maxDepth = clampedMaxDepth)
    }

    /**
     * Extracts visible, valid-bounds nodes in depth-first order.
     *
     * Root is at depth `0`; nodes at depths `0..clampedMaxDepth` are visited. Empty
     * non-interactive containers are omitted when [onlyInteractiveOrText] is `true`,
     * while their visible descendants continue to be traversed up to [maxDepth].
     */
    fun extract(
        root: RawUiNode?,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        maxNodes: Int = DEFAULT_MAX_NODES,
        onlyInteractiveOrText: Boolean = true,
    ): List<UiNodeDto> {
        if (root == null) {
            return emptyList()
        }
        val clampedMaxDepth = maxDepth.coerceIn(MIN_DEPTH, MAX_DEPTH_LIMIT)
        val clampedMaxNodes = maxNodes.coerceIn(MIN_NODES, MAX_NODES_LIMIT)
        val results = ArrayList<UiNodeDto>(minOf(clampedMaxNodes, 64))

        fun visit(node: RawUiNode, depth: Int) {
            if (results.size >= clampedMaxNodes || depth > clampedMaxDepth) {
                return
            }
            if (!node.visibleToUser) {
                return
            }
            val bounds = node.bounds
            if (bounds.size != 4 || bounds[2] <= bounds[0] || bounds[3] <= bounds[1]) {
                return
            }

            val text = node.text?.takeIf { it.isNotBlank() }
            val desc = node.desc?.takeIf { it.isNotBlank() }
            val resourceId = node.resourceId?.takeIf { it.isNotBlank() }
            val className = node.className?.takeIf { it.isNotBlank() }
            val isInteractiveOrText =
                text != null || desc != null || node.clickable || node.editable || node.scrollable

            if (!onlyInteractiveOrText || isInteractiveOrText) {
                val left = bounds[0]
                val top = bounds[1]
                val right = bounds[2]
                val bottom = bounds[3]
                results.add(
                    UiNodeDto(
                        nodeId = "n${results.size}",
                        text = text,
                        desc = desc,
                        resourceId = resourceId,
                        className = className,
                        bounds = listOf(left, top, right, bottom),
                        center = listOf((left + right) / 2, (top + bottom) / 2),
                        clickable = node.clickable,
                        editable = node.editable,
                        scrollable = node.scrollable,
                    ),
                )
            }

            if (results.size >= clampedMaxNodes || depth >= clampedMaxDepth) {
                return
            }
            for (child in node.children) {
                if (results.size >= clampedMaxNodes) {
                    break
                }
                visit(child, depth + 1)
            }
        }

        visit(root, depth = 0)
        return results
    }

    private fun convertNode(
        node: AccessibilityNodeInfo,
        depth: Int,
        maxDepth: Int,
    ): RawUiNode? {
        val visible = try {
            node.isVisibleToUser
        } catch (ignored: RuntimeException) {
            return null
        }
        val rect = Rect()
        try {
            node.getBoundsInScreen(rect)
        } catch (ignored: RuntimeException) {
            return null
        }

        val text: String?
        val desc: String?
        val resourceId: String?
        val className: String?
        val clickable: Boolean
        val editable: Boolean
        val scrollable: Boolean
        try {
            text = node.text?.toString()
            desc = node.contentDescription?.toString()
            resourceId = node.viewIdResourceName
            className = node.className?.toString()
            clickable = node.isClickable
            editable = node.isEditable
            scrollable = node.isScrollable
        } catch (ignored: RuntimeException) {
            return null
        }

        val children = if (visible && depth < maxDepth) {
            val childCount = try {
                node.childCount
            } catch (ignored: RuntimeException) {
                0
            }
            val list = ArrayList<RawUiNode>(childCount)
            for (i in 0 until childCount) {
                val child = try {
                    node.getChild(i)
                } catch (ignored: RuntimeException) {
                    null
                } ?: continue
                try {
                    convertNode(child, depth + 1, maxDepth)?.let(list::add)
                } finally {
                    safeRecycle(child)
                }
            }
            list
        } else {
            emptyList()
        }

        return RawUiNode(
            text = text,
            desc = desc,
            resourceId = resourceId,
            className = className,
            bounds = listOf(rect.left, rect.top, rect.right, rect.bottom),
            clickable = clickable,
            editable = editable,
            scrollable = scrollable,
            visibleToUser = visible,
            children = children,
        )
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
