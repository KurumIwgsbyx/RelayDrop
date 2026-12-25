package com.gyrex.relaydrop

import android.Manifest
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import android.view.DragEvent
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

class FloatingPanelService : Service() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val downloadExecutor = Executors.newSingleThreadExecutor()
    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val thumbnailCache = object : LruCache<String, Bitmap>(1 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private lateinit var windowManager: WindowManager
    private var activeWindowManager: WindowManager? = null
    private var isAccessibilityOverlay = false
    private var themedContext: Context = this

    // Single reused WindowManager root to avoid ViewRootImpl & BLASTBufferQueue leaks
    private var overlayRoot: FrameLayout? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var expandedView: LinearLayout? = null
    private var minimizedView: LinearLayout? = null

    private var isShowing = false
    private var isMinimized = false
    private var isSyncing = false
    private var isUploadingClipboard = false
    private var isDragHovering = false
    private var dragHoverIsLocal = false
    private var isOverlayPassThrough = false
    private var currentDragMayHaveUri = false
    private var currentDragIsSamsungOneTouch = false
    private val outgoingDragToken = Any()
    private var isOutgoingDragActive = false
    private var outgoingDragItemId: String? = null
    private val manualCacheDownloads = mutableSetOf<String>()
    private var observersRegistered = false
    private var limitEditorExpanded = false

    private var expandedX = Int.MIN_VALUE
    private var expandedY = Int.MIN_VALUE
    private var minimizedX = Int.MIN_VALUE
    private var minimizedY = Int.MIN_VALUE
    private var minimizedSideLeft = false

    private var selectedFilter = Filter.ALL
    private var floatingLimit = RelayConfig.DEFAULT_FLOATING_LIMIT
    private var customAccentHex: String? = null
    private var customAccentColor: Int? = null
    private var customLocalColorHex: String? = null
    private var customLocalColor: Int? = null
    private var floatingSplitMode = RelayConfig.FLOATING_SPLIT_HORIZONTAL
    private val items = mutableListOf<RelayItem>()

    private var headerStatusView: TextView? = null
    private var statusDotView: View? = null
    private var limitChipView: TextView? = null
    private var limitStepperView: LinearLayout? = null
    private var limitValueView: TextView? = null
    private var syncButtonView: View? = null
    private var filterRowView: LinearLayout? = null
    private var listContainerView: LinearLayout? = null
    private var scrollContainerView: MaxHeightScrollView? = null
    private var pillCountView: TextView? = null
    private var pillDotView: View? = null

    private var statusResetRunnable: Runnable? = null
    private var statusOverrideText: String? = null
    private var lastSyncFailed = false
    private var lastRenderedKey: String? = null

    private val accessibilityAvailabilityListener: (Boolean) -> Unit = {
        mainHandler.post {
            remountOverlayForAccessibilityChange()
        }
    }

    private enum class Filter(val label: String) {
        ALL("全部"),
        TEXT("文本"),
        IMAGES("图片"),
        FILES("文件")
    }

    private val itemsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!isShowing) return
            reloadLocalItemsAsync()
        }
    }

    private val statusObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!isShowing) return
            reloadConfigAsync()
        }
    }

    private val dropProxyHost = object : FloatingDropProxyActivity.Host {
        override fun setOverlayPassThrough(passThrough: Boolean) {
            if (isOverlayPassThrough == passThrough) return
            isOverlayPassThrough = passThrough
            val root = overlayRoot ?: return
            val params = overlayParams ?: return
            params.flags = if (passThrough) {
                params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            runCatching { activeOverlayWindowManager().updateViewLayout(root, params) }
        }

        override fun setDropHoverHighlight(active: Boolean, isLocal: Boolean) {
            val target: View = (if (isMinimized) minimizedView else expandedView) ?: return
            isDragHovering = active
            dragHoverIsLocal = isLocal
            updateDragHighlight(target, isMinimized, active, isLocal)
            if (!isMinimized) {
                if (active) {
                    flashHeaderStatus(if (isLocal) "松手存本机" else "松手上传", 5_000L)
                } else if (statusOverrideText == "松手上传" || statusOverrideText == "松手存本机") {
                    statusResetRunnable?.let { mainHandler.removeCallbacks(it) }
                    statusOverrideText = null
                    updateHeaderStatusUi()
                }
            }
        }

        override fun onProxyDroppedPayload(
            payload: ExtractedDropPayload,
            isPill: Boolean,
            isLocal: Boolean
        ) {
            submitExtractedDropPayload(payload, isPill, isLocalStash = isLocal)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        themedContext = this
        FloatingDropProxyActivity.host = dropProxyHost
        RelayPasteAccessibilityService.setOverlayAvailabilityListener(accessibilityAvailabilityListener)
        startForegroundCompat()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()

        if (intent?.action == ACTION_TOGGLE) {
            if (isShowing) {
                hideAndStop()
                return START_NOT_STICKY
            }
            if (!canShowOverlay()) {
                hideAndStop()
                return START_NOT_STICKY
            }
            loadConfigSync()
            registerObserversIfNeeded()
            reloadLocalItemsSync()
            showExpanded()
            syncFromServer(ignoreDismissed = false)
            return START_STICKY
        }

        if (intent == null) {
            if (!canShowOverlay()) {
                hideAndStop()
                return START_NOT_STICKY
            }
            if (!isShowing) {
                loadConfigSync()
                registerObserversIfNeeded()
                reloadLocalItemsSync()
                showExpanded()
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        themedContext = createConfigurationContext(newConfig)
        if (!isShowing) return
        rebuildViewsInsideRoot()
        if (isMinimized) {
            applyMinimizedLayout(preservePosition = true)
        } else {
            applyExpandedLayout(preservePosition = true)
        }
    }

    override fun onDestroy() {
        FloatingDropProxyActivity.finishIfActive()
        if (FloatingDropProxyActivity.host === dropProxyHost) {
            FloatingDropProxyActivity.host = null
        }
        RelayPasteAccessibilityService.setOverlayAvailabilityListener(null)
        outgoingDragItemId?.let { id ->
            runCatching { RelayRepo.scheduleHideDragUri(this, id, 0L) }
            outgoingDragItemId = null
        }
        isOutgoingDragActive = false
        statusResetRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        unregisterObserversIfNeeded()
        removeOverlayRoot()
        thumbnailCache.evictAll()
        syncExecutor.shutdownNow()
        downloadExecutor.shutdownNow()
        thumbExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = RelayNotifications.buildFloatingServiceNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                RelayNotifications.FLOATING_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(RelayNotifications.FLOATING_NOTIFICATION_ID, notification)
        }
    }

    private fun hideAndStop() {
        FloatingDropProxyActivity.finishIfActive()
        if (FloatingDropProxyActivity.host === dropProxyHost) {
            FloatingDropProxyActivity.host = null
        }
        isOverlayPassThrough = false
        currentDragMayHaveUri = false
        currentDragIsSamsungOneTouch = false
        outgoingDragItemId?.let { id ->
            runCatching { RelayRepo.scheduleHideDragUri(this, id, 0L) }
            outgoingDragItemId = null
        }
        isOutgoingDragActive = false
        isShowing = false
        isMinimized = false
        isUploadingClipboard = false
        limitEditorExpanded = false
        statusResetRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        unregisterObserversIfNeeded()
        removeOverlayRoot()
        thumbnailCache.evictAll()
        lastRenderedKey = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun registerObserversIfNeeded() {
        if (observersRegistered) return
        runCatching {
            contentResolver.registerContentObserver(
                RelayContentProvider.ITEMS_URI,
                true,
                itemsObserver
            )
            contentResolver.registerContentObserver(
                RelayContentProvider.STATUS_URI,
                true,
                statusObserver
            )
            observersRegistered = true
        }
    }

    private fun unregisterObserversIfNeeded() {
        if (!observersRegistered) return
        runCatching { contentResolver.unregisterContentObserver(itemsObserver) }
        runCatching { contentResolver.unregisterContentObserver(statusObserver) }
        observersRegistered = false
    }

    private fun isVerticalSplitMode(): Boolean =
        floatingSplitMode == RelayConfig.FLOATING_SPLIT_VERTICAL

    private fun loadConfigSync() {
        floatingLimit = runCatching { RelayConfig.floatingLimit(this) }
            .getOrDefault(RelayConfig.DEFAULT_FLOATING_LIMIT)
        customAccentHex = runCatching { RelayConfig.floatingAccentHex(this) }.getOrNull()
        customAccentColor = RelayConfig.parseHexColor(customAccentHex)
        customLocalColorHex = runCatching { RelayConfig.floatingLocalColorHex(this) }.getOrNull()
        customLocalColor = RelayConfig.parseHexColor(customLocalColorHex)
        floatingSplitMode = runCatching { RelayConfig.floatingSplitMode(this) }
            .getOrDefault(RelayConfig.FLOATING_SPLIT_HORIZONTAL)
    }

    private fun reloadLocalItemsSync() {
        val loaded = runCatching { RelayRepo.listItems(this) }.getOrDefault(emptyList())
        items.clear()
        items.addAll(loaded)
    }

    private fun reloadLocalItemsAsync() {
        if (syncExecutor.isShutdown) return
        runCatching {
            syncExecutor.execute {
                val loaded = runCatching { RelayRepo.listItems(this) }.getOrNull() ?: return@execute
                mainHandler.post {
                    if (!isShowing) return@post
                    items.clear()
                    items.addAll(loaded)
                    refreshCurrentUi()
                }
            }
        }
    }

    private fun reloadConfigAsync() {
        if (syncExecutor.isShutdown) return
        runCatching {
            syncExecutor.execute {
                val latestLimit = runCatching { RelayConfig.floatingLimit(this) }.getOrNull()
                val latestAccent = runCatching { RelayConfig.floatingAccentHex(this) }.getOrNull()
                val latestLocalColor = runCatching { RelayConfig.floatingLocalColorHex(this) }.getOrNull()
                val latestSplitMode = runCatching { RelayConfig.floatingSplitMode(this) }.getOrNull()
                mainHandler.post {
                    if (!isShowing) return@post
                    val accentChanged = latestAccent != customAccentHex
                    val localColorChanged = latestLocalColor != customLocalColorHex
                    val limitChanged = latestLimit != null && latestLimit != floatingLimit
                    val splitChanged = latestSplitMode != null && latestSplitMode != floatingSplitMode
                    if (latestLimit != null) floatingLimit = latestLimit
                    if (latestSplitMode != null) floatingSplitMode = latestSplitMode
                    if (accentChanged || localColorChanged) {
                        customAccentHex = latestAccent
                        customAccentColor = RelayConfig.parseHexColor(latestAccent)
                        customLocalColorHex = latestLocalColor
                        customLocalColor = RelayConfig.parseHexColor(latestLocalColor)
                        rebuildViewsInsideRoot()
                        if (isMinimized) {
                            applyMinimizedLayout(preservePosition = true)
                        } else {
                            applyExpandedLayout(preservePosition = true)
                        }
                    } else if (limitChanged || splitChanged) {
                        if (isDragHovering) {
                            val target: View? = if (isMinimized) minimizedView else expandedView
                            if (target != null) {
                                updateDragHighlight(target, isMinimized, true, dragHoverIsLocal)
                            }
                        }
                        if (limitChanged) {
                            refreshLimitUi()
                            refreshCurrentUi()
                        }
                    }
                }
            }
        }
    }

    private fun syncFromServer(ignoreDismissed: Boolean) {
        if (isSyncing || syncExecutor.isShutdown) return
        isSyncing = true
        lastSyncFailed = false
        statusOverrideText = if (ignoreDismissed) "强行同步…" else "同步中…"
        updateHeaderStatusUi()

        val fetchLimit = maxOf(RelayConfig.DEFAULT_SYNC_LIMIT, floatingLimit)
        runCatching {
            syncExecutor.execute {
                try {
                    val response = RelayConfig.api(this).listItemsResponse(fetchLimit)
                    val result = RelayRepo.syncFromServer(
                        this,
                        response,
                        limit = fetchLimit,
                        ignoreDismissed = ignoreDismissed
                    )
                    result.removedIds.forEach { RelayNotifications.cancelItem(this, it) }
                    val latest = RelayRepo.listItems(this)
                    mainHandler.post {
                        isSyncing = false
                        lastSyncFailed = false
                        if (!isShowing) return@post
                        items.clear()
                        items.addAll(latest)
                        refreshCurrentUi()
                        flashHeaderStatus("已同步", 1_000L)
                    }
                } catch (_: Exception) {
                    mainHandler.post {
                        isSyncing = false
                        lastSyncFailed = true
                        if (!isShowing) return@post
                        updateHeaderStatusUi()
                        flashHeaderStatus("连接失败", 1_800L)
                    }
                }
            }
        }.onFailure {
            isSyncing = false
            updateHeaderStatusUi()
        }
    }

    // X is a total cap across all types: take recent X first, then filter by category
    private fun computeVisibleItems(): List<RelayItem> {
        val recent = items.take(floatingLimit)
        return recent.filter { item ->
            when (selectedFilter) {
                Filter.ALL -> true
                Filter.TEXT -> item.type == "text"
                Filter.IMAGES -> item.isImage
                Filter.FILES -> item.type == "file" && !item.isImage
            }
        }
    }

    private fun displayedItemCount(): Int = min(items.size, floatingLimit)

    private fun refreshCurrentUi() {
        if (!isShowing) return
        if (isMinimized) {
            pillCountView?.text = displayedItemCount().toString()
            updateStatusDot(pillDotView)
        } else {
            renderItemsIfNeeded()
            updateHeaderStatusUi()
            refreshLimitUi()
        }
    }

    private fun openMainApp() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            })
        }
    }

    private fun showExpanded() {
        FloatingDropProxyActivity.host = dropProxyHost
        isShowing = true
        isMinimized = false
        ensureOverlayRootMounted()
        applyExpandedLayout(preservePosition = expandedX != Int.MIN_VALUE && expandedY != Int.MIN_VALUE)
    }

    private fun switchToMinimized() {
        val currentParams = overlayParams ?: return
        if (!isMinimized) {
            expandedX = currentParams.x
            expandedY = currentParams.y
        }
        isShowing = true
        isMinimized = true
        limitEditorExpanded = false
        limitStepperView?.visibility = View.GONE
        thumbnailCache.evictAll()
        listContainerView?.removeAllViews()
        lastRenderedKey = null

        val (sw, _) = screenSize()
        val center = expandedX + expandedPanelWidth() / 2
        minimizedSideLeft = center < sw / 2
        minimizedY = expandedY
        minimizedX = Int.MIN_VALUE

        ensureOverlayRootMounted()
        applyMinimizedLayout(preservePosition = false)
    }

    private fun switchToExpanded() {
        val currentParams = overlayParams ?: return
        if (isMinimized) {
            minimizedX = currentParams.x
            minimizedY = currentParams.y
        }
        isShowing = true
        isMinimized = false

        val (sw, _) = screenSize()
        val margin = dp(6)
        val panelW = expandedPanelWidth()
        val pillW = minimizedView?.width?.takeIf { it > 0 } ?: dp(48)
        expandedX = if (minimizedX + pillW / 2 < sw / 2) {
            margin
        } else {
            (sw - panelW - margin).coerceAtLeast(margin)
        }
        expandedY = minimizedY

        ensureOverlayRootMounted()
        applyExpandedLayout(preservePosition = true)
    }

    private fun canShowOverlay(): Boolean =
        FloatingShortcutHelper.canDrawOverlays(this) || RelayPasteAccessibilityService.isEnabled()

    private fun activeOverlayWindowManager(): WindowManager = activeWindowManager ?: windowManager

    private fun resolveOverlayWindowTarget(): Pair<WindowManager, Boolean> {
        val a11yWm = RelayPasteAccessibilityService.overlayWindowManager()
        return if (a11yWm != null) {
            a11yWm to true
        } else {
            windowManager to false
        }
    }

    private fun remountOverlayForAccessibilityChange() {
        if (!isShowing) return
        val (_, preferA11y) = resolveOverlayWindowTarget()
        if (preferA11y == isAccessibilityOverlay) return
        if (!preferA11y && !FloatingShortcutHelper.canDrawOverlays(this)) {
            hideAndStop()
            return
        }
        overlayParams?.let { params ->
            if (isMinimized) {
                minimizedX = params.x
                minimizedY = params.y
            } else {
                expandedX = params.x
                expandedY = params.y
            }
        }
        isOverlayPassThrough = false
        removeOverlayRoot()
        ensureOverlayRootMounted()
        if (!isShowing) return
        if (isMinimized) {
            applyMinimizedLayout(preservePosition = true)
        } else {
            applyExpandedLayout(preservePosition = true)
        }
    }

    private fun ensureOverlayRootMounted() {
        if (overlayRoot != null && overlayParams != null) {
            if (expandedView == null || minimizedView == null) {
                rebuildViewsInsideRoot()
            }
            return
        }
        val (targetWm, useAccessibility) = resolveOverlayWindowTarget()
        val root = FrameLayout(themedContext).apply {
            clipChildren = false
            clipToPadding = false
        }
        val params = createOverlayParams(useAccessibility)
        activeWindowManager = targetWm
        isAccessibilityOverlay = useAccessibility
        overlayRoot = root
        overlayParams = params
        rebuildViewsInsideRoot()
        Log.d(
            FloatingDropProxyActivity.TAG,
            "Mounting floating overlay useAccessibility=$useAccessibility type=${params.type}"
        )
        runCatching { targetWm.addView(root, params) }
            .onSuccess {
                // Re-assert foreground status immediately after overlay mount to prevent
                // Samsung Freecess from freezing the process during the race window.
                startForegroundCompat()
            }
            .onFailure { err ->
                Log.w(FloatingDropProxyActivity.TAG, "Failed mounting overlay: ${err.message}")
                if (useAccessibility && FloatingShortcutHelper.canDrawOverlays(this)) {
                    val fallbackParams = createOverlayParams(false)
                    activeWindowManager = windowManager
                    isAccessibilityOverlay = false
                    overlayParams = fallbackParams
                    runCatching { windowManager.addView(root, fallbackParams) }
                        .onFailure { hideAndStop() }
                } else {
                    hideAndStop()
                }
            }
    }

    private fun rebuildViewsInsideRoot() {
        val root = overlayRoot ?: return
        root.removeAllViews()
        lastRenderedKey = null

        val panelWidth = expandedPanelWidth()
        val maxScrollHeight = expandedMaxHeight()
        val exp = buildExpandedView(panelWidth, maxScrollHeight).apply {
            visibility = if (isMinimized) View.GONE else View.VISIBLE
        }
        val min = buildMinimizedView().apply {
            visibility = if (isMinimized) View.VISIBLE else View.GONE
        }
        expandedView = exp
        minimizedView = min

        root.addView(exp, FrameLayout.LayoutParams(panelWidth, FrameLayout.LayoutParams.WRAP_CONTENT))
        root.addView(
            min,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
    }

    private fun applyExpandedLayout(preservePosition: Boolean) {
        val root = overlayRoot ?: return
        val params = overlayParams ?: return
        val exp = expandedView ?: return
        val min = minimizedView ?: return

        min.visibility = View.GONE
        exp.visibility = View.VISIBLE

        val panelWidth = expandedPanelWidth()
        val expLp = (exp.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(panelWidth, FrameLayout.LayoutParams.WRAP_CONTENT)
        expLp.width = panelWidth
        expLp.height = FrameLayout.LayoutParams.WRAP_CONTENT
        exp.layoutParams = expLp

        scrollContainerView?.setMaxHeightPx(expandedMaxHeight())
        renderItemsIfNeeded(force = true)
        refreshLimitUi()
        updateHeaderStatusUi()

        val (sw, sh) = screenSize()
        exp.measure(
            View.MeasureSpec.makeMeasureSpec(panelWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(sh, View.MeasureSpec.AT_MOST)
        )
        val measuredH = exp.measuredHeight.takeIf { it > 0 } ?: dp(140)

        val margin = dp(6)
        val topMin = statusBarHeight() + dp(6)
        if (!preservePosition || expandedX == Int.MIN_VALUE || expandedY == Int.MIN_VALUE) {
            expandedX = (sw - panelWidth - margin).coerceAtLeast(margin)
            expandedY = topMin + dp(10)
        }
        val maxX = (sw - panelWidth - margin).coerceAtLeast(margin)
        val maxY = (sh - measuredH - margin).coerceAtLeast(topMin)
        expandedX = expandedX.coerceIn(margin, maxX)
        expandedY = expandedY.coerceIn(topMin, maxY)

        params.width = panelWidth
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.x = expandedX
        params.y = expandedY

        root.requestLayout()
        runCatching { activeOverlayWindowManager().updateViewLayout(root, params) }
    }

    private fun applyMinimizedLayout(preservePosition: Boolean) {
        val root = overlayRoot ?: return
        val params = overlayParams ?: return
        val exp = expandedView ?: return
        val min = minimizedView ?: return

        pillCountView?.text = displayedItemCount().toString()
        updateStatusDot(pillDotView)

        val unspec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        min.measure(unspec, unspec)
        val actualW = min.measuredWidth.coerceAtLeast(dp(40))
        val actualH = min.measuredHeight.coerceAtLeast(dp(26))

        val margin = dp(6)
        val topMin = statusBarHeight() + dp(6)
        val (sw, sh) = screenSize()
        val maxX = (sw - actualW - margin).coerceAtLeast(margin)
        val maxY = (sh - actualH - margin).coerceAtLeast(topMin)

        val onLeft = if (preservePosition && minimizedX != Int.MIN_VALUE) {
            minimizedX + actualW / 2 < sw / 2
        } else {
            minimizedSideLeft
        }
        minimizedSideLeft = onLeft
        minimizedX = if (onLeft) margin else maxX
        val baseY = if (minimizedY != Int.MIN_VALUE) minimizedY else topMin + dp(10)
        minimizedY = baseY.coerceIn(topMin, maxY)

        exp.visibility = View.GONE
        min.visibility = View.VISIBLE

        params.width = WindowManager.LayoutParams.WRAP_CONTENT
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.x = minimizedX
        params.y = minimizedY

        root.requestLayout()
        runCatching { activeOverlayWindowManager().updateViewLayout(root, params) }
    }

    private fun createOverlayParams(useAccessibilityOverlay: Boolean): WindowManager.LayoutParams {
        val type = when {
            useAccessibilityOverlay -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ->
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
    }

    private fun removeOverlayRoot() {
        val existing = overlayRoot ?: return
        val targetWm = activeOverlayWindowManager()
        overlayRoot = null
        overlayParams = null
        activeWindowManager = null
        isAccessibilityOverlay = false
        expandedView = null
        minimizedView = null
        headerStatusView = null
        statusDotView = null
        limitChipView = null
        limitStepperView = null
        limitValueView = null
        syncButtonView = null
        filterRowView = null
        listContainerView = null
        scrollContainerView = null
        pillCountView = null
        pillDotView = null
        runCatching { targetWm.removeViewImmediate(existing) }
    }

    private fun buildExpandedView(panelWidth: Int, scrollMaxHeight: Int): LinearLayout {
        val dark = isDarkTheme()
        val cornerPx = dp(12).toFloat()
        val innerWidth = panelWidth - dp(12)

        val root = LinearLayout(themedContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(6))
            background = AcrylicDrawable(
                topColor = tColor(R.color.floating_bg_top),
                bottomColor = tColor(R.color.floating_bg_bottom),
                borderColor = panelBorderColor(),
                cornerRadiusPx = cornerPx,
                strokeWidthPx = dp(1).toFloat(),
                isDark = dark
            )
            outlineProvider = roundedOutline(cornerPx)
            clipToOutline = true
        }

        // Compact draggable header (NO close button — dismiss only via home shortcut toggle)
        val header = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(1), 0, 0, dp(4))
        }

        val logoArea = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            contentDescription = "打开 RelayDrop"
        }

        val appIcon = ImageView(themedContext).apply {
            setImageResource(R.drawable.ic_relaydrop)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(tColor(R.color.floating_text_primary), PorterDuff.Mode.SRC_IN)
        }
        logoArea.addView(appIcon, LinearLayout.LayoutParams(dp(12), dp(12)))

        val dot = View(themedContext).apply {
            background = circleDrawable(tColor(R.color.floating_success))
        }
        statusDotView = dot
        logoArea.addView(dot, LinearLayout.LayoutParams(dp(4), dp(4)).apply {
            marginStart = dp(4)
        })

        val titleText = TextView(themedContext).apply {
            text = "RelayDrop"
            textSize = 10.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(tColor(R.color.floating_text_primary))
            setSingleLine(true)
        }
        logoArea.addView(titleText, LinearLayout.LayoutParams(-2, -2).apply {
            marginStart = dp(4)
        })

        attachDragListener(logoArea, isPill = false, onTap = { openMainApp() })
        header.addView(logoArea, LinearLayout.LayoutParams(-2, dp(22)))

        val statusText = TextView(themedContext).apply {
            text = ""
            textSize = 8.5f
            setTextColor(tColor(R.color.floating_text_secondary))
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        headerStatusView = statusText
        header.addView(statusText, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(3)
            marginEnd = dp(2)
        })

        val limitChip = TextView(themedContext).apply {
            text = "近${floatingLimit}条"
            textSize = 8.5f
            gravity = Gravity.CENTER
            setTextColor(accentTextColor())
            setPadding(dp(4), 0, dp(4), 0)
            background = roundedDrawable(
                fillColor = tColor(R.color.floating_chip_bg),
                strokeColor = accentBorderColor(),
                radiusPx = dp(7).toFloat()
            )
            setOnClickListener {
                limitEditorExpanded = !limitEditorExpanded
                limitStepperView?.visibility = if (limitEditorExpanded) View.VISIBLE else View.GONE
            }
        }
        limitChipView = limitChip
        header.addView(limitChip, LinearLayout.LayoutParams(-2, dp(20)))

        val syncBtn = compactHeaderButton("⟳", "同步（长按强行同步）") {
            syncFromServer(ignoreDismissed = false)
        }.apply {
            setOnLongClickListener {
                syncFromServer(ignoreDismissed = true)
                true
            }
        }
        syncButtonView = syncBtn
        header.addView(syncBtn, LinearLayout.LayoutParams(dp(22), dp(22)).apply {
            marginStart = dp(3)
        })

        val minBtn = compactHeaderButton("—", "最小化") {
            switchToMinimized()
        }
        header.addView(minBtn, LinearLayout.LayoutParams(dp(22), dp(22)).apply {
            marginStart = dp(3)
        })

        attachDragListener(header, isPill = false)
        root.addView(header, LinearLayout.LayoutParams(innerWidth, -2))

        // Collapsible inline stepper for user-specified total X recent items
        val stepper = buildLimitStepperRow()
        stepper.visibility = if (limitEditorExpanded) View.VISIBLE else View.GONE
        limitStepperView = stepper
        root.addView(stepper, LinearLayout.LayoutParams(innerWidth, -2))

        // Compact filter chips + right-aligned clipboard paste-upload button
        val filterRow = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        filterRowView = filterRow
        rebuildFilterChips()
        root.addView(filterRow, LinearLayout.LayoutParams(innerWidth, -2))

        // Bounded scrollable compact item list
        val listContainer = LinearLayout(themedContext).apply {
            orientation = LinearLayout.VERTICAL
        }
        listContainerView = listContainer

        val scroll = MaxHeightScrollView(themedContext, scrollMaxHeight).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(listContainer, FrameLayout.LayoutParams(-1, -2))
        }
        scrollContainerView = scroll
        root.addView(scroll, LinearLayout.LayoutParams(innerWidth, -2))
        root.setOnDragListener { view, event -> handleExternalDragEvent(view, event, isPill = false) }

        return root
    }

    private fun buildLimitStepperRow(): LinearLayout {
        val row = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(1), dp(2), dp(4))
        }
        row.addView(TextView(themedContext).apply {
            text = "总数"
            textSize = 8.5f
            setTextColor(tColor(R.color.floating_text_secondary))
        }, LinearLayout.LayoutParams(0, -2, 1f))

        row.addView(stepperButton("−") {
            updateFloatingLimit(floatingLimit - 1)
        }, LinearLayout.LayoutParams(dp(20), dp(20)))

        val valueLabel = TextView(themedContext).apply {
            text = floatingLimit.toString()
            textSize = 9.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(tColor(R.color.floating_text_primary))
        }
        limitValueView = valueLabel
        row.addView(valueLabel, LinearLayout.LayoutParams(dp(22), dp(20)))

        row.addView(stepperButton("+") {
            updateFloatingLimit(floatingLimit + 1)
        }, LinearLayout.LayoutParams(dp(20), dp(20)))

        listOf(3, 5, 10).forEach { preset ->
            row.addView(stepperButton(preset.toString()) {
                updateFloatingLimit(preset)
                limitEditorExpanded = false
                limitStepperView?.visibility = View.GONE
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                marginStart = dp(2)
            })
        }
        return row
    }

    private fun stepperButton(label: String, onClick: () -> Unit): TextView =
        TextView(themedContext).apply {
            text = label
            textSize = 9f
            gravity = Gravity.CENTER
            setTextColor(tColor(R.color.floating_text_primary))
            background = roundedDrawable(
                fillColor = tColor(R.color.floating_btn_bg),
                strokeColor = tColor(R.color.floating_btn_border),
                radiusPx = dp(5).toFloat()
            )
            setOnClickListener { onClick() }
        }

    private fun updateFloatingLimit(next: Int) {
        val clamped = next.coerceIn(RelayConfig.MIN_FLOATING_LIMIT, RelayConfig.MAX_FLOATING_LIMIT)
        if (clamped == floatingLimit) return
        floatingLimit = clamped
        refreshLimitUi()
        renderItemsIfNeeded(force = true)
        updateHeaderStatusUi()
        if (!syncExecutor.isShutdown) {
            runCatching {
                syncExecutor.execute {
                    runCatching { RelayConfig.setFloatingLimit(this, clamped) }
                }
            }
        }
        if (clamped > items.size) {
            syncFromServer(ignoreDismissed = false)
        }
    }

    private fun refreshLimitUi() {
        limitChipView?.text = "近${floatingLimit}条"
        limitValueView?.text = floatingLimit.toString()
    }

    private fun buildMinimizedView(): LinearLayout {
        val dark = isDarkTheme()
        val cornerPx = dp(13).toFloat()

        val pill = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(26)
            setPadding(dp(6), dp(4), dp(7), dp(4))
            background = AcrylicDrawable(
                topColor = tColor(R.color.floating_pill_bg_top),
                bottomColor = tColor(R.color.floating_pill_bg_bottom),
                borderColor = panelBorderColor(),
                cornerRadiusPx = cornerPx,
                strokeWidthPx = dp(1).toFloat(),
                isDark = dark
            )
            outlineProvider = roundedOutline(cornerPx)
            clipToOutline = true
        }

        val icon = ImageView(themedContext).apply {
            setImageResource(R.drawable.ic_relaydrop)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setColorFilter(tColor(R.color.floating_text_primary), PorterDuff.Mode.SRC_IN)
        }
        pill.addView(icon, LinearLayout.LayoutParams(dp(12), dp(12)))

        val countLabel = TextView(themedContext).apply {
            text = displayedItemCount().toString()
            textSize = 9.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(tColor(R.color.floating_text_primary))
            setSingleLine(true)
        }
        pillCountView = countLabel
        pill.addView(countLabel, LinearLayout.LayoutParams(-2, -2).apply {
            marginStart = dp(4)
        })

        val dot = View(themedContext)
        updateStatusDot(dot)
        pillDotView = dot
        pill.addView(dot, LinearLayout.LayoutParams(dp(4), dp(4)).apply {
            marginStart = dp(4)
        })

        attachDragListener(
            pill,
            isPill = true,
            onTap = { switchToExpanded() },
            onLongPress = { openMainApp() }
        )
        pill.setOnDragListener { view, event -> handleExternalDragEvent(view, event, isPill = true) }
        return pill
    }

    private fun rebuildFilterChips() {
        val row = filterRowView ?: return
        row.removeAllViews()
        Filter.entries.forEachIndexed { index, filter ->
            val active = selectedFilter == filter
            val chip = TextView(themedContext).apply {
                text = filter.label
                textSize = 8.5f
                gravity = Gravity.CENTER
                if (active) setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    if (active) accentTextColor() else tColor(R.color.floating_text_secondary)
                )
                setPadding(dp(4), 0, dp(4), 0)
                background = roundedDrawable(
                    fillColor = if (active) chipActiveBgColor() else tColor(R.color.floating_chip_bg),
                    strokeColor = if (active) chipActiveBorderColor() else tColor(R.color.floating_chip_border),
                    radiusPx = dp(8).toFloat()
                )
                setOnClickListener {
                    if (selectedFilter == filter) return@setOnClickListener
                    selectedFilter = filter
                    rebuildFilterChips()
                    renderItemsIfNeeded(force = true)
                }
            }
            val lp = LinearLayout.LayoutParams(-2, dp(20)).apply {
                if (index < Filter.entries.size - 1) marginEnd = dp(3)
            }
            row.addView(chip, lp)
        }

        // Push the paste-upload action button to the right edge of the filter row
        row.addView(View(themedContext), LinearLayout.LayoutParams(0, 1, 1f))

        val pasteUploadBtn = TextView(themedContext).apply {
            text = "贴传"
            contentDescription = "粘贴上传（上传剪贴板首个文本或图像）"
            textSize = 8.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(accentTextColor())
            setPadding(dp(5), 0, dp(5), 0)
            background = roundedDrawable(
                fillColor = accentSoftBgColor(),
                strokeColor = accentBorderColor(),
                radiusPx = dp(8).toFloat()
            )
            setOnClickListener { uploadClipboardFirstItem(this) }
        }
        row.addView(pasteUploadBtn, LinearLayout.LayoutParams(-2, dp(20)))
    }

    private fun uploadClipboardFirstItem(btn: TextView) {
        if (isUploadingClipboard || downloadExecutor.isShutdown) return
        val root = overlayRoot ?: return
        val params = overlayParams ?: return

        isUploadingClipboard = true
        btn.isEnabled = false
        btn.text = "…"
        flashHeaderStatus("读取剪贴板…", 2_500L)

        // Temporarily focus the overlay window so Android 10+ grants primaryClip access in-place
        val originalFlags = params.flags
        var handled = false
        var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
        val timeoutRunnable = Runnable {
            if (!handled) {
                handled = true
                focusListener?.let { l ->
                    runCatching { root.viewTreeObserver.removeOnWindowFocusChangeListener(l) }
                }
                restoreOverlayFlags(root, params, originalFlags)
                readAndUploadClipboard(btn)
            }
        }

        focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
            if (hasFocus && !handled) {
                handled = true
                mainHandler.removeCallbacks(timeoutRunnable)
                focusListener?.let { l ->
                    runCatching { root.viewTreeObserver.removeOnWindowFocusChangeListener(l) }
                }
                readAndUploadClipboard(btn)
                restoreOverlayFlags(root, params, originalFlags)
            }
        }

        root.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
        params.flags = originalFlags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        val updated = runCatching {
            activeOverlayWindowManager().updateViewLayout(root, params)
            root.isFocusableInTouchMode = true
            root.requestFocus()
        }.isSuccess

        if (!updated) {
            handled = true
            focusListener.let { l ->
                runCatching { root.viewTreeObserver.removeOnWindowFocusChangeListener(l) }
            }
            restoreOverlayFlags(root, params, originalFlags)
            readAndUploadClipboard(btn)
            return
        }

        mainHandler.postDelayed(timeoutRunnable, 220L)
    }

    private fun restoreOverlayFlags(
        root: FrameLayout,
        params: WindowManager.LayoutParams,
        originalFlags: Int
    ) {
        params.flags = originalFlags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        runCatching { activeOverlayWindowManager().updateViewLayout(root, params) }
    }

    private fun readAndUploadClipboard(btn: TextView) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = runCatching { clipboard?.primaryClip }.getOrNull()
        val first = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)

        val uri = first?.uri?.takeIf { it.scheme == "content" || it.scheme == "file" }
        val rawText = first?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: first?.coerceToText(this)?.toString()?.trim()?.takeIf { it.isNotEmpty() }

        val mime = uri?.let { runCatching { contentResolver.getType(it) }.getOrNull() }
        val isImageUri = uri != null && (
            mime?.startsWith("image/", ignoreCase = true) == true ||
                rawText == null ||
                uri.toString().substringAfterLast('.', "").lowercase(Locale.ROOT) in
                setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic")
            )

        if (uri != null && isImageUri) {
            val displayName = DropPayloadExtractor.queryDisplayName(this, uri)
                ?: "clip-${System.currentTimeMillis()}.${DropPayloadExtractor.extensionForMime(mime ?: "image/png")}"
            val uploadMime = mime ?: "image/png"
            flashHeaderStatus("上传图片…", 3_000L)
            runCatching {
                downloadExecutor.execute {
                    try {
                        RelayConfig.api(this).upload(contentResolver, uri, displayName, uploadMime)
                        mainHandler.post {
                            isUploadingClipboard = false
                            if (!isShowing) return@post
                            btn.isEnabled = true
                            btn.text = "✓"
                            btn.setTextColor(tColor(R.color.floating_success))
                            flashHeaderStatus("已上传图片", 1_400L)
                            toast("已上传图片")
                            syncFromServer(ignoreDismissed = false)
                            mainHandler.postDelayed({
                                if (!isShowing) return@postDelayed
                                btn.text = "贴传"
                                btn.setTextColor(accentTextColor())
                            }, 1_100L)
                        }
                    } catch (error: Exception) {
                        onPasteUploadFailed(btn, error.message ?: "上传失败")
                    }
                }
            }.onFailure {
                onPasteUploadFailed(btn, "上传失败")
            }
            return
        }

        if (!rawText.isNullOrEmpty()) {
            flashHeaderStatus("上传文本…", 3_000L)
            runCatching {
                downloadExecutor.execute {
                    try {
                        RelayConfig.api(this).sendText(rawText)
                        mainHandler.post {
                            isUploadingClipboard = false
                            if (!isShowing) return@post
                            btn.isEnabled = true
                            btn.text = "✓"
                            btn.setTextColor(tColor(R.color.floating_success))
                            flashHeaderStatus("已上传", 1_400L)
                            toast("已上传文本")
                            syncFromServer(ignoreDismissed = false)
                            mainHandler.postDelayed({
                                if (!isShowing) return@postDelayed
                                btn.text = "贴传"
                                btn.setTextColor(accentTextColor())
                            }, 1_100L)
                        }
                    } catch (error: Exception) {
                        onPasteUploadFailed(btn, error.message ?: "上传失败")
                    }
                }
            }.onFailure {
                onPasteUploadFailed(btn, "上传失败")
            }
            return
        }

        isUploadingClipboard = false
        if (isShowing) {
            btn.isEnabled = true
            btn.text = "贴传"
            flashHeaderStatus("剪贴板为空", 1_500L)
            toast("剪贴板为空")
        }
    }

    private fun onPasteUploadFailed(btn: TextView, message: String) {
        mainHandler.post {
            isUploadingClipboard = false
            if (!isShowing) return@post
            btn.isEnabled = true
            btn.text = "贴传"
            btn.setTextColor(accentTextColor())
            flashHeaderStatus(message, 1_800L)
            toast(message)
        }
    }

    private fun handleExternalDragEvent(target: View, event: DragEvent, isPill: Boolean): Boolean {
        val isOutgoing = event.localState === outgoingDragToken || isOutgoingDragActive
        if (isOutgoing) {
            return when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    if (event.localState === outgoingDragToken) {
                        isOutgoingDragActive = true
                        true
                    } else {
                        isOutgoingDragActive = false
                        false
                    }
                }
                DragEvent.ACTION_DRAG_ENTERED,
                DragEvent.ACTION_DRAG_LOCATION,
                DragEvent.ACTION_DRAG_EXITED -> true
                DragEvent.ACTION_DROP -> false
                DragEvent.ACTION_DRAG_ENDED -> {
                    isOutgoingDragActive = false
                    val draggedId = outgoingDragItemId
                    outgoingDragItemId = null
                    if (draggedId != null) {
                        val delayMs = if (event.result) 30_000L else 2_000L
                        runCatching { RelayRepo.scheduleHideDragUri(this, draggedId, delayMs) }
                    }
                    expandedView?.alpha = 1f
                    if (statusOverrideText == "拖动中…") {
                        statusResetRunnable?.let { mainHandler.removeCallbacks(it) }
                        statusOverrideText = null
                        updateHeaderStatusUi()
                    }
                    Log.d(
                        FloatingDropProxyActivity.TAG,
                        "Outgoing drag ended result=${event.result}"
                    )
                    true
                }
                else -> true
            }
        }

        return when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> {
                isOutgoingDragActive = false
                val description = event.clipDescription
                val mimeTypes = if (description != null) {
                    (0 until description.mimeTypeCount).map { description.getMimeType(it) }
                } else {
                    emptyList()
                }
                val label = description?.label?.toString()
                val extras = description?.extras
                currentDragIsSamsungOneTouch = label == "OneTouchLongPress" ||
                    extras?.containsKey("com.samsung.android.content.clipdescription.extra.IGNORE_RIGHT_EDGE") == true ||
                    extras?.containsKey("com.samsung.android.content.clipdescription.extra.IGNORE_LEFT_EDGE") == true
                currentDragMayHaveUri = mimeTypes.isEmpty() || mimeTypes.any { mime ->
                    !mime.equals("text/plain", ignoreCase = true) &&
                        !mime.equals("text/html", ignoreCase = true)
                }
                Log.d(
                    FloatingDropProxyActivity.TAG,
                    "Overlay DRAG_STARTED mayHaveUri=$currentDragMayHaveUri oneTouch=$currentDragIsSamsungOneTouch a11yOverlay=$isAccessibilityOverlay mimes=${mimeTypes.joinToString()}"
                )
                description == null || description.mimeTypeCount > 0
            }
            DragEvent.ACTION_DRAG_ENTERED -> {
                val isLocal = isLocalDropZone(target, event)
                isDragHovering = true
                dragHoverIsLocal = isLocal
                updateDragHighlight(target, isPill, active = true, isLocal = isLocal)
                if (!isPill) {
                    flashHeaderStatus(if (isLocal) "松手存本机" else "松手上传", 5_000L)
                }
                // Under Accessibility overlay, Samsung OneTouch sits at Layer 23 (type 2440), above Activity Layer 2.
                // Making the overlay pass-through for OneTouch would let Layer 2440 steal the drop, while
                // OtchExternalEventProvider already grants shared URI reads directly without FloatingDropProxyActivity.
                val shouldLaunchProxy = currentDragMayHaveUri &&
                    !(isAccessibilityOverlay && currentDragIsSamsungOneTouch) &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                    !FloatingDropProxyActivity.isActive()
                if (shouldLaunchProxy) {
                    val loc = IntArray(2)
                    target.getLocationOnScreen(loc)
                    Log.d(
                        FloatingDropProxyActivity.TAG,
                        "Launching FloatingDropProxyActivity for rect=(${loc[0]},${loc[1]},${loc[0] + target.width},${loc[1] + target.height}) isPill=$isPill splitVertical=${isVerticalSplitMode()}"
                    )
                    runCatching {
                        startActivity(Intent(this, FloatingDropProxyActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                                Intent.FLAG_ACTIVITY_NO_ANIMATION
                            putExtra(FloatingDropProxyActivity.EXTRA_LEFT, loc[0])
                            putExtra(FloatingDropProxyActivity.EXTRA_TOP, loc[1])
                            putExtra(FloatingDropProxyActivity.EXTRA_RIGHT, loc[0] + target.width)
                            putExtra(FloatingDropProxyActivity.EXTRA_BOTTOM, loc[1] + target.height)
                            putExtra(FloatingDropProxyActivity.EXTRA_IS_PILL, isPill)
                            putExtra(FloatingDropProxyActivity.EXTRA_SPLIT_VERTICAL, isVerticalSplitMode())
                        })
                    }.onFailure { err ->
                        Log.w(
                            FloatingDropProxyActivity.TAG,
                            "Failed launching FloatingDropProxyActivity: ${err.message}"
                        )
                    }
                }
                true
            }
            DragEvent.ACTION_DRAG_LOCATION -> {
                val isLocal = isLocalDropZone(target, event)
                if (!isDragHovering || dragHoverIsLocal != isLocal) {
                    isDragHovering = true
                    dragHoverIsLocal = isLocal
                    updateDragHighlight(target, isPill, active = true, isLocal = isLocal)
                    if (!isPill) {
                        flashHeaderStatus(if (isLocal) "松手存本机" else "松手上传", 5_000L)
                    }
                }
                true
            }
            DragEvent.ACTION_DRAG_EXITED -> {
                if (isOverlayPassThrough) {
                    true
                } else {
                    if (isDragHovering) {
                        isDragHovering = false
                        updateDragHighlight(target, isPill, active = false)
                        if (!isPill && (statusOverrideText == "松手上传" || statusOverrideText == "松手存本机")) {
                            statusResetRunnable?.let { mainHandler.removeCallbacks(it) }
                            statusOverrideText = null
                            updateHeaderStatusUi()
                        }
                    }
                    true
                }
            }
            DragEvent.ACTION_DRAG_ENDED -> {
                FloatingDropProxyActivity.finishIfActive()
                dropProxyHost.setOverlayPassThrough(false)
                currentDragIsSamsungOneTouch = false
                if (isDragHovering) {
                    isDragHovering = false
                    updateDragHighlight(target, isPill, active = false)
                    if (!isPill && (statusOverrideText == "松手上传" || statusOverrideText == "松手存本机")) {
                        statusResetRunnable?.let { mainHandler.removeCallbacks(it) }
                        statusOverrideText = null
                        updateHeaderStatusUi()
                    }
                }
                true
            }
            DragEvent.ACTION_DROP -> {
                val isLocal = isLocalDropZone(target, event)
                FloatingDropProxyActivity.finishIfActive()
                dropProxyHost.setOverlayPassThrough(false)
                currentDragIsSamsungOneTouch = false
                isDragHovering = false
                updateDragHighlight(target, isPill, active = false)
                val clip = event.clipData ?: return false
                submitExtractedDropPayload(
                    DropPayloadExtractor.extractAndOpen(this, clip),
                    isPill,
                    isLocalStash = isLocal
                )
            }
            else -> true
        }
    }

    private fun isLocalDropZone(target: View, event: DragEvent): Boolean {
        return if (isVerticalSplitMode()) {
            target.height > 0 && event.y >= target.height / 2f
        } else {
            target.width > 0 && event.x < target.width / 2f
        }
    }

    private fun updateDragHighlight(
        target: View,
        isPill: Boolean,
        active: Boolean,
        isLocal: Boolean = false
    ) {
        val dark = isDarkTheme()
        val cornerPx = dp(if (isPill) 13 else 12).toFloat()
        val baseTop = tColor(if (isPill) R.color.floating_pill_bg_top else R.color.floating_bg_top)
        val baseBottom = tColor(if (isPill) R.color.floating_pill_bg_bottom else R.color.floating_bg_bottom)
        val accent = if (active && isLocal) localColor() else accentTextColor()
        val topColor = if (active) tintColor(baseTop, accent, if (isPill) 0x28 else 0x1A) else baseTop
        val bottomColor = if (active) tintColor(baseBottom, accent, if (isPill) 0x28 else 0x1A) else baseBottom
        val strokePx = if (active) {
            1.5f * themedContext.resources.displayMetrics.density
        } else {
            dp(1).toFloat()
        }
        target.background = AcrylicDrawable(
            topColor = topColor,
            bottomColor = bottomColor,
            borderColor = if (active) withAlpha(accent, 0xD9) else panelBorderColor(),
            cornerRadiusPx = cornerPx,
            strokeWidthPx = strokePx,
            isDark = dark,
            splitHighlightActive = active,
            splitVertical = isVerticalSplitMode(),
            splitIsLocal = isLocal,
            splitActiveColor = accent
        )
        if (isPill) {
            target.scaleX = 1f
            target.scaleY = 1f
        }
        target.invalidate()
    }

    private fun tintColor(base: Int, tint: Int, tintAlpha: Int): Int {
        val a = (base ushr 24) and 0xFF
        val br = (base ushr 16) and 0xFF
        val bg = (base ushr 8) and 0xFF
        val bb = base and 0xFF
        val tr = (tint ushr 16) and 0xFF
        val tg = (tint ushr 8) and 0xFF
        val tb = tint and 0xFF
        val inv = 255 - tintAlpha
        val r = (br * inv + tr * tintAlpha) / 255
        val g = (bg * inv + tg * tintAlpha) / 255
        val b = (bb * inv + tb * tintAlpha) / 255
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun submitExtractedDropPayload(
        payload: ExtractedDropPayload,
        isPill: Boolean,
        isLocalStash: Boolean = false
    ): Boolean {
        val sharedText = payload.sharedText
        val openedSources = payload.openedSources
        val permissionDeniedCount = payload.permissionDeniedCount

        if (sharedText.isNullOrBlank() && openedSources.isEmpty()) {
            if (permissionDeniedCount > 0) {
                if (payload.deniedMediaUri && !FloatingShortcutHelper.hasMediaReadPermissions(this)) {
                    flashHeaderStatus("需相册权限", 2_000L)
                    toast("请打开 RelayDrop → ◫ 授予「相册媒体权限」后即可直接拖入")
                } else {
                    flashHeaderStatus("权限受限", 2_000L)
                    toast("该文件受跨应用权限限制，请拖入时在悬浮窗上稍停后松手，或拖入主界面")
                }
            } else {
                flashHeaderStatus("无法读取拖入内容", 1_600L)
            }
            return false
        }

        if (downloadExecutor.isShutdown) {
            openedSources.forEach { it.closeQuietly() }
            return false
        }

        if (isLocalStash) {
            if (isPill) {
                toast("正在存入本机中转…")
            } else {
                flashHeaderStatus("存入本机…", 4_000L)
            }
        } else {
            if (isPill) {
                toast("正在上传拖入内容…")
            } else {
                flashHeaderStatus("上传中…", 4_000L)
            }
        }

        val submitted = runCatching {
            downloadExecutor.execute {
                try {
                    if (isLocalStash) {
                        sharedText?.let { RelayRepo.addLocalStashText(this, it) }
                        openedSources.forEach { src ->
                            RelayRepo.addLocalStashFile(
                                this,
                                src.name,
                                src.mime,
                                src.pfd,
                                src.stream
                            )
                        }
                        mainHandler.post {
                            if (!isShowing) return@post
                            val msg = if (permissionDeniedCount > 0) {
                                "部分已存本机中转（个别文件受权限限制）"
                            } else {
                                "已存入本机中转（3天有效）"
                            }
                            flashHeaderStatus("已存本机", 1_500L)
                            toast(msg)
                            reloadLocalItemsAsync()
                        }
                    } else {
                        val api = RelayConfig.api(this)
                        sharedText?.let { api.sendText(it) }
                        openedSources.forEach { src ->
                            when {
                                src.pfd != null -> api.upload(src.pfd, src.name, src.mime)
                                src.stream != null -> api.upload(src.stream, -1L, src.name, src.mime)
                            }
                        }
                        mainHandler.post {
                            if (!isShowing) return@post
                            val msg = if (permissionDeniedCount > 0) {
                                "部分已上传（个别文件受权限限制）"
                            } else {
                                "已上传到 RelayDrop"
                            }
                            flashHeaderStatus("已上传", 1_500L)
                            toast(msg)
                            syncFromServer(ignoreDismissed = false)
                        }
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (!isShowing) return@post
                        val msg = error.message ?: if (isLocalStash) "存入本机失败" else "拖放上传失败"
                        flashHeaderStatus(msg, 1_800L)
                        toast(msg)
                    }
                } finally {
                    openedSources.forEach { it.closeQuietly() }
                }
            }
        }.isSuccess

        if (!submitted) {
            openedSources.forEach { it.closeQuietly() }
            return false
        }
        return true
    }

    private fun renderItemsIfNeeded(force: Boolean = false) {
        val container = listContainerView ?: return
        val visible = computeVisibleItems()
        val key = buildString {
            append(isDarkTheme()).append('|')
            append(customAccentHex.orEmpty()).append('|')
            append(customLocalColorHex.orEmpty()).append('|')
            append(selectedFilter.name).append('|')
            append(floatingLimit).append('|')
            visible.forEach {
                append(it.id).append(':').append(it.timestamp).append(':').append(it.text?.hashCode() ?: 0)
                    .append(';')
            }
        }
        if (!force && key == lastRenderedKey) return
        lastRenderedKey = key

        container.removeAllViews()

        if (visible.isEmpty()) {
            val emptyCard = LinearLayout(themedContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = roundedDrawable(
                    fillColor = tColor(R.color.floating_card_bg),
                    strokeColor = tColor(R.color.floating_card_border),
                    radiusPx = dp(8).toFloat()
                )
            }
            emptyCard.addView(TextView(themedContext).apply {
                text = if (items.isEmpty()) "中转站暂无内容" else "最近 ${floatingLimit} 条中暂无该分类"
                textSize = 9.5f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(tColor(R.color.floating_text_secondary))
                gravity = Gravity.CENTER
            })
            emptyCard.addView(TextView(themedContext).apply {
                text = "点击右上角 ⟳ 同步"
                textSize = 8.5f
                setTextColor(tColor(R.color.floating_text_hint))
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(2) })
            container.addView(emptyCard, LinearLayout.LayoutParams(-1, -2))
            return
        }

        visible.forEachIndexed { index, item ->
            val card = buildCompactItemCard(item)
            val lp = LinearLayout.LayoutParams(-1, -2).apply {
                if (index < visible.size - 1) bottomMargin = dp(3)
            }
            container.addView(card, lp)
        }
    }

    private fun buildCompactItemCard(item: RelayItem): View {
        val card = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(4), dp(5), dp(4))
            background = roundedDrawable(
                fillColor = tColor(R.color.floating_card_bg),
                strokeColor = tColor(R.color.floating_card_border),
                radiusPx = dp(8).toFloat()
            )
        }

        when {
            item.isImage -> {
                val thumbFrame = FrameLayout(themedContext).apply {
                    background = roundedDrawable(
                        fillColor = tColor(R.color.floating_chip_bg),
                        strokeColor = tColor(R.color.floating_card_border),
                        radiusPx = dp(5).toFloat()
                    )
                    outlineProvider = roundedOutline(dp(5).toFloat())
                    clipToOutline = true
                }
                val thumbView = ImageView(themedContext).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    tag = item.id
                }
                thumbFrame.addView(thumbView, FrameLayout.LayoutParams(-1, -1))
                card.addView(thumbFrame, LinearLayout.LayoutParams(dp(24), dp(24)))
                loadThumbnail(item, thumbView)
            }
            item.type == "text" -> {
                val badge = TextView(themedContext).apply {
                    text = "文"
                    textSize = 8.5f
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(accentTextColor())
                    background = roundedDrawable(
                        fillColor = accentSoftBgColor(),
                        strokeColor = accentBorderColor(),
                        radiusPx = dp(5).toFloat()
                    )
                }
                card.addView(badge, LinearLayout.LayoutParams(dp(20), dp(20)))
            }
            else -> {
                val badge = TextView(themedContext).apply {
                    text = "▤"
                    textSize = 10f
                    setTypeface(typeface, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(accentTextColor())
                    background = roundedDrawable(
                        fillColor = accentSoftBgColor(),
                        strokeColor = accentBorderColor(),
                        radiusPx = dp(5).toFloat()
                    )
                }
                card.addView(badge, LinearLayout.LayoutParams(dp(20), dp(20)))
            }
        }

        val middle = LinearLayout(themedContext).apply {
            orientation = LinearLayout.VERTICAL
        }
        val titleLine = TextView(themedContext).apply {
            textSize = 10f
            setTextColor(tColor(R.color.floating_text_primary))
            setSingleLine(true)
            maxLines = 1
            if (item.type == "text") {
                text = item.text.orEmpty().trim().replace(Regex("\\s+"), " ")
                ellipsize = TextUtils.TruncateAt.END
            } else {
                text = item.name ?: if (item.isImage) "图片" else "文件"
                setTypeface(typeface, Typeface.BOLD)
                ellipsize = TextUtils.TruncateAt.MIDDLE
            }
        }
        middle.addView(titleLine)

        val metaText = buildString {
            if (item.type != "text" && item.size > 0L) {
                append(formatSize(item.size))
                append(" · ")
            }
            append(formatTime(item))
        }.trim().trim('·', ' ')

        if (metaText.isNotEmpty()) {
            middle.addView(TextView(themedContext).apply {
                text = metaText
                textSize = 8f
                setTextColor(tColor(R.color.floating_text_hint))
                setSingleLine(true)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(1) })
        }

        card.addView(middle, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(5)
            marginEnd = dp(4)
        })

        val isText = item.type == "text"
        val isImage = item.isImage
        val actionLabel = if (isText) "复制" else "下载"
        val actionBtn = TextView(themedContext).apply {
            text = actionLabel
            textSize = 9.5f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setTextColor(accentTextColor())
            setPadding(dp(6), 0, dp(6), 0)
            background = roundedDrawable(
                fillColor = accentSoftBgColor(),
                strokeColor = accentBorderColor(),
                radiusPx = dp(7).toFloat()
            )
        }

        val onClickAction = {
            if (isText) {
                copyItemText(item, actionBtn)
            } else {
                downloadItem(item, actionBtn)
            }
        }
        actionBtn.setOnClickListener { onClickAction() }

        if (isText) {
            actionBtn.setOnLongClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                pasteItemText(item, actionBtn)
                true
            }
            attachTextCardGestureListener(card, item, actionBtn)
        } else {
            card.setOnClickListener { onClickAction() }
            if (isImage) {
                actionBtn.setOnLongClickListener { view ->
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    copyItemImage(item, actionBtn)
                    true
                }
            } else {
                // Keep download button dedicated to download without triggering row drag
                actionBtn.setOnLongClickListener { true }
            }
            card.setOnLongClickListener { view ->
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                startItemNativeDrag(card, item)
                true
            }
        }

        card.addView(actionBtn, LinearLayout.LayoutParams(-2, dp(22)))
        return card
    }

    private fun copyTextToClipboard(item: RelayItem, value: String): Boolean {
        val copiedDirectly = runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RelayDrop", value))
        }.isSuccess
        if (!copiedDirectly) {
            runCatching {
                startActivity(Intent(this, ClipboardActionActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                    putExtra(ClipboardActionActivity.EXTRA_ITEM_ID, item.id)
                    putExtra(ClipboardActionActivity.EXTRA_FALLBACK_TEXT, value.take(32_768))
                })
            }
        }
        return copiedDirectly
    }

    private fun copyItemText(item: RelayItem, actionBtn: TextView) {
        val value = item.text.orEmpty()
        if (value.isEmpty()) {
            toast("内容为空")
            return
        }
        if (copyTextToClipboard(item, value)) {
            toast("已复制")
        }

        actionBtn.text = "✓"
        actionBtn.setTextColor(tColor(R.color.floating_success))
        flashHeaderStatus("已复制", 1_200L)
        mainHandler.postDelayed({
            if (!isShowing) return@postDelayed
            actionBtn.text = "复制"
            actionBtn.setTextColor(accentTextColor())
        }, 1_100L)
    }

    private fun pasteItemText(item: RelayItem, actionBtn: TextView) {
        val value = item.text.orEmpty()
        if (value.isEmpty()) {
            toast("内容为空")
            return
        }
        copyTextToClipboard(item, value)
        if (downloadExecutor.isShutdown) return

        actionBtn.isEnabled = false
        actionBtn.text = "…"
        runCatching {
            downloadExecutor.execute {
                val result = runCatching { RelayRepo.pasteIntoFocusedInput(this, value) }
                    .getOrDefault(RelayPasteAccessibilityService.RESULT_NEED_ACCESSIBILITY)
                mainHandler.post {
                    if (!isShowing) return@post
                    actionBtn.isEnabled = true
                    when (result) {
                        RelayPasteAccessibilityService.RESULT_PASTED -> {
                            actionBtn.text = "✓"
                            actionBtn.setTextColor(tColor(R.color.floating_success))
                            flashHeaderStatus("已粘贴", 1_200L)
                            toast("已粘贴")
                        }
                        RelayPasteAccessibilityService.RESULT_APP_BLOCKED -> {
                            actionBtn.text = "✓"
                            actionBtn.setTextColor(tColor(R.color.floating_success))
                            flashHeaderStatus("已复制", 1_500L)
                            toast("当前应用屏蔽了无障碍直贴，已复制到剪贴板，请直接粘贴")
                        }
                        RelayPasteAccessibilityService.RESULT_NO_INPUT -> {
                            actionBtn.text = "✓"
                            actionBtn.setTextColor(tColor(R.color.floating_success))
                            flashHeaderStatus("已复制", 1_200L)
                            toast("未检测到输入框，已复制")
                        }
                        else -> {
                            actionBtn.text = "✓"
                            actionBtn.setTextColor(accentTextColor())
                            flashHeaderStatus("需无障碍", 1_600L)
                            toast("已复制；请开启「RelayDrop 快捷粘贴」无障碍服务以支持长按直贴")
                            FloatingShortcutHelper.openAccessibilitySettings(this)
                        }
                    }
                    mainHandler.postDelayed({
                        if (!isShowing) return@postDelayed
                        actionBtn.text = "复制"
                        actionBtn.setTextColor(accentTextColor())
                    }, 1_100L)
                }
            }
        }.onFailure {
            actionBtn.isEnabled = true
            actionBtn.text = "复制"
        }
    }

    private fun prepareClipImageFile(item: RelayItem): File {
        val clipDir = File(cacheDir, RelayContentProvider.CLIP_DIR_NAME).apply {
            mkdirs()
        }
        val clipFile = File(clipDir, buildClipFileName(item))
        if (!clipFile.isFile || clipFile.length() == 0L) {
            val tempFile = File(clipDir, "${clipFile.name}.tmp")
            val cachedState = runCatching { RelayRepo.getDragCacheState(this, item.id) }.getOrNull()
            val copiedFromCache = cachedState?.uri?.let { cachedUri ->
                runCatching {
                    contentResolver.openInputStream(cachedUri)?.use { input ->
                        FileOutputStream(tempFile).use { output ->
                            input.copyTo(output)
                        }
                        true
                    } ?: false
                }.getOrDefault(false)
            } ?: false
            if (!copiedFromCache) {
                val cachedBytes = RelayRepo.getContentBlob(this, item.id)
                val localStream = if (cachedBytes == null && item.isLocal) {
                    RelayRepo.openLocalStashStream(this, item.id)
                } else null
                FileOutputStream(tempFile).use { output ->
                    if (cachedBytes != null) {
                        output.write(cachedBytes)
                        output.flush()
                    } else if (localStream != null) {
                        localStream.use { it.copyTo(output) }
                        output.flush()
                    } else if (item.isLocal) {
                        error("本机中转文件已丢失")
                    } else {
                        RelayConfig.api(this).download(item, output)
                    }
                }
            }
            if (!tempFile.renameTo(clipFile)) {
                tempFile.copyTo(clipFile, overwrite = true)
                tempFile.delete()
            }
        } else {
            clipFile.setLastModified(System.currentTimeMillis())
        }
        pruneClipCache(clipDir, keepCount = 3)
        return clipFile
    }

    private fun copyImageUriToClipboard(clipUri: Uri, label: String): Boolean {
        val copiedDirectly = runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newUri(contentResolver, label, clipUri))
        }.isSuccess
        if (!copiedDirectly) {
            runCatching {
                startActivity(Intent(this, ClipboardActionActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                    putExtra(ClipboardActionActivity.EXTRA_CLIP_URI, clipUri.toString())
                    putExtra(ClipboardActionActivity.EXTRA_CLIP_LABEL, label)
                })
            }
        }
        return copiedDirectly
    }

    private fun copyItemImage(item: RelayItem, actionBtn: TextView) {
        if (downloadExecutor.isShutdown) return
        actionBtn.isEnabled = false
        actionBtn.text = "…"
        flashHeaderStatus("复制图片…", 3_000L)

        runCatching {
            downloadExecutor.execute {
                try {
                    val clipFile = prepareClipImageFile(item)
                    val clipUri = RelayContentProvider.buildClipUri(clipFile.name)
                    val label = item.name ?: "RelayDrop"
                    mainHandler.post {
                        if (!isShowing) return@post
                        actionBtn.isEnabled = true
                        if (copyImageUriToClipboard(clipUri, label)) {
                            toast("已复制图片")
                        }
                        actionBtn.text = "✓"
                        actionBtn.setTextColor(tColor(R.color.floating_success))
                        flashHeaderStatus("已复制图片", 1_400L)
                        mainHandler.postDelayed({
                            if (!isShowing) return@postDelayed
                            actionBtn.text = "下载"
                            actionBtn.setTextColor(accentTextColor())
                        }, 1_100L)
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (!isShowing) return@post
                        actionBtn.isEnabled = true
                        actionBtn.text = "下载"
                        actionBtn.setTextColor(accentTextColor())
                        val msg = error.message ?: "复制失败"
                        flashHeaderStatus(msg, 1_800L)
                        toast(msg)
                    }
                }
            }
        }.onFailure {
            actionBtn.isEnabled = true
            actionBtn.text = "下载"
        }
    }

    private fun attachTextCardGestureListener(
        card: View,
        item: RelayItem,
        actionBtn: TextView
    ) {
        val touchSlop = ViewConfiguration.get(themedContext).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        var downRawX = 0f
        var downRawY = 0f
        var longPressArmed = false
        var dragStarted = false
        var movedBeforeArm = false

        val longPressRunnable = Runnable {
            if (!movedBeforeArm && isShowing) {
                longPressArmed = true
                card.parent?.requestDisallowInterceptTouchEvent(true)
                card.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                flashHeaderStatus("松手粘贴 · 拖动发送", 3_000L)
            }
        }

        card.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    downRawX = event.rawX
                    downRawY = event.rawY
                    longPressArmed = false
                    dragStarted = false
                    movedBeforeArm = false
                    view.isPressed = true
                    mainHandler.postDelayed(longPressRunnable, longPressTimeout)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    val moved = abs(dx) > touchSlop || abs(dy) > touchSlop
                    if (!longPressArmed) {
                        if (moved) {
                            movedBeforeArm = true
                            mainHandler.removeCallbacks(longPressRunnable)
                            view.isPressed = false
                        }
                    } else if (!dragStarted && moved) {
                        dragStarted = true
                        view.isPressed = false
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                        startTextNativeDrag(view, item)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    view.isPressed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (!dragStarted) {
                        if (longPressArmed) {
                            if (statusOverrideText == "松手粘贴 · 拖动发送") {
                                statusResetRunnable?.let { mainHandler.removeCallbacks(it) }
                                statusOverrideText = null
                                updateHeaderStatusUi()
                            }
                            pasteItemText(item, actionBtn)
                        } else if (!movedBeforeArm) {
                            view.playSoundEffect(SoundEffectConstants.CLICK)
                            copyItemText(item, actionBtn)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    view.isPressed = false
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (longPressArmed && !dragStarted && statusOverrideText == "松手粘贴 · 拖动发送") {
                        statusResetRunnable?.let { mainHandler.removeCallbacks(it) }
                        statusOverrideText = null
                        updateHeaderStatusUi()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun startTextNativeDrag(card: View, item: RelayItem) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            toast("当前系统版本不支持跨应用拖动")
            return
        }
        val value = item.text.orEmpty()
        if (value.isEmpty()) {
            toast("内容为空")
            return
        }
        val clipData = ClipData.newPlainText("RelayDrop", value)
        val shadowBuilder = View.DragShadowBuilder(card)
        val dragFlags = View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_OPAQUE

        isOutgoingDragActive = true
        val started = runCatching {
            card.startDragAndDrop(clipData, shadowBuilder, outgoingDragToken, dragFlags)
        }.getOrElse { err ->
            Log.w(
                FloatingDropProxyActivity.TAG,
                "Outgoing text startDragAndDrop threw ${err.javaClass.simpleName}: ${err.message}"
            )
            false
        }
        Log.d(
            FloatingDropProxyActivity.TAG,
            "Outgoing text startDragAndDrop started=$started item=${item.id} len=${value.length}"
        )
        if (started) {
            expandedView?.alpha = 0.72f
            flashHeaderStatus("拖动中…", 6_000L)
        } else {
            isOutgoingDragActive = false
            flashHeaderStatus("无法启动拖动", 1_600L)
            toast("系统暂不支持从悬浮窗发起该文本的原生拖动")
        }
    }

    private fun startItemNativeDrag(card: View, item: RelayItem) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            toast("当前系统版本不支持跨应用拖动")
            return
        }
        val cacheState = runCatching { RelayRepo.getDragCacheState(this, item.id) }
            .getOrElse { RelayRepo.DragCacheState(null, 0L, false) }
        val dragUri = cacheState.uri
        if (dragUri == null) {
            val alreadyDownloading = cacheState.isDownloading || manualCacheDownloads.contains(item.id)
            flashHeaderStatus("正在下载…", 3_000L)
            toast("正在下载，完成后即可拖动")
            if (!alreadyDownloading && !downloadExecutor.isShutdown) {
                manualCacheDownloads.add(item.id)
                val submitted = runCatching {
                    downloadExecutor.execute {
                        val ok = runCatching { RelayRepo.prepareDragFile(this, item.id) }
                            .getOrDefault(false)
                        mainHandler.post {
                            manualCacheDownloads.remove(item.id)
                            if (!isShowing) return@post
                            if (ok) {
                                flashHeaderStatus("已缓存，可拖动", 1_600L)
                                toast("下载完成，可长按拖动")
                            } else {
                                flashHeaderStatus("下载失败", 1_800L)
                                toast("下载失败，请重试")
                            }
                        }
                    }
                }.isSuccess
                if (!submitted) {
                    manualCacheDownloads.remove(item.id)
                }
            }
            return
        }

        val activeDragUri = runCatching { RelayRepo.exposeDragUri(this, item.id) }.getOrNull()
            ?: dragUri
        val dragFileName = buildDragFileName(item)
        val mime = resolveDragMime(item, dragFileName)
        val label = item.name?.takeIf { it.isNotBlank() } ?: dragFileName
        val clipData = ClipData(
            ClipDescription(label, arrayOf(mime)),
            ClipData.Item(activeDragUri)
        )
        val shadowBuilder = View.DragShadowBuilder(card)
        val dragFlags = View.DRAG_FLAG_GLOBAL or
            View.DRAG_FLAG_GLOBAL_URI_READ or
            View.DRAG_FLAG_OPAQUE

        // Dispatch may call ACTION_DRAG_STARTED synchronously before returning
        isOutgoingDragActive = true
        outgoingDragItemId = item.id
        val started = runCatching {
            card.startDragAndDrop(clipData, shadowBuilder, outgoingDragToken, dragFlags)
        }.getOrElse { err ->
            Log.w(
                FloatingDropProxyActivity.TAG,
                "Outgoing startDragAndDrop threw ${err.javaClass.simpleName}: ${err.message}"
            )
            false
        }
        Log.d(
            FloatingDropProxyActivity.TAG,
            "Outgoing startDragAndDrop started=$started item=${item.id} cachedBytes=${cacheState.size} mime=$mime flags=0x${Integer.toHexString(dragFlags)} uri=$activeDragUri"
        )
        if (started) {
            expandedView?.alpha = 0.72f
            flashHeaderStatus("拖动中…", 6_000L)
        } else {
            isOutgoingDragActive = false
            outgoingDragItemId = null
            runCatching { RelayRepo.scheduleHideDragUri(this, item.id, 0L) }
            flashHeaderStatus("无法启动拖动", 1_600L)
            toast("系统暂不支持从悬浮窗发起该项的原生拖动")
        }
    }

    private fun buildDragFileName(item: RelayItem): String {
        val rawLeaf = item.name.orEmpty()
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace(Regex("[\\x00-\\x1f\"*/:<>?\\\\|]"), "_")
            .trim('.', ' ', '_')
        if (rawLeaf.isNotBlank() && rawLeaf.contains('.')) {
            return rawLeaf.take(80)
        }
        val ext = DropPayloadExtractor.extensionForMime(item.mime)
        val base = rawLeaf.ifBlank { if (item.isImage) "image" else "file" }.take(60)
        return "$base.$ext"
    }

    private fun resolveDragMime(item: RelayItem, fileName: String): String {
        val declared = item.mime?.trim()?.takeIf { it.isNotBlank() && it != "*/*" }
        if (declared != null) return declared
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotBlank()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
        }
        return if (item.isImage) "image/png" else "application/octet-stream"
    }

    private fun buildClipFileName(item: RelayItem): String {
        val safeId = item.id.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifEmpty { "img" }
        val rawLeaf = item.name.orEmpty()
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_')
        val extFromName = rawLeaf.substringAfterLast('.', "").lowercase(Locale.ROOT)
            .takeIf { it in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic") }
        val extFromMime = when (item.mime?.lowercase(Locale.ROOT)) {
            "image/jpeg", "image/jpg" -> "jpg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp" -> "bmp"
            "image/heic" -> "heic"
            "image/png" -> "png"
            else -> null
        }
        val ext = extFromName ?: extFromMime ?: "png"
        val stem = rawLeaf.substringBeforeLast('.', rawLeaf)
            .take(40)
            .ifBlank { "image" }
        return "${safeId}_$stem.$ext"
    }

    private fun pruneClipCache(clipDir: File, keepCount: Int) {
        val files = clipDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") } ?: return
        if (files.size <= keepCount) return
        files.sortedByDescending { it.lastModified() }
            .drop(keepCount)
            .forEach { runCatching { it.delete() } }
    }

    private fun downloadItem(item: RelayItem, actionBtn: TextView) {
        val restoreLabel = "下载"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            toast("请先打开 RelayDrop 主界面授予存储权限")
            return
        }
        if (downloadExecutor.isShutdown) return

        actionBtn.isEnabled = false
        actionBtn.text = "…"
        flashHeaderStatus("下载中…", 3_000L)

        runCatching {
            downloadExecutor.execute {
                try {
                    val cachedBytes = RelayRepo.getContentBlob(this, item.id)
                    val folder = RelayDownloader.saveItem(
                        this,
                        item,
                        RelayConfig.api(this),
                        cachedBytes
                    )
                    mainHandler.post {
                        if (!isShowing) return@post
                        actionBtn.isEnabled = true
                        actionBtn.text = "✓"
                        actionBtn.setTextColor(tColor(R.color.floating_success))
                        flashHeaderStatus("已保存", 1_500L)
                        toast("已保存至 $folder")
                        mainHandler.postDelayed({
                            if (!isShowing) return@postDelayed
                            actionBtn.text = restoreLabel
                            actionBtn.setTextColor(accentTextColor())
                        }, 1_200L)
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (!isShowing) return@post
                        actionBtn.isEnabled = true
                        actionBtn.text = restoreLabel
                        actionBtn.setTextColor(accentTextColor())
                        val msg = error.message ?: "下载失败"
                        flashHeaderStatus(msg, 1_800L)
                        toast(msg)
                    }
                }
            }
        }.onFailure {
            actionBtn.isEnabled = true
            actionBtn.text = restoreLabel
        }
    }

    private fun loadThumbnail(item: RelayItem, target: ImageView) {
        thumbnailCache.get(item.id)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }
        if (thumbExecutor.isShutdown) return
        runCatching {
            thumbExecutor.execute {
                try {
                    val localBytes = RelayRepo.getThumbnailBlob(this, item.id)
                    val bytes = localBytes ?: if (item.isLocal) {
                        null
                    } else {
                        RelayConfig.api(this).thumbnail(item).also {
                            RelayRepo.saveThumbnailBlob(this, item.id, it)
                        }
                    }
                    val bitmap = bytes?.let { decodeSampledBitmap(it, dp(28), dp(28)) }
                    if (bitmap != null) {
                        thumbnailCache.put(item.id, bitmap)
                    }
                    mainHandler.post {
                        if (isShowing && target.tag == item.id && bitmap != null) {
                            target.setImageBitmap(bitmap)
                        }
                    }
                } catch (_: Exception) {
                    mainHandler.post {
                        if (isShowing && target.tag == item.id) {
                            target.setImageResource(android.R.drawable.ic_menu_gallery)
                        }
                    }
                }
            }
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var inSampleSize = 1
        while (opts.outWidth / inSampleSize > reqWidth * 2 &&
            opts.outHeight / inSampleSize > reqHeight * 2
        ) {
            inSampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun attachDragListener(
        target: View,
        isPill: Boolean,
        onTap: (() -> Unit)? = null,
        onLongPress: (() -> Unit)? = null
    ) {
        val touchSlop = ViewConfiguration.get(themedContext).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        var startRawX = 0f
        var startRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        var longPressTriggered = false

        val longPressRunnable = Runnable {
            if (!dragging && onLongPress != null) {
                longPressTriggered = true
                target.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongPress.invoke()
            }
        }

        target.setOnTouchListener { _, event ->
            val params = overlayParams ?: return@setOnTouchListener false
            val root = overlayRoot ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    startRawX = event.rawX
                    startRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    longPressTriggered = false
                    if (onLongPress != null) {
                        mainHandler.postDelayed(longPressRunnable, longPressTimeout)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (dragging) {
                        val (sw, sh) = screenSize()
                        val activeChild = if (isPill) minimizedView else expandedView
                        val viewW = activeChild?.width?.takeIf { it > 0 }
                            ?: dp(if (isPill) 48 else 190)
                        val viewH = activeChild?.height?.takeIf { it > 0 }
                            ?: dp(if (isPill) 26 else 120)
                        val margin = dp(6)
                        val topMin = statusBarHeight() + dp(4)
                        val maxX = (sw - viewW - margin).coerceAtLeast(margin)
                        val maxY = (sh - viewH - margin).coerceAtLeast(topMin)
                        val nextX = (startX + dx.roundToInt()).coerceIn(margin, maxX)
                        val nextY = (startY + dy.roundToInt()).coerceIn(topMin, maxY)
                        if (nextX != params.x || nextY != params.y) {
                            params.x = nextX
                            params.y = nextY
                            runCatching { activeOverlayWindowManager().updateViewLayout(root, params) }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (longPressTriggered) {
                        return@setOnTouchListener true
                    }
                    if (!dragging && event.actionMasked == MotionEvent.ACTION_UP && onTap != null) {
                        onTap.invoke()
                        return@setOnTouchListener true
                    }
                    if (isPill) {
                        snapPillToEdge(root, params)
                    } else {
                        expandedX = params.x
                        expandedY = params.y
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun snapPillToEdge(root: View, params: WindowManager.LayoutParams) {
        val (sw, _) = screenSize()
        val viewW = minimizedView?.width?.takeIf { it > 0 } ?: dp(48)
        val margin = dp(6)
        val maxX = (sw - viewW - margin).coerceAtLeast(margin)
        val onLeft = params.x + viewW / 2 < sw / 2
        val targetX = if (onLeft) margin else maxX
        minimizedSideLeft = onLeft
        minimizedY = params.y
        minimizedX = targetX
        if (params.x != targetX) {
            params.x = targetX
            runCatching { activeOverlayWindowManager().updateViewLayout(root, params) }
        }
    }

    private fun flashHeaderStatus(message: String, durationMs: Long) {
        statusResetRunnable?.let { mainHandler.removeCallbacks(it) }
        statusOverrideText = message
        updateHeaderStatusUi()
        val reset = Runnable {
            statusOverrideText = null
            if (isShowing) updateHeaderStatusUi()
        }
        statusResetRunnable = reset
        mainHandler.postDelayed(reset, durationMs)
    }

    private fun updateHeaderStatusUi() {
        val label = headerStatusView ?: return
        label.text = statusOverrideText.orEmpty()
        updateStatusDot(statusDotView)
        syncButtonView?.alpha = if (isSyncing) 0.5f else 1f
    }

    private fun updateStatusDot(dot: View?) {
        dot ?: return
        val dotColor = when {
            isSyncing -> accentTextColor()
            lastSyncFailed -> tColor(R.color.danger)
            else -> tColor(R.color.floating_success)
        }
        dot.background = circleDrawable(dotColor)
    }

    private fun localColor(): Int =
        customLocalColor?.let { it or 0xFF000000.toInt() } ?: tColor(R.color.floating_success)

    private fun accentTextColor(): Int =
        customAccentColor?.let { it or 0xFF000000.toInt() } ?: tColor(R.color.floating_accent)

    private fun accentBorderColor(): Int =
        customAccentColor?.let { withAlpha(it, if (isDarkTheme()) 0x80 else 0x77) }
            ?: tColor(R.color.floating_action_border)

    private fun accentSoftBgColor(): Int =
        customAccentColor?.let { withAlpha(it, if (isDarkTheme()) 0x45 else 0x2E) }
            ?: tColor(R.color.floating_action_bg)

    private fun chipActiveBgColor(): Int =
        customAccentColor?.let { withAlpha(it, if (isDarkTheme()) 0x4D else 0x36) }
            ?: tColor(R.color.floating_chip_active_bg)

    private fun chipActiveBorderColor(): Int =
        customAccentColor?.let { withAlpha(it, 0x99) }
            ?: tColor(R.color.floating_chip_active_border)

    private fun panelBorderColor(): Int =
        customAccentColor?.let { withAlpha(it, if (isDarkTheme()) 0x66 else 0x77) }
            ?: tColor(R.color.floating_border)

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

    private fun compactHeaderButton(
        symbol: String,
        description: String,
        onClick: () -> Unit
    ): View = View(themedContext).apply {
        contentDescription = description
        val boxDrawable = roundedDrawable(
            fillColor = tColor(R.color.floating_btn_bg),
            strokeColor = tColor(R.color.floating_btn_border),
            radiusPx = dp(7).toFloat()
        )
        val glyphDrawable = centeredGlyphDrawable(
            symbol = symbol,
            color = tColor(R.color.floating_text_primary),
            textSizePx = 11.5f * themedContext.resources.displayMetrics.scaledDensity
        )
        background = LayerDrawable(arrayOf(boxDrawable, glyphDrawable))
        setOnClickListener { onClick() }
    }

    private fun centeredGlyphDrawable(
        symbol: String,
        color: Int,
        textSizePx: Float
    ): Drawable = object : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.textSize = textSizePx
            textAlign = Paint.Align.LEFT
        }
        private val textBounds = Rect()

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            paint.getTextBounds(symbol, 0, symbol.length, textBounds)
            val x = b.exactCenterX() - textBounds.exactCenterX()
            val y = b.exactCenterY() - textBounds.exactCenterY()
            canvas.drawText(symbol, x, y, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private fun roundedDrawable(
        fillColor: Int,
        strokeColor: Int,
        radiusPx: Float
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = radiusPx
        setStroke(dp(1), strokeColor)
    }

    private fun circleDrawable(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun roundedOutline(radiusPx: Float): ViewOutlineProvider =
        object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radiusPx)
            }
        }

    private fun expandedPanelWidth(): Int {
        val (sw, _) = screenSize()
        return min(dp(190), (sw * 0.55f).toInt())
    }

    private fun expandedMaxHeight(): Int {
        val (_, sh) = screenSize()
        return min(dp(165), (sh * 0.27f).toInt())
    }

    private fun screenSize(): Pair<Int, Int> {
        val dm = themedContext.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    private fun statusBarHeight(): Int {
        val resId = themedContext.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) themedContext.resources.getDimensionPixelSize(resId) else dp(24)
    }

    private fun isDarkTheme(): Boolean =
        (themedContext.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES

    private fun tColor(id: Int): Int = themedContext.getColor(id)

    private fun dp(value: Int): Int =
        (value * themedContext.resources.displayMetrics.density).roundToInt()

    private fun formatTime(item: RelayItem): String {
        val date = item.timestamp.takeIf { it > 0 }?.let { Date((it * 1000).toLong()) }
            ?: item.createdAt?.let { runCatching { Date(it.toLong()) }.getOrNull() }
            ?: return item.sender ?: ""
        return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(date)
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 ->
            String.format(Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024))
        else -> String.format(Locale.getDefault(), "%.2f GB", bytes / (1024.0 * 1024 * 1024))
    }

    private fun toast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    private class MaxHeightScrollView(
        context: Context,
        private var maxHeightPx: Int
    ) : ScrollView(context) {
        fun setMaxHeightPx(value: Int) {
            if (maxHeightPx != value) {
                maxHeightPx = value
                requestLayout()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    companion object {
        private const val ACTION_TOGGLE = "com.gyrex.relaydrop.action.TOGGLE_OVERLAY_SERVICE"

        fun toggle(context: Context) {
            val intent = Intent(context, FloatingPanelService::class.java).apply {
                action = ACTION_TOGGLE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
