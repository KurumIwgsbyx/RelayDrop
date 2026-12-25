package com.gyrex.relaydrop

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import android.view.DragEvent
import android.view.WindowManager
import android.widget.FrameLayout
import java.io.InputStream
import java.util.Locale
import kotlin.math.roundToInt

internal data class DroppedDropSource(
    val name: String,
    val mime: String?,
    val pfd: ParcelFileDescriptor?,
    val stream: InputStream?
) {
    fun closeQuietly() {
        runCatching { pfd?.close() }
        runCatching { stream?.close() }
    }
}

internal data class ExtractedDropPayload(
    val sharedText: String?,
    val openedSources: List<DroppedDropSource>,
    val permissionDeniedCount: Int,
    val deniedMediaUri: Boolean,
    val deniedFileProviderUri: Boolean
)

internal object DropPayloadExtractor {
    fun extractAndOpen(context: Context, clip: ClipData): ExtractedDropPayload {
        val resolver = context.contentResolver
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
                val parsed = Uri.parse(value)
                if (isReadableUri(parsed)) {
                    uris.add(parsed)
                    foundUri = true
                } else {
                    texts.add(value)
                }
            }
            if (!foundUri) {
                item.coerceToText(context)?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { fallback ->
                    val parsed = Uri.parse(fallback)
                    if (isReadableUri(parsed)) uris.add(parsed) else texts.add(fallback)
                }
            }
        }

        val desc = clip.description
        val descMimes = (0 until desc.mimeTypeCount).joinToString { desc.getMimeType(it) }
        Log.d(
            FloatingDropProxyActivity.TAG,
            "Incoming drop clip count=${clip.itemCount} label=${desc.label} mimes=[$descMimes] extras=${desc.extras}"
        )

        val sharedText = texts.distinct().takeIf { it.isNotEmpty() }?.joinToString("\n")
        val openedSources = mutableListOf<DroppedDropSource>()
        var permissionDeniedCount = 0
        var deniedMediaUri = false
        var deniedFileProviderUri = false

        for (uri in uris) {
            val mime = runCatching { resolver.getType(uri) }.getOrNull()
            logIncomingUriMetadata(context, uri, mime)
            val name = queryDisplayName(context, uri)
                ?: "dropped-${System.currentTimeMillis()}.${extensionForMime(mime)}"
            try {
                val pfd = runCatching { resolver.openFileDescriptor(uri, "r") }
                    .getOrElse { err ->
                        if (err is SecurityException) throw err
                        null
                    }
                if (pfd != null) {
                    openedSources.add(DroppedDropSource(name, mime, pfd, null))
                } else {
                    val stream = resolver.openInputStream(uri)
                    if (stream != null) {
                        openedSources.add(DroppedDropSource(name, mime, null, stream))
                    }
                }
            } catch (sec: SecurityException) {
                permissionDeniedCount++
                Log.w(FloatingDropProxyActivity.TAG, "SecurityException reading uri=$uri: ${sec.message}")
                if (uri.authority == "media") {
                    deniedMediaUri = true
                } else {
                    deniedFileProviderUri = true
                }
            } catch (err: Exception) {
                Log.w(FloatingDropProxyActivity.TAG, "Failed opening uri=$uri: ${err.message}")
            }
        }

        return ExtractedDropPayload(
            sharedText = sharedText,
            openedSources = openedSources,
            permissionDeniedCount = permissionDeniedCount,
            deniedMediaUri = deniedMediaUri,
            deniedFileProviderUri = deniedFileProviderUri
        )
    }

    private fun logIncomingUriMetadata(context: Context, uri: Uri, mime: String?) {
        runCatching {
            val cols = mutableListOf<String>()
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    for (i in 0 until cursor.columnCount) {
                        val colName = cursor.getColumnName(i)
                        val value = runCatching { cursor.getString(i) }.getOrNull()
                        cols.add("$colName=$value")
                    }
                }
            }
            Log.d(
                FloatingDropProxyActivity.TAG,
                "Incoming uri=$uri mime=$mime cols=[${cols.joinToString()}]"
            )
        }.onFailure { err ->
            Log.d(
                FloatingDropProxyActivity.TAG,
                "Incoming uri=$uri mime=$mime queryErr=${err.javaClass.simpleName}:${err.message}"
            )
        }
    }

    fun isReadableUri(uri: Uri): Boolean =
        uri.scheme == "content" || uri.scheme == "file"

    fun queryDisplayName(context: Context, uri: Uri): String? =
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        }.getOrNull()

    fun extensionForMime(mime: String?): String = when (mime?.lowercase(Locale.ROOT)) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/bmp" -> "bmp"
        "image/heic" -> "heic"
        "video/mp4" -> "mp4"
        "video/quicktime" -> "mov"
        "video/x-matroska" -> "mkv"
        "audio/mpeg" -> "mp3"
        "audio/mp4", "audio/m4a" -> "m4a"
        "audio/wav", "audio/x-wav" -> "wav"
        "application/pdf" -> "pdf"
        "application/zip" -> "zip"
        "text/plain" -> "txt"
        else -> "bin"
    }
}

/**
 * Transparent fullscreen proxy Activity in :floating that temporarily takes over drop reception
 * from FloatingPanelService when a dragged item may hold private FileProvider URI grants requiring
 * Activity.requestDragAndDropPermissions(event).
 */
class FloatingDropProxyActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var receivedDragStarted = false
    private var finished = false

    private val watchdogRunnable = Runnable {
        if (!receivedDragStarted && !finished) {
            Log.d(TAG, "Proxy watchdog timeout waiting for DRAG_STARTED")
            finishProxy()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)
        activeInstance = this

        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.setDimAmount(0f)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        )

        val dropRect = Rect(
            intent.getIntExtra(EXTRA_LEFT, 0),
            intent.getIntExtra(EXTRA_TOP, 0),
            intent.getIntExtra(EXTRA_RIGHT, 0),
            intent.getIntExtra(EXTRA_BOTTOM, 0)
        )
        val marginPx = (18 * resources.displayMetrics.density).roundToInt()
        val exitRect = Rect(dropRect).apply {
            if (!isEmpty) inset(-marginPx, -marginPx)
        }
        val isPill = intent.getBooleanExtra(EXTRA_IS_PILL, false)
        val splitVertical = intent.getBooleanExtra(EXTRA_SPLIT_VERTICAL, false)

        val dropCanvas = FrameLayout(this)
        setContentView(dropCanvas)

        var lastHoverIsLocal: Boolean? = null

        fun isLocalDrop(screenX: Int, screenY: Int): Boolean {
            return if (splitVertical) {
                screenY >= (dropRect.top + dropRect.bottom) / 2f
            } else {
                screenX < (dropRect.left + dropRect.right) / 2f
            }
        }

        dropCanvas.setOnDragListener { view, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    receivedDragStarted = true
                    mainHandler.removeCallbacks(watchdogRunnable)
                    Log.d(TAG, "Proxy received DRAG_STARTED")
                    host?.setOverlayPassThrough(true)
                    true
                }
                DragEvent.ACTION_DRAG_LOCATION -> {
                    if (!exitRect.isEmpty) {
                        val origin = IntArray(2)
                        view.getLocationOnScreen(origin)
                        val screenX = origin[0] + event.x.roundToInt()
                        val screenY = origin[1] + event.y.roundToInt()
                        if (!exitRect.contains(screenX, screenY)) {
                            Log.d(TAG, "Proxy finger exited rect ($screenX,$screenY) vs $exitRect")
                            lastHoverIsLocal = null
                            host?.setDropHoverHighlight(false, false)
                            finishProxy()
                        } else {
                            val isLocal = isLocalDrop(screenX, screenY)
                            if (lastHoverIsLocal != isLocal) {
                                lastHoverIsLocal = isLocal
                                host?.setDropHoverHighlight(true, isLocal)
                            }
                        }
                    }
                    true
                }
                DragEvent.ACTION_DROP -> {
                    Log.d(TAG, "Proxy received ACTION_DROP")
                    val origin = IntArray(2)
                    view.getLocationOnScreen(origin)
                    val screenX = origin[0] + event.x.roundToInt()
                    val screenY = origin[1] + event.y.roundToInt()
                    val isLocal = if (!dropRect.isEmpty) {
                        isLocalDrop(screenX, screenY)
                    } else {
                        lastHoverIsLocal ?: false
                    }
                    val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        runCatching { requestDragAndDropPermissions(event) }.getOrNull()
                    } else null
                    Log.d(TAG, "Proxy requestDragAndDropPermissions granted=${perms != null}")
                    val payload = try {
                        val clip = event.clipData
                        if (clip != null) DropPayloadExtractor.extractAndOpen(this, clip) else null
                    } finally {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            runCatching { perms?.release() }
                        }
                    }
                    lastHoverIsLocal = null
                    host?.setDropHoverHighlight(false, false)
                    if (payload != null) {
                        host?.onProxyDroppedPayload(payload, isPill, isLocal)
                    }
                    finishProxy()
                    payload != null
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    Log.d(TAG, "Proxy received DRAG_ENDED result=${event.result}")
                    lastHoverIsLocal = null
                    host?.setDropHoverHighlight(false, false)
                    finishProxy()
                    true
                }
                else -> true
            }
        }

        mainHandler.postDelayed(watchdogRunnable, 650L)
    }

    override fun finish() {
        super.finish()
        disableTransitions()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(watchdogRunnable)
        if (activeInstance === this) {
            activeInstance = null
        }
        host?.setOverlayPassThrough(false)
        super.onDestroy()
    }

    private fun finishProxy() {
        if (finished) return
        finished = true
        mainHandler.removeCallbacks(watchdogRunnable)
        host?.setOverlayPassThrough(false)
        if (!isFinishing) {
            finish()
        }
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    internal interface Host {
        fun setOverlayPassThrough(passThrough: Boolean)
        fun setDropHoverHighlight(active: Boolean, isLocal: Boolean)
        fun onProxyDroppedPayload(payload: ExtractedDropPayload, isPill: Boolean, isLocal: Boolean)
    }

    companion object {
        const val TAG = "RelayDropDrag"
        const val EXTRA_LEFT = "left"
        const val EXTRA_TOP = "top"
        const val EXTRA_RIGHT = "right"
        const val EXTRA_BOTTOM = "bottom"
        const val EXTRA_IS_PILL = "is_pill"
        const val EXTRA_SPLIT_VERTICAL = "split_vertical"

        @Volatile
        internal var host: Host? = null

        @Volatile
        private var activeInstance: FloatingDropProxyActivity? = null

        fun isActive(): Boolean = activeInstance != null

        fun finishIfActive() {
            activeInstance?.finishProxy()
        }
    }
}
