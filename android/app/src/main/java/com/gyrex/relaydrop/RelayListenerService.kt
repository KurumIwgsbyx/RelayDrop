package com.gyrex.relaydrop

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Base64
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class RelayListenerService : Service() {
    private val seenEvents = LinkedHashSet<String>()
    private val dedupeLock = Any()
    private val reconnectLock = java.lang.Object()
    private val syncExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var running = false

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var currentBaseUrl: String = ""

    private var listenerThread: Thread? = null

    private val statusObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            if (!running) return
            val latest = RelayConfig.baseUrl(this@RelayListenerService).trimEnd('/')
            if (currentBaseUrl.isNotEmpty() && latest != currentBaseUrl) {
                synchronized(reconnectLock) {
                    reconnectLock.notifyAll()
                }
                Thread { runCatching { activeConnection?.disconnect() } }.start()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        FloatingShortcutHelper.ensureDynamicShortcut(this)
        startForegroundCompat()
        contentResolver.registerContentObserver(RelayContentProvider.STATUS_URI, true, statusObserver)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (intent?.action == ACTION_STOP || !RelayConfig.isListenerEnabled(this)) {
            stopListener()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        startListenerIfNeeded()
        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { contentResolver.unregisterContentObserver(statusObserver) }
        stopListener()
        syncExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = RelayNotifications.buildServiceNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                RelayNotifications.SERVICE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(RelayNotifications.SERVICE_NOTIFICATION_ID, notification)
        }
    }

    private fun startListenerIfNeeded() {
        if (running && listenerThread?.isAlive == true) return
        running = true
        RelayConfig.setListenerRunning(this, true)
        listenerThread = Thread({
            listenLoop()
        }, "RelaySseListener").apply { start() }
    }

    private fun stopListener() {
        running = false
        synchronized(reconnectLock) {
            reconnectLock.notifyAll()
        }
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
        listenerThread?.interrupt()
        listenerThread = null
        runCatching { RelayConfig.setListenerRunning(this, false) }
    }

    private fun listenLoop() {
        var shouldSyncOnConnect = true
        var consecutiveFailures = 0
        while (running) {
            var conn: HttpURLConnection? = null
            var reconnectDelayMs = 2_000L
            try {
                val base = RelayConfig.baseUrl(this).trimEnd('/')
                currentBaseUrl = base
                conn = (URL("$base/api/v1/events").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 45_000
                    useCaches = false
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("X-Relay-Client", RelayConfig.clientId(this@RelayListenerService))
                }
                activeConnection = conn
                if (conn.responseCode !in 200..299) {
                    throw IllegalStateException("SSE HTTP ${conn.responseCode}")
                }
                consecutiveFailures = 0
                if (shouldSyncOnConnect) {
                    shouldSyncOnConnect = false
                    triggerReconnectSync()
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (running) {
                        val line = reader.readLine()
                        if (line == null) {
                            shouldSyncOnConnect = true
                            reconnectDelayMs = 300L
                            consecutiveFailures = 0
                            break
                        }
                        if (line.startsWith("data:")) {
                            val payload = line.substring(5).trim()
                            if (payload.isNotEmpty()) handleEventJson(payload)
                        }
                    }
                }
            } catch (_: Exception) {
                shouldSyncOnConnect = true
                consecutiveFailures++
                reconnectDelayMs = minOf(30_000L, 2_000L shl minOf(consecutiveFailures - 1, 4))
            } finally {
                runCatching { conn?.disconnect() }
                if (activeConnection === conn) activeConnection = null
            }
            if (running) {
                synchronized(reconnectLock) {
                    if (running) {
                        try {
                            reconnectLock.wait(reconnectDelayMs)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
        }
    }

    private fun triggerReconnectSync() {
        if (!running || syncExecutor.isShutdown) return
        runCatching {
            syncExecutor.execute {
                if (!running) return@execute
                try {
                    val response = RelayConfig.api(this)
                        .listItemsResponse(RelayConfig.DEFAULT_SYNC_LIMIT)
                    val result = RelayRepo.syncFromServer(
                        this,
                        response,
                        limit = RelayConfig.DEFAULT_SYNC_LIMIT,
                        ignoreDismissed = false
                    )
                    result.removedIds.forEach { removedId ->
                        RelayNotifications.cancelItem(this, removedId)
                    }
                } catch (_: Exception) {
                    // Best-effort catch-up sync; SSE listener continues independently.
                }
            }
        }
    }

    private fun handleEventJson(raw: String) {
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (json.optString("app") != "lan-relay") return
        if (json.optString("kind") != "event") return

        val event = json.optString("event")
        val ts = json.optDouble("ts", 0.0)
        when (event) {
            "item_created" -> handleItemCreated(json, ts)
            "item_deleted" -> handleItemDeleted(json, ts)
            "cleared" -> handleCleared(ts)
        }
    }

    private fun handleItemCreated(json: JSONObject, eventTs: Double) {
        val itemJson = json.optJSONObject("item") ?: return
        val parsed = RelayItem.fromJson(itemJson)
        if (parsed.id.isBlank()) return
        if (!markEventSeen("create:${parsed.id}")) return

        val fromClient = json.optJSONObject("from")?.optString("client")
            ?.takeUnless { it.isBlank() || it == "null" }
        val item = if (parsed.sender == null && fromClient != null) {
            parsed.copy(sender = fromClient)
        } else {
            parsed
        }

        val thumbB64 = itemJson.optString("thumbnail_b64")
            .takeIf { it.isNotBlank() && it != "null" }
            ?: json.optString("thumbnail_b64").takeIf { it.isNotBlank() && it != "null" }
        val contentB64 = itemJson.optString("content_b64")
            .takeIf { it.isNotBlank() && it != "null" }
            ?: json.optString("content_b64").takeIf { it.isNotBlank() && it != "null" }

        val ip = json.optString("ip").takeIf { it.isNotBlank() && it != "null" }
        val port = json.optInt("http_port", 0)
        val sourceUrl = if (ip != null && port in 1..65535) "http://$ip:$port" else null

        val normalizedItem = if (item.timestamp <= 0.0 && eventTs > 0.0) {
            item.copy(timestamp = eventTs)
        } else {
            item
        }

        val thumbBytes = thumbB64?.let { decodeBase64(it) } ?: if (normalizedItem.isImage) {
            runCatching { RelayConfig.api(this, sourceUrl).thumbnail(normalizedItem) }.getOrNull()
        } else {
            null
        }
        val contentBytes = contentB64?.let { decodeBase64(it) }

        RelayRepo.upsertItem(this, normalizedItem, thumbBytes, contentBytes, sourceUrl)

        val myClientId = RelayConfig.clientId(this)
        val isFromSelf = fromClient == myClientId || normalizedItem.sender == myClientId
        if (!isFromSelf && !RelayConfig.isUiForeground(this)) {
            RelayNotifications.showIncomingItem(this, normalizedItem, thumbBytes, sourceUrl)
        }
    }

    private fun handleItemDeleted(json: JSONObject, eventTs: Double) {
        val deletedId = json.optString("id")
            .takeIf { it.isNotBlank() && it != "null" }
            ?: json.optJSONObject("item")?.optString("id")
                ?.takeIf { it.isNotBlank() && it != "null" }
            ?: return
        if (!markEventSeen("delete:$deletedId:$eventTs")) return

        RelayRepo.deleteItem(this, deletedId)
        RelayNotifications.cancelItem(this, deletedId)
    }

    private fun handleCleared(eventTs: Double) {
        if (!markEventSeen("clear:$eventTs")) return
        RelayRepo.clearAll(this)
        RelayNotifications.cancelAllIncoming(this)
    }

    private fun markEventSeen(key: String): Boolean = synchronized(dedupeLock) {
        if (seenEvents.contains(key)) return false
        seenEvents.add(key)
        if (seenEvents.size > 200) {
            val iterator = seenEvents.iterator()
            if (iterator.hasNext()) {
                iterator.next()
                iterator.remove()
            }
        }
        true
    }

    private fun decodeBase64(value: String): ByteArray? =
        runCatching { Base64.decode(value, Base64.DEFAULT) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }

    companion object {
        private const val ACTION_START = "com.gyrex.relaydrop.action.START_LISTENER"
        private const val ACTION_STOP = "com.gyrex.relaydrop.action.STOP_LISTENER"

        fun start(context: Context) {
            if (!RelayConfig.isListenerEnabled(context)) return
            val intent = Intent(context, RelayListenerService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val appContext = context.applicationContext
            appContext.stopService(Intent(appContext, RelayListenerService::class.java))
        }
    }
}
