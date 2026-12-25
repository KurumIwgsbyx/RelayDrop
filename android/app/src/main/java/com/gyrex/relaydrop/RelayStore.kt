package com.gyrex.relaydrop

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

class RelayStore private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    data class SyncResult(
        val changed: Boolean,
        val addedCount: Int,
        val updatedCount: Int,
        val removedIds: List<String>,
        val localCount: Int,
        val serverCount: Int,
        val total: Int,
        val permanentlyDeletedTrashIds: List<String> = emptyList()
    )

    data class LocalLifecycleResult(
        val movedToTrashIds: List<String>,
        val permanentlyDeletedIds: List<String>
    ) {
        val changed: Boolean get() = movedToTrashIds.isNotEmpty() || permanentlyDeletedIds.isNotEmpty()
    }

    private val appContext = context.applicationContext
    private val storeLock = Any()
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    @Volatile
    private var migratedLegacyCache = false

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE items (
                id TEXT PRIMARY KEY,
                type TEXT NOT NULL,
                text TEXT,
                name TEXT,
                size INTEGER NOT NULL DEFAULT 0,
                mime TEXT,
                created_at TEXT,
                ts REAL NOT NULL DEFAULT 0,
                sender TEXT,
                is_local INTEGER NOT NULL DEFAULT 0,
                local_expires_at INTEGER NOT NULL DEFAULT 0,
                thumbnail_blob BLOB,
                content_blob BLOB
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_items_ts ON items(ts DESC)")
        createLocalTrashTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE items ADD COLUMN is_local INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE items ADD COLUMN local_expires_at INTEGER NOT NULL DEFAULT 0")
            createLocalTrashTable(db)
        } else {
            db.execSQL("DROP TABLE IF EXISTS items")
            db.execSQL("DROP TABLE IF EXISTS $TABLE_LOCAL_TRASH")
            onCreate(db)
        }
    }

    private fun createLocalTrashTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_LOCAL_TRASH (
                id TEXT PRIMARY KEY,
                type TEXT NOT NULL,
                text TEXT,
                name TEXT,
                size INTEGER NOT NULL DEFAULT 0,
                mime TEXT,
                created_at TEXT,
                ts REAL NOT NULL DEFAULT 0,
                sender TEXT,
                local_expires_at INTEGER NOT NULL DEFAULT 0,
                thumbnail_blob BLOB,
                content_blob BLOB,
                deleted_at INTEGER NOT NULL DEFAULT 0,
                trash_expires_at INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_local_trash_deleted ON $TABLE_LOCAL_TRASH(deleted_at DESC)")
    }

    fun listItems(): List<RelayItem> = synchronized(storeLock) {
        migrateLegacyPrefsIfNeeded()
        return queryAllItemsLocked(readableDatabase)
    }

    fun getItem(id: String): RelayItem? = synchronized(storeLock) {
        readableDatabase.query(
            TABLE_ITEMS,
            ITEM_COLUMNS,
            "id = ?",
            arrayOf(id),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return itemFromCursor(cursor)
        }
    }

    fun upsertItem(
        item: RelayItem,
        thumbnailBlob: ByteArray? = null,
        contentBlob: ByteArray? = null
    ) = synchronized(storeLock) {
        if (item.id.isBlank()) return
        val dismissedMap = loadDismissedMapLocked()
        if (dismissedMap.remove(item.id.lowercase(Locale.ROOT)) != null) {
            saveDismissedMapLocked(dismissedMap)
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existingThumb = if (thumbnailBlob == null) queryBlob(db, "thumbnail_blob", item.id) else null
            val existingContent = if (contentBlob == null) queryBlob(db, "content_blob", item.id) else null
            val values = metadataContentValues(item, includeId = true).apply {
                val thumb = thumbnailBlob ?: existingThumb
                if (thumb != null) put("thumbnail_blob", thumb) else putNull("thumbnail_blob")
                val content = contentBlob ?: existingContent
                if (content != null) put("content_blob", content) else putNull("content_blob")
            }
            db.insertWithOnConflict(TABLE_ITEMS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun syncFromServer(
        response: JSONObject,
        limit: Int?,
        ignoreDismissed: Boolean
    ): SyncResult = synchronized(storeLock) {
        migrateLegacyPrefsIfNeeded()
        val itemsArray = response.optJSONArray("items") ?: JSONArray()
        val serverItems = mutableListOf<RelayItem>()
        val seenLowerIds = HashSet<String>()
        for (i in 0 until itemsArray.length()) {
            val json = itemsArray.optJSONObject(i) ?: continue
            val parsed = RelayItem.fromJson(json)
            if (parsed.id.isBlank()) continue
            val lowerId = parsed.id.lowercase(Locale.ROOT)
            if (seenLowerIds.add(lowerId)) {
                serverItems.add(parsed)
            }
        }
        val serverIdSet = seenLowerIds
        val total = response.optInt("total", serverItems.size).coerceAtLeast(serverItems.size)

        val activeIdsJson = response.optJSONArray("active_ids")
        val activeIdsSet: Set<String>? = when {
            activeIdsJson != null -> buildSet {
                for (i in 0 until activeIdsJson.length()) {
                    val rawId = activeIdsJson.optString(i).trim()
                    if (rawId.isNotEmpty()) add(rawId.lowercase(Locale.ROOT))
                }
            }
            limit == null || limit <= 0 -> serverIdSet
            serverItems.size < limit -> serverIdSet
            else -> null
        }

        val dismissedMap = loadDismissedMapLocked()
        var dismissedChanged = false
        if (ignoreDismissed) {
            if (limit == null || limit <= 0) {
                if (dismissedMap.isNotEmpty()) {
                    dismissedMap.clear()
                    dismissedChanged = true
                }
            } else if (serverIdSet.isNotEmpty()) {
                for (key in serverIdSet) {
                    if (dismissedMap.remove(key) != null) {
                        dismissedChanged = true
                    }
                }
            }
            if (dismissedChanged) {
                saveDismissedMapLocked(dismissedMap)
            }
        }

        val activeItems = if (ignoreDismissed) {
            serverItems
        } else {
            serverItems.filter { !dismissedMap.containsKey(it.id.lowercase(Locale.ROOT)) }
        }

        val removedIds = mutableListOf<String>()
        var addedCount = 0
        var updatedCount = 0
        val localCount: Int
        val lifecycleResult: LocalLifecycleResult

        val db = writableDatabase
        db.beginTransaction()
        try {
            lifecycleResult = pruneLocalLifecycleLocked(db, System.currentTimeMillis())
            removedIds.addAll(lifecycleResult.movedToTrashIds)

            val existingByLowerId = HashMap<String, RelayItem>()
            queryAllItemsLocked(db).forEach { existing ->
                if (existing.id.isNotBlank()) {
                    existingByLowerId[existing.id.lowercase(Locale.ROOT)] = existing
                }
            }

            val minServerTs = if (serverItems.isNotEmpty()) {
                serverItems.minOf { it.timestamp }
            } else {
                0.0
            }

            val toRemove = mutableListOf<Pair<String, String>>()
            for ((lowerId, existing) in existingByLowerId) {
                if (existing.isLocal) continue
                val isGhost = if (activeIdsSet != null) {
                    !activeIdsSet.contains(lowerId)
                } else {
                    serverItems.isNotEmpty() && existing.timestamp >= minServerTs && !serverIdSet.contains(lowerId)
                }
                val isLocallyDismissed = !ignoreDismissed && dismissedMap.containsKey(lowerId)
                if (isGhost || isLocallyDismissed) {
                    toRemove.add(lowerId to existing.id)
                }
            }

            for ((lowerId, originalId) in toRemove) {
                db.delete(TABLE_ITEMS, "id = ?", arrayOf(originalId))
                existingByLowerId.remove(lowerId)
                removedIds.add(originalId)
            }

            for (incoming in activeItems) {
                val lowerId = incoming.id.lowercase(Locale.ROOT)
                val existing = existingByLowerId[lowerId]
                if (existing == null) {
                    db.insertWithOnConflict(
                        TABLE_ITEMS,
                        null,
                        metadataContentValues(incoming, includeId = true),
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                    existingByLowerId[lowerId] = incoming
                    addedCount++
                } else if (itemMetadataChanged(existing, incoming)) {
                    db.update(
                        TABLE_ITEMS,
                        metadataContentValues(incoming, includeId = false),
                        "id = ?",
                        arrayOf(existing.id)
                    )
                    existingByLowerId[lowerId] = incoming
                    updatedCount++
                }
            }

            localCount = countItemsLocked(db)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        val changed = addedCount > 0 || updatedCount > 0 || removedIds.isNotEmpty()
        return SyncResult(
            changed = changed,
            addedCount = addedCount,
            updatedCount = updatedCount,
            removedIds = removedIds,
            localCount = localCount,
            serverCount = serverItems.size,
            total = total,
            permanentlyDeletedTrashIds = lifecycleResult.permanentlyDeletedIds
        )
    }

    fun replaceAll(items: List<RelayItem>) = synchronized(storeLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existingThumbs = mutableMapOf<String, ByteArray>()
            val existingContents = mutableMapOf<String, ByteArray>()
            db.query(
                TABLE_ITEMS,
                arrayOf("id", "thumbnail_blob", "content_blob"),
                "thumbnail_blob IS NOT NULL OR content_blob IS NOT NULL",
                null,
                null,
                null,
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    cursor.getBlob(1)?.let { existingThumbs[id] = it }
                    cursor.getBlob(2)?.let { existingContents[id] = it }
                }
            }
            db.delete(TABLE_ITEMS, "is_local = 0", null)
            items.forEach { item ->
                if (item.id.isBlank()) return@forEach
                val values = metadataContentValues(item, includeId = true).apply {
                    existingThumbs[item.id]?.let { put("thumbnail_blob", it) }
                    existingContents[item.id]?.let { put("content_blob", it) }
                }
                db.insertWithOnConflict(TABLE_ITEMS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteItem(id: String): Boolean = synchronized(storeLock) {
        if (id.isBlank()) return false
        val db = writableDatabase
        val existing = getItemLocked(db, id) ?: return false
        if (existing.isLocal) {
            db.beginTransaction()
            try {
                moveItemToTrashLocked(db, id, System.currentTimeMillis())
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return true
        }
        val dismissedMap = loadDismissedMapLocked()
        addDismissedLocked(dismissedMap, id)
        saveDismissedMapLocked(dismissedMap)
        return db.delete(TABLE_ITEMS, "id = ?", arrayOf(id)) > 0
    }

    fun dismissItem(id: String): Boolean = synchronized(storeLock) {
        if (id.isBlank()) return false
        val db = writableDatabase
        val existing = getItemLocked(db, id) ?: return false
        if (existing.isLocal) {
            db.beginTransaction()
            try {
                moveItemToTrashLocked(db, id, System.currentTimeMillis())
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            return true
        }
        val dismissedMap = loadDismissedMapLocked()
        addDismissedLocked(dismissedMap, id)
        saveDismissedMapLocked(dismissedMap)
        return db.delete(TABLE_ITEMS, "id = ?", arrayOf(id)) > 0
    }

    fun dismissAllLocal(): Int = synchronized(storeLock) {
        val db = writableDatabase
        val existing = queryAllItemsLocked(db)
        val dismissedMap = loadDismissedMapLocked()
        var added = false
        val nowMs = System.currentTimeMillis()
        var affected = 0
        db.beginTransaction()
        try {
            for (item in existing) {
                if (item.id.isBlank()) continue
                if (item.isLocal) {
                    if (moveItemToTrashLocked(db, item.id, nowMs)) affected++
                } else {
                    addDismissedLocked(dismissedMap, item.id)
                    added = true
                    affected += db.delete(TABLE_ITEMS, "id = ?", arrayOf(item.id))
                }
            }
            if (added) {
                saveDismissedMapLocked(dismissedMap)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return affected
    }

    fun clearAll() = synchronized(storeLock) {
        writableDatabase.delete(TABLE_ITEMS, "is_local = 0", null)
    }

    fun getThumbnailBlob(id: String): ByteArray? =
        queryBlob(readableDatabase, "thumbnail_blob", id)

    fun saveThumbnailBlob(id: String, bytes: ByteArray) {
        val values = ContentValues().apply { put("thumbnail_blob", bytes) }
        writableDatabase.update(TABLE_ITEMS, values, "id = ?", arrayOf(id))
    }

    fun getContentBlob(id: String): ByteArray? =
        queryBlob(readableDatabase, "content_blob", id)

    fun pruneLocalLifecycle(nowMs: Long = System.currentTimeMillis()): LocalLifecycleResult =
        synchronized(storeLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val result = pruneLocalLifecycleLocked(db, nowMs)
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }

    fun listTrash(nowMs: Long = System.currentTimeMillis()): List<LocalTrashItem> =
        synchronized(storeLock) {
            val db = readableDatabase
            val result = mutableListOf<LocalTrashItem>()
            db.query(
                TABLE_LOCAL_TRASH,
                TRASH_COLUMNS,
                "trash_expires_at <= 0 OR trash_expires_at > ?",
                arrayOf(nowMs.toString()),
                null,
                null,
                "deleted_at DESC"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    result.add(
                        LocalTrashItem(
                            item = RelayItem(
                                id = cursor.getString(0),
                                type = cursor.getString(1),
                                text = cursor.getString(2),
                                name = cursor.getString(3),
                                size = cursor.getLong(4),
                                mime = cursor.getString(5),
                                createdAt = cursor.getString(6),
                                timestamp = cursor.getDouble(7),
                                sender = cursor.getString(8),
                                isLocal = true,
                                localExpiresAt = cursor.getLong(9)
                            ),
                            deletedAt = cursor.getLong(10),
                            trashExpiresAt = cursor.getLong(11)
                        )
                    )
                }
            }
            return result
        }

    fun restoreFromTrash(id: String, nowMs: Long = System.currentTimeMillis()): Boolean =
        synchronized(storeLock) {
            if (id.isBlank()) return false
            val db = writableDatabase
            db.beginTransaction()
            try {
                val values = ContentValues()
                db.query(
                    TABLE_LOCAL_TRASH,
                    arrayOf(
                        "id", "type", "text", "name", "size", "mime", "created_at", "ts",
                        "sender", "thumbnail_blob", "content_blob"
                    ),
                    "id = ?",
                    arrayOf(id),
                    null,
                    null,
                    null
                ).use { cursor ->
                    if (!cursor.moveToFirst()) return false
                    values.put("id", cursor.getString(0))
                    values.put("type", cursor.getString(1))
                    values.put("text", cursor.getString(2))
                    values.put("name", cursor.getString(3))
                    values.put("size", cursor.getLong(4))
                    values.put("mime", cursor.getString(5))
                    values.put("created_at", cursor.getString(6))
                    values.put("ts", cursor.getDouble(7))
                    values.put("sender", cursor.getString(8))
                    values.put("is_local", 1)
                    values.put("local_expires_at", nowMs + RelayConfig.LOCAL_STASH_TTL_MS)
                    if (!cursor.isNull(9)) values.put("thumbnail_blob", cursor.getBlob(9))
                    if (!cursor.isNull(10)) values.put("content_blob", cursor.getBlob(10))
                }
                db.insertWithOnConflict(TABLE_ITEMS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                db.delete(TABLE_LOCAL_TRASH, "id = ?", arrayOf(id))
                db.setTransactionSuccessful()
                return true
            } finally {
                db.endTransaction()
            }
        }

    fun deleteFromTrash(id: String): Boolean = synchronized(storeLock) {
        if (id.isBlank()) return false
        return writableDatabase.delete(TABLE_LOCAL_TRASH, "id = ?", arrayOf(id)) > 0
    }

    fun clearTrash(): List<String> = synchronized(storeLock) {
        val db = writableDatabase
        val ids = mutableListOf<String>()
        db.beginTransaction()
        try {
            db.query(TABLE_LOCAL_TRASH, arrayOf("id"), null, null, null, null, null).use { cursor ->
                while (cursor.moveToNext()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { ids.add(it) }
                }
            }
            db.delete(TABLE_LOCAL_TRASH, null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ids
    }

    private fun pruneLocalLifecycleLocked(db: SQLiteDatabase, nowMs: Long): LocalLifecycleResult {
        val movedToTrash = mutableListOf<String>()
        db.query(
            TABLE_ITEMS,
            arrayOf("id"),
            "is_local = 1 AND local_expires_at > 0 AND local_expires_at <= ?",
            arrayOf(nowMs.toString()),
            null,
            null,
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { movedToTrash.add(it) }
            }
        }
        movedToTrash.forEach { id ->
            moveItemToTrashLocked(db, id, nowMs)
        }

        val permanentlyDeleted = mutableListOf<String>()
        db.query(
            TABLE_LOCAL_TRASH,
            arrayOf("id"),
            "trash_expires_at > 0 AND trash_expires_at <= ?",
            arrayOf(nowMs.toString()),
            null,
            null,
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { permanentlyDeleted.add(it) }
            }
        }
        if (permanentlyDeleted.isNotEmpty()) {
            db.delete(
                TABLE_LOCAL_TRASH,
                "trash_expires_at > 0 AND trash_expires_at <= ?",
                arrayOf(nowMs.toString())
            )
        }
        return LocalLifecycleResult(movedToTrash, permanentlyDeleted)
    }

    private fun moveItemToTrashLocked(db: SQLiteDatabase, id: String, nowMs: Long): Boolean {
        val values = ContentValues()
        db.query(
            TABLE_ITEMS,
            arrayOf(
                "id", "type", "text", "name", "size", "mime", "created_at", "ts",
                "sender", "local_expires_at", "thumbnail_blob", "content_blob"
            ),
            "id = ?",
            arrayOf(id),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return false
            values.put("id", cursor.getString(0))
            values.put("type", cursor.getString(1))
            values.put("text", cursor.getString(2))
            values.put("name", cursor.getString(3))
            values.put("size", cursor.getLong(4))
            values.put("mime", cursor.getString(5))
            values.put("created_at", cursor.getString(6))
            values.put("ts", cursor.getDouble(7))
            values.put("sender", cursor.getString(8))
            values.put("local_expires_at", cursor.getLong(9))
            if (!cursor.isNull(10)) values.put("thumbnail_blob", cursor.getBlob(10))
            if (!cursor.isNull(11)) values.put("content_blob", cursor.getBlob(11))
            values.put("deleted_at", nowMs)
            values.put("trash_expires_at", nowMs + RelayConfig.LOCAL_TRASH_TTL_MS)
        }
        db.insertWithOnConflict(TABLE_LOCAL_TRASH, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        return db.delete(TABLE_ITEMS, "id = ?", arrayOf(id)) > 0
    }

    private fun getItemLocked(db: SQLiteDatabase, id: String): RelayItem? {
        db.query(
            TABLE_ITEMS,
            ITEM_COLUMNS,
            "id = ?",
            arrayOf(id),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return itemFromCursor(cursor)
        }
    }

    private fun queryAllItemsLocked(db: SQLiteDatabase): List<RelayItem> {
        val result = mutableListOf<RelayItem>()
        db.query(
            TABLE_ITEMS,
            ITEM_COLUMNS,
            null,
            null,
            null,
            null,
            "ts DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(itemFromCursor(cursor))
            }
        }
        return result
    }

    private fun itemFromCursor(cursor: Cursor): RelayItem =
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
            isLocal = cursor.getInt(9) != 0,
            localExpiresAt = cursor.getLong(10)
        )

    private fun metadataContentValues(item: RelayItem, includeId: Boolean): ContentValues =
        ContentValues().apply {
            if (includeId) put("id", item.id)
            put("type", item.type)
            put("text", item.text)
            put("name", item.name)
            put("size", item.size)
            put("mime", item.mime)
            put("created_at", item.createdAt)
            put("ts", item.timestamp)
            put("sender", item.sender)
            put("is_local", if (item.isLocal) 1 else 0)
            put("local_expires_at", item.localExpiresAt)
        }

    private fun itemMetadataChanged(existing: RelayItem, incoming: RelayItem): Boolean =
        existing.type != incoming.type ||
            existing.text != incoming.text ||
            existing.name != incoming.name ||
            existing.size != incoming.size ||
            existing.mime != incoming.mime ||
            existing.createdAt != incoming.createdAt ||
            abs(existing.timestamp - incoming.timestamp) > 1e-6 ||
            existing.sender != incoming.sender ||
            existing.isLocal != incoming.isLocal ||
            existing.localExpiresAt != incoming.localExpiresAt

    private fun loadDismissedMapLocked(): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        val raw = prefs.getString(PREF_DISMISSED_IDS, null) ?: return map
        try {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val id = array.optString(i).trim()
                if (id.isNotEmpty()) {
                    map[id.lowercase(Locale.ROOT)] = id
                }
            }
        } catch (_: Exception) {
            prefs.edit().remove(PREF_DISMISSED_IDS).commit()
        }
        return map
    }

    private fun addDismissedLocked(map: LinkedHashMap<String, String>, id: String) {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) return
        val key = trimmed.lowercase(Locale.ROOT)
        map.remove(key)
        map[key] = trimmed
    }

    private fun saveDismissedMapLocked(map: LinkedHashMap<String, String>) {
        if (map.size > RelayConfig.MAX_DISMISSED_IDS) {
            val excess = map.size - RelayConfig.MAX_DISMISSED_IDS
            val iterator = map.entries.iterator()
            var removed = 0
            while (iterator.hasNext() && removed < excess) {
                iterator.next()
                iterator.remove()
                removed++
            }
        }
        val array = JSONArray()
        map.values.forEach { array.put(it) }
        prefs.edit().putString(PREF_DISMISSED_IDS, array.toString()).commit()
    }

    private fun queryBlob(db: SQLiteDatabase, column: String, id: String): ByteArray? {
        db.query(
            TABLE_ITEMS,
            arrayOf(column),
            "id = ?",
            arrayOf(id),
            null,
            null,
            null
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) return null
            return cursor.getBlob(0)
        }
    }

    private fun migrateLegacyPrefsIfNeeded() {
        if (migratedLegacyCache) return
        synchronized(this) {
            if (migratedLegacyCache) return
            migratedLegacyCache = true
            val legacy = prefs.getString("items_cache", null) ?: return
            try {
                val array = JSONArray(legacy)
                val loaded = mutableListOf<RelayItem>()
                for (i in 0 until array.length()) {
                    val json = array.optJSONObject(i) ?: continue
                    if (json.optString("id").isNotBlank()) loaded.add(RelayItem.fromJson(json))
                }
                if (loaded.isNotEmpty() && countItems() == 0) {
                    replaceAll(loaded)
                }
                prefs.edit().remove("items_cache").apply()
            } catch (_: Exception) {
                prefs.edit().remove("items_cache").apply()
            }
        }
    }

    private fun countItems(): Int = countItemsLocked(readableDatabase)

    private fun countItemsLocked(db: SQLiteDatabase): Int {
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_ITEMS", null).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
    }

    companion object {
        private const val DB_NAME = "relaydrop.db"
        private const val DB_VERSION = 2
        private const val TABLE_ITEMS = "items"
        private const val TABLE_LOCAL_TRASH = "local_trash"
        private const val PREFS_NAME = "relaydrop"
        private const val PREF_DISMISSED_IDS = "dismissed_ids_json"
        private val ITEM_COLUMNS = arrayOf(
            "id", "type", "text", "name", "size", "mime", "created_at", "ts", "sender",
            "is_local", "local_expires_at"
        )
        private val TRASH_COLUMNS = arrayOf(
            "id", "type", "text", "name", "size", "mime", "created_at", "ts", "sender",
            "local_expires_at", "deleted_at", "trash_expires_at"
        )

        @Volatile
        private var instance: RelayStore? = null

        fun get(context: Context): RelayStore =
            instance ?: synchronized(this) {
                instance ?: RelayStore(context).also { instance = it }
            }
    }
}
