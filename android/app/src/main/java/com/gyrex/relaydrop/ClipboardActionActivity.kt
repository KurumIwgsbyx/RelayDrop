package com.gyrex.relaydrop

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast

class ClipboardActionActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var copied = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        RelayNotifications.cancelNotification(this, notificationId)

        // Fallback in case window focus callback is delayed or skipped by the system.
        handler.postDelayed({ finishCopy() }, 250L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) finishCopy()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun finishCopy() {
        if (copied) return
        copied = true
        handler.removeCallbacksAndMessages(null)

        val clipUriStr = intent.getStringExtra(EXTRA_CLIP_URI)
        if (!clipUriStr.isNullOrBlank()) {
            val label = intent.getStringExtra(EXTRA_CLIP_LABEL) ?: "RelayDrop"
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newUri(contentResolver, label, Uri.parse(clipUriStr)))
            Toast.makeText(applicationContext, "已复制图片", Toast.LENGTH_SHORT).show()
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
            handler.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 150L)
            return
        }

        val itemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        val text = RelayRepo.getItem(this, itemId)?.text
            ?: intent.getStringExtra(EXTRA_FALLBACK_TEXT)
        if (!text.isNullOrEmpty()) {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("RelayDrop", text))
            Toast.makeText(applicationContext, "已复制", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(applicationContext, "内容已失效", Toast.LENGTH_SHORT).show()
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        handler.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 150L)
    }

    companion object {
        const val EXTRA_ITEM_ID = "item_id"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        const val EXTRA_FALLBACK_TEXT = "fallback_text"
        const val EXTRA_CLIP_URI = "clip_uri"
        const val EXTRA_CLIP_LABEL = "clip_label"
    }
}
