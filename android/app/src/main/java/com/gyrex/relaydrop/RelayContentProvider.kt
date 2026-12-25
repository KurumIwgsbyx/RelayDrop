package com.gyrex.relaydrop

import android.content.ClipDescription
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.BaseColumns
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class RelayContentProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        context?.applicationContext?.let { appCtx ->
            runCatching {
                cacheExecutor.execute {
                    runCatching { maybePruneExpiredDragCache(appCtx, force = true) }
                }
            }
        }
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        val segments = uri.pathSegments
        if (segments.size == 2 && segments[0] == "clip") {
            val file = resolveClipFile(ctx, uri)
            val cols = projection ?: DEFAULT_FILE_COLUMNS
            if (file == null) {
                Log.d(
                    TAG,
                    "query clip missing caller=$callingPackage uri=$uri proj=${projection?.joinToString()}"
                )
                return MatrixCursor(cols)
            }
            val mime = getType(uri) ?: "image/png"
            Log.d(
                TAG,
                "query clip caller=$callingPackage uri=$uri cols=${cols.joinToString()} name=${file.name} size=${file.length()} mime=$mime data=${file.absolutePath}"
            )
            return buildFileCursor(
                cols = cols,
                displayName = file.name,
                size = file.length(),
                mime = mime,
                docId = "clip:${file.name}",
                filePath = file.absolutePath,
                lastModifiedMs = file.lastModified()
            )
        }
        if (segments.size == 3 && segments[0] == "drag") {
            val itemId = segments[1]
            val fallbackName = segments[2]
            val item = RelayStore.get(ctx).getItem(itemId)
            val cachedFile = item?.let { dragCacheFile(ctx, it) }
                ?.takeIf { it.isFile && it.length() > 0L }
            val cols = projection ?: DEFAULT_FILE_COLUMNS
            val displayName = item?.name?.takeIf { it.isNotBlank() } ?: fallbackName
            val size = cachedFile?.length() ?: item?.size?.takeIf { it > 0L } ?: 0L
            val mime = getType(uri) ?: "application/octet-stream"
            val modifiedMs = cachedFile?.lastModified() ?: System.currentTimeMillis()
            Log.d(
                TAG,
                "query drag caller=$callingPackage uri=$uri cols=${cols.joinToString()} name=$displayName size=$size mime=$mime cached=${cachedFile != null} data=${cachedFile?.absolutePath}"
            )
            return buildFileCursor(
                cols = cols,
                displayName = displayName,
                size = size,
                mime = mime,
                docId = "drag:$itemId",
                filePath = cachedFile?.absolutePath,
                lastModifiedMs = modifiedMs
            )
        }
        val store = RelayStore.get(ctx)
        maybePruneLocalLifecycle(ctx, force = false)
        val cursor = MatrixCursor(ITEM_COLUMNS)
        if (segments.size == 2 && segments[0] == "items") {
            store.getItem(segments[1])?.let { addRow(cursor, it) }
        } else if (segments.size == 1 && segments[0] == "items") {
            store.listItems().forEach { addRow(cursor, it) }
        }
        return cursor
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        val store = RelayStore.get(ctx)
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val result = Bundle()
        when (method) {
            METHOD_UPSERT_ITEM -> {
                val jsonStr = arg ?: return result
                val json = JSONObject(jsonStr)
                val item = RelayItem.fromJson(json)
                val thumb = extras?.getByteArray(KEY_THUMB)
                val content = extras?.getByteArray(KEY_CONTENT)
                val sourceUrl = extras?.getString(KEY_SOURCE_URL)
                store.upsertItem(item, thumb, content)
                ctx.contentResolver.notifyChange(ITEMS_URI, null)
                if (!item.isLocal && item.type != "text") {
                    enqueueAutoCache(ctx, item, sourceUrl)
                }
            }
            METHOD_ADD_LOCAL_STASH -> {
                val jsonStr = arg ?: return result
                val json = JSONObject(jsonStr)
                val parsed = RelayItem.fromJson(json)
                val nowMs = System.currentTimeMillis()
                val expiresAt = if (parsed.localExpiresAt > 0L) {
                    parsed.localExpiresAt
                } else {
                    nowMs + RelayConfig.LOCAL_STASH_TTL_MS
                }
                val item = parsed.copy(isLocal = true, localExpiresAt = expiresAt)
                val tempPath = extras?.getString(KEY_STASH_TEMP_PATH)
                var thumb = extras?.getByteArray(KEY_THUMB)
                var finalSize = item.size
                if (!tempPath.isNullOrBlank()) {
                    val tempFile = File(tempPath)
                    if (tempFile.isFile) {
                        val target = localStashFile(ctx, item.id)
                        target.parentFile?.mkdirs()
                        if (!tempFile.renameTo(target)) {
                            tempFile.copyTo(target, overwrite = true)
                            runCatching { tempFile.delete() }
                        }
                        finalSize = target.length()
                        if (thumb == null && item.isImage) {
                            thumb = buildLocalThumbnailBytes(target)
                        }
                    }
                }
                val finalItem = item.copy(size = finalSize)
                store.upsertItem(finalItem, thumb, null)
                ctx.contentResolver.notifyChange(ITEMS_URI, null)
                result.putBoolean(KEY_CACHE_READY, true)
            }
            METHOD_PRUNE_LOCAL_LIFECYCLE -> {
                val changed = pruneLocalLifecycleNow(ctx)
                result.putBoolean(KEY_SYNC_CHANGED, changed)
            }
            METHOD_LIST_TRASH -> {
                pruneLocalLifecycleNow(ctx)
                val trashItems = store.listTrash()
                val arr = JSONArray()
                trashItems.forEach { t ->
                    arr.put(JSONObject().apply {
                        put("id", t.item.id)
                        put("type", t.item.type)
                        t.item.text?.let { put("text", it) }
                        t.item.name?.let { put("name", it) }
                        put("size", t.item.size)
                        t.item.mime?.let { put("mime", it) }
                        t.item.createdAt?.let { put("created_at", it) }
                        put("ts", t.item.timestamp)
                        t.item.sender?.let { put("from", JSONObject().put("client", it)) }
                        put("is_local", true)
                        put("local_expires_at", t.item.localExpiresAt)
                        put("deleted_at", t.deletedAt)
                        put("trash_expires_at", t.trashExpiresAt)
                    })
                }
                result.putString(KEY_TRASH_JSON, arr.toString())
            }
            METHOD_RESTORE_TRASH -> {
                val id = arg.orEmpty()
                val restored = store.restoreFromTrash(id)
                if (restored) {
                    ctx.contentResolver.notifyChange(ITEMS_URI, null)
                }
                result.putBoolean(KEY_CACHE_READY, restored)
            }
            METHOD_DELETE_TRASH -> {
                val id = arg.orEmpty()
                val deleted = store.deleteFromTrash(id)
                deleteLocalStashFile(ctx, id)
                deleteDragCacheFiles(ctx, id)
                result.putBoolean(KEY_CACHE_READY, deleted)
            }
            METHOD_CLEAR_TRASH -> {
                val deletedIds = store.clearTrash()
                deletedIds.forEach { id ->
                    deleteLocalStashFile(ctx, id)
                    deleteDragCacheFiles(ctx, id)
                }
                result.putInt(KEY_SYNC_LOCAL_COUNT, deletedIds.size)
            }
            METHOD_REPLACE_ALL -> {
                val array = JSONArray(arg ?: "[]")
                val loaded = mutableListOf<RelayItem>()
                for (i in 0 until array.length()) {
                    val json = array.optJSONObject(i) ?: continue
                    if (json.optString("id").isNotBlank()) loaded.add(RelayItem.fromJson(json))
                }
                store.replaceAll(loaded)
                ctx.contentResolver.notifyChange(ITEMS_URI, null)
                maybePruneExpiredDragCache(ctx, force = false)
                loaded.filter { it.type != "text" }.forEach {
                    enqueueAutoCache(ctx, it, enforceItemAge = true)
                }
            }
            METHOD_SYNC_SERVER -> {
                val payloadPath = extras?.getString(KEY_PAYLOAD_FILE)
                val payloadText = if (!payloadPath.isNullOrBlank()) {
                    val file = File(payloadPath)
                    try {
                        file.readText(Charsets.UTF_8)
                    } finally {
                        file.delete()
                    }
                } else {
                    arg ?: "{}"
                }
                val rawLimit = extras?.getInt(KEY_SYNC_LIMIT, -1) ?: -1
                val limit = if (rawLimit > 0) rawLimit else null
                val ignoreDismissed = extras?.getBoolean(KEY_IGNORE_DISMISSED, false) ?: false
                val syncResult = store.syncFromServer(JSONObject(payloadText), limit, ignoreDismissed)
                syncResult.removedIds.forEach { deleteDragCacheFiles(ctx, it) }
                syncResult.permanentlyDeletedTrashIds.forEach { id ->
                    deleteLocalStashFile(ctx, id)
                    deleteDragCacheFiles(ctx, id)
                }
                maybePruneExpiredDragCache(ctx, force = false)
                if (syncResult.changed) {
                    ctx.contentResolver.notifyChange(ITEMS_URI, null)
                }
                store.listItems().filter { !it.isLocal && it.type != "text" }.forEach {
                    enqueueAutoCache(ctx, it, enforceItemAge = true)
                }
                result.putBoolean(KEY_SYNC_CHANGED, syncResult.changed)
                result.putInt(KEY_SYNC_ADDED, syncResult.addedCount)
                result.putInt(KEY_SYNC_UPDATED, syncResult.updatedCount)
                result.putStringArrayList(KEY_SYNC_REMOVED_IDS, ArrayList(syncResult.removedIds))
                result.putInt(KEY_SYNC_LOCAL_COUNT, syncResult.localCount)
                result.putInt(KEY_SYNC_SERVER_COUNT, syncResult.serverCount)
                result.putInt(KEY_SYNC_TOTAL, syncResult.total)
            }
            METHOD_DELETE_ITEM -> {
                val id = arg.orEmpty()
                deleteDragCacheFiles(ctx, id)
                if (store.deleteItem(id)) {
                    ctx.contentResolver.notifyChange(ITEMS_URI, null)
                }
            }
            METHOD_DISMISS_ITEM -> {
                val id = arg.orEmpty()
                deleteDragCacheFiles(ctx, id)
                if (store.dismissItem(id)) {
                    ctx.contentResolver.notifyChange(ITEMS_URI, null)
                }
            }
            METHOD_DISMISS_ALL -> {
                clearAllDragCache(ctx)
                if (store.dismissAllLocal() > 0) {
                    ctx.contentResolver.notifyChange(ITEMS_URI, null)
                }
            }
            METHOD_CLEAR_ALL -> {
                clearAllDragCache(ctx)
                store.clearAll()
                ctx.contentResolver.notifyChange(ITEMS_URI, null)
            }
            METHOD_GET_THUMB -> {
                val id = arg.orEmpty()
                store.getThumbnailBlob(id)?.let { result.putByteArray(KEY_BYTES, it) }
            }
            METHOD_SAVE_THUMB -> {
                val id = arg.orEmpty()
                val bytes = extras?.getByteArray(KEY_BYTES)
                if (id.isNotBlank() && bytes != null && bytes.isNotEmpty()) {
                    store.saveThumbnailBlob(id, bytes)
                }
            }
            METHOD_GET_CONTENT -> {
                val id = arg.orEmpty()
                store.getContentBlob(id)?.let { result.putByteArray(KEY_BYTES, it) }
            }
            METHOD_GET_CONFIG -> {
                val clientId = prefs.getString(KEY_CLIENT_ID, null) ?: run {
                    "android-${UUID.randomUUID().toString().take(8)}".also {
                        prefs.edit().putString(KEY_CLIENT_ID, it).apply()
                    }
                }
                result.putString(KEY_BASE_URL, prefs.getString(KEY_BASE_URL, RelayConfig.DEFAULT_URL))
                result.putString(KEY_CLIENT_ID, clientId)
                result.putBoolean(KEY_LISTENER_ENABLED, prefs.getBoolean(KEY_LISTENER_ENABLED, true))
                result.putBoolean(KEY_LISTENER_RUNNING, listenerRunning)
                result.putBoolean(KEY_UI_FOREGROUND, uiForeground)
                result.putInt(
                    KEY_FLOATING_LIMIT,
                    prefs.getInt(KEY_FLOATING_LIMIT, RelayConfig.DEFAULT_FLOATING_LIMIT)
                )
                result.putBoolean(
                    KEY_PASTE_SERVICE_ENABLED,
                    RelayPasteAccessibilityService.isEnabled()
                )
                result.putString(
                    KEY_FLOATING_ACCENT,
                    prefs.getString(KEY_FLOATING_ACCENT, "").orEmpty()
                )
                result.putString(
                    KEY_FLOATING_LOCAL_COLOR,
                    prefs.getString(KEY_FLOATING_LOCAL_COLOR, "").orEmpty()
                )
                result.putString(
                    KEY_FLOATING_SPLIT_MODE,
                    prefs.getString(KEY_FLOATING_SPLIT_MODE, RelayConfig.FLOATING_SPLIT_HORIZONTAL)
                        ?: RelayConfig.FLOATING_SPLIT_HORIZONTAL
                )
            }
            METHOD_PASTE_TEXT -> {
                val pasteResult = RelayPasteAccessibilityService.pasteIntoFocusedInput(arg.orEmpty())
                result.putString(KEY_PASTE_RESULT, pasteResult)
            }
            METHOD_CHECK_FOCUSED_INPUT -> {
                result.putString(KEY_PASTE_RESULT, RelayPasteAccessibilityService.checkFocusedInput())
            }
            METHOD_PASTE_CLIPBOARD -> {
                result.putString(
                    KEY_PASTE_RESULT,
                    RelayPasteAccessibilityService.pasteClipboardIntoFocusedInput()
                )
            }
            METHOD_PREPARE_DRAG_FILE -> {
                val id = arg.orEmpty()
                val sourceUrl = extras?.getString(KEY_SOURCE_URL)
                var readyUri: Uri? = null
                if (id.isNotBlank()) {
                    store.getItem(id)?.let { item ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            readyUri = runCatching { ensureMediaDragUri(ctx, item, sourceUrl) }.getOrNull()
                        } else if (runCatching { ensureDragFile(ctx, item, sourceUrl) }.isSuccess) {
                            readyUri = buildDragUri(item.id, buildCleanCacheFileName(item))
                        }
                    }
                }
                result.putBoolean(KEY_CACHE_READY, readyUri != null)
                readyUri?.let { result.putString(KEY_DRAG_URI, it.toString()) }
            }
            METHOD_GET_DRAG_CACHE_STATE -> {
                val id = arg.orEmpty()
                val item = if (id.isNotBlank()) store.getItem(id) else null
                val cached = item?.let { getCachedDragUriAndSize(ctx, it) }
                if (cached != null) {
                    result.putString(KEY_DRAG_URI, cached.first.toString())
                    result.putLong(KEY_CACHED_SIZE, cached.second)
                }
                result.putBoolean(KEY_DOWNLOADING, downloadingIds.contains(id))
            }
            METHOD_IS_ITEM_DOWNLOADING -> {
                val id = arg.orEmpty()
                result.putBoolean(KEY_DOWNLOADING, downloadingIds.contains(id))
            }
            METHOD_EXPOSE_DRAG_URI -> {
                val id = arg.orEmpty()
                val uri = if (id.isNotBlank()) exposeMediaDragUri(ctx, id) else null
                result.putBoolean(KEY_CACHE_READY, uri != null)
                uri?.let { result.putString(KEY_DRAG_URI, it.toString()) }
            }
            METHOD_HIDE_DRAG_URI -> {
                val id = arg.orEmpty()
                val delayMs = extras?.getLong(KEY_HIDE_DELAY_MS, DEFAULT_HIDE_DELAY_MS)
                    ?: DEFAULT_HIDE_DELAY_MS
                if (id.isNotBlank()) {
                    scheduleHideMediaDragUri(ctx.applicationContext, id, delayMs)
                }
            }
            METHOD_SET_FLOATING_ACCENT -> {
                val value = arg?.trim().orEmpty()
                if (value.isEmpty()) {
                    prefs.edit().remove(KEY_FLOATING_ACCENT).apply()
                } else {
                    prefs.edit().putString(KEY_FLOATING_ACCENT, value).apply()
                }
                ctx.contentResolver.notifyChange(STATUS_URI, null)
            }
            METHOD_SET_FLOATING_LOCAL_COLOR -> {
                val value = arg?.trim().orEmpty()
                if (value.isEmpty()) {
                    prefs.edit().remove(KEY_FLOATING_LOCAL_COLOR).apply()
                } else {
                    prefs.edit().putString(KEY_FLOATING_LOCAL_COLOR, value).apply()
                }
                ctx.contentResolver.notifyChange(STATUS_URI, null)
            }
            METHOD_SET_FLOATING_SPLIT_MODE -> {
                val value = if (arg?.trim() == RelayConfig.FLOATING_SPLIT_VERTICAL) {
                    RelayConfig.FLOATING_SPLIT_VERTICAL
                } else {
                    RelayConfig.FLOATING_SPLIT_HORIZONTAL
                }
                prefs.edit().putString(KEY_FLOATING_SPLIT_MODE, value).apply()
                ctx.contentResolver.notifyChange(STATUS_URI, null)
            }
            METHOD_SET_BASE_URL -> {
                val url = arg?.trim()?.trimEnd('/').orEmpty()
                if (url.isNotEmpty()) {
                    prefs.edit().putString(KEY_BASE_URL, url).apply()
                    ctx.contentResolver.notifyChange(STATUS_URI, null)
                }
            }
            METHOD_SET_LISTENER_ENABLED -> {
                val enabled = extras?.getBoolean(KEY_LISTENER_ENABLED, true) ?: true
                prefs.edit().putBoolean(KEY_LISTENER_ENABLED, enabled).apply()
                ctx.contentResolver.notifyChange(STATUS_URI, null)
            }
            METHOD_SET_LISTENER_RUNNING -> {
                listenerRunning = extras?.getBoolean(KEY_LISTENER_RUNNING, false) ?: false
                ctx.contentResolver.notifyChange(STATUS_URI, null)
            }
            METHOD_SET_UI_FOREGROUND -> {
                uiForeground = extras?.getBoolean(KEY_UI_FOREGROUND, false) ?: false
            }
            METHOD_SET_FLOATING_LIMIT -> {
                val raw = extras?.getInt(KEY_FLOATING_LIMIT, RelayConfig.DEFAULT_FLOATING_LIMIT)
                    ?: RelayConfig.DEFAULT_FLOATING_LIMIT
                val clamped = raw.coerceIn(RelayConfig.MIN_FLOATING_LIMIT, RelayConfig.MAX_FLOATING_LIMIT)
                prefs.edit().putInt(KEY_FLOATING_LIMIT, clamped).apply()
                ctx.contentResolver.notifyChange(STATUS_URI, null)
            }
        }
        return result
    }

    override fun getType(uri: Uri): String? {
        val segments = uri.pathSegments
        val result = when {
            segments.size == 2 && segments[0] == "clip" -> {
                val ext = segments[1].substringAfterLast('.', "").lowercase(Locale.ROOT)
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/png"
            }
            segments.size == 3 && segments[0] == "drag" -> {
                val item = context?.let { RelayStore.get(it).getItem(segments[1]) }
                val ext = segments[2].substringAfterLast('.', "").lowercase(Locale.ROOT)
                item?.mime?.takeIf { it.isNotBlank() && it != "*/*" }
                    ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                    ?: "application/octet-stream"
            }
            else -> null
        }
        if ((segments.size == 2 && segments[0] == "clip") ||
            (segments.size == 3 && segments[0] == "drag")
        ) {
            Log.d(TAG, "getType caller=$callingPackage uri=$uri -> $result")
        }
        return result
    }

    override fun getStreamTypes(uri: Uri, mimeTypeFilter: String): Array<String>? {
        val segments = uri.pathSegments
        val isClip = segments.size == 2 && segments[0] == "clip"
        val isDrag = segments.size == 3 && segments[0] == "drag"
        if (isClip || isDrag) {
            val mime = getType(uri) ?: if (isClip) "image/png" else "application/octet-stream"
            val result = if (ClipDescription.compareMimeTypes(mime, mimeTypeFilter)) {
                arrayOf(mime)
            } else {
                null
            }
            Log.d(
                TAG,
                "getStreamTypes caller=$callingPackage uri=$uri filter=$mimeTypeFilter -> ${result?.joinToString()}"
            )
            return result
        }
        return super.getStreamTypes(uri, mimeTypeFilter)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: throw FileNotFoundException("No context")
        Log.d(TAG, "openFile caller=$callingPackage uri=$uri mode=$mode")
        validateReadOnlyMode(mode)
        val file = resolveReadableFile(ctx, uri)
        Log.d(TAG, "openFile ready caller=$callingPackage path=${file.name} size=${file.length()}")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor? {
        val segments = uri.pathSegments
        val isClip = segments.size == 2 && segments[0] == "clip"
        val isDrag = segments.size == 3 && segments[0] == "drag"
        if (isClip || isDrag) {
            val ctx = context ?: throw FileNotFoundException("No context")
            Log.d(TAG, "openAssetFile caller=$callingPackage uri=$uri mode=$mode")
            validateReadOnlyMode(mode)
            val file = resolveReadableFile(ctx, uri)
            val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            Log.d(
                TAG,
                "openAssetFile ready caller=$callingPackage path=${file.name} length=${file.length()}"
            )
            return AssetFileDescriptor(pfd, 0L, file.length())
        }
        return super.openAssetFile(uri, mode)
    }

    private fun validateReadOnlyMode(mode: String) {
        val parsed = runCatching { ParcelFileDescriptor.parseMode(mode) }.getOrNull()
        val isReadOnly = if (parsed != null) {
            parsed == ParcelFileDescriptor.MODE_READ_ONLY
        } else {
            val lower = mode.lowercase(Locale.ROOT)
            lower.startsWith("r") && !lower.contains("w") && !lower.contains("+")
        }
        if (!isReadOnly) throw SecurityException("Read-only URI: $mode")
    }

    private fun resolveReadableFile(ctx: Context, uri: Uri): File {
        val segments = uri.pathSegments
        if (segments.size == 2 && segments[0] == "local") {
            val file = localStashFile(ctx, segments[1])
            if (!file.isFile) throw FileNotFoundException("Local stash file not found")
            return file
        }
        if (segments.size == 3 && segments[0] == "drag") {
            val item = RelayStore.get(ctx).getItem(segments[1])
                ?: throw FileNotFoundException("Relay item not found")
            return runCatching { ensureDragFile(ctx, item) }.getOrElse { err ->
                Log.w(TAG, "Failed preparing drag file for ${item.id}: ${err.message}")
                throw FileNotFoundException(err.message ?: "Failed to prepare dragged file")
            }
        }
        return resolveClipFile(ctx, uri) ?: throw FileNotFoundException("Clip image not found")
    }

    private fun buildFileCursor(
        cols: Array<out String>,
        displayName: String,
        size: Long,
        mime: String,
        docId: String,
        filePath: String?,
        lastModifiedMs: Long
    ): MatrixCursor {
        val cursor = MatrixCursor(cols)
        val row = Array<Any?>(cols.size) { idx ->
            when (cols[idx]) {
                BaseColumns._ID -> abs(docId.hashCode()).toLong().coerceAtLeast(1L)
                OpenableColumns.DISPLAY_NAME -> displayName
                OpenableColumns.SIZE -> size
                MediaStore.MediaColumns.MIME_TYPE -> mime
                MediaStore.MediaColumns.DATA -> filePath
                MediaStore.MediaColumns.TITLE -> displayName.substringBeforeLast('.', displayName)
                MediaStore.MediaColumns.DATE_MODIFIED -> lastModifiedMs / 1000L
                MediaStore.MediaColumns.DATE_ADDED -> lastModifiedMs / 1000L
                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> docId
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    private fun enqueueAutoCache(
        ctx: Context,
        item: RelayItem,
        overrideBaseUrl: String? = null,
        enforceItemAge: Boolean = false
    ) {
        if (item.isLocal || item.type == "text" || item.id.isBlank()) return
        if (enforceItemAge && item.timestamp > 0.0) {
            val ageMs = System.currentTimeMillis() - (item.timestamp * 1000.0).toLong()
            if (ageMs > CACHE_TTL_MS) return
        }
        if (getCachedDragUriAndSize(ctx, item) != null || downloadingIds.contains(item.id)) return
        val appCtx = ctx.applicationContext
        runCatching {
            cacheExecutor.execute {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ensureMediaDragUri(appCtx, item, overrideBaseUrl)
                    } else {
                        ensureDragFile(appCtx, item, overrideBaseUrl)
                    }
                }.onFailure { err ->
                    Log.w(TAG, "Auto-cache failed for ${item.id}: ${err.message}")
                }
            }
        }
    }

    private fun getCachedDragUriAndSize(ctx: Context, item: RelayItem): Pair<Uri, Long>? {
        if (item.type == "text" || item.id.isBlank()) return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return getCachedMediaDragState(ctx, item)
        }
        val file = dragCacheFile(ctx, item)
        if (!isDragFileValid(file, item)) return null
        return buildDragUri(item.id, buildCleanCacheFileName(item)) to file.length()
    }

    private fun getCachedMediaDragState(ctx: Context, item: RelayItem): Pair<Uri, Long>? {
        if (downloadingIds.contains(item.id)) return null
        val cachePrefs = ctx.getSharedPreferences(DRAG_CACHE_PREFS, Context.MODE_PRIVATE)
        val uriKey = "uri_${item.id}"
        val tsKey = "ts_${item.id}"
        val exposedKey = "exposed_at_${item.id}"
        val uriStr = cachePrefs.getString(uriKey, null) ?: return null
        val cachedAt = cachePrefs.getLong(tsKey, 0L)
        val uri = runCatching { Uri.parse(uriStr) }.getOrNull()
        if (uri == null || cachedAt <= 0L || System.currentTimeMillis() - cachedAt > CACHE_TTL_MS) {
            if (uri != null) {
                runCatching { ctx.contentResolver.delete(uri, null, null) }
            }
            cachePrefs.edit().remove(uriKey).remove(tsKey).remove(exposedKey).apply()
            return null
        }
        val state = runCatching {
            ctx.contentResolver.query(
                MediaStore.setIncludePending(uri),
                arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val sizeIdx = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val pendingIdx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                val size = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                val pending = if (pendingIdx >= 0) cursor.getInt(pendingIdx) else 0
                pending to size
            }
        }.getOrNull()
        if (state == null) {
            cachePrefs.edit().remove(uriKey).remove(tsKey).remove(exposedKey).apply()
            return null
        }
        val actualSize = if (state.second > 0L) {
            state.second
        } else {
            runCatching {
                ctx.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
            }.getOrDefault(0L)
        }
        if (actualSize <= 0L || (item.size > 0L && actualSize != item.size)) {
            if (state.first == 0) {
                cachePrefs.edit().remove(uriKey).remove(tsKey).remove(exposedKey).apply()
            }
            return null
        }
        return uri to actualSize
    }

    private fun ensureMediaDragUri(
        ctx: Context,
        item: RelayItem,
        overrideBaseUrl: String? = null
    ): Uri {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ensureDragFile(ctx, item, overrideBaseUrl)
            return buildDragUri(item.id, buildCleanCacheFileName(item))
        }
        val lock = dragLockFor(item.id)
        synchronized(lock) {
            getCachedMediaDragState(ctx, item)?.let { return it.first }
            downloadingIds.add(item.id)
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val baseUrl = overrideBaseUrl?.takeIf { it.isNotBlank() }
                ?: prefs.getString(KEY_BASE_URL, RelayConfig.DEFAULT_URL)
                ?: RelayConfig.DEFAULT_URL
            val clientId = prefs.getString(KEY_CLIENT_ID, null) ?: "android-default"
            val displayName = buildCleanCacheFileName(item)
            val mime = resolveCacheMime(item, displayName)
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, MEDIA_CACHE_RELATIVE_PATH)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val insertedUri = ctx.contentResolver.insert(collection, values)
                ?: error("无法创建拖放缓存文件")
            Log.d(TAG, "Downloading media drag cache item=${item.id} name=$displayName mime=$mime size=${item.size}")
            try {
                val cachedBytes = RelayStore.get(ctx).getContentBlob(item.id)
                val localFile = localStashFile(ctx, item.id).takeIf { it.isFile && it.length() > 0L }
                val output = ctx.contentResolver.openOutputStream(insertedUri)
                    ?: error("无法写入拖放缓存文件")
                output.use { stream ->
                    if (cachedBytes != null) {
                        stream.write(cachedBytes)
                        stream.flush()
                    } else if (localFile != null) {
                        localFile.inputStream().use { it.copyTo(stream) }
                        stream.flush()
                    } else if (item.isLocal) {
                        error("本机中转文件已丢失")
                    } else {
                        RelayApi(baseUrl, clientId).download(item, stream)
                    }
                }
                if (RelayStore.get(ctx).getItem(item.id) == null) {
                    runCatching { ctx.contentResolver.delete(insertedUri, null, null) }
                    Log.d(TAG, "Discarded media drag cache for deleted item=${item.id}")
                    error("条目已被删除")
                }
                val cachePrefs = ctx.getSharedPreferences(DRAG_CACHE_PREFS, Context.MODE_PRIVATE)
                cachePrefs.edit()
                    .putString("uri_${item.id}", insertedUri.toString())
                    .putLong("ts_${item.id}", System.currentTimeMillis())
                    .remove("exposed_at_${item.id}")
                    .apply()
                maybePruneExpiredDragCache(ctx, force = false)
                Log.d(TAG, "Cached hidden media drag file item=${item.id} uri=$insertedUri name=$displayName mime=$mime")
                return insertedUri
            } catch (t: Throwable) {
                runCatching { ctx.contentResolver.delete(insertedUri, null, null) }
                throw t
            } finally {
                downloadingIds.remove(item.id)
            }
        }
    }

    private fun exposeMediaDragUri(ctx: Context, itemId: String): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return RelayStore.get(ctx).getItem(itemId)?.let { getCachedDragUriAndSize(ctx, it)?.first }
        }
        pendingHideTasks.remove(itemId)?.cancel(false)
        synchronized(dragLockFor(itemId)) {
            val cachePrefs = ctx.getSharedPreferences(DRAG_CACHE_PREFS, Context.MODE_PRIVATE)
            val uriStr = cachePrefs.getString("uri_$itemId", null) ?: return null
            val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return null
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            val updated = runCatching {
                ctx.contentResolver.update(uri, values, null, null)
            }.onFailure { err ->
                Log.w(TAG, "Failed exposing media drag cache item=$itemId uri=$uri: ${err.message}")
            }.getOrNull() ?: return null
            if (updated <= 0) {
                Log.w(TAG, "No rows updated exposing media drag cache item=$itemId uri=$uri")
                return null
            }
            cachePrefs.edit()
                .putLong("exposed_at_$itemId", System.currentTimeMillis())
                .apply()
            Log.d(TAG, "Exposed media drag cache item=$itemId uri=$uri")
            return uri
        }
    }

    private fun scheduleHideMediaDragUri(appCtx: Context, itemId: String, delayMs: Long) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || itemId.isBlank()) return
        pendingHideTasks.remove(itemId)?.cancel(false)
        val clampedDelay = delayMs.coerceAtLeast(0L)
        val minAgeMs = if (clampedDelay <= 0L) 0L else (clampedDelay - 500L).coerceAtLeast(0L)
        val future = hideScheduler.schedule({
            pendingHideTasks.remove(itemId)
            hideMediaDragUriNow(appCtx, itemId, minAgeMs)
        }, clampedDelay, TimeUnit.MILLISECONDS)
        pendingHideTasks[itemId] = future
    }

    private fun hideMediaDragUriNow(ctx: Context, itemId: String, minAgeSinceExposeMs: Long = 0L) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        synchronized(dragLockFor(itemId)) {
            if (downloadingIds.contains(itemId)) return
            val cachePrefs = ctx.getSharedPreferences(DRAG_CACHE_PREFS, Context.MODE_PRIVATE)
            val uriStr = cachePrefs.getString("uri_$itemId", null) ?: return
            val uri = runCatching { Uri.parse(uriStr) }.getOrNull() ?: return
            val exposedAt = cachePrefs.getLong("exposed_at_$itemId", 0L)
            if (minAgeSinceExposeMs > 0L && exposedAt > 0L &&
                System.currentTimeMillis() - exposedAt < minAgeSinceExposeMs
            ) {
                return
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            runCatching {
                ctx.contentResolver.update(uri, values, null, null)
            }.onSuccess { updated ->
                cachePrefs.edit().remove("exposed_at_$itemId").apply()
                Log.d(TAG, "Re-hid media drag cache item=$itemId uri=$uri updated=$updated")
            }.onFailure { err ->
                Log.w(TAG, "Failed re-hiding media drag cache item=$itemId uri=$uri: ${err.message}")
            }
        }
    }

    private fun ensureDragFile(
        ctx: Context,
        item: RelayItem,
        overrideBaseUrl: String? = null
    ): File {
        val lock = dragLockFor(item.id)
        synchronized(lock) {
            val target = dragCacheFile(ctx, item)
            if (isDragFileValid(target, item)) {
                return target
            }
            downloadingIds.add(item.id)
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val baseUrl = overrideBaseUrl?.takeIf { it.isNotBlank() }
                ?: prefs.getString(KEY_BASE_URL, RelayConfig.DEFAULT_URL)
                ?: RelayConfig.DEFAULT_URL
            val clientId = prefs.getString(KEY_CLIENT_ID, null) ?: "android-default"
            val tempFile = File(target.parentFile, "${target.name}.tmp")
            Log.d(TAG, "Downloading drag cache item=${item.id} name=${item.name} size=${item.size}")
            try {
                val cachedBytes = RelayStore.get(ctx).getContentBlob(item.id)
                val localFile = localStashFile(ctx, item.id).takeIf { it.isFile && it.length() > 0L }
                FileOutputStream(tempFile).use { output ->
                    if (cachedBytes != null) {
                        output.write(cachedBytes)
                        output.flush()
                    } else if (localFile != null) {
                        localFile.inputStream().use { it.copyTo(output) }
                        output.flush()
                    } else if (item.isLocal) {
                        error("本机中转文件已丢失")
                    } else {
                        RelayApi(baseUrl, clientId).download(item, output)
                    }
                }
                if (!tempFile.renameTo(target)) {
                    tempFile.copyTo(target, overwrite = true)
                    tempFile.delete()
                }
                target.setLastModified(System.currentTimeMillis())
                pruneExpiredDragDirFiles(target.parentFile)
                Log.d(TAG, "Cached drag file item=${item.id} bytes=${target.length()} path=${target.name}")
                return target
            } finally {
                downloadingIds.remove(item.id)
                if (tempFile.exists()) {
                    runCatching { tempFile.delete() }
                }
            }
        }
    }

    private fun maybePruneExpiredDragCache(ctx: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastPruneMs < PRUNE_INTERVAL_MS) return
        synchronized(pruneLock) {
            val current = System.currentTimeMillis()
            if (!force && current - lastPruneMs < PRUNE_INTERVAL_MS) return
            pruneExpiredDragCache(ctx)
            lastPruneMs = System.currentTimeMillis()
        }
    }

    private fun pruneExpiredDragCache(ctx: Context) {
        synchronized(pruneLock) {
            val dragDir = File(ctx.cacheDir, DRAG_DIR_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Clean up legacy private drag_cache files now superseded by MediaStore
                dragDir.listFiles()?.forEach { file ->
                    if (file.isFile) runCatching { file.delete() }
                }
                val now = System.currentTimeMillis()
                val validIds = RelayStore.get(ctx).listItems().mapTo(HashSet()) { it.id }
                val cachePrefs = ctx.getSharedPreferences(DRAG_CACHE_PREFS, Context.MODE_PRIVATE)
                val editor = cachePrefs.edit()
                var prefsChanged = false
                val trackedRowIds = HashSet<Long>()

                for ((key, value) in cachePrefs.all) {
                    if (!key.startsWith("ts_")) continue
                    val id = key.removePrefix("ts_")
                    val ts = (value as? Long) ?: 0L
                    val uriStr = cachePrefs.getString("uri_$id", null)
                    val parsedUri = uriStr?.let { runCatching { Uri.parse(it) }.getOrNull() }
                    val expired = ts <= 0L || now - ts > CACHE_TTL_MS
                    val orphaned = !validIds.contains(id) && !downloadingIds.contains(id)
                    if (expired || orphaned || parsedUri == null) {
                        if (parsedUri != null) {
                            runCatching { ctx.contentResolver.delete(parsedUri, null, null) }
                        }
                        editor.remove(key).remove("uri_$id").remove("exposed_at_$id")
                        prefsChanged = true
                    } else {
                        parsedUri.lastPathSegment?.toLongOrNull()?.let { trackedRowIds.add(it) }
                        val pendingState = runCatching {
                            ctx.contentResolver.query(
                                MediaStore.setIncludePending(parsedUri),
                                arrayOf(MediaStore.MediaColumns.IS_PENDING),
                                null,
                                null,
                                null
                            )?.use { cursor ->
                                if (cursor.moveToFirst()) {
                                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                                    if (idx >= 0) cursor.getInt(idx) else -1
                                } else null
                            }
                        }.getOrNull()
                        if (pendingState == 0) {
                            val exposedAt = cachePrefs.getLong("exposed_at_$id", 0L)
                            if (exposedAt <= 0L || now - exposedAt > EXPOSED_GRACE_MS) {
                                runCatching {
                                    val hideValues = ContentValues().apply {
                                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                                    }
                                    ctx.contentResolver.update(parsedUri, hideValues, null, null)
                                }.onSuccess { updated ->
                                    Log.d(TAG, "Migrated/re-hid media drag cache item=$id uri=$parsedUri updated=$updated")
                                    editor.remove("exposed_at_$id")
                                    prefsChanged = true
                                }.onFailure { err ->
                                    Log.w(TAG, "Failed migrating/re-hiding media drag cache item=$id uri=$parsedUri: ${err.message}")
                                }
                            }
                        }
                    }
                }
                if (prefsChanged) editor.apply()

                runCatching {
                    val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    val queryCollection = MediaStore.setIncludePending(collection)
                    val projection = arrayOf(
                        BaseColumns._ID,
                        MediaStore.MediaColumns.DATE_MODIFIED,
                        MediaStore.MediaColumns.DATE_ADDED,
                        MediaStore.MediaColumns.IS_PENDING
                    )
                    val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
                    val args = arrayOf(MEDIA_CACHE_RELATIVE_PATH, "$MEDIA_CACHE_RELATIVE_PATH/")
                    ctx.contentResolver.query(queryCollection, projection, selection, args, null)?.use { cursor ->
                        val idIdx = cursor.getColumnIndexOrThrow(BaseColumns._ID)
                        val modIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                        val addIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                        val pendIdx = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                        while (cursor.moveToNext()) {
                            val rowId = cursor.getLong(idIdx)
                            val modSec = if (modIdx >= 0) cursor.getLong(modIdx) else 0L
                            val addSec = if (addIdx >= 0) cursor.getLong(addIdx) else 0L
                            val tsMs = maxOf(modSec, addSec) * 1000L
                            val pending = if (pendIdx >= 0) cursor.getInt(pendIdx) else 0
                            val ageMs = if (tsMs > 0L) now - tsMs else 0L
                            val isTracked = trackedRowIds.contains(rowId)
                            val expiredFile = ageMs > CACHE_TTL_MS
                            val untrackedVisibleOrphan = !isTracked && pending == 0 && ageMs > 30_000L
                            val untrackedPendingOrphan = !isTracked && pending != 0 && ageMs > TMP_TTL_MS
                            if (expiredFile || untrackedVisibleOrphan || untrackedPendingOrphan) {
                                val rowUri = ContentUris.withAppendedId(collection, rowId)
                                runCatching { ctx.contentResolver.delete(rowUri, null, null) }
                            }
                        }
                    }
                }
            } else {
                pruneExpiredDragDirFiles(dragDir)
            }
        }
    }

    private fun pruneExpiredDragDirFiles(dragDir: File?) {
        val now = System.currentTimeMillis()
        val files = dragDir?.listFiles() ?: return
        for (file in files) {
            if (!file.isFile) continue
            val ageMs = now - file.lastModified()
            if (file.name.endsWith(".tmp")) {
                if (ageMs > TMP_TTL_MS) runCatching { file.delete() }
            } else if (ageMs > CACHE_TTL_MS) {
                runCatching { file.delete() }
            }
        }
    }

    private fun deleteDragCacheFiles(ctx: Context, itemId: String) {
        if (itemId.isBlank()) return
        pendingHideTasks.remove(itemId)?.cancel(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cachePrefs = ctx.getSharedPreferences(DRAG_CACHE_PREFS, Context.MODE_PRIVATE)
            val uriStr = cachePrefs.getString("uri_$itemId", null)
            if (!uriStr.isNullOrBlank()) {
                runCatching { ctx.contentResolver.delete(Uri.parse(uriStr), null, null) }
            }
            cachePrefs.edit()
                .remove("uri_$itemId")
                .remove("ts_$itemId")
                .remove("exposed_at_$itemId")
                .apply()
        }
        val safeId = sanitizeIdForFile(itemId)
        val prefix = "${safeId}_"
        val dragDir = File(ctx.cacheDir, DRAG_DIR_NAME)
        dragDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(prefix)) {
                runCatching { file.delete() }
            }
        }
    }

    private fun clearAllDragCache(ctx: Context) {
        pendingHideTasks.values.forEach { it.cancel(false) }
        pendingHideTasks.clear()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val collection = MediaStore.setIncludePending(
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                )
                val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
                val args = arrayOf(MEDIA_CACHE_RELATIVE_PATH, "$MEDIA_CACHE_RELATIVE_PATH/")
                ctx.contentResolver.delete(collection, selection, args)
            }
            ctx.getSharedPreferences(DRAG_CACHE_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
        val dragDir = File(ctx.cacheDir, DRAG_DIR_NAME)
        dragDir.listFiles()?.forEach { file ->
            if (file.isFile) {
                runCatching { file.delete() }
            }
        }
    }

    private fun resolveClipFile(ctx: Context, uri: Uri): File? {
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != "clip") return null
        val fileName = segments[1]
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        val clipDir = File(ctx.cacheDir, CLIP_DIR_NAME)
        val target = File(clipDir, fileName)
        return runCatching {
            val canonicalDir = clipDir.canonicalFile
            val canonicalTarget = target.canonicalFile
            if (canonicalTarget.parentFile == canonicalDir && canonicalTarget.isFile) canonicalTarget else null
        }.getOrNull()
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    private fun addRow(cursor: MatrixCursor, item: RelayItem) {
        cursor.addRow(
            arrayOf<Any?>(
                item.id,
                item.type,
                item.text,
                item.name,
                item.size,
                item.mime,
                item.createdAt,
                item.timestamp,
                item.sender,
                if (item.isLocal) 1 else 0,
                item.localExpiresAt
            )
        )
    }

    private fun localStashFile(ctx: Context, itemId: String): File {
        val safeId = itemId.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "local" }
        return File(File(ctx.filesDir, LOCAL_STASH_DIR_NAME), safeId)
    }

    private fun deleteLocalStashFile(ctx: Context, itemId: String) {
        runCatching {
            val file = localStashFile(ctx, itemId)
            if (file.exists()) file.delete()
        }
    }

    private fun buildLocalThumbnailBytes(file: File): ByteArray? = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return@runCatching null
        var sample = 1
        while (opts.outWidth / sample > 256 || opts.outHeight / sample > 256) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, decodeOpts) ?: return@runCatching null
        try {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            out.toByteArray()
        } finally {
            bmp.recycle()
        }
    }.getOrNull()

    private fun maybePruneLocalLifecycle(ctx: Context, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastLifecyclePruneMs < LIFECYCLE_PRUNE_INTERVAL_MS) return
        synchronized(lifecyclePruneLock) {
            val current = System.currentTimeMillis()
            if (!force && current - lastLifecyclePruneMs < LIFECYCLE_PRUNE_INTERVAL_MS) return
            pruneLocalLifecycleNow(ctx)
            lastLifecyclePruneMs = System.currentTimeMillis()
        }
    }

    private fun pruneLocalLifecycleNow(ctx: Context): Boolean {
        val res = RelayStore.get(ctx).pruneLocalLifecycle()
        res.movedToTrashIds.forEach { deleteDragCacheFiles(ctx, it) }
        res.permanentlyDeletedIds.forEach { id ->
            deleteLocalStashFile(ctx, id)
            deleteDragCacheFiles(ctx, id)
        }
        if (res.movedToTrashIds.isNotEmpty()) {
            ctx.contentResolver.notifyChange(ITEMS_URI, null)
        }
        return res.changed
    }

    companion object {
        private const val TAG = "RelayDropDrag"
        const val AUTHORITY = "com.gyrex.relaydrop.provider"
        const val CLIP_DIR_NAME = "clip_images"
        const val DRAG_DIR_NAME = "drag_cache"
        private const val DRAG_CACHE_PREFS = "relaydrop_drag_cache"
        val MEDIA_CACHE_RELATIVE_PATH = "${Environment.DIRECTORY_DOWNLOADS}/RelayDropCache"
        const val CACHE_TTL_MS = 3L * 24 * 60 * 60 * 1000
        private const val TMP_TTL_MS = 60L * 60 * 1000
        private const val EXPOSED_GRACE_MS = 30_000L
        private const val DEFAULT_HIDE_DELAY_MS = 30_000L
        val ITEMS_URI: Uri = Uri.parse("content://$AUTHORITY/items")
        val STATUS_URI: Uri = Uri.parse("content://$AUTHORITY/status")

        private val dragLockStripes = Array(32) { Any() }
        private val pruneLock = Any()
        @Volatile
        private var lastPruneMs = 0L
        private const val PRUNE_INTERVAL_MS = 10L * 60 * 1000
        private val cacheExecutor = Executors.newFixedThreadPool(2)
        private val hideScheduler = Executors.newSingleThreadScheduledExecutor()
        private val pendingHideTasks = ConcurrentHashMap<String, ScheduledFuture<*>>()
        private val downloadingIds = ConcurrentHashMap.newKeySet<String>()

        private fun dragLockFor(itemId: String): Any =
            dragLockStripes[(itemId.hashCode() and 0x7fffffff) % dragLockStripes.size]
        private val DEFAULT_FILE_COLUMNS = arrayOf(
            BaseColumns._ID,
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.TITLE,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.DATE_ADDED
        )

        fun sanitizeIdForFile(id: String): String =
            id.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifEmpty { "item" }

        fun buildCleanCacheFileName(item: RelayItem): String {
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

        fun resolveCacheMime(item: RelayItem, fileName: String): String {
            val declared = item.mime?.trim()?.takeIf { it.isNotBlank() && it != "*/*" }
            if (declared != null) return declared
            val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext.isNotBlank()) {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            }
            return if (item.isImage) "image/png" else "application/octet-stream"
        }

        fun dragCacheFile(ctx: Context, item: RelayItem): File {
            val dragDir = File(ctx.cacheDir, DRAG_DIR_NAME).apply { mkdirs() }
            val safeId = sanitizeIdForFile(item.id)
            val rawLeaf = item.name.orEmpty()
                .replace('\\', '/')
                .substringAfterLast('/')
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .trim('_')
            val extFromName = rawLeaf.substringAfterLast('.', "")
                .takeIf { it.isNotBlank() && it != rawLeaf }
                ?.lowercase(Locale.ROOT)
            val ext = extFromName ?: DropPayloadExtractor.extensionForMime(item.mime)
            val stem = rawLeaf.substringBeforeLast('.', rawLeaf)
                .take(40)
                .ifBlank { "file" }
            return File(dragDir, "${safeId}_$stem.$ext")
        }

        fun isDragFileValid(file: File, item: RelayItem): Boolean {
            if (!file.isFile || file.length() <= 0L) return false
            if (item.size > 0L && file.length() != item.size) return false
            return System.currentTimeMillis() - file.lastModified() <= CACHE_TTL_MS
        }

        fun isDragFileCached(ctx: Context, item: RelayItem): Boolean {
            if (item.type == "text" || item.id.isBlank()) return false
            return isDragFileValid(dragCacheFile(ctx, item), item)
        }

        fun buildClipUri(fileName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("clip")
                .appendPath(fileName)
                .build()

        fun buildDragUri(itemId: String, fileName: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("drag")
                .appendPath(itemId)
                .appendPath(fileName)
                .build()

        const val METHOD_UPSERT_ITEM = "upsert_item"
        const val METHOD_REPLACE_ALL = "replace_all"
        const val METHOD_SYNC_SERVER = "sync_server"
        const val METHOD_DELETE_ITEM = "delete_item"
        const val METHOD_DISMISS_ITEM = "dismiss_item"
        const val METHOD_DISMISS_ALL = "dismiss_all"
        const val METHOD_CLEAR_ALL = "clear_all"
        const val METHOD_GET_THUMB = "get_thumb"
        const val METHOD_SAVE_THUMB = "save_thumb"
        const val METHOD_GET_CONTENT = "get_content"
        const val METHOD_GET_CONFIG = "get_config"
        const val METHOD_SET_BASE_URL = "set_base_url"
        const val METHOD_SET_LISTENER_ENABLED = "set_listener_enabled"
        const val METHOD_SET_LISTENER_RUNNING = "set_listener_running"
        const val METHOD_SET_UI_FOREGROUND = "set_ui_foreground"
        const val METHOD_SET_FLOATING_LIMIT = "set_floating_limit"
        const val METHOD_PASTE_TEXT = "paste_text"
        const val METHOD_CHECK_FOCUSED_INPUT = "check_focused_input"
        const val METHOD_PASTE_CLIPBOARD = "paste_clipboard"
        const val METHOD_PREPARE_DRAG_FILE = "prepare_drag_file"
        const val METHOD_GET_DRAG_CACHE_STATE = "get_drag_cache_state"
        const val METHOD_IS_ITEM_DOWNLOADING = "is_item_downloading"
        const val METHOD_EXPOSE_DRAG_URI = "expose_drag_uri"
        const val METHOD_HIDE_DRAG_URI = "hide_drag_uri"
        const val METHOD_SET_FLOATING_ACCENT = "set_floating_accent"
        const val METHOD_SET_FLOATING_LOCAL_COLOR = "set_floating_local_color"
        const val METHOD_SET_FLOATING_SPLIT_MODE = "set_floating_split_mode"
        const val METHOD_ADD_LOCAL_STASH = "add_local_stash"
        const val METHOD_PRUNE_LOCAL_LIFECYCLE = "prune_local_lifecycle"
        const val METHOD_LIST_TRASH = "list_trash"
        const val METHOD_RESTORE_TRASH = "restore_trash"
        const val METHOD_DELETE_TRASH = "delete_trash"
        const val METHOD_CLEAR_TRASH = "clear_trash"

        const val LOCAL_STASH_DIR_NAME = "local_stash"
        const val KEY_STASH_TEMP_PATH = "stash_temp_path"
        const val KEY_TRASH_JSON = "trash_json"

        fun buildLocalStashUri(itemId: String): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath("local")
                .appendPath(itemId)
                .build()

        const val KEY_THUMB = "thumb"
        const val KEY_CONTENT = "content"
        const val KEY_BYTES = "bytes"
        const val KEY_PAYLOAD_FILE = "payload_file"
        const val KEY_SOURCE_URL = "source_url"
        const val KEY_CACHE_READY = "cache_ready"
        const val KEY_DRAG_URI = "drag_uri"
        const val KEY_CACHED_SIZE = "cached_size"
        const val KEY_DOWNLOADING = "downloading"
        const val KEY_HIDE_DELAY_MS = "hide_delay_ms"
        const val KEY_SYNC_LIMIT = "sync_limit"
        const val KEY_IGNORE_DISMISSED = "ignore_dismissed"
        const val KEY_SYNC_CHANGED = "sync_changed"
        const val KEY_SYNC_ADDED = "sync_added"
        const val KEY_SYNC_UPDATED = "sync_updated"
        const val KEY_SYNC_REMOVED_IDS = "sync_removed_ids"
        const val KEY_SYNC_LOCAL_COUNT = "sync_local_count"
        const val KEY_SYNC_SERVER_COUNT = "sync_server_count"
        const val KEY_SYNC_TOTAL = "sync_total"
        const val KEY_BASE_URL = "base_url"
        const val KEY_CLIENT_ID = "client_id"
        const val KEY_LISTENER_ENABLED = "listener_enabled"
        const val KEY_LISTENER_RUNNING = "listener_running"
        const val KEY_UI_FOREGROUND = "ui_foreground"
        const val KEY_FLOATING_LIMIT = "floating_limit"
        const val KEY_PASTE_RESULT = "paste_result"
        const val KEY_PASTE_SERVICE_ENABLED = "paste_service_enabled"
        const val KEY_FLOATING_ACCENT = "floating_accent"
        const val KEY_FLOATING_LOCAL_COLOR = "floating_local_color"
        const val KEY_FLOATING_SPLIT_MODE = "floating_split_mode"

        private const val PREFS_NAME = "relaydrop"
        private const val LIFECYCLE_PRUNE_INTERVAL_MS = 60_000L
        private val lifecyclePruneLock = Any()
        @Volatile
        private var lastLifecyclePruneMs = 0L

        private val ITEM_COLUMNS = arrayOf(
            "id", "type", "text", "name", "size", "mime", "created_at", "ts", "sender",
            "is_local", "local_expires_at"
        )

        @Volatile
        private var listenerRunning = false

        @Volatile
        private var uiForeground = false
    }
}
