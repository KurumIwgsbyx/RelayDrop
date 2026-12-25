package com.gyrex.relaydrop

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * On-demand helper service in :listener that pastes text into the currently focused
 * editable input field when the user long-presses a text card in the floating panel,
 * and also supplies a TYPE_ACCESSIBILITY_OVERLAY WindowManager token when enabled.
 */
class RelayPasteAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        notifyAvailabilityChanged(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
            notifyAvailabilityChanged(false)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            notifyAvailabilityChanged(false)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RelayDropPaste"
        private const val OWN_PACKAGE = "com.gyrex.relaydrop"
        private const val MAX_DFS_NODES = 3000

        const val RESULT_PASTED = "pasted"
        const val RESULT_NO_INPUT = "no_input"
        const val RESULT_APP_BLOCKED = "app_blocked"
        const val RESULT_NEED_ACCESSIBILITY = "need_accessibility"
        const val RESULT_HAS_INPUT = "has_input"
        const val RESULT_PASTE_UNSUPPORTED = "paste_unsupported"

        @Volatile
        private var instance: RelayPasteAccessibilityService? = null

        @Volatile
        private var overlayAvailabilityListener: ((Boolean) -> Unit)? = null

        fun isEnabled(): Boolean = instance != null

        fun overlayWindowManager(): WindowManager? =
            instance?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager

        fun setOverlayAvailabilityListener(listener: ((Boolean) -> Unit)?) {
            overlayAvailabilityListener = listener
        }

        private fun notifyAvailabilityChanged(available: Boolean) {
            overlayAvailabilityListener?.invoke(available)
        }

        fun checkFocusedInput(): String {
            val service = instance ?: return RESULT_NEED_ACCESSIBILITY
            val target = findFocusedEditableNode(service) ?: return RESULT_NO_INPUT
            runCatching { target.recycle() }
            return RESULT_HAS_INPUT
        }

        fun pasteClipboardIntoFocusedInput(): String {
            val service = instance ?: return RESULT_NEED_ACCESSIBILITY
            val target = findFocusedEditableNode(service) ?: return RESULT_NO_INPUT
            return try {
                if (!target.isFocused) {
                    target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    RESULT_PASTED
                } else {
                    RESULT_PASTE_UNSUPPORTED
                }
            } finally {
                runCatching { target.recycle() }
            }
        }

        @Suppress("DEPRECATION")
        fun pasteIntoFocusedInput(text: String): String {
            val service = instance ?: return RESULT_NEED_ACCESSIBILITY
            val (target, appBlocked) = findFocusedEditableNodeState(service)
            if (target == null) {
                Log.d(TAG, "pasteIntoFocusedInput: no editable input found (appBlocked=$appBlocked)")
                return if (appBlocked) RESULT_APP_BLOCKED else RESULT_NO_INPUT
            }
            try {
                if (!target.isFocused) {
                    val focused = target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    Log.d(TAG, "ACTION_FOCUS on target pkg=${target.packageName} -> $focused")
                }
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    Log.d(TAG, "ACTION_PASTE succeeded on pkg=${target.packageName} cls=${target.className}")
                    return RESULT_PASTED
                }
                val supportsSetText = target.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
                }
                if (supportsSetText || target.isEditable) {
                    val showingHint = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                        target.isShowingHintText
                    val existing = if (showingHint) "" else target.text?.toString().orEmpty()
                    val rawStart = target.textSelectionStart
                    val rawEnd = target.textSelectionEnd
                    val start = if (rawStart in 0..existing.length) rawStart else existing.length
                    val end = if (rawEnd in start..existing.length) rawEnd else start
                    val nextText = existing.substring(0, start) + text + existing.substring(end)
                    val args = Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            nextText
                        )
                    }
                    if (target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                        val cursor = start + text.length
                        val selArgs = Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
                        }
                        target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                        Log.d(TAG, "ACTION_SET_TEXT succeeded on pkg=${target.packageName} cls=${target.className}")
                        return RESULT_PASTED
                    }
                }
                Log.d(
                    TAG,
                    "pasteIntoFocusedInput failed on pkg=${target.packageName} cls=${target.className} editable=${target.isEditable} focused=${target.isFocused}"
                )
                return RESULT_NO_INPUT
            } finally {
                runCatching { target.recycle() }
            }
        }

        @Suppress("DEPRECATION")
        private fun isEditableInput(node: AccessibilityNodeInfo): Boolean {
            if (node.packageName?.toString() == OWN_PACKAGE) return false
            if (node.isEditable) return true
            if (node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_PASTE ||
                        it.id == AccessibilityNodeInfo.ACTION_SET_TEXT
                }
            ) {
                return true
            }
            return node.className?.toString()?.contains("EditText", ignoreCase = true) == true
        }

        @Suppress("DEPRECATION")
        private fun findFocusedEditableNode(
            service: RelayPasteAccessibilityService
        ): AccessibilityNodeInfo? = findFocusedEditableNodeState(service).first

        @Suppress("DEPRECATION")
        private fun findFocusedEditableNodeState(
            service: RelayPasteAccessibilityService
        ): Pair<AccessibilityNodeInfo?, Boolean> {
            val direct = runCatching {
                service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            if (direct != null) {
                if (isEditableInput(direct)) {
                    Log.d(TAG, "Tier1 FOCUS_INPUT hit pkg=${direct.packageName} cls=${direct.className}")
                    return direct to false
                }
                Log.d(
                    TAG,
                    "Tier1 FOCUS_INPUT non-editable pkg=${direct.packageName} cls=${direct.className} editable=${direct.isEditable} actions=${direct.actionList.map { it.id }}"
                )
                runCatching { direct.recycle() }
            } else {
                Log.d(TAG, "Tier1 FOCUS_INPUT null")
            }

            val rawWindows = runCatching { service.windows }.getOrNull().orEmpty()
            val candidateWindows = rawWindows
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { it.isFocused }
                        .thenByDescending { it.isActive }
                        .thenByDescending { it.layer }
                )

            for (window in candidateWindows) {
                val root = runCatching { window.root }.getOrNull() ?: continue
                if (root.packageName?.toString() == OWN_PACKAGE) {
                    runCatching { root.recycle() }
                    continue
                }
                val focused = runCatching {
                    root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                }.getOrNull()
                if (focused != null && isEditableInput(focused)) {
                    Log.d(
                        TAG,
                        "Tier2 window FOCUS_INPUT hit pkg=${focused.packageName} cls=${focused.className} winFocused=${window.isFocused}"
                    )
                    if (root !== focused) runCatching { root.recycle() }
                    return focused to false
                }
                if (focused != null && focused !== root) {
                    runCatching { focused.recycle() }
                }
                runCatching { root.recycle() }
            }

            // Tier 3 reverse-child-order DFS fallback (visits bottom bars like WeChat ChatFooter first)
            var bestNode: AccessibilityNodeInfo? = null
            var bestIsFocused = false
            var bestBottom = Int.MIN_VALUE
            var blockedEmptyTree = false

            for (window in candidateWindows) {
                val root = runCatching { window.root }.getOrNull() ?: continue
                if (root.packageName?.toString() == OWN_PACKAGE) {
                    runCatching { root.recycle() }
                    continue
                }
                val rootPkg = root.packageName?.toString()
                val rootCls = root.className?.toString()
                val rootChildren = root.childCount
                if ((window.isFocused || window.isActive) && rootCls == null && rootChildren == 0) {
                    blockedEmptyTree = true
                }
                val found = findBestEditableInTree(
                    root = root,
                    winPkg = rootPkg,
                    winCls = rootCls,
                    winChildren = rootChildren,
                    winFocused = window.isFocused,
                    winActive = window.isActive,
                    winLayer = window.layer
                )
                if (found != null) {
                    val rect = Rect()
                    found.getBoundsInScreen(rect)
                    val focused = found.isFocused
                    val better = bestNode == null ||
                        (focused && !bestIsFocused) ||
                        (focused == bestIsFocused && rect.bottom > bestBottom)
                    if (better) {
                        bestNode?.let { runCatching { it.recycle() } }
                        bestNode = found
                        bestIsFocused = focused
                        bestBottom = rect.bottom
                    } else {
                        runCatching { found.recycle() }
                    }
                    if (bestIsFocused && window.isFocused) {
                        break
                    }
                }
            }

            if (bestNode != null) {
                Log.d(
                    TAG,
                    "Tier3 DFS hit pkg=${bestNode.packageName} cls=${bestNode.className} focused=$bestIsFocused bottom=$bestBottom editable=${bestNode.isEditable}"
                )
            } else {
                Log.d(TAG, "No editable input found across ${candidateWindows.size} app windows (blockedEmptyTree=$blockedEmptyTree)")
                if (!blockedEmptyTree) {
                    for (window in candidateWindows) {
                        val root = runCatching { window.root }.getOrNull() ?: continue
                        if (root.packageName?.toString() == OWN_PACKAGE) {
                            runCatching { root.recycle() }
                            continue
                        }
                        dumpLowerWindowNodes(root)
                        break
                    }
                }
            }
            return bestNode to (bestNode == null && blockedEmptyTree)
        }

        private fun findBestEditableInTree(
            root: AccessibilityNodeInfo,
            winPkg: String?,
            winCls: String?,
            winChildren: Int,
            winFocused: Boolean,
            winActive: Boolean,
            winLayer: Int
        ): AccessibilityNodeInfo? {
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            var bestNode: AccessibilityNodeInfo? = null
            var bestIsFocused = false
            var bestBottom = Int.MIN_VALUE

            while (stack.isNotEmpty() && visited < MAX_DFS_NODES) {
                val node = stack.removeLast()
                visited++
                var kept = false
                if (node.isVisibleToUser && node.isEnabled && isEditableInput(node)) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    val focused = node.isFocused
                    val better = bestNode == null ||
                        (focused && !bestIsFocused) ||
                        (focused == bestIsFocused && rect.bottom > bestBottom)
                    if (better) {
                        bestNode?.let { runCatching { it.recycle() } }
                        bestNode = node
                        bestIsFocused = focused
                        bestBottom = rect.bottom
                        kept = true
                    }
                }
                val childCount = node.childCount
                if (visited + stack.size < MAX_DFS_NODES) {
                    for (i in 0 until childCount) {
                        val child = node.getChild(i) ?: continue
                        stack.addLast(child)
                    }
                }
                if (!kept) {
                    runCatching { node.recycle() }
                }
            }
            val hitCap = stack.isNotEmpty()
            while (stack.isNotEmpty()) {
                val rem = stack.removeLast()
                runCatching { rem.recycle() }
            }
            Log.d(
                TAG,
                "Window DFS pkg=$winPkg rootCls=$winCls children=$winChildren focused=$winFocused active=$winActive layer=$winLayer visited=$visited hitCap=$hitCap found=${bestNode != null}"
            )
            return bestNode
        }

        private fun dumpLowerWindowNodes(root: AccessibilityNodeInfo) {
            val rootRect = Rect()
            root.getBoundsInScreen(rootRect)
            val lowerThreshold = rootRect.top + (rootRect.height() / 2)
            val stack = ArrayDeque<AccessibilityNodeInfo>()
            stack.addLast(root)
            var visited = 0
            var logged = 0
            while (stack.isNotEmpty() && visited < MAX_DFS_NODES && logged < 15) {
                val node = stack.removeLast()
                visited++
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (node.isVisibleToUser && rect.bottom >= lowerThreshold &&
                    (node.isClickable || node.isFocusable || node.isEditable ||
                        node.className?.toString()?.contains("Edit", ignoreCase = true) == true)
                ) {
                    val actions = node.actionList.map { it.id }
                    Log.d(
                        TAG,
                        "DiagNode cls=${node.className} id=${node.viewIdResourceName} editable=${node.isEditable} click=${node.isClickable} focusable=${node.isFocusable} focused=${node.isFocused} bounds=$rect actions=$actions"
                    )
                    logged++
                }
                val childCount = node.childCount
                if (visited + stack.size < MAX_DFS_NODES) {
                    for (i in 0 until childCount) {
                        val child = node.getChild(i) ?: continue
                        stack.addLast(child)
                    }
                }
                runCatching { node.recycle() }
            }
            while (stack.isNotEmpty()) {
                runCatching { stack.removeLast().recycle() }
            }
        }
    }
}
