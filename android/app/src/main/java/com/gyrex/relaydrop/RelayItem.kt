package com.gyrex.relaydrop

import org.json.JSONObject

data class RelayItem(
    val id: String,
    val type: String,
    val text: String?,
    val name: String?,
    val size: Long,
    val mime: String?,
    val createdAt: String?,
    val timestamp: Double,
    val sender: String?,
    val isLocal: Boolean = false,
    val localExpiresAt: Long = 0L
) {
    val isImage: Boolean
        get() = mime?.startsWith("image/", ignoreCase = true) == true ||
            name?.substringAfterLast('.', "")?.lowercase() in
            setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "heic")

    companion object {
        fun fromJson(json: JSONObject): RelayItem {
            val from = json.optJSONObject("from")
            return RelayItem(
                id = json.optString("id"),
                type = json.optString("type"),
                text = json.optString("text").takeUnless { it.isBlank() || it == "null" },
                name = json.optString("name").takeUnless { it.isBlank() || it == "null" },
                size = json.optLong("size"),
                mime = json.optString("mime").takeUnless { it.isBlank() || it == "null" },
                createdAt = json.optString("created_at").takeUnless { it.isBlank() || it == "null" },
                timestamp = json.optDouble("ts", 0.0),
                sender = from?.optString("client")?.takeUnless { it.isBlank() || it == "null" },
                isLocal = json.optBoolean("is_local", false),
                localExpiresAt = json.optLong("local_expires_at", 0L)
            )
        }
    }
}

data class LocalTrashItem(
    val item: RelayItem,
    val deletedAt: Long,
    val trashExpiresAt: Long
)
