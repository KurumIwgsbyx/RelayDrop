package com.gyrex.relaydrop

import android.annotation.TargetApi
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.Locale

object RelayDownloader {
    fun downloadFolder(item: RelayItem): String =
        if (item.isImage) "Pictures/RelayDrop" else "Download/RelayDrop"

    fun saveItem(
        context: Context,
        item: RelayItem,
        api: RelayApi,
        cachedBytes: ByteArray? = null
    ): String {
        val resolver = context.contentResolver
        var insertedUri: Uri? = null
        try {
            val mediaStoreUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                createMediaStoreDownload(context, item)
            } else {
                null
            }
            val writePayload: (OutputStream) -> Unit = { output ->
                if (cachedBytes != null) {
                    output.write(cachedBytes)
                    output.flush()
                } else {
                    val cachedStream = runCatching {
                        RelayRepo.getDragCacheState(context, item.id).uri?.let { uri ->
                            resolver.openInputStream(uri)
                        }
                    }.getOrNull() ?: if (item.isLocal) {
                        RelayRepo.openLocalStashStream(context, item.id)
                    } else null
                    if (cachedStream != null) {
                        cachedStream.use { input ->
                            input.copyTo(output)
                            output.flush()
                        }
                    } else if (item.isLocal) {
                        error("本机中转文件已丢失")
                    } else {
                        api.download(item, output)
                    }
                }
            }
            if (mediaStoreUri != null) {
                insertedUri = mediaStoreUri
                val output = resolver.openOutputStream(mediaStoreUri)
                    ?: error("无法创建目标文件")
                output.use(writePayload)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(mediaStoreUri, values, null, null)
            } else {
                FileOutputStream(createLegacyDownload(item)).use(writePayload)
            }
            return downloadFolder(item)
        } catch (error: Exception) {
            insertedUri?.let { resolver.delete(it, null, null) }
            throw error
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun createMediaStoreDownload(context: Context, item: RelayItem): Uri {
        val isImage = item.isImage
        val collection = if (isImage) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val directory = if (isImage) {
            "${Environment.DIRECTORY_PICTURES}/RelayDrop"
        } else {
            "${Environment.DIRECTORY_DOWNLOADS}/RelayDrop"
        }
        val extension = item.name?.substringAfterLast('.', "")
        val mimeType = item.mime?.takeIf { !isImage || it.startsWith("image/") }
            ?: extension?.let {
                MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase(Locale.ROOT))
            }
            ?: if (isImage) "image/jpeg" else "application/octet-stream"
        val values = ContentValues().apply {
            put(
                MediaStore.MediaColumns.DISPLAY_NAME,
                uniqueDisplayName(context, safeFileName(item.name, item.id), directory)
            )
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        return context.contentResolver.insert(collection, values) ?: error("无法创建下载文件")
    }

    private fun createLegacyDownload(item: RelayItem): File {
        val base = if (item.isImage) {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
        } else {
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        val directory = File(base, "RelayDrop")
        if (!directory.exists() && !directory.mkdirs()) error("无法创建 ${directory.path}")
        return uniqueFile(directory, safeFileName(item.name, item.id))
    }

    private fun safeFileName(name: String?, id: String): String {
        val leaf = name.orEmpty().replace('\\', '/').substringAfterLast('/').trim()
        return leaf.takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: "RelayDrop-$id"
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private fun uniqueDisplayName(context: Context, name: String, relativePath: String): String {
        val collection = if (relativePath.startsWith(Environment.DIRECTORY_PICTURES)) {
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val existing = mutableSetOf<String>()
        context.contentResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
            arrayOf(relativePath),
            null
        )?.use { cursor ->
            val index = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            while (cursor.moveToNext()) existing.add(cursor.getString(index))
        }
        return uniqueName(name, existing::contains)
    }

    private fun uniqueFile(directory: File, name: String): File =
        File(directory, uniqueName(name) { File(directory, it).exists() })

    private fun uniqueName(name: String, exists: (String) -> Boolean): String {
        if (!exists(name)) return name
        val extension = name.substringAfterLast('.', "").takeIf { it.isNotEmpty() }?.let { ".$it" }.orEmpty()
        val stem = name.removeSuffix(extension)
        var index = 1
        while (exists("$stem ($index)$extension")) index++
        return "$stem ($index)$extension"
    }
}
