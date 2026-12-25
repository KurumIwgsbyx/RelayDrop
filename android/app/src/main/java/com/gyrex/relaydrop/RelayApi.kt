package com.gyrex.relaydrop

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class RelayApi(
    private val baseUrl: String,
    private val clientId: String
) {
    fun checkHealth(): JSONObject = request("GET", "/api/v1/health").useResponse {
        JSONObject(it.bufferedReader().use { reader -> reader.readText() })
    }

    fun listItemsResponse(limit: Int? = RelayConfig.DEFAULT_SYNC_LIMIT): JSONObject {
        val query = if (limit != null && limit > 0) "?limit=$limit" else ""
        return request("GET", "/api/v1/items$query").useResponse {
            JSONObject(it.bufferedReader().use { reader -> reader.readText() })
        }
    }

    fun listItems(limit: Int? = RelayConfig.DEFAULT_SYNC_LIMIT): JSONArray =
        listItemsResponse(limit).optJSONArray("items") ?: JSONArray()

    fun sendText(text: String): JSONObject {
        val body = JSONObject().put("text", text).toString().toByteArray(Charsets.UTF_8)
        return request("POST", "/api/v1/items", "application/json; charset=utf-8", body.size.toLong()) {
            it.write(body)
        }.useResponse {
            JSONObject(it.bufferedReader().use { reader -> reader.readText() })
        }
    }

    fun upload(
        resolver: ContentResolver,
        uri: Uri,
        filename: String,
        mimeType: String?
    ): JSONObject {
        val length = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        val stream = resolver.openInputStream(uri) ?: error("无法读取所选文件")
        return upload(stream, length, filename, mimeType)
    }

    fun upload(
        pfd: ParcelFileDescriptor,
        filename: String,
        mimeType: String?
    ): JSONObject {
        return pfd.use { descriptor ->
            val length = descriptor.statSize
            upload(FileInputStream(descriptor.fileDescriptor), length, filename, mimeType)
        }
    }

    fun upload(
        input: InputStream,
        contentLength: Long,
        filename: String,
        mimeType: String?
    ): JSONObject {
        val connection = createConnection(
            "PUT",
            "/api/v1/files/${encodePathSegment(filename)}",
            mimeType ?: "application/octet-stream"
        )
        connection.doOutput = true
        if (contentLength >= 0) connection.setFixedLengthStreamingMode(contentLength)
        try {
            BufferedInputStream(input).use { buffered ->
                BufferedOutputStream(connection.outputStream).use { output ->
                    buffered.copyTo(output)
                }
            }
            return readJsonResponse(connection)
        } finally {
            connection.disconnect()
        }
    }

    fun deleteItem(id: String) {
        try {
            request("DELETE", "/api/v1/items/${encodePathSegment(id)}").useResponse { }
        } catch (error: HttpStatusException) {
            if (error.statusCode != 404) throw error
        }
    }

    fun clearItems() {
        request("DELETE", "/api/v1/items").useResponse { }
    }

    fun download(item: RelayItem, output: OutputStream) {
        request(
            "GET",
            "/api/v1/items/${encodePathSegment(item.id)}/content"
        ).useResponse { response ->
            response.copyTo(output, DEFAULT_BUFFER_SIZE)
        }
    }

    fun thumbnail(item: RelayItem): ByteArray =
        request(
            "GET",
            "/api/v1/items/${encodePathSegment(item.id)}/thumbnail?w=480"
        ).useResponse { it.readBytes() }

    private fun request(
        method: String,
        path: String,
        contentType: String? = null,
        contentLength: Long? = null,
        writeBody: ((OutputStream) -> Unit)? = null
    ): HttpResponse {
        val connection = createConnection(method, path, contentType)
        try {
            if (writeBody != null) {
                connection.doOutput = true
                if (contentLength != null) connection.setFixedLengthStreamingMode(contentLength)
                connection.outputStream.use(writeBody)
            }
            val status = connection.responseCode
            if (status !in 200..299) {
                val message = connection.errorStream?.bufferedReader()?.use { it.readText() }
                throw HttpStatusException(status, parseError(message, status))
            }
            val stream = connection.inputStream
            return HttpResponse(connection, stream)
        } catch (error: Exception) {
            connection.disconnect()
            throw error
        }
    }

    private fun createConnection(method: String, path: String, contentType: String?): HttpURLConnection {
        val connection = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 8_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("X-Relay-Client", clientId)
        if (contentType != null) connection.setRequestProperty("Content-Type", contentType)
        return connection
    }

    private fun readJsonResponse(connection: HttpURLConnection): JSONObject {
        try {
            if (connection.responseCode !in 200..299) {
                val body = connection.errorStream?.bufferedReader()?.use { it.readText() }
                throw HttpStatusException(connection.responseCode, parseError(body, connection.responseCode))
            }
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
    }

    class HttpStatusException(val statusCode: Int, message: String) : IllegalStateException(message)

    private fun parseError(body: String?, status: Int): String =
        runCatching { JSONObject(body ?: "").optString("error") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: "请求失败 (HTTP $status)"

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    private class HttpResponse(
        private val connection: HttpURLConnection,
        private val stream: InputStream
    ) : AutoCloseable {
        fun <T> useResponse(block: (InputStream) -> T): T {
            return try {
                block(stream)
            } finally {
                close()
            }
        }

        override fun close() {
            stream.close()
            connection.disconnect()
        }
    }
}
