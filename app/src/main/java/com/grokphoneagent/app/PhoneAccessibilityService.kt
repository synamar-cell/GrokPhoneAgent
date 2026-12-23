package com.grokphoneagent.app

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.grokphoneagent.tools.OpResult
import com.grokphoneagent.tools.OpStatus
import com.grokphoneagent.tools.OpType
import com.grokphoneagent.tools.Operation
import com.grokphoneagent.tools.ScreenSnapshot
import com.grokphoneagent.tools.UiActionGuard
import com.grokphoneagent.tools.UiNode
import java.util.UUID

/**
 * AccessibilityService stub for Phone Tools Step 2.
 *
 * READ: [captureSnapshot] traverses the active window into a
 * [ScreenSnapshot] (package, best-effort activity, node tree with
 * id/text/contentDescription/className/clickable/bounds).
 *
 * EXECUTE: [performUiAction] implements UI_TAP and UI_TYPE only.
 * It refuses stale snapshot ids (see [UiActionGuard]), performs the
 * action, then re-captures and verifies the screen actually changed.
 * When this service is not enabled there is no instance, and
 * AndroidPhoneTools returns FAILED "AccessibilityService not
 * enabled" — screen state is never fabricated.
 */
class PhoneAccessibilityService : AccessibilityService() {

    @Volatile
    private var latestSnapshot: ScreenSnapshot? = null

    @Volatile
    private var lastActivityClassName: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val className = event.className?.toString()
            // Activity class names are fully qualified; view class
            // names from content events are not recorded as activity.
            if (!className.isNullOrBlank() && className.contains('.')) {
                lastActivityClassName = className
            }
        }
    }

    override fun onInterrupt() {
        // Nothing to interrupt: actions are short and synchronous.
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    /** Captures a fresh snapshot, or null when no window is readable. */
    fun captureSnapshot(): ScreenSnapshot? {
        val root = rootInActiveWindow ?: return null
        val budget = intArrayOf(MAX_NODES)
        val snapshot = ScreenSnapshot(
            id = UUID.randomUUID().toString(),
            capturedAtEpochMs = System.currentTimeMillis(),
            packageName = root.packageName?.toString(),
            activityName = lastActivityClassName,
            root = root.toUiNode(depth = 0, budget = budget)
        )
        latestSnapshot = snapshot
        return snapshot
    }

    fun latestSnapshotId(): String? = latestSnapshot?.id

    /**
     * UI_TAP / UI_TYPE against [snapshotId]. Blocking (waits briefly
     * for the screen to settle); call off the main thread.
     */
    fun performUiAction(snapshotId: String, op: Operation): OpResult {
        val error = UiActionGuard.validate(
            serviceEnabled = true,
            latestSnapshotId = latestSnapshot?.id,
            requestedSnapshotId = snapshotId,
            op = op
        )
        if (error != null) return failed(op, error)

        val root = rootInActiveWindow
            ?: return failed(op, "no active window readable; screen state unavailable")
        val before = latestSnapshot

        val performed = when (op.type) {
            OpType.UI_TAP -> performTap(root, op)
            OpType.UI_TYPE -> performType(root, op)
            else -> false // UiActionGuard already rejected other types.
        }
        if (!performed) {
            return failed(op, "target node not found or action refused by the target app")
        }

        Thread.sleep(SETTLE_MS)
        val after = captureSnapshot()
        val changed = UiActionGuard.screenChanged(before, after)
        return if (changed) {
            OpResult(
                operation = op,
                status = OpStatus.SUCCESS,
                message = "${op.type} performed and screen changed " +
                    "(package=${after?.packageName}, activity=${after?.activityName})"
            )
        } else {
            failed(op, "${op.type} was performed but the screen did not change")
        }
    }

    private fun performTap(root: AccessibilityNodeInfo, op: Operation): Boolean {
        val target = findTarget(root, op) ?: return false
        var node: AccessibilityNodeInfo? = target
        while (node != null) {
            if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            node = node.parent
        }
        return false
    }

    private fun performType(root: AccessibilityNodeInfo, op: Operation): Boolean {
        val text = op.uiText ?: return false
        val target = findTarget(root, op) ?: findEditable(root) ?: return false
        if (!target.isFocused) {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /** Resolves the target node by view id, then text, then coordinates. */
    private fun findTarget(root: AccessibilityNodeInfo, op: Operation): AccessibilityNodeInfo? {
        op.uiNodeId?.let { id ->
            root.findAccessibilityNodeInfosByViewId(id).firstOrNull()?.let { return it }
        }
        val wantedText = if (op.type == OpType.UI_TAP) op.uiText else null
        if (wantedText != null) {
            root.findAccessibilityNodeInfosByText(wantedText).firstOrNull()?.let { return it }
        }
        val x = op.uiX
        val y = op.uiY
        if (x != null && y != null) {
            return findNodeAt(root, x, y)
        }
        return null
    }

    private fun findNodeAt(node: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findNodeAt(child, x, y)?.let { return it }
        }
        return node
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findEditable(child)?.let { return it }
        }
        return null
    }

    private fun AccessibilityNodeInfo.toUiNode(depth: Int, budget: IntArray): UiNode {
        budget[0]--
        val bounds = Rect()
        getBoundsInScreen(bounds)
        val children = mutableListOf<UiNode>()
        if (depth < MAX_DEPTH && budget[0] > 0) {
            for (i in 0 until childCount) {
                if (budget[0] <= 0) break
                val child = getChild(i) ?: continue
                children += child.toUiNode(depth + 1, budget)
            }
        }
        return UiNode(
            id = viewIdResourceName,
            text = text?.toString(),
            contentDescription = contentDescription?.toString(),
            className = className?.toString(),
            bounds = "${bounds.left},${bounds.top},${bounds.right},${bounds.bottom}",
            clickable = isClickable,
            children = children
        )
    }

    private fun failed(op: Operation, message: String): OpResult =
        OpResult(operation = op, status = OpStatus.FAILED, message = message)

    companion object {
        /** Non-null only while the user has the service enabled. */
        @Volatile
        var instance: PhoneAccessibilityService? = null
            private set

        private const val MAX_NODES = 500
        private const val MAX_DEPTH = 40
        private const val SETTLE_MS = 350L
    }
}
