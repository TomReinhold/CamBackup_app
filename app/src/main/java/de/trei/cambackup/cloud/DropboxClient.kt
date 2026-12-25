package de.trei.cambackup.cloud

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Nativer Dropbox-Client über die Dropbox API v2 (OAuth 2.0 PKCE + Upload Sessions für große Videos).
 */
class DropboxClient(
    private val context: Context,
    override val account: CloudAccount,
) : CloudClient {

    private val http = CloudOAuthManager.httpClient
    private val json = Json { ignoreUnknownKeys = true }

    private fun bearer() = "Bearer ${context.validBearerToken(account.id)}"

    private fun normalizePath(path: String): String {
        val trimmed = path.trim('/')
        return if (trimmed.isEmpty()) "" else "/$trimmed"
    }

    override fun rootItem(): CloudItem = CloudItem(
        id = "",
        name = account.displayName,
        isDirectory = true,
        sizeBytes = 0L,
        displayPath = "",
    )

    override fun getItem(remoteId: String, displayPath: String): CloudItem? {
        val path = normalizePath(remoteId)
        if (path.isEmpty()) return rootItem()
        val body = buildJsonObject { put("path", path) }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url("$RPC_BASE/files/get_metadata")
            .header("Authorization", bearer())
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 409) return null
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
            return parseEntry(json.parseToJsonElement(raw).jsonObject)
        }
    }

    override fun listChildren(folderId: String, parentDisplayPath: String): List<CloudItem> {
        val result = mutableListOf<CloudItem>()
        val firstBody = buildJsonObject {
            put("path", normalizePath(folderId))
            put("recursive", false)
            put("include_deleted", false)
        }.toString().toRequestBody(JSON_MEDIA)
        var obj = postRpc("$RPC_BASE/files/list_folder", firstBody)
        while (true) {
            obj["entries"]?.jsonArray?.forEach { el ->
                result += parseEntry(el.jsonObject)
            }
            val hasMore = obj["has_more"]?.jsonPrimitive?.content == "true"
            val cursor = obj["cursor"]?.jsonPrimitive?.content.orEmpty()
            if (!hasMore || cursor.isBlank()) break
            val contBody = buildJsonObject { put("cursor", cursor) }.toString().toRequestBody(JSON_MEDIA)
            obj = postRpc("$RPC_BASE/files/list_folder/continue", contBody)
        }
        return result.sortedWith(compareByDescending<CloudItem> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override fun findChild(folderId: String, parentDisplayPath: String, name: String): CloudItem? {
        val childPath = normalizePath(joinDisplayPath(folderId, name))
        return getItem(childPath, childPath.trimStart('/'))
    }

    override fun createDirectory(parentId: String, parentDisplayPath: String, name: String): CloudItem {
        val targetPath = normalizePath(joinDisplayPath(parentId, name))
        val body = buildJsonObject {
            put("path", targetPath)
            put("autorename", false)
        }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url("$RPC_BASE/files/create_folder_v2")
            .header("Authorization", bearer())
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 409) {
                return getItem(targetPath, targetPath.trimStart('/')) ?: throw httpError("Dropbox", resp.code, raw)
            }
            if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
            val meta = json.parseToJsonElement(raw).jsonObject["metadata"]?.jsonObject
                ?: throw IOException("Dropbox: fehlende Ordner-Metadaten")
            return CloudItem(
                id = meta["path_display"]?.jsonPrimitive?.content ?: targetPath,
                name = meta["name"]?.jsonPrimitive?.content ?: name,
                isDirectory = true,
                sizeBytes = 0L,
                displayPath = (meta["path_display"]?.jsonPrimitive?.content ?: targetPath).trimStart('/'),
            )
        }
    }

    override fun <T> uploadFile(
        parentId: String,
        parentDisplayPath: String,
        name: String,
        existingFileId: String?,
        expectedBytes: Long,
        block: (OutputStream) -> T,
    ): Pair<CloudItem, T> {
        val targetPath = normalizePath(joinDisplayPath(parentId, name))
        if (expectedBytes in 0..SIMPLE_UPLOAD_LIMIT) {
            val (bytes, result) = captureSmallBytes(block)
            val arg = buildJsonObject {
                put("path", targetPath)
                put("mode", "overwrite")
                put("autorename", false)
                put("mute", true)
            }.toString()
            val req = Request.Builder()
                .url("$CONTENT_BASE/files/upload")
                .header("Authorization", bearer())
                .header("Dropbox-API-Arg", asciiHeader(arg))
                .post(bytes.toRequestBody(OCTET_MEDIA))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
                return parseFileMeta(json.parseToJsonElement(raw).jsonObject) to result
            }
        }

        var sessionId: String? = null
        var uploaded: CloudItem? = null
        val chunkStream = ChunkedUploadOutputStream(CHUNK_SIZE) { bytes, len, offset, isFinal ->
            val body = object : RequestBody() {
                override fun contentType() = OCTET_MEDIA
                override fun contentLength() = len.toLong()
                override fun writeTo(sink: BufferedSink) {
                    if (len > 0) sink.write(bytes, 0, len)
                }
            }
            if (sessionId == null) {
                if (isFinal) {
                    val arg = buildJsonObject {
                        put("path", targetPath)
                        put("mode", "overwrite")
                        put("autorename", false)
                        put("mute", true)
                    }.toString()
                    val req = Request.Builder()
                        .url("$CONTENT_BASE/files/upload")
                        .header("Authorization", bearer())
                        .header("Dropbox-API-Arg", asciiHeader(arg))
                        .post(body)
                        .build()
                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
                        uploaded = parseFileMeta(json.parseToJsonElement(raw).jsonObject)
                    }
                } else {
                    val arg = buildJsonObject { put("close", false) }.toString()
                    val req = Request.Builder()
                        .url("$CONTENT_BASE/files/upload_session/start")
                        .header("Authorization", bearer())
                        .header("Dropbox-API-Arg", asciiHeader(arg))
                        .post(body)
                        .build()
                    http.newCall(req).execute().use { resp ->
                        val raw = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
                        sessionId = json.parseToJsonElement(raw).jsonObject["session_id"]?.jsonPrimitive?.content
                            ?: throw IOException("Dropbox: keine session_id")
                    }
                }
            } else if (!isFinal) {
                val arg = buildJsonObject {
                    put("cursor", buildJsonObject {
                        put("session_id", sessionId!!)
                        put("offset", offset)
                    })
                    put("close", false)
                }.toString()
                val req = Request.Builder()
                    .url("$CONTENT_BASE/files/upload_session/append_v2")
                    .header("Authorization", bearer())
                    .header("Dropbox-API-Arg", asciiHeader(arg))
                    .post(body)
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
                }
            } else {
                val arg = buildJsonObject {
                    put("cursor", buildJsonObject {
                        put("session_id", sessionId!!)
                        put("offset", offset)
                    })
                    put("commit", buildJsonObject {
                        put("path", targetPath)
                        put("mode", "overwrite")
                        put("autorename", false)
                        put("mute", true)
                    })
                }.toString()
                val req = Request.Builder()
                    .url("$CONTENT_BASE/files/upload_session/finish")
                    .header("Authorization", bearer())
                    .header("Dropbox-API-Arg", asciiHeader(arg))
                    .post(body)
                    .build()
                http.newCall(req).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
                    uploaded = parseFileMeta(json.parseToJsonElement(raw).jsonObject)
                }
            }
        }
        val result = block(chunkStream)
        chunkStream.finish()
        return (uploaded ?: throw IOException("Dropbox Upload wurde nicht abgeschlossen")) to result
    }

    override fun openDownload(itemId: String): InputStream {
        val arg = buildJsonObject { put("path", normalizePath(itemId)) }.toString()
        val req = Request.Builder()
            .url("$CONTENT_BASE/files/download")
            .header("Authorization", bearer())
            .header("Dropbox-API-Arg", asciiHeader(arg))
            .post(ByteArray(0).toRequestBody(null))
            .build()
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) {
            val raw = resp.body?.string().orEmpty()
            resp.close()
            throw httpError("Dropbox", resp.code, raw)
        }
        val body = resp.body ?: run {
            resp.close()
            throw IOException("Dropbox: leerer Download-Stream")
        }
        return object : InputStream() {
            private val inner = body.byteStream()
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
            override fun close() {
                inner.close()
                resp.close()
            }
        }
    }

    override fun rename(item: CloudItem, newName: String): CloudItem {
        val parentPath = item.displayPath.substringBeforeLast('/', "")
        return move(item, parentPath, parentPath, parentPath, newName)
    }

    override fun move(
        item: CloudItem,
        fromParentId: String,
        toParentId: String,
        toParentDisplayPath: String,
        newName: String,
    ): CloudItem {
        val toPath = normalizePath(joinDisplayPath(toParentId, newName))
        val body = buildJsonObject {
            put("from_path", normalizePath(item.id))
            put("to_path", toPath)
            put("autorename", false)
        }.toString().toRequestBody(JSON_MEDIA)
        val obj = postRpc("$RPC_BASE/files/move_v2", body)
        val meta = obj["metadata"]?.jsonObject ?: throw IOException("Dropbox: fehlende Move-Metadaten")
        return parseEntry(meta)
    }

    override fun delete(itemId: String): Boolean {
        val body = buildJsonObject { put("path", normalizePath(itemId)) }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url("$RPC_BASE/files/delete_v2")
            .header("Authorization", bearer())
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            return resp.isSuccessful || resp.code == 409
        }
    }

    override fun quota(): CloudQuota? = runCatching {
        val req = Request.Builder()
            .url("$RPC_BASE/users/get_space_usage")
            .header("Authorization", bearer())
            .post("null".toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val used = obj["used"]?.jsonPrimitive?.longOrNull ?: 0L
            val allocated = obj["allocation"]?.jsonObject?.get("allocated")?.jsonPrimitive?.longOrNull ?: return null
            CloudQuota(freeBytes = (allocated - used).coerceAtLeast(0L), totalBytes = allocated)
        }
    }.getOrNull()

    private fun postRpc(url: String, body: RequestBody): JsonObject {
        val req = Request.Builder().url(url).header("Authorization", bearer()).post(body).build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Dropbox", resp.code, raw)
            return json.parseToJsonElement(raw).jsonObject
        }
    }

    private fun parseEntry(obj: JsonObject): CloudItem {
        val tag = obj[".tag"]?.jsonPrimitive?.content.orEmpty()
        val path = obj["path_display"]?.jsonPrimitive?.content ?: ""
        val name = obj["name"]?.jsonPrimitive?.content ?: path.substringAfterLast('/')
        val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
        return CloudItem(
            id = path,
            name = name,
            isDirectory = tag == "folder",
            sizeBytes = size,
            displayPath = path.trimStart('/'),
        )
    }

    private fun parseFileMeta(obj: JsonObject): CloudItem {
        val path = obj["path_display"]?.jsonPrimitive?.content ?: ""
        val name = obj["name"]?.jsonPrimitive?.content ?: path.substringAfterLast('/')
        val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
        return CloudItem(
            id = path,
            name = name,
            isDirectory = false,
            sizeBytes = size,
            displayPath = path.trimStart('/'),
        )
    }

    /** Dropbox verlangt non-ASCII-Zeichen in Dropbox-API-Arg als \uXXXX escaped. */
    private fun asciiHeader(jsonStr: String): String = buildString(jsonStr.length) {
        for (ch in jsonStr) {
            if (ch.code < 0x80) append(ch) else append("\\u%04x".format(ch.code))
        }
    }

    companion object {
        private const val RPC_BASE = "https://api.dropboxapi.com/2"
        private const val CONTENT_BASE = "https://content.dropboxapi.com/2"
        private const val SIMPLE_UPLOAD_LIMIT = 8L * 1024 * 1024
        private const val CHUNK_SIZE = 4 * 1024 * 1024
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
    }
}
