package com.gyrex.relaydrop

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast

class ShareReceiverActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val payload = readPayload(intent)
        if (payload.text == null && payload.uris.isEmpty()) {
            finish()
            return
        }

        Thread {
            try {
                val api = RelayConfig.api(this)
                payload.text?.let { api.sendText(it) }
                payload.uris.forEach { uri ->
                    val name = displayName(uri) ?: "shared-${System.currentTimeMillis()}"
                    api.upload(contentResolver, uri, name, contentResolver.getType(uri))
                }
                showResult("已发送到 RelayDrop")
            } catch (error: Exception) {
                showResult(error.message ?: "分享发送失败")
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun readPayload(sharedIntent: android.content.Intent): SharePayload {
        val texts = mutableListOf<String>()
        sharedIntent.getCharSequenceExtra(android.content.Intent.EXTRA_TEXT)
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(texts::add)
        val uris = linkedSetOf<Uri>()
        if (sharedIntent.action == android.content.Intent.ACTION_SEND_MULTIPLE) {
            val streams = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sharedIntent.getParcelableArrayListExtra(
                    android.content.Intent.EXTRA_STREAM,
                    Uri::class.java
                )
            } else {
                sharedIntent.getParcelableArrayListExtra<Uri>(
                    android.content.Intent.EXTRA_STREAM
                )
            }
            streams?.filterTo(uris, ::isReadableUri)
        } else {
            val stream = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sharedIntent.getParcelableExtra(
                    android.content.Intent.EXTRA_STREAM,
                    Uri::class.java
                )
            } else {
                sharedIntent.getParcelableExtra<Uri>(android.content.Intent.EXTRA_STREAM)
            }
            stream?.takeIf(::isReadableUri)?.let(uris::add)
        }

        sharedIntent.data?.takeIf(::isReadableUri)?.let(uris::add)
        sharedIntent.clipData?.let { clip ->
            for (index in 0 until clip.itemCount) {
                val item = clip.getItemAt(index)
                item.uri?.takeIf(::isReadableUri)?.let(uris::add)
                item.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
                    val uri = Uri.parse(value)
                    if (isReadableUri(uri)) uris.add(uri) else texts.add(value)
                }
            }
        }
        return SharePayload(texts.distinct().takeIf { it.isNotEmpty() }?.joinToString("\n"), uris.toList())
    }

    private fun displayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }

    private fun isReadableUri(uri: Uri): Boolean =
        uri.scheme == "content" || uri.scheme == "file"

    private fun showResult(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            finish()
            window.decorView.postDelayed({
                android.os.Process.killProcess(android.os.Process.myPid())
            }, 200L)
        }
    }

    private data class SharePayload(val text: String?, val uris: List<Uri>)
}
