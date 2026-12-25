package com.gyrex.relaydrop

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.util.LruCache
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val syncExecutor = Executors.newSingleThreadExecutor()
    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val itemsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            loadLocalItems()
            renderItems(updateStatus = SystemClock.uptimeMillis() >= statusLockedUntilMs)
        }
    }
    private val statusObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            updateListenerStatusUi()
            updateAccentButtonUi()
        }
    }
    private val thumbnailCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val items = mutableListOf<RelayItem>()
    private val syncClickTimestamps = mutableListOf<Long>()
    private var selectedFilter = Filter.ALL
    private var searchQuery = ""
    private var pendingDownload: RelayItem? = null
    private var searchField: EditText? = null
    private var itemsContainer: LinearLayout? = null
    private var statusLabel: TextView? = null
    private var serverLabel: TextView? = null
    private var listenerToggleButton: Button? = null
    private var accentButton: TextView? = null
    private var connectionDot: View? = null
    private var progress: ProgressBar? = null
    private var waitingForSubActivity = false
    private var statusLockedUntilMs = 0L
    private var searchDebounceRunnable: Runnable? = null

    private enum class Filter(val label: String) {
        ALL("全部"), TEXT("文本"), IMAGES("图片"), FILES("文件")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = color(R.color.surface_page)
        window.navigationBarColor = color(R.color.surface_page)
        val isLightMode = (resources.configuration.uiMode and 0x30) == 0x10
        var systemUiFlags = if (isLightMode) View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR else 0
        if (isLightMode && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            systemUiFlags = systemUiFlags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        window.decorView.systemUiVisibility = systemUiFlags
        buildScreen()
        FloatingShortcutHelper.ensureDynamicShortcut(this)
        loadLocalItems()
        renderItems()
        ensureBackgroundListener()
        refresh(limit = RelayConfig.DEFAULT_SYNC_LIMIT, ignoreDismissed = false)
        if (intent?.getBooleanExtra(EXTRA_REQUEST_MEDIA_PERMISSION, false) == true &&
            !FloatingShortcutHelper.hasMediaReadPermissions(this)
        ) {
            requestMediaReadPermissions()
        }
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(RelayContentProvider.ITEMS_URI, true, itemsObserver)
        contentResolver.registerContentObserver(RelayContentProvider.STATUS_URI, true, statusObserver)
        loadLocalItems()
        renderItems(updateStatus = SystemClock.uptimeMillis() >= statusLockedUntilMs)
        updateListenerStatusUi()
        updateAccentButtonUi()
    }

    override fun onResume() {
        super.onResume()
        waitingForSubActivity = false
        RelayConfig.setUiForeground(this, true)
        RelayNotifications.cancelAllIncoming(this)
        updateListenerStatusUi()
    }

    override fun onPause() {
        RelayConfig.setUiForeground(this, false)
        super.onPause()
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(itemsObserver)
        contentResolver.unregisterContentObserver(statusObserver)
        super.onStop()
        if (!waitingForSubActivity && !isChangingConfigurations) {
            finishAndRemoveTask()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            thumbnailCache.evictAll()
        }
    }

    override fun onDestroy() {
        RelayConfig.setUiForeground(this, false)
        searchDebounceRunnable = null
        mainHandler.removeCallbacksAndMessages(null)
        itemsContainer?.removeAllViews()
        thumbnailCache.evictAll()
        syncExecutor.shutdown()
        thumbExecutor.shutdown()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQUEST_FILE, REQUEST_IMAGE -> upload(uri)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQUEST_STORAGE_PERMISSION -> {
                val item = pendingDownload
                pendingDownload = null
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    item?.let(::saveDownload)
                } else {
                    toast("需要存储权限才能保存文件")
                }
            }
            REQUEST_NOTIFICATION_PERMISSION -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    RelayListenerService.start(this)
                    updateListenerStatusUi()
                } else {
                    toast("未授予通知权限，将无法弹出新消息横幅")
                }
            }
            REQUEST_MEDIA_PERMISSION -> {
                if (FloatingShortcutHelper.hasMediaReadPermissions(this)) {
                    toast("已授予相册媒体权限，可直接拖入悬浮窗上传")
                } else {
                    toast("未完整授予相册媒体权限，部分相册照片/视频可能无法直接拖入")
                }
            }
        }
    }

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            setBackgroundColor(color(R.color.surface_page))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            addView(page)
        }
        setContentView(scroll)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleBlock = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleBlock.addView(text("RelayDrop", 23, R.color.text_primary, true))
        titleBlock.addView(text("局域网中转 · 拖入即可发送", 12, R.color.text_secondary))
        header.addView(titleBlock, LinearLayout.LayoutParams(0, -2, 1f))
        accentButton = actionButton("◉", "悬浮窗颜色设置") { showFloatingAccentColorDialog() }
        header.addView(accentButton)
        updateAccentButtonUi()
        header.addView(actionButton("◫", "悬浮面板") { showFloatingShortcutMenu() })
        header.addView(actionButton("⟳", "刷新（3秒内连按3次或长按打开同步选项）") { onRefreshClicked() }.apply {
            setOnLongClickListener {
                syncClickTimestamps.clear()
                showSyncOptionsDialog()
                true
            }
        })
        header.addView(actionButton("⚙", "服务器设置") { showSettings() }.apply {
            setOnLongClickListener {
                confirmClearAll()
                true
            }
        })
        page.addView(header)

        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(R.color.surface_card, R.color.border_normal, 14)
        }
        val statusLinkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        connectionDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.text_hint))
            }
        }
        statusLinkRow.addView(connectionDot, LinearLayout.LayoutParams(dp(8), dp(8)))
        serverLabel = text("本地模式", 12, R.color.text_secondary)
        statusLinkRow.addView(serverLabel, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(8)
        })
        statusCard.addView(statusLinkRow, LinearLayout.LayoutParams(-1, -2))

        val statusActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        listenerToggleButton = smallButton("监听中") { toggleBackgroundListener() }
        statusActionsRow.addView(listenerToggleButton)
        val trashButton = smallButton("回收站") { showTrashDialog() }
        statusActionsRow.addView(trashButton)
        val clearButton = smallButton("清空") { confirmClearAll() }
        statusActionsRow.addView(clearButton)
        statusCard.addView(statusActionsRow, LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(8)
        })
        page.addView(statusCard, vertical(12))

        val composer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(4), dp(6), dp(4))
            background = rounded(R.color.surface_card, R.color.border_normal, 16)
        }
        val editor = EditText(this).apply {
            hint = "粘贴或输入要发送的文本…"
            textSize = 14f
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            setPadding(dp(4), 0, dp(4), 0)
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_hint))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitText(this)
                    true
                } else false
            }
        }
        composer.addView(editor, LinearLayout.LayoutParams(0, dp(44), 1f))
        composer.addView(primaryButton("发送") { submitText(editor) },
            LinearLayout.LayoutParams(-2, dp(40)))
        page.addView(composer)

        val uploadRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        uploadRow.addView(secondaryButton("＋ 上传文件") { chooseFile() },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(6) })
        uploadRow.addView(secondaryButton("▧ 上传图片") { chooseImage() },
            LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginStart = dp(6) })
        page.addView(uploadRow, vertical(10))

        val sectionRow = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(8))
        }
        sectionRow.addView(text("中转站", 17, R.color.text_primary, true),
            LinearLayout.LayoutParams(0, -2, 1f))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
        }
        sectionRow.addView(progress, LinearLayout.LayoutParams(dp(20), dp(20)))
        page.addView(sectionRow)

        searchField = EditText(this).apply {
            hint = "搜索文本、文件名…"
            textSize = 14f
            setSingleLine(true)
            setPadding(dp(12), 0, dp(12), 0)
            setTextColor(color(R.color.text_primary))
            setHintTextColor(color(R.color.text_hint))
            background = rounded(R.color.surface_card, R.color.border_normal, 13)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim().orEmpty()
                    statusLockedUntilMs = 0L
                    searchDebounceRunnable?.let { mainHandler.removeCallbacks(it) }
                    if (searchQuery.isEmpty()) {
                        searchDebounceRunnable = null
                        renderItems()
                    } else {
                        val runnable = Runnable { renderItems() }
                        searchDebounceRunnable = runnable
                        mainHandler.postDelayed(runnable, 150L)
                    }
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        page.addView(searchField, LinearLayout.LayoutParams(-1, dp(44)))

        val filters = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val filterScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filters)
        }
        Filter.entries.forEach { filter ->
            filters.addView(filterButton(filter))
        }
        page.addView(filterScroll, vertical(8))

        itemsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }
        page.addView(itemsContainer)
        statusLabel = text("就绪", 12, R.color.text_secondary).apply {
            gravity = Gravity.CENTER
        }
        page.addView(statusLabel, vertical(8))
        attachDragTargets(scroll)
    }

    private fun filterButton(filter: Filter): Button = Button(this).apply {
        removeElevation()
        isAllCaps = false
        text = filter.label
        textSize = 12f
        minHeight = dp(36)
        minimumHeight = dp(36)
        setPadding(dp(14), 0, dp(14), 0)
        setTextColor(color(if (selectedFilter == filter) R.color.accent else R.color.text_secondary))
        background = rounded(
            if (selectedFilter == filter) R.color.accent_soft else R.color.surface_page,
            if (selectedFilter == filter) R.color.accent else R.color.border_normal,
            20
        )
        setOnClickListener {
            selectedFilter = filter
            statusLockedUntilMs = 0L
            val parent = this.parent as? LinearLayout ?: return@setOnClickListener
            parent.removeAllViews()
            Filter.entries.forEach { parent.addView(filterButton(it)) }
            renderItems()
        }
        layoutParams = LinearLayout.LayoutParams(-2, dp(36)).apply {
            marginEnd = dp(8)
        }
    }

    private fun onRefreshClicked() {
        val now = System.currentTimeMillis()
        syncClickTimestamps.removeAll { now - it > 3_000L }
        syncClickTimestamps.add(now)
        if (syncClickTimestamps.size >= 3) {
            syncClickTimestamps.clear()
            showSyncOptionsDialog()
            return
        }
        refresh(limit = RelayConfig.DEFAULT_SYNC_LIMIT, ignoreDismissed = false)
    }

    private fun showSyncOptionsDialog() {
        val limit = RelayConfig.DEFAULT_SYNC_LIMIT
        val options = arrayOf(
            "⚡ 强行同步（拉取最近 $limit 条，无视防回溯）",
            "🗄 彻底同步（同步全部数据库，无视防回溯）",
            "关闭"
        )
        AlertDialog.Builder(this)
            .setTitle("同步选项")
            .setItems(options) { dialog, which ->
                when (which) {
                    0 -> refresh(limit = limit, ignoreDismissed = true)
                    1 -> refresh(limit = null, ignoreDismissed = true)
                    else -> dialog.dismiss()
                }
            }
            .show()
    }

    private fun refresh(
        limit: Int? = RelayConfig.DEFAULT_SYNC_LIMIT,
        ignoreDismissed: Boolean = false
    ) {
        val loadingLabel = when {
            ignoreDismissed && limit == null -> "正在清除防回溯并彻底同步全部数据库…"
            ignoreDismissed -> "正在强行同步最近 ${limit ?: RelayConfig.DEFAULT_SYNC_LIMIT} 条…"
            limit == null -> "正在同步全部数据…"
            else -> "正在同步最近 $limit 条…"
        }
        statusLockedUntilMs = SystemClock.uptimeMillis() + 3_000L
        statusLabel?.text = loadingLabel
        progress?.visibility = View.VISIBLE
        syncExecutor.execute {
            try {
                val api = api()
                val response = api.listItemsResponse(limit)
                val result = RelayRepo.syncFromServer(
                    this,
                    response,
                    limit = limit,
                    ignoreDismissed = ignoreDismissed
                )
                result.removedIds.forEach { RelayNotifications.cancelItem(this, it) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (result.changed) {
                        loadLocalItems()
                        renderItems(updateStatus = false)
                    }
                    val listenerRunning = RelayConfig.isListenerRunning(this)
                    serverLabel?.text = if (listenerRunning) {
                        "实时监听中 · ${serverHost()} · 服务端 ${result.total} 项"
                    } else {
                        "已同步 · ${serverHost()} · 服务端 ${result.total} 项"
                    }
                    connectionDot?.background = dot(R.color.success)
                    val doneLabel = when {
                        ignoreDismissed && limit == null ->
                            "已彻底同步全部 · 本地 ${result.localCount} 项（服务端 ${result.total} 项）"
                        ignoreDismissed ->
                            "已强行同步最近 ${limit ?: RelayConfig.DEFAULT_SYNC_LIMIT} 条 · 本地 ${result.localCount} 项"
                        limit == null ->
                            "已同步全部 · 本地 ${result.localCount} 项"
                        else ->
                            "已同步最近 $limit 条 · 本地 ${result.localCount} 项（服务端 ${result.total} 项）"
                    }
                    statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                    statusLabel?.text = doneLabel
                    progress?.visibility = View.GONE
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    serverLabel?.text = "连接失败 · ${serverHost()}"
                    connectionDot?.background = dot(R.color.danger)
                    statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                    statusLabel?.text = error.message ?: "同步失败"
                    progress?.visibility = View.GONE
                }
            }
        }
    }

    private fun renderItems(updateStatus: Boolean = true) {
        val container = itemsContainer ?: return
        container.removeAllViews()
        val visible = items.filter { item ->
            val matchesFilter = when (selectedFilter) {
                Filter.ALL -> true
                Filter.TEXT -> item.type == "text"
                Filter.IMAGES -> item.isImage
                Filter.FILES -> item.type == "file" && !item.isImage
            }
            val query = searchQuery
            matchesFilter && (query.isBlank() ||
                item.text?.contains(query, ignoreCase = true) == true ||
                item.name?.contains(query, ignoreCase = true) == true)
        }
        if (visible.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(30), dp(20), dp(30))
                background = rounded(R.color.surface_card, R.color.border_normal, 16)
            }
            empty.addView(text(if (items.isEmpty()) "中转站暂时为空" else "没有匹配的项目",
                14, R.color.text_secondary, true))
            empty.addView(text("发送文本或上传文件后会显示在这里", 12, R.color.text_hint)
                .apply { gravity = Gravity.CENTER })
            container.addView(empty, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(3), dp(4), dp(3), dp(4))
            })
            if (updateStatus) {
                statusLabel?.text = if (items.isEmpty()) "点击右上角刷新同步内容" else "共 0 项"
            }
            return
        }
        val columns = List(2) {
            LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        }
        val columnHeights = intArrayOf(0, 0)
        visible.forEach { item ->
            val column = if (columnHeights[0] <= columnHeights[1]) 0 else 1
            columns[column].addView(itemCard(item), vertical(6))
            columnHeights[column] += estimateCardHeight(item) + 6
        }
        container.addView(columns[0], LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginEnd = dp(3)
        })
        container.addView(columns[1], LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(3)
        })
        if (updateStatus) {
            statusLabel?.text = "共 ${visible.size} 项"
        }
    }

    private fun estimateCardHeight(item: RelayItem): Int {
        if (item.isImage) return 192
        if (item.type != "text") return if ((item.name?.length ?: 0) > 22) 120 else 106

        val columnWidth = (resources.displayMetrics.widthPixels /
            resources.displayMetrics.density - 42) / 2
        val charsPerLine = ((columnWidth - 20) / 6).toInt().coerceAtLeast(8)
        val lines = item.text.orEmpty().split('\n').sumOf { line ->
            ((line.length + charsPerLine - 1) / charsPerLine).coerceAtLeast(1)
        }.coerceIn(1, 4)
        return 70 + lines * 15
    }

    private fun itemCard(item: RelayItem): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(9), dp(10), dp(8))
            background = rounded(R.color.surface_card, R.color.border_normal, 14)
        }
        val heading = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val badge = if (item.type == "text") "文本" else if (item.isImage) "图片" else "文件"
        heading.addView(text(badge, 10, R.color.accent, true), LinearLayout.LayoutParams(-2, -2))
        heading.addView(text(formatDate(item), 9, R.color.text_hint).apply {
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(heading)

        if (item.isImage) {
            val previewFrame = FrameLayout(this).apply {
                background = rounded(R.color.surface_card_alt, R.color.border_normal, 12)
                foreground = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setCornerRadius(dp(12).toFloat())
                    setStroke(dp(1), color(R.color.border_normal))
                }
                clipToOutline = true
                clipChildren = true
                clipToPadding = true
            }
            val preview = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                tag = item.id
            }
            previewFrame.addView(preview, FrameLayout.LayoutParams(-1, -1))
            card.addView(previewFrame, LinearLayout.LayoutParams(-1, dp(104)).apply {
                topMargin = dp(7)
            })
            loadThumbnail(item, preview)
            card.addView(text(item.name ?: item.text ?: "图片", 11, R.color.text_primary, true).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }, vertical(5))
        } else if (item.type == "text") {
            val content = text(item.text.orEmpty(), 12, R.color.text_primary).apply {
                maxLines = 4
                ellipsize = android.text.TextUtils.TruncateAt.END
                setOnClickListener { showText(item.text.orEmpty()) }
            }
            card.addView(content, vertical(7))
        } else {
            val fileRow = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            fileRow.addView(text("▤", 19, R.color.accent, true))
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            info.addView(text(item.name ?: "文件", 11, R.color.text_primary, true).apply {
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            info.addView(text(formatSize(item.size), 10, R.color.text_secondary), vertical(2))
            fileRow.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = dp(8)
            })
            card.addView(fileRow)
        }

        val actions = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        if (item.type == "text") {
            actions.addView(smallButton("复制") { copyText(item.text.orEmpty()) })
        } else {
            actions.addView(smallButton("下载") { chooseDownload(item) })
        }
        actions.addView(smallButton("删除", R.color.danger) { confirmDelete(item) })
        card.addView(actions)
        attachDragTargets(card)
        return card
    }

    private fun loadThumbnail(item: RelayItem, target: ImageView) {
        thumbnailCache.get(item.id)?.let { cached ->
            target.setImageBitmap(cached)
            return
        }
        val reqWidth = ((resources.displayMetrics.widthPixels - dp(42)) / 2).coerceAtLeast(dp(120))
        val reqHeight = dp(104)
        thumbExecutor.execute {
            if (isFinishing || isDestroyed) return@execute
            try {
                val localBytes = RelayRepo.getThumbnailBlob(this, item.id)
                val bytes = localBytes ?: if (item.isLocal) {
                    null
                } else {
                    api().thumbnail(item).also {
                        RelayRepo.saveThumbnailBlob(this, item.id, it)
                    }
                }
                val bitmap = bytes?.let { decodeSampledBitmap(it, reqWidth, reqHeight) }
                if (bitmap != null) thumbnailCache.put(item.id, bitmap)
                runOnUiThread {
                    if (target.tag == item.id && bitmap != null) target.setImageBitmap(bitmap)
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (target.tag == item.id) target.setImageResource(android.R.drawable.ic_menu_gallery)
                }
            }
        }
    }

    private fun decodeSampledBitmap(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var inSampleSize = 1
        while (opts.outWidth / inSampleSize > reqWidth * 2 ||
            opts.outHeight / inSampleSize > reqHeight * 2
        ) {
            inSampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun sendText(value: String) {
        perform("发送中…") { api().sendText(value) }
    }

    private fun handleDragEvent(event: DragEvent): Boolean = when (event.action) {
        DragEvent.ACTION_DRAG_STARTED -> {
            val description = event.clipDescription
            description == null || description.mimeTypeCount > 0
        }
        DragEvent.ACTION_DRAG_ENTERED -> {
            statusLabel?.text = "松开放入文本或文件"
            true
        }
        DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> {
            statusLabel?.text = "拖放文本或文件即可快速发送"
            true
        }
        DragEvent.ACTION_DROP -> handleDroppedContent(event)
        else -> true
    }

    private fun handleDroppedContent(event: DragEvent): Boolean {
        val clip = event.clipData ?: return false
        val uris = linkedSetOf<Uri>()
        val texts = mutableListOf<String>()
        for (index in 0 until clip.itemCount) {
            val item = clip.getItemAt(index)
            var foundUri = false
            item.uri?.takeIf(::isReadableUri)?.let {
                uris.add(it)
                foundUri = true
            }
            item.intent?.data?.takeIf(::isReadableUri)?.let {
                uris.add(it)
                foundUri = true
            }
            item.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
                val uri = Uri.parse(value)
                if (isReadableUri(uri)) {
                    uris.add(uri)
                    foundUri = true
                } else {
                    texts.add(value)
                }
            }
            if (!foundUri) {
                item.coerceToText(this)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { fallback ->
                    val uri = Uri.parse(fallback)
                    if (isReadableUri(uri)) uris.add(uri) else texts.add(fallback)
                }
            }
        }
        if (uris.isEmpty() && texts.isEmpty()) return false

        val permissions = if (uris.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            requestDragAndDropPermissions(event)
        } else null
        val sharedText = texts.takeIf { it.isNotEmpty() }?.joinToString("\n")
        statusLabel?.text = "正在接收拖放内容…"
        perform("正在接收拖放内容…") {
            try {
                sharedText?.let { api().sendText(it) }
                uris.forEach { uri ->
                    val name = queryDisplayName(uri) ?: "dropped-${System.currentTimeMillis()}"
                    api().upload(contentResolver, uri, name, contentResolver.getType(uri))
                }
            } finally {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) permissions?.release()
            }
        }
        return true
    }

    private fun isReadableUri(uri: Uri): Boolean =
        uri.scheme == "content" || uri.scheme == "file"

    private fun attachDragTargets(view: View) {
        view.setOnDragListener { _, event -> handleDragEvent(event) }
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                attachDragTargets(view.getChildAt(index))
            }
        }
    }

    private fun submitText(editor: EditText) {
        val value = editor.text.toString().trim()
        if (value.isEmpty()) return
        editor.setText("")
        sendText(value)
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(editor.windowToken, 0)
    }

    private fun chooseFile() {
        waitingForSubActivity = true
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }, REQUEST_FILE)
    }

    private fun chooseImage() {
        waitingForSubActivity = true
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
        }, REQUEST_IMAGE)
    }

    private fun upload(uri: Uri) {
        val name = queryDisplayName(uri) ?: "upload-${System.currentTimeMillis()}"
        val mime = contentResolver.getType(uri)
        perform("上传中：$name") { api().upload(contentResolver, uri, name, mime) }
    }

    private fun chooseDownload(item: RelayItem) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownload = item
            waitingForSubActivity = true
            requestPermissions(
                arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQUEST_STORAGE_PERMISSION
            )
            return
        }
        saveDownload(item)
    }

    private fun saveDownload(item: RelayItem) {
        statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
        statusLabel?.text = "下载中：${item.name ?: "文件"}"
        progress?.visibility = View.VISIBLE
        thumbExecutor.execute {
            try {
                val cachedBytes = RelayRepo.getContentBlob(this, item.id)
                val folder = RelayDownloader.saveItem(this, item, api(), cachedBytes)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progress?.visibility = View.GONE
                    statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                    statusLabel?.text = "已保存至 $folder"
                    toast("已保存至 $folder")
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progress?.visibility = View.GONE
                    statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                    statusLabel?.text = error.message ?: "下载失败"
                    toast(error.message ?: "下载失败")
                }
            }
        }
    }

    private fun confirmDelete(item: RelayItem) {
        if (item.isLocal) {
            AlertDialog.Builder(this)
                .setTitle("删除本机中转")
                .setMessage("将移入本机回收站，14 天后彻底删除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("移入回收站") { _, _ ->
                    dismissLocalItem(item)
                }
                .show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("删除项目")
            .setMessage("可仅从本机隐藏（默认同步不会恢复，需强行/彻底同步），或从中转站彻底删除。")
            .setNeutralButton("仅删本地") { _, _ ->
                dismissLocalItem(item)
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("删除服务端") { _, _ ->
                perform("正在删除…") {
                    api().deleteItem(item.id)
                    RelayRepo.deleteItem(this, item.id)
                    RelayNotifications.cancelItem(this, item.id)
                }
            }
            .show()
    }

    private fun showTrashDialog() {
        syncExecutor.execute {
            val trashList = runCatching { RelayRepo.listTrash(this) }.getOrDefault(emptyList())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(12), dp(16), dp(8))
                }
                if (trashList.isEmpty()) {
                    container.addView(TextView(this).apply {
                        text = "本机回收站暂无内容（本机中转文件超过 3 天会进入此处，14 天后彻底删除）。"
                        textSize = 13f
                        setTextColor(color(R.color.text_secondary))
                    })
                } else {
                    val nowMs = System.currentTimeMillis()
                    trashList.forEach { entry ->
                        val remainDays = (((entry.trashExpiresAt - nowMs).coerceAtLeast(0L)) /
                            (24L * 60L * 60L * 1000L) + 1L).coerceAtMost(14L)
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(10), dp(8), dp(10), dp(8))
                            background = rounded(R.color.surface_card, R.color.border_normal, 12)
                        }
                        val infoCol = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                        }
                        val title = if (entry.item.type == "text") {
                            entry.item.text.orEmpty().replace('\n', ' ').take(40).ifBlank { "(文本)" }
                        } else {
                            entry.item.name ?: "(文件)"
                        }
                        infoCol.addView(TextView(this).apply {
                            text = title
                            textSize = 13f
                            setTypeface(typeface, Typeface.BOLD)
                            setTextColor(color(R.color.text_primary))
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        infoCol.addView(TextView(this).apply {
                            text = "剩余 ${remainDays} 天彻底删除"
                            textSize = 11f
                            setTextColor(color(R.color.text_hint))
                        })
                        row.addView(infoCol, LinearLayout.LayoutParams(0, -2, 1f))
                        val restoreBtn = smallButton("恢复") {
                            syncExecutor.execute {
                                RelayRepo.restoreFromTrash(this, entry.item.id)
                                runOnUiThread {
                                    container.removeView(row)
                                    loadLocalItems()
                                    renderItems(updateStatus = false)
                                    toast("已恢复至中转站（3天有效）")
                                }
                            }
                        }
                        row.addView(restoreBtn, LinearLayout.LayoutParams(-2, -2).apply {
                            marginStart = dp(6)
                        })
                        val delBtn = smallButton("彻底删除") {
                            syncExecutor.execute {
                                RelayRepo.deleteFromTrash(this, entry.item.id)
                                runOnUiThread {
                                    container.removeView(row)
                                    toast("已彻底删除")
                                }
                            }
                        }
                        row.addView(delBtn, LinearLayout.LayoutParams(-2, -2).apply {
                            marginStart = dp(4)
                        })
                        container.addView(row, LinearLayout.LayoutParams(-1, -2).apply {
                            bottomMargin = dp(8)
                        })
                    }
                }
                val scroll = android.widget.ScrollView(this).apply {
                    addView(container)
                }
                val builder = AlertDialog.Builder(this)
                    .setTitle("本机回收站 (${trashList.size})")
                    .setView(scroll)
                    .setNegativeButton("关闭", null)
                if (trashList.isNotEmpty()) {
                    builder.setNeutralButton("清空回收站") { _, _ ->
                        syncExecutor.execute {
                            RelayRepo.clearTrash(this)
                            runOnUiThread { toast("回收站已清空") }
                        }
                    }
                }
                builder.show()
            }
        }
    }

    private fun confirmClearAll() {
        AlertDialog.Builder(this)
            .setTitle("清空记录")
            .setMessage("可仅清空本机缓存（中转站仍保留），或彻底清空服务器上的全部内容。")
            .setNeutralButton("仅清本地") { _, _ ->
                dismissAllLocalItems()
            }
            .setNegativeButton("取消", null)
            .setPositiveButton("清空中转站") { _, _ ->
                perform("正在清空…") {
                    api().clearItems()
                    RelayRepo.clearAll(this)
                    RelayNotifications.cancelAllIncoming(this)
                }
            }
            .show()
    }

    private fun dismissLocalItem(item: RelayItem) {
        statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
        statusLabel?.text = "正在删除本地记录…"
        syncExecutor.execute {
            RelayRepo.dismissItem(this, item.id)
            RelayNotifications.cancelItem(this, item.id)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                loadLocalItems()
                renderItems(updateStatus = false)
                statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                statusLabel?.text = "已删除本地记录（中转站仍保留）"
            }
        }
    }

    private fun dismissAllLocalItems() {
        statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
        statusLabel?.text = "正在清空本地记录…"
        syncExecutor.execute {
            RelayRepo.dismissAllLocal(this)
            RelayNotifications.cancelAllIncoming(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                loadLocalItems()
                renderItems(updateStatus = false)
                statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                statusLabel?.text = "已清空本地记录（中转站仍保留）"
            }
        }
    }

    private fun showSettings() {
        val field = EditText(this).apply {
            setText(baseUrl())
            hint = "http://192.168.1.100:8787"
            setSingleLine(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val wrapper = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field, FrameLayout.LayoutParams(-1, dp(48)))
        }
        AlertDialog.Builder(this)
            .setTitle("服务器地址")
            .setMessage("输入 RelayDrop 局域网服务器的 HTTP 地址")
            .setView(wrapper)
            .setNegativeButton("取消", null)
            .setNeutralButton("恢复默认") { _, _ ->
                RelayConfig.setBaseUrl(this, RelayConfig.DEFAULT_URL)
                refresh(limit = RelayConfig.DEFAULT_SYNC_LIMIT, ignoreDismissed = false)
            }
            .setPositiveButton("保存") { _, _ ->
                val value = field.text.toString().trim().trimEnd('/')
                if (RelayConfig.isValidBaseUrl(value)) {
                    RelayConfig.setBaseUrl(this, value)
                    refresh(limit = RelayConfig.DEFAULT_SYNC_LIMIT, ignoreDismissed = false)
                } else {
                    toast("地址格式无效")
                }
            }
            .show()
    }

    private fun requestMediaReadPermissions() {
        waitingForSubActivity = true
        requestPermissions(
            FloatingShortcutHelper.requiredMediaReadPermissions(),
            REQUEST_MEDIA_PERMISSION
        )
    }

    private fun showFloatingShortcutMenu() {
        val hasOverlay = FloatingShortcutHelper.canDrawOverlays(this)
        val hasPasteService = RelayConfig.isPasteServiceEnabled(this)
        val hasMediaPerms = FloatingShortcutHelper.hasMediaReadPermissions(this)
        val currentLimit = RelayConfig.floatingLimit(this)
        val accentHex = RelayConfig.floatingAccentHex(this)
        val accentColor = RelayConfig.parseHexColor(accentHex) ?: color(R.color.accent)
        val localColorHex = RelayConfig.floatingLocalColorHex(this)
        val localColor = RelayConfig.parseHexColor(localColorHex) ?: color(R.color.floating_success)
        val isVerticalSplit = RelayConfig.isFloatingVerticalSplit(this)

        lateinit var dialog: AlertDialog

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(6))
        }

        val quickGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(R.color.surface_card_alt, R.color.border_normal, 14)
        }
        quickGroup.addView(
            panelSettingRow(
                title = "开关悬浮面板",
                subtitle = if (hasOverlay || hasPasteService) {
                    "在当前屏幕上显示或收起悬浮窗"
                } else {
                    "需先开启悬浮窗或无障碍显示权限"
                },
                badgeText = if (hasOverlay || hasPasteService) "切换" else "去授权",
                badgeHighlighted = true,
                onClick = {
                    dialog.dismiss()
                    if (!FloatingShortcutHelper.canDrawOverlays(this) &&
                        !RelayConfig.isPasteServiceEnabled(this)
                    ) {
                        waitingForSubActivity = true
                        toast("请先授予悬浮窗权限")
                        FloatingShortcutHelper.openOverlayPermissionSettings(this)
                    } else {
                        FloatingPanelService.toggle(this)
                    }
                }
            )
        )
        quickGroup.addView(panelRowDivider())
        quickGroup.addView(
            panelSettingRow(
                title = "添加到主屏幕",
                subtitle = "固定快捷开关图标到桌面",
                badgeText = "创建",
                onClick = {
                    dialog.dismiss()
                    waitingForSubActivity = true
                    FloatingShortcutHelper.requestPinShortcut(this)
                }
            )
        )
        body.addView(quickGroup, LinearLayout.LayoutParams(-1, -2))

        body.addView(panelSectionTitle("显示与外观"))
        val appearanceGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(R.color.surface_card_alt, R.color.border_normal, 14)
        }
        appearanceGroup.addView(
            panelSettingRow(
                title = "展示条数",
                subtitle = "各分类共享的最近条目上限",
                badgeText = "近 $currentLimit 条",
                onClick = {
                    dialog.dismiss()
                    showFloatingLimitDialog()
                }
            )
        )
        appearanceGroup.addView(panelRowDivider())
        appearanceGroup.addView(
            panelSettingRow(
                title = "面板配色",
                subtitle = "自定义边框与强调元素颜色",
                badgeText = accentHex ?: "默认",
                swatchColor = accentColor,
                onClick = {
                    dialog.dismiss()
                    showFloatingAccentColorDialog()
                }
            )
        )
        appearanceGroup.addView(panelRowDivider())
        appearanceGroup.addView(
            panelSettingRow(
                title = "本机中转颜色",
                subtitle = "自定义拖放存入本机中转的高亮颜色",
                badgeText = localColorHex ?: "默认",
                swatchColor = localColor,
                onClick = {
                    dialog.dismiss()
                    showFloatingLocalColorDialog()
                }
            )
        )
        appearanceGroup.addView(panelRowDivider())
        appearanceGroup.addView(
            panelSettingRow(
                title = "拖放分区方式",
                subtitle = if (isVerticalSplit) {
                    "按悬浮窗高度上下对称：上部服务器，下部本机"
                } else {
                    "按悬浮窗宽度左右对称：左侧本机，右侧服务器"
                },
                badgeText = if (isVerticalSplit) "上下对称" else "左右对称",
                onClick = {
                    dialog.dismiss()
                    showFloatingSplitModeDialog()
                }
            )
        )
        body.addView(appearanceGroup, LinearLayout.LayoutParams(-1, -2))

        body.addView(panelSectionTitle("权限与支持"))
        val permissionGroup = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(R.color.surface_card_alt, R.color.border_normal, 14)
        }
        permissionGroup.addView(
            panelSettingRow(
                title = "悬浮窗权限",
                subtitle = "允许在其他应用上层显示",
                badgeText = if (hasOverlay) "已开启" else "去开启",
                badgeActive = hasOverlay,
                onClick = {
                    dialog.dismiss()
                    waitingForSubActivity = true
                    FloatingShortcutHelper.openOverlayPermissionSettings(this)
                }
            )
        )
        permissionGroup.addView(panelRowDivider())
        permissionGroup.addView(
            panelSettingRow(
                title = "相册拖入读取",
                subtitle = "支持从系统相册直接拖入图片或视频",
                badgeText = if (hasMediaPerms) "已授予" else "去授权",
                badgeActive = hasMediaPerms,
                onClick = {
                    dialog.dismiss()
                    requestMediaReadPermissions()
                }
            )
        )
        permissionGroup.addView(panelRowDivider())
        permissionGroup.addView(
            panelSettingRow(
                title = "无障碍增强（拖入 & 直贴）",
                subtitle = "开启后：悬浮窗支持三星智能拖放直拖，长按文字支持自动粘贴",
                badgeText = if (hasPasteService) "已开启" else "去开启",
                badgeActive = hasPasteService,
                onClick = {
                    dialog.dismiss()
                    waitingForSubActivity = true
                    FloatingShortcutHelper.openAccessibilitySettings(this)
                }
            )
        )
        body.addView(permissionGroup, LinearLayout.LayoutParams(-1, -2))

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("悬浮面板")
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .create()
        dialog.show()
    }

    private fun panelSectionTitle(label: String): TextView =
        text(label, 11, R.color.text_hint, true).apply {
            setPadding(dp(4), dp(14), dp(4), dp(6))
        }

    private fun panelRowDivider(): View = View(this).apply {
        setBackgroundColor(color(R.color.border_normal))
        alpha = 0.55f
        layoutParams = LinearLayout.LayoutParams(-1, 1).apply {
            marginStart = dp(14)
            marginEnd = dp(14)
        }
    }

    private fun panelSettingRow(
        title: String,
        subtitle: String,
        badgeText: String,
        badgeActive: Boolean = false,
        badgeHighlighted: Boolean = false,
        swatchColor: Int? = null,
        onClick: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setOnClickListener { onClick() }
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        info.addView(text(title, 14, R.color.text_primary, true))
        info.addView(text(subtitle, 11, R.color.text_secondary), vertical(2))
        row.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginEnd = dp(10)
        })

        val badgeFill: Int
        val badgeStroke: Int
        val badgeTextColor: Int
        when {
            badgeHighlighted -> {
                badgeFill = color(R.color.accent)
                badgeStroke = color(R.color.accent)
                badgeTextColor = Color.WHITE
            }
            badgeActive -> {
                badgeFill = color(R.color.accent_soft)
                badgeStroke = color(R.color.success)
                badgeTextColor = color(R.color.success)
            }
            else -> {
                badgeFill = color(R.color.surface_card)
                badgeStroke = color(R.color.border_normal)
                badgeTextColor = color(R.color.text_secondary)
            }
        }

        val badge = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = GradientDrawable().apply {
                setColor(badgeFill)
                setCornerRadius(dp(9).toFloat())
                setStroke(dp(1), badgeStroke)
            }
        }
        if (swatchColor != null) {
            badge.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(swatchColor)
                    setStroke(dp(1), color(R.color.border_normal))
                }
            }, LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(5)
            })
        }
        badge.addView(TextView(this).apply {
            text = badgeText
            textSize = 11.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(badgeTextColor)
            setSingleLine(true)
        })
        row.addView(badge, LinearLayout.LayoutParams(-2, -2))
        return row
    }

    private fun updateAccentButtonUi() {
        val customColor = RelayConfig.parseHexColor(RelayConfig.floatingAccentHex(this))
        accentButton?.setTextColor(customColor ?: color(R.color.text_secondary))
    }

    private fun showFloatingAccentColorDialog() {
        showHexColorDialog(
            title = "悬浮窗文字/边框颜色",
            message = "输入十六进制颜色代码（#RGB、#RRGGBB 或 #AARRGGBB），控制悬浮窗强调文字与边框颜色",
            currentHex = RelayConfig.floatingAccentHex(this).orEmpty(),
            defaultColor = color(R.color.accent),
            presets = listOf("#1E88E5", "#E55353", "#26A69A", "#F59E0B", "#8B5CF6", "#EC4899"),
            resetToast = "已恢复悬浮窗默认配色",
            saveToastPrefix = "已更新悬浮窗配色"
        ) { hex ->
            RelayConfig.setFloatingAccentHex(this, hex)
            updateAccentButtonUi()
        }
    }

    private fun showFloatingLocalColorDialog() {
        showHexColorDialog(
            title = "本机中转颜色",
            message = "输入十六进制颜色代码（#RGB、#RRGGBB 或 #AARRGGBB），控制拖放至本机中转区域时的高亮颜色",
            currentHex = RelayConfig.floatingLocalColorHex(this).orEmpty(),
            defaultColor = color(R.color.floating_success),
            presets = listOf("#1E7E53", "#64D29B", "#1E88E5", "#F59E0B", "#8B5CF6", "#EC4899"),
            resetToast = "已恢复本机中转默认颜色",
            saveToastPrefix = "已更新本机中转颜色"
        ) { hex ->
            RelayConfig.setFloatingLocalColorHex(this, hex)
        }
    }

    private fun showHexColorDialog(
        title: String,
        message: String,
        currentHex: String,
        defaultColor: Int,
        presets: List<String>,
        resetToast: String,
        saveToastPrefix: String,
        onApplyHex: (String?) -> Unit
    ) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), 0)
        }

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val previewSwatch = View(this)
        val applyPreview: (Int) -> Unit = { c ->
            previewSwatch.background = GradientDrawable().apply {
                setColor(c)
                setCornerRadius(dp(8).toFloat())
                setStroke(dp(1), color(R.color.border_normal))
            }
        }
        applyPreview(RelayConfig.parseHexColor(currentHex) ?: defaultColor)
        inputRow.addView(previewSwatch, LinearLayout.LayoutParams(dp(30), dp(30)))

        val field = EditText(this).apply {
            setText(currentHex)
            setSelection(text.length)
            hint = "如 #FF6B6B 或 #00BFA5（留空默认）"
            textSize = 14f
            setSingleLine(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val parsed = RelayConfig.parseHexColor(s?.toString())
                    applyPreview(parsed ?: defaultColor)
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        inputRow.addView(field, LinearLayout.LayoutParams(0, dp(48), 1f).apply {
            marginStart = dp(10)
        })
        container.addView(inputRow)

        val presetsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        presets.forEach { hex ->
            val parsed = Color.parseColor(hex)
            val swatch = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(parsed)
                    setStroke(dp(1), color(R.color.border_normal))
                }
                setOnClickListener {
                    field.setText(hex)
                    field.setSelection(hex.length)
                }
            }
            presetsRow.addView(swatch, LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                marginEnd = dp(10)
            })
        }
        container.addView(presetsRow)

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setView(container)
            .setNegativeButton("取消", null)
            .setNeutralButton("恢复默认") { _, _ ->
                onApplyHex(null)
                toast(resetToast)
            }
            .setPositiveButton("保存") { _, _ ->
                val raw = field.text.toString().trim()
                if (raw.isEmpty()) {
                    onApplyHex(null)
                    toast(resetToast)
                } else {
                    val normalized = RelayConfig.normalizeHexColor(raw)
                    if (normalized == null) {
                        toast("颜色代码无效（示例：#1E88E5）")
                    } else {
                        onApplyHex(normalized)
                        toast("$saveToastPrefix $normalized")
                    }
                }
            }
            .show()
    }

    private fun showFloatingLimitDialog() {
        val current = RelayConfig.floatingLimit(this)
        val field = EditText(this).apply {
            setText(current.toString())
            setSelection(text.length)
            hint = "请输入 ${RelayConfig.MIN_FLOATING_LIMIT} ~ ${RelayConfig.MAX_FLOATING_LIMIT}（默认 ${RelayConfig.DEFAULT_FLOATING_LIMIT}）"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val wrapper = FrameLayout(this).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(field, FrameLayout.LayoutParams(-1, dp(48)))
        }
        AlertDialog.Builder(this)
            .setTitle("悬浮窗显示条数")
            .setMessage("设置悬浮面板最多展示的最近总条数（所有分类共享该总数，${RelayConfig.MIN_FLOATING_LIMIT}~${RelayConfig.MAX_FLOATING_LIMIT}）")
            .setView(wrapper)
            .setNegativeButton("取消", null)
            .setNeutralButton("恢复默认 (${RelayConfig.DEFAULT_FLOATING_LIMIT})") { _, _ ->
                RelayConfig.setFloatingLimit(this, RelayConfig.DEFAULT_FLOATING_LIMIT)
                toast("悬浮窗将仅展示最近 ${RelayConfig.DEFAULT_FLOATING_LIMIT} 条")
            }
            .setPositiveButton("保存") { _, _ ->
                val parsed = field.text.toString().trim().toIntOrNull()
                if (parsed == null || parsed !in RelayConfig.MIN_FLOATING_LIMIT..RelayConfig.MAX_FLOATING_LIMIT) {
                    toast("请输入 ${RelayConfig.MIN_FLOATING_LIMIT} ~ ${RelayConfig.MAX_FLOATING_LIMIT} 的整数")
                } else {
                    RelayConfig.setFloatingLimit(this, parsed)
                    toast("悬浮窗将仅展示最近 $parsed 条")
                }
            }
            .show()
    }

    private fun showFloatingSplitModeDialog() {
        val isVertical = RelayConfig.isFloatingVerticalSplit(this)
        val options = arrayOf(
            "左右对称（左侧本机中转 · 右侧服务器中转）",
            "上下对称（上部服务器中转 · 下部本机中转）"
        )
        AlertDialog.Builder(this)
            .setTitle("悬浮窗拖放分区")
            .setSingleChoiceItems(options, if (isVertical) 1 else 0) { dialog, which ->
                val mode = if (which == 1) {
                    RelayConfig.FLOATING_SPLIT_VERTICAL
                } else {
                    RelayConfig.FLOATING_SPLIT_HORIZONTAL
                }
                RelayConfig.setFloatingSplitMode(this, mode)
                toast(if (which == 1) "已切换为上下对称分区（上部服务器 / 下部本机）" else "已切换为左右对称分区（左侧本机 / 右侧服务器）")
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showText(value: String) {
        AlertDialog.Builder(this)
            .setMessage(value)
            .setPositiveButton("复制") { _, _ -> copyText(value) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun copyText(value: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("RelayDrop", value))
        toast("已复制")
    }

    private fun perform(label: String, action: () -> Any?) {
        statusLockedUntilMs = SystemClock.uptimeMillis() + 3_000L
        statusLabel?.text = label
        progress?.visibility = View.VISIBLE
        syncExecutor.execute {
            try {
                action()
                val response = api().listItemsResponse(RelayConfig.DEFAULT_SYNC_LIMIT)
                val result = RelayRepo.syncFromServer(
                    this,
                    response,
                    limit = RelayConfig.DEFAULT_SYNC_LIMIT,
                    ignoreDismissed = false
                )
                result.removedIds.forEach { RelayNotifications.cancelItem(this, it) }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (result.changed) {
                        loadLocalItems()
                        renderItems(updateStatus = false)
                    }
                    statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                    statusLabel?.text = "操作成功 · 本地 ${result.localCount} 项"
                    progress?.visibility = View.GONE
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    statusLockedUntilMs = SystemClock.uptimeMillis() + 2_500L
                    statusLabel?.text = error.message ?: "操作失败"
                    progress?.visibility = View.GONE
                    toast(error.message ?: "操作失败")
                }
            }
        }
    }

    private fun loadLocalItems() {
        items.clear()
        items.addAll(RelayRepo.listItems(this))
    }

    private fun ensureBackgroundListener() {
        if (!RelayConfig.isListenerEnabled(this)) {
            updateListenerStatusUi()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            waitingForSubActivity = true
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATION_PERMISSION
            )
            return
        }
        RelayListenerService.start(this)
        updateListenerStatusUi()
    }

    private fun toggleBackgroundListener() {
        val next = !RelayConfig.isListenerEnabled(this)
        RelayConfig.setListenerEnabled(this, next)
        if (next) {
            ensureBackgroundListener()
            toast("已开启后台广播接收")
        } else {
            RelayListenerService.stop(this)
            updateListenerStatusUi()
            toast("已暂停后台广播接收")
        }
    }

    private fun updateListenerStatusUi() {
        val enabled = RelayConfig.isListenerEnabled(this)
        val running = RelayConfig.isListenerRunning(this)
        if (enabled && running) {
            serverLabel?.text = "实时监听中 · ${serverHost()}"
            connectionDot?.background = dot(R.color.success)
            listenerToggleButton?.text = "暂停监听"
        } else if (enabled) {
            serverLabel?.text = "正在启动监听… · ${serverHost()}"
            connectionDot?.background = dot(R.color.accent)
            listenerToggleButton?.text = "暂停监听"
        } else {
            serverLabel?.text = "监听已暂停 · ${serverHost()}"
            connectionDot?.background = dot(R.color.text_hint)
            listenerToggleButton?.text = "开启监听"
        }
    }

    private fun api(): RelayApi = RelayConfig.api(this)

    private fun baseUrl(): String = RelayConfig.baseUrl(this)

    private fun serverHost(): String = RelayConfig.serverHost(this)

    private fun queryDisplayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }

    private fun actionButton(label: String, description: String, action: () -> Unit): TextView =
        text(label, 22, R.color.text_secondary).apply {
            contentDescription = description
            gravity = Gravity.CENTER
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }

    private fun primaryButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            removeElevation()
            text = label
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp(20), 0, dp(20), 0)
            background = rounded(R.color.accent, R.color.accent, 12)
            setOnClickListener { action() }
        }

    private fun secondaryButton(label: String, action: () -> Unit): Button =
        Button(this).apply {
            removeElevation()
            text = label
            isAllCaps = false
            textSize = 13f
            setTextColor(color(R.color.text_primary))
            background = rounded(R.color.surface_card, R.color.border_normal, 13)
            setOnClickListener { action() }
        }

    private fun smallButton(
        label: String,
        textColor: Int = R.color.text_secondary,
        action: () -> Unit
    ): Button = Button(this).apply {
        removeElevation()
        text = label
        isAllCaps = false
        textSize = 12f
        minHeight = dp(34)
        minimumHeight = dp(34)
        setPadding(dp(8), 0, dp(8), 0)
        setTextColor(color(textColor))
        background = rounded(R.color.surface_card, R.color.border_normal, 10)
        setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(-2, dp(34)).apply {
            marginStart = dp(6)
        }
    }

    private fun text(
        value: String,
        size: Int,
        colorId: Int,
        bold: Boolean = false
    ): TextView = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color(colorId))
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun rounded(fill: Int, stroke: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color(fill))
            setCornerRadius(dp(radius).toFloat())
            setStroke(dp(1), color(stroke))
        }

    private fun dot(colorId: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color(colorId))
    }

    private fun vertical(top: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun Button.removeElevation() {
        elevation = 0f
        translationZ = 0f
        stateListAnimator = null
    }

    private fun color(id: Int): Int = getColor(id)
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun formatDate(item: RelayItem): String {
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

    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_SHORT).show()

    companion object {
        const val EXTRA_REQUEST_MEDIA_PERMISSION = "request_media_permission"
        private const val REQUEST_FILE = 101
        private const val REQUEST_IMAGE = 102
        private const val REQUEST_STORAGE_PERMISSION = 104
        private const val REQUEST_NOTIFICATION_PERMISSION = 105
        private const val REQUEST_MEDIA_PERMISSION = 106
    }
}
