package com.gyrex.relaydrop

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import java.net.URL
import java.util.Locale

object RelayConfig {
    const val DEFAULT_URL = "http://192.168.1.100:8787"
    const val UDP_PORT = 8788
    const val DEFAULT_SYNC_LIMIT = 15
    const val DEFAULT_FLOATING_LIMIT = 5
    const val MIN_FLOATING_LIMIT = 1
    const val MAX_FLOATING_LIMIT = 50
    const val MAX_DISMISSED_IDS = 500
    const val LOCAL_STASH_TTL_MS = 3L * 24 * 60 * 60 * 1000L
    const val LOCAL_TRASH_TTL_MS = 14L * 24 * 60 * 60 * 1000L
    const val FLOATING_SPLIT_HORIZONTAL = "horizontal"
    const val FLOATING_SPLIT_VERTICAL = "vertical"

    private fun readConfigBundle(context: Context): Bundle? =
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_GET_CONFIG,
            null,
            null
        )

    fun baseUrl(context: Context): String =
        readConfigBundle(context)?.getString(RelayContentProvider.KEY_BASE_URL) ?: DEFAULT_URL

    fun setBaseUrl(context: Context, url: String) {
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_BASE_URL,
            url,
            null
        )
    }

    fun serverHost(context: Context): String {
        val url = baseUrl(context)
        return runCatching { URL(url).host }.getOrDefault(url)
    }

    fun isValidBaseUrl(value: String): Boolean =
        runCatching {
            val url = URL(value)
            (url.protocol == "http" || url.protocol == "https") && !url.host.isNullOrBlank()
        }.getOrDefault(false)

    fun clientId(context: Context): String =
        readConfigBundle(context)?.getString(RelayContentProvider.KEY_CLIENT_ID)
            ?: "android-default"

    fun isListenerEnabled(context: Context): Boolean =
        readConfigBundle(context)?.getBoolean(RelayContentProvider.KEY_LISTENER_ENABLED, true) ?: true

    fun setListenerEnabled(context: Context, enabled: Boolean) {
        val extras = Bundle().apply {
            putBoolean(RelayContentProvider.KEY_LISTENER_ENABLED, enabled)
        }
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_LISTENER_ENABLED,
            null,
            extras
        )
    }

    fun isListenerRunning(context: Context): Boolean =
        readConfigBundle(context)?.getBoolean(RelayContentProvider.KEY_LISTENER_RUNNING, false) ?: false

    fun setListenerRunning(context: Context, running: Boolean) {
        val extras = Bundle().apply {
            putBoolean(RelayContentProvider.KEY_LISTENER_RUNNING, running)
        }
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_LISTENER_RUNNING,
            null,
            extras
        )
    }

    fun isUiForeground(context: Context): Boolean =
        readConfigBundle(context)?.getBoolean(RelayContentProvider.KEY_UI_FOREGROUND, false) ?: false

    fun setUiForeground(context: Context, foreground: Boolean) {
        val extras = Bundle().apply {
            putBoolean(RelayContentProvider.KEY_UI_FOREGROUND, foreground)
        }
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_UI_FOREGROUND,
            null,
            extras
        )
    }

    fun floatingLimit(context: Context): Int =
        (readConfigBundle(context)?.getInt(
            RelayContentProvider.KEY_FLOATING_LIMIT,
            DEFAULT_FLOATING_LIMIT
        ) ?: DEFAULT_FLOATING_LIMIT).coerceIn(MIN_FLOATING_LIMIT, MAX_FLOATING_LIMIT)

    fun setFloatingLimit(context: Context, limit: Int) {
        val extras = Bundle().apply {
            putInt(
                RelayContentProvider.KEY_FLOATING_LIMIT,
                limit.coerceIn(MIN_FLOATING_LIMIT, MAX_FLOATING_LIMIT)
            )
        }
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_FLOATING_LIMIT,
            null,
            extras
        )
    }

    fun isPasteServiceEnabled(context: Context): Boolean =
        readConfigBundle(context)?.getBoolean(
            RelayContentProvider.KEY_PASTE_SERVICE_ENABLED,
            false
        ) ?: false

    fun floatingAccentHex(context: Context): String? =
        readConfigBundle(context)?.getString(RelayContentProvider.KEY_FLOATING_ACCENT)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun setFloatingAccentHex(context: Context, hex: String?) {
        val normalized = hex?.let(::normalizeHexColor).orEmpty()
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_FLOATING_ACCENT,
            normalized,
            null
        )
    }

    fun floatingLocalColorHex(context: Context): String? =
        readConfigBundle(context)?.getString(RelayContentProvider.KEY_FLOATING_LOCAL_COLOR)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    fun setFloatingLocalColorHex(context: Context, hex: String?) {
        val normalized = hex?.let(::normalizeHexColor).orEmpty()
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_FLOATING_LOCAL_COLOR,
            normalized,
            null
        )
    }

    fun floatingSplitMode(context: Context): String {
        val raw = readConfigBundle(context)?.getString(RelayContentProvider.KEY_FLOATING_SPLIT_MODE)
        return if (raw == FLOATING_SPLIT_VERTICAL) FLOATING_SPLIT_VERTICAL else FLOATING_SPLIT_HORIZONTAL
    }

    fun isFloatingVerticalSplit(context: Context): Boolean =
        floatingSplitMode(context) == FLOATING_SPLIT_VERTICAL

    fun setFloatingSplitMode(context: Context, mode: String) {
        val normalized = if (mode == FLOATING_SPLIT_VERTICAL) {
            FLOATING_SPLIT_VERTICAL
        } else {
            FLOATING_SPLIT_HORIZONTAL
        }
        context.contentResolver.call(
            RelayContentProvider.STATUS_URI,
            RelayContentProvider.METHOD_SET_FLOATING_SPLIT_MODE,
            normalized,
            null
        )
    }

    fun normalizeHexColor(raw: String): String? {
        val cleaned = raw.trim().removePrefix("#")
        if (!cleaned.matches(Regex("^[0-9a-fA-F]+$"))) return null
        val expanded = when (cleaned.length) {
            3 -> buildString {
                for (ch in cleaned) {
                    append(ch).append(ch)
                }
            }
            6, 8 -> cleaned
            else -> return null
        }
        return "#${expanded.uppercase(Locale.ROOT)}"
    }

    fun parseHexColor(raw: String?): Int? {
        val normalized = raw?.let(::normalizeHexColor) ?: return null
        return runCatching { Color.parseColor(normalized) }.getOrNull()
    }

    fun api(context: Context, overrideBaseUrl: String? = null): RelayApi =
        RelayApi(overrideBaseUrl ?: baseUrl(context), clientId(context))
}
