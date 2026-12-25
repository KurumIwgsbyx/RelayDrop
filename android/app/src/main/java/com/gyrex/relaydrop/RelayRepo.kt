package com.gyrex.relaydrop

import android.content.Context
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

object RelayRepo {
    fun listItems(context: Context): List<RelayItem> {
        val result = mutableListOf<RelayItem>()
        context.contentResolver.query(
            RelayContentProvider.ITEMS_URI,
            null,
            null,
            null,
            null
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    RelayItem(
                        id = cursor.getString(0),
                        type = cursor.getString(1),
                        text = cursor.getString(2),
                        name = cursor.getString(3),
                        size = cursor.getLong(4),
                        mime = cursor.getString(5),
                        createdAt = cursor.getString(6),
                        timestamp = cursor.getDouble(7),
                        sender = cursor.getString(8),
                        isLocal = cursor.columnCount > 9 && cursor.getInt(9) != 0,
                        localExpiresAt = if (cursor.columnCount > 10) cursor.getLong(10) else 0L
                    )
                )
            }
        }
        return result
    }

    fun getItem(context: Context, id: String): RelayItem? {
        if (id.isBlank()) return null
        val uri = Uri.withAppendedPath(RelayContentProvider.ITEMS_URI, Uri.encode(id))
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            return RelayItem(
                id = cursor.getString(0),
                type = cursor.getString(1),
                text = cursor.getString(2),
                name = cursor.getString(3),
                size = cursor.getLong(4),
                mime = cursor.getString(5),
                createdAt = cursor.getString(6),
                timestamp = cursor.getDouble(7),
                sender = cursor.getString(8),
                isLocal = cursor.columnCount > 9 && cursor.getInt(9) != 0,
                localExpiresAt = if (cursor.columnCount > 10) cursor.getLong(10) else 0L
            )
        }
        return null
    }

    fun upsertItem(
        context: Context,
        item: RelayItem,
        thumbnailBlob: ByteArray? = null,
        contentBlob: ByteArray? = null,
        sourceUrl: String? = null
    ) {
        val json = JSONObject().apply {
            put("id", item.id)
            put("type", item.type)
            item.text?.let { put("text", it) }
            item.name?.let { put("name", it) }
            put("size", item.size)
            item.mime?.let { put("mime", it) }
            item.createdAt?.let { put("created_at", it) }
            put("ts", item.timestamp)
            item.sender?.let {
                put("from", JSONObject().put("client", it))
            }
            put("is_local", item.isLocal)
            put("local_expires_at", item.localExpiresAt)
        }
        val extras = Bundle().apply {
            if (thumbnailBlob != null && thumbnailBlob.size <= MAX_BINDER_BLOB_BYTES) {
                putByteArray(RelayContentProvider.KEY_THUMB, thumbnailBlob)
            }
            if (contentBlob != null && contentBlob.size <= MAX_BINDER_BLOB_BYTES) {
                putByteArray(RelayContentProvider.KEY_CONTENT, contentBlob)
            }
            if (!sourceUrl.isNullOrBlank()) {
                putString(RelayContentProvider.KEY_SOURCE_URL, sourceUrl)
            }
        }
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_UPSERT_ITEM,
            json.toString(),
            extras
        )
    }

    fun replaceAllJson(context: Context, itemsArray: JSONArray) {
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_REPLACE_ALL,
            itemsArray.toString(),
            null
        )
    }

    fun syncFromServer(
        context: Context,
        response: JSONObject,
        limit: Int? = RelayConfig.DEFAULT_SYNC_LIMIT,
        ignoreDismissed: Boolean = false
    ): RelayStore.SyncResult {
        val jsonText = response.toString()
        val extras = Bundle().apply {
            putInt(RelayContentProvider.KEY_SYNC_LIMIT, limit ?: -1)
            putBoolean(RelayContentProvider.KEY_IGNORE_DISMISSED, ignoreDismissed)
        }
        var tempFile: File? = null
        try {
            val arg = if (jsonText.toByteArray(Charsets.UTF_8).size > MAX_BINDER_JSON_BYTES) {
                File(context.cacheDir, "sync_${UUID.randomUUID()}.json").also { file ->
                    file.writeText(jsonText, Charsets.UTF_8)
                    tempFile = file
                    extras.putString(RelayContentProvider.KEY_PAYLOAD_FILE, file.absolutePath)
                }
                null
            } else {
                jsonText
            }
            val bundle = context.contentResolver.call(
                RelayContentProvider.ITEMS_URI,
                RelayContentProvider.METHOD_SYNC_SERVER,
                arg,
                extras
            )
            return RelayStore.SyncResult(
                changed = bundle?.getBoolean(RelayContentProvider.KEY_SYNC_CHANGED, false) ?: false,
                addedCount = bundle?.getInt(RelayContentProvider.KEY_SYNC_ADDED, 0) ?: 0,
                updatedCount = bundle?.getInt(RelayContentProvider.KEY_SYNC_UPDATED, 0) ?: 0,
                removedIds = bundle?.getStringArrayList(RelayContentProvider.KEY_SYNC_REMOVED_IDS)
                    ?: emptyList(),
                localCount = bundle?.getInt(RelayContentProvider.KEY_SYNC_LOCAL_COUNT, 0) ?: 0,
                serverCount = bundle?.getInt(RelayContentProvider.KEY_SYNC_SERVER_COUNT, 0) ?: 0,
                total = bundle?.getInt(RelayContentProvider.KEY_SYNC_TOTAL, 0) ?: 0
            )
        } finally {
            tempFile?.let { runCatching { it.delete() } }
        }
    }

    fun deleteItem(context: Context, id: String) {
        if (id.isBlank()) return
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_DELETE_ITEM,
            id,
            null
        )
    }

    fun dismissItem(context: Context, id: String) {
        if (id.isBlank()) return
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_DISMISS_ITEM,
            id,
            null
        )
    }

    fun dismissAllLocal(context: Context) {
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_DISMISS_ALL,
            null,
            null
        )
    }

    fun clearAll(context: Context) {
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_CLEAR_ALL,
            null,
            null
        )
    }

    fun getThumbnailBlob(context: Context, id: String): ByteArray? =
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_GET_THUMB,
            id,
            null
        )?.getByteArray(RelayContentProvider.KEY_BYTES)

    fun saveThumbnailBlob(context: Context, id: String, bytes: ByteArray) {
        if (bytes.size > MAX_BINDER_BLOB_BYTES) return
        val extras = Bundle().apply { putByteArray(RelayContentProvider.KEY_BYTES, bytes) }
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_SAVE_THUMB,
            id,
            extras
        )
    }

    fun getContentBlob(context: Context, id: String): ByteArray? =
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_GET_CONTENT,
            id,
            null
        )?.getByteArray(RelayContentProvider.KEY_BYTES)

    fun pasteIntoFocusedInput(context: Context, text: String): String =
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_PASTE_TEXT,
            text,
            null
        )?.getString(RelayContentProvider.KEY_PASTE_RESULT)
            ?: RelayPasteAccessibilityService.RESULT_NEED_ACCESSIBILITY

    fun checkFocusedInput(context: Context): String =
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_CHECK_FOCUSED_INPUT,
            null,
            null
        )?.getString(RelayContentProvider.KEY_PASTE_RESULT)
            ?: RelayPasteAccessibilityService.RESULT_NEED_ACCESSIBILITY

    fun pasteClipboardIntoFocusedInput(context: Context): String =
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_PASTE_CLIPBOARD,
            null,
            null
        )?.getString(RelayContentProvider.KEY_PASTE_RESULT)
            ?: RelayPasteAccessibilityService.RESULT_NEED_ACCESSIBILITY

    data class DragCacheState(
        val uri: Uri?,
        val size: Long,
        val isDownloading: Boolean
    )

    fun getDragCacheState(context: Context, id: String): DragCacheState {
        if (id.isBlank()) return DragCacheState(null, 0L, false)
        val bundle = context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_GET_DRAG_CACHE_STATE,
            id,
            null
        )
        val uri = bundle?.getString(RelayContentProvider.KEY_DRAG_URI)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val size = bundle?.getLong(RelayContentProvider.KEY_CACHED_SIZE, 0L) ?: 0L
        val isDownloading = bundle?.getBoolean(RelayContentProvider.KEY_DOWNLOADING, false) ?: false
        return DragCacheState(uri = uri, size = size, isDownloading = isDownloading)
    }

    fun prepareDragFile(context: Context, id: String, sourceUrl: String? = null): Boolean {
        if (id.isBlank()) return false
        val extras = if (!sourceUrl.isNullOrBlank()) {
            Bundle().apply { putString(RelayContentProvider.KEY_SOURCE_URL, sourceUrl) }
        } else {
            null
        }
        return context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_PREPARE_DRAG_FILE,
            id,
            extras
        )?.getBoolean(RelayContentProvider.KEY_CACHE_READY, false) ?: false
    }

    fun isItemDownloading(context: Context, id: String): Boolean {
        if (id.isBlank()) return false
        return context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_IS_ITEM_DOWNLOADING,
            id,
            null
        )?.getBoolean(RelayContentProvider.KEY_DOWNLOADING, false) ?: false
    }

    fun exposeDragUri(context: Context, id: String): Uri? {
        if (id.isBlank()) return null
        val bundle = context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_EXPOSE_DRAG_URI,
            id,
            null
        )
        return bundle?.getString(RelayContentProvider.KEY_DRAG_URI)
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Uri.parse(it) }.getOrNull() }
    }

    fun scheduleHideDragUri(context: Context, id: String, delayMs: Long = 30_000L) {
        if (id.isBlank()) return
        val extras = Bundle().apply {
            putLong(RelayContentProvider.KEY_HIDE_DELAY_MS, delayMs)
        }
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_HIDE_DRAG_URI,
            id,
            extras
        )
    }

    fun addLocalStashText(context: Context, text: String) {
        val nowMs = System.currentTimeMillis()
        val id = "local_${UUID.randomUUID()}"
        val json = JSONObject().apply {
            put("id", id)
            put("type", "text")
            put("text", text)
            put("size", text.toByteArray(Charsets.UTF_8).size.toLong())
            put("mime", "text/plain")
            put("created_at", isoUtcNow(nowMs))
            put("ts", nowMs / 1000.0)
            put("from", JSONObject().put("client", "本机"))
            put("is_local", true)
            put("local_expires_at", nowMs + RelayConfig.LOCAL_STASH_TTL_MS)
        }
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_ADD_LOCAL_STASH,
            json.toString(),
            null
        )
    }

    fun addLocalStashFile(
        context: Context,
        name: String,
        mime: String?,
        pfd: android.os.ParcelFileDescriptor?,
        stream: InputStream?
    ) {
        val nowMs = System.currentTimeMillis()
        val id = "local_${UUID.randomUUID()}"
        val tempFile = File(context.cacheDir, "stash_in_$id.tmp")
        try {
            FileOutputStream(tempFile).use { output ->
                when {
                    pfd != null -> FileInputStream(pfd.fileDescriptor).use { it.copyTo(output) }
                    stream != null -> stream.copyTo(output)
                    else -> error("无法读取拖入文件内容")
                }
                output.flush()
            }
            val size = tempFile.length()
            val json = JSONObject().apply {
                put("id", id)
                put("type", "file")
                put("name", name)
                put("size", size)
                if (!mime.isNullOrBlank()) put("mime", mime)
                put("created_at", isoUtcNow(nowMs))
                put("ts", nowMs / 1000.0)
                put("from", JSONObject().put("client", "本机"))
                put("is_local", true)
                put("local_expires_at", nowMs + RelayConfig.LOCAL_STASH_TTL_MS)
            }
            val extras = Bundle().apply {
                putString(RelayContentProvider.KEY_STASH_TEMP_PATH, tempFile.absolutePath)
            }
            context.contentResolver.call(
                RelayContentProvider.ITEMS_URI,
                RelayContentProvider.METHOD_ADD_LOCAL_STASH,
                json.toString(),
                extras
            )
        } finally {
            if (tempFile.exists()) {
                runCatching { tempFile.delete() }
            }
        }
    }

    fun openLocalStashStream(context: Context, id: String): InputStream? {
        if (id.isBlank()) return null
        return runCatching {
            context.contentResolver.openInputStream(RelayContentProvider.buildLocalStashUri(id))
        }.getOrNull()
    }

    fun pruneLocalLifecycle(context: Context): Boolean =
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_PRUNE_LOCAL_LIFECYCLE,
            null,
            null
        )?.getBoolean(RelayContentProvider.KEY_SYNC_CHANGED, false) ?: false

    fun listTrash(context: Context): List<LocalTrashItem> {
        val raw = context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_LIST_TRASH,
            null,
            null
        )?.getString(RelayContentProvider.KEY_TRASH_JSON) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val result = mutableListOf<LocalTrashItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val item = RelayItem.fromJson(obj)
            result.add(
                LocalTrashItem(
                    item = item,
                    deletedAt = obj.optLong("deleted_at", 0L),
                    trashExpiresAt = obj.optLong("trash_expires_at", 0L)
                )
            )
        }
        return result
    }

    fun restoreFromTrash(context: Context, id: String): Boolean {
        if (id.isBlank()) return false
        return context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_RESTORE_TRASH,
            id,
            null
        )?.getBoolean(RelayContentProvider.KEY_CACHE_READY, false) ?: false
    }

    fun deleteFromTrash(context: Context, id: String): Boolean {
        if (id.isBlank()) return false
        return context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_DELETE_TRASH,
            id,
            null
        )?.getBoolean(RelayContentProvider.KEY_CACHE_READY, false) ?: false
    }

    fun clearTrash(context: Context): Int =
        context.contentResolver.call(
            RelayContentProvider.ITEMS_URI,
            RelayContentProvider.METHOD_CLEAR_TRASH,
            null,
            null
        )?.getInt(RelayContentProvider.KEY_SYNC_LOCAL_COUNT, 0) ?: 0

    private fun isoUtcNow(nowMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(nowMs))
    }

    private const val MAX_BINDER_BLOB_BYTES = 512 * 1024
    private const val MAX_BINDER_JSON_BYTES = 256 * 1024
}
