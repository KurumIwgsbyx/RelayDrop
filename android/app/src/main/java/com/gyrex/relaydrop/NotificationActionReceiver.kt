package com.gyrex.relaydrop

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.util.concurrent.Executors

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        when (intent.action) {
            ACTION_DISMISS -> {
                val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
                RelayNotifications.cancelNotification(appContext, notificationId)
            }
            ACTION_STOP_SERVICE -> {
                RelayConfig.setListenerEnabled(appContext, false)
                RelayListenerService.stop(appContext)
            }
            ACTION_COPY -> handleCopy(appContext, intent)
            ACTION_DOWNLOAD -> handleDownload(appContext, intent)
        }
    }

    private fun handleCopy(context: Context, intent: Intent) {
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        RelayNotifications.cancelNotification(context, notificationId)
        val itemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        val text = RelayRepo.getItem(context, itemId)?.text
            ?: intent.getStringExtra(EXTRA_FALLBACK_TEXT)
        if (text.isNullOrEmpty()) return
        try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RelayDrop", text))
            showToast(context, "已复制")
        } catch (_: Exception) {
            context.startActivity(
                Intent(context, ClipboardActionActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                    putExtra(ClipboardActionActivity.EXTRA_ITEM_ID, itemId)
                    putExtra(ClipboardActionActivity.EXTRA_NOTIFICATION_ID, notificationId)
                    putExtra(ClipboardActionActivity.EXTRA_FALLBACK_TEXT, text.take(32_768))
                }
            )
        }
    }

    private fun handleDownload(context: Context, intent: Intent) {
        val itemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val sourceUrl = intent.getStringExtra(EXTRA_SOURCE_URL)
        RelayNotifications.cancelNotification(context, notificationId)

        if (itemId.isBlank()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            showToast(context, "请先打开 RelayDrop 授予存储权限")
            return
        }

        val pendingResult = goAsync()
        executor.execute {
            try {
                val item = RelayRepo.getItem(context, itemId) ?: RelayItem(
                    id = itemId,
                    type = intent.getStringExtra(EXTRA_ITEM_TYPE) ?: "file",
                    text = null,
                    name = intent.getStringExtra(EXTRA_ITEM_NAME),
                    size = intent.getLongExtra(EXTRA_ITEM_SIZE, 0L),
                    mime = intent.getStringExtra(EXTRA_ITEM_MIME),
                    createdAt = null,
                    timestamp = 0.0,
                    sender = null
                )
                val cachedBytes = RelayRepo.getContentBlob(context, itemId)
                val folder = try {
                    RelayDownloader.saveItem(context, item, RelayConfig.api(context), cachedBytes)
                } catch (primaryError: Exception) {
                    if (!sourceUrl.isNullOrBlank() &&
                        sourceUrl != RelayConfig.baseUrl(context) &&
                        cachedBytes == null
                    ) {
                        RelayDownloader.saveItem(
                            context,
                            item,
                            RelayConfig.api(context, sourceUrl),
                            null
                        )
                    } else {
                        throw primaryError
                    }
                }
                showToast(context, "已保存至 $folder")
            } catch (error: Exception) {
                showToast(context, error.message ?: "下载失败")
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun showToast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        const val ACTION_COPY = "com.gyrex.relaydrop.action.COPY"
        const val ACTION_DOWNLOAD = "com.gyrex.relaydrop.action.DOWNLOAD"
        const val ACTION_DISMISS = "com.gyrex.relaydrop.action.DISMISS"
        const val ACTION_STOP_SERVICE = "com.gyrex.relaydrop.action.STOP_SERVICE"

        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val EXTRA_FALLBACK_TEXT = "fallback_text"
        const val EXTRA_ITEM_NAME = "item_name"
        const val EXTRA_ITEM_MIME = "item_mime"
        const val EXTRA_ITEM_TYPE = "item_type"
        const val EXTRA_ITEM_SIZE = "item_size"
        const val EXTRA_SOURCE_URL = "source_url"

        private val executor = Executors.newSingleThreadExecutor()
    }
}
