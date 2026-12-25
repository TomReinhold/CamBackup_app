package de.trei.cambackup.cloud

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Nativer Google-Drive-Client über die Google Drive REST API v3 (OAuth 2.0 PKCE + Resumable Upload).
 */
class GoogleDriveClient(
    private val context: Context,
    override val account: CloudAccount,
) : CloudClient {

    private val http = CloudOAuthManager.httpClient
    private val json = Json { ignoreUnknownKeys = true }

    private fun bearer() = "Bearer ${context.validBearerToken(account.id)}"

    override fun rootItem(): CloudItem = CloudItem(
        id = "root",
        name = account.displayName,
        isDirectory = true,
        sizeBytes = 0L,
        displayPath = "",
    )

    override fun getItem(remoteId: String, displayPath: String): CloudItem? {
        if (remoteId == "root" || remoteId.isEmpty()) return rootItem()
        val url = "$API_BASE/files/$remoteId".toHttpUrl().newBuilder()
            .addQueryParameter("fields", "id,name,mimeType,size,trashed")
            .build()
        val req = Request.Builder().url(url).header("Authorization", bearer()).build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Google Drive", resp.code, raw)
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj["trashed"]?.jsonPrimitive?.content == "true") return null
            return parseFile(obj, displayPath)
        }
    }

    override fun listChildren(folderId: String, parentDisplayPath: String): List<CloudItem> {
        val result = mutableListOf<CloudItem>()
        var pageToken: String? = null
        val escapedParent = escapeQuery(folderId.ifEmpty { "root" })
        do {
            val url = "$API_BASE/files".toHttpUrl().newBuilder()
                .addQueryParameter("q", "'$escapedParent' in parents and trashed = false")
                .addQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size)")
                .addQueryParameter("pageSize", "1000")
                .addQueryParameter("orderBy", "folder,name_natural")
                .apply { if (pageToken != null) addQueryParameter("pageToken", pageToken) }
                .build()
            val req = Request.Builder().url(url).header("Authorization", bearer()).build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw httpError("Google Drive", resp.code, raw)
                val obj = json.parseToJsonElement(raw).jsonObject
                obj["files"]?.jsonArray?.forEach { el ->
                    val f = el.jsonObject
                    val name = f["name"]?.jsonPrimitive?.content ?: return@forEach
                    result += parseFile(f, joinDisplayPath(parentDisplayPath, name))
                }
                pageToken = obj["nextPageToken"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            }
        } while (pageToken != null)
        return result
    }

    override fun findChild(folderId: String, parentDisplayPath: String, name: String): CloudItem? {
        val escapedParent = escapeQuery(folderId.ifEmpty { "root" })
        val escapedName = escapeQuery(name)
        val url = "$API_BASE/files".toHttpUrl().newBuilder()
            .addQueryParameter("q", "'$escapedParent' in parents and name = '$escapedName' and trashed = false")
            .addQueryParameter("fields", "files(id,name,mimeType,size)")
            .addQueryParameter("pageSize", "1")
            .build()
        val req = Request.Builder().url(url).header("Authorization", bearer()).build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Google Drive", resp.code, raw)
            val first = json.parseToJsonElement(raw).jsonObject["files"]?.jsonArray?.firstOrNull()?.jsonObject ?: return null
            return parseFile(first, joinDisplayPath(parentDisplayPath, name))
        }
    }

    override fun createDirectory(parentId: String, parentDisplayPath: String, name: String): CloudItem {
        val meta = buildJsonObject {
            put("name", name)
            put("mimeType", FOLDER_MIME)
            put("parents", JsonArray(listOf(JsonPrimitive(parentId.ifEmpty { "root" }))))
        }
        val url = "$API_BASE/files?fields=id,name,mimeType,size"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", bearer())
            .post(meta.toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Google Drive", resp.code, raw)
            return parseFile(json.parseToJsonElement(raw).jsonObject, joinDisplayPath(parentDisplayPath, name))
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
        val meta = buildJsonObject {
            put("name", name)
            if (existingFileId == null) {
                put("parents", JsonArray(listOf(JsonPrimitive(parentId.ifEmpty { "root" }))))
            }
        }
        val initUrl = if (existingFileId != null) {
            "$UPLOAD_BASE/files/$existingFileId?uploadType=resumable&fields=id,name,mimeType,size"
        } else {
            "$UPLOAD_BASE/files?uploadType=resumable&fields=id,name,mimeType,size"
        }
        val initBuilder = Request.Builder()
            .url(initUrl)
            .header("Authorization", bearer())
            .header("X-Upload-Content-Type", "application/octet-stream")
            .apply { if (expectedBytes >= 0) header("X-Upload-Content-Length", expectedBytes.toString()) }
        val initReq = if (existingFileId != null) {
            initBuilder.patch(meta.toString().toRequestBody(JSON_MEDIA)).build()
        } else {
            initBuilder.post(meta.toString().toRequestBody(JSON_MEDIA)).build()
        }

        val sessionUrl = http.newCall(initReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Google Drive", resp.code, raw)
            resp.header("Location") ?: throw IOException("Google Drive hat keine Upload-Session-URL geliefert")
        }

        var uploadedObj: JsonObject? = null
        val chunkStream = ChunkedUploadOutputStream(CHUNK_SIZE) { bytes, len, offset, isFinal ->
            val totalStr = if (isFinal) (offset + len).toString() else if (expectedBytes >= 0) expectedBytes.toString() else "*"
            val rangeHeader = if (len == 0 && isFinal) {
                "bytes */$offset"
            } else {
                "bytes $offset-${offset + len - 1}/$totalStr"
            }
            val body = object : RequestBody() {
                override fun contentType() = OCTET_MEDIA
                override fun contentLength() = len.toLong()
                override fun writeTo(sink: BufferedSink) {
                    if (len > 0) sink.write(bytes, 0, len)
                }
            }
            val putReq = Request.Builder()
                .url(sessionUrl)
                .header("Content-Range", rangeHeader)
                .put(body)
                .build()
            http.newCall(putReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                when (resp.code) {
                    308 -> Unit // Resume Incomplete -> nächster Chunk
                    in 200..299 -> uploadedObj = json.parseToJsonElement(raw).jsonObject
                    else -> throw httpError("Google Drive", resp.code, raw)
                }
            }
        }

        val result = block(chunkStream)
        chunkStream.finish()
        val obj = uploadedObj ?: throw IOException("Google Drive Upload wurde nicht abgeschlossen")
        return parseFile(obj, joinDisplayPath(parentDisplayPath, name)) to result
    }

    override fun openDownload(itemId: String): InputStream {
        val req = Request.Builder()
            .url("$API_BASE/files/$itemId?alt=media")
            .header("Authorization", bearer())
            .build()
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) {
            val raw = resp.body?.string().orEmpty()
            resp.close()
            throw httpError("Google Drive", resp.code, raw)
        }
        val body = resp.body ?: run {
            resp.close()
            throw IOException("Google Drive: leerer Download-Stream")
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
        val body = buildJsonObject { put("name", newName) }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url("$API_BASE/files/${item.id}?fields=id,name,mimeType,size")
            .header("Authorization", bearer())
            .patch(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Google Drive", resp.code, raw)
            val parentPath = item.displayPath.substringBeforeLast('/', "")
            return parseFile(json.parseToJsonElement(raw).jsonObject, joinDisplayPath(parentPath, newName))
        }
    }

    override fun move(
        item: CloudItem,
        fromParentId: String,
        toParentId: String,
        toParentDisplayPath: String,
        newName: String,
    ): CloudItem {
        val url = "$API_BASE/files/${item.id}".toHttpUrl().newBuilder()
            .addQueryParameter("addParents", toParentId.ifEmpty { "root" })
            .addQueryParameter("removeParents", fromParentId.ifEmpty { "root" })
            .addQueryParameter("fields", "id,name,mimeType,size")
            .build()
        val body = buildJsonObject { put("name", newName) }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder().url(url).header("Authorization", bearer()).patch(body).build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("Google Drive", resp.code, raw)
            return parseFile(json.parseToJsonElement(raw).jsonObject, joinDisplayPath(toParentDisplayPath, newName))
        }
    }

    override fun delete(itemId: String): Boolean {
        val req = Request.Builder()
            .url("$API_BASE/files/$itemId")
            .header("Authorization", bearer())
            .delete()
            .build()
        http.newCall(req).execute().use { resp ->
            return resp.isSuccessful || resp.code == 404
        }
    }

    override fun quota(): CloudQuota? = runCatching {
        val req = Request.Builder()
            .url("$API_BASE/about?fields=storageQuota(limit,usage)")
            .header("Authorization", bearer())
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val q = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["storageQuota"]?.jsonObject ?: return null
            val limit = q["limit"]?.jsonPrimitive?.content?.toLongOrNull() ?: return null
            val usage = q["usage"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            CloudQuota(freeBytes = (limit - usage).coerceAtLeast(0L), totalBytes = limit)
        }
    }.getOrNull()

    private fun parseFile(obj: JsonObject, displayPath: String): CloudItem {
        val id = obj["id"]?.jsonPrimitive?.content ?: throw IOException("Google Drive: fehlende Datei-ID")
        val name = obj["name"]?.jsonPrimitive?.content ?: id
        val mime = obj["mimeType"]?.jsonPrimitive?.content.orEmpty()
        val size = obj["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
        return CloudItem(
            id = id,
            name = name,
            isDirectory = mime == FOLDER_MIME,
            sizeBytes = size,
            displayPath = displayPath,
        )
    }

    private fun escapeQuery(s: String): String = s.replace("\\", "\\\\").replace("'", "\\'")

    companion object {
        private const val API_BASE = "https://www.googleapis.com/drive/v3"
        private const val UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        private const val FOLDER_MIME = "application/vnd.google-apps.folder"
        // Exaktes Vielfaches von 256 KiB (Google Drive Resumable-Upload-Anforderung)
        private const val CHUNK_SIZE = 4 * 1024 * 1024
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
    }
}
