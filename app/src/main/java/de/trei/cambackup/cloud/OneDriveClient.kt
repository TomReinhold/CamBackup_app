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
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder

/**
 * Nativer Microsoft-OneDrive-Client über die Microsoft Graph API v1.0
 * (OAuth 2.0 PKCE + UploadSession Chunked Uploads für große Videos).
 */
class OneDriveClient(
    private val context: Context,
    override val account: CloudAccount,
) : CloudClient {

    private val http = CloudOAuthManager.httpClient
    private val json = Json { ignoreUnknownKeys = true }

    private fun bearer() = "Bearer ${context.validBearerToken(account.id)}"

    private fun itemEndpoint(id: String): String =
        if (id == "root" || id.isEmpty()) "$GRAPH_BASE/me/drive/root" else "$GRAPH_BASE/me/drive/items/$id"

    override fun rootItem(): CloudItem = CloudItem(
        id = "root",
        name = account.displayName,
        isDirectory = true,
        sizeBytes = 0L,
        displayPath = "",
    )

    override fun getItem(remoteId: String, displayPath: String): CloudItem? {
        if (remoteId == "root" || remoteId.isEmpty()) return rootItem()
        val req = Request.Builder()
            .url("${itemEndpoint(remoteId)}?\$select=id,name,size,folder,deleted")
            .header("Authorization", bearer())
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
            val obj = json.parseToJsonElement(raw).jsonObject
            if (obj["deleted"] != null) return null
            return parseItem(obj, displayPath)
        }
    }

    override fun listChildren(folderId: String, parentDisplayPath: String): List<CloudItem> {
        val result = mutableListOf<CloudItem>()
        var nextUrl: String? = "${itemEndpoint(folderId)}/children?\$select=id,name,size,folder&\$top=500"
        while (nextUrl != null) {
            val req = Request.Builder().url(nextUrl).header("Authorization", bearer()).build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
                val obj = json.parseToJsonElement(raw).jsonObject
                obj["value"]?.jsonArray?.forEach { el ->
                    val f = el.jsonObject
                    val name = f["name"]?.jsonPrimitive?.content ?: return@forEach
                    result += parseItem(f, joinDisplayPath(parentDisplayPath, name))
                }
                nextUrl = obj["@odata.nextLink"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            }
        }
        return result.sortedWith(compareByDescending<CloudItem> { it.isDirectory }.thenBy { it.name.lowercase() })
    }

    override fun findChild(folderId: String, parentDisplayPath: String, name: String): CloudItem? {
        val encoded = encodePathSegment(name)
        val url = "${itemEndpoint(folderId)}:/$encoded:?\$select=id,name,size,folder"
        val req = Request.Builder().url(url).header("Authorization", bearer()).build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
            return parseItem(json.parseToJsonElement(raw).jsonObject, joinDisplayPath(parentDisplayPath, name))
        }
    }

    override fun createDirectory(parentId: String, parentDisplayPath: String, name: String): CloudItem {
        val body = buildJsonObject {
            put("name", name)
            put("folder", buildJsonObject {})
            put("@microsoft.graph.conflictBehavior", "fail")
        }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url("${itemEndpoint(parentId)}/children")
            .header("Authorization", bearer())
            .post(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code == 409) {
                return findChild(parentId, parentDisplayPath, name) ?: throw httpError("OneDrive", resp.code, raw)
            }
            if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
            return parseItem(json.parseToJsonElement(raw).jsonObject, joinDisplayPath(parentDisplayPath, name))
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
        val displayPath = joinDisplayPath(parentDisplayPath, name)
        // Einfacher Upload für kleine Dateien (<= 4 MiB)
        if (expectedBytes in 0..SIMPLE_UPLOAD_LIMIT) {
            val (bytes, result) = captureSmallBytes(block)
            val url = if (existingFileId != null) {
                "$GRAPH_BASE/me/drive/items/$existingFileId/content"
            } else {
                "${itemEndpoint(parentId)}:/${encodePathSegment(name)}:/content"
            }
            val req = Request.Builder()
                .url(url)
                .header("Authorization", bearer())
                .put(bytes.toRequestBody(OCTET_MEDIA))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
                return parseItem(json.parseToJsonElement(raw).jsonObject, displayPath) to result
            }
        }

        // UploadSession verlangt exakte Gesamtlänge in jedem Content-Range-Header
        if (expectedBytes < 0) {
            val (tmp, result) = spoolToTempFile(context.cacheDir, block)
            try {
                val uploaded = uploadViaSession(parentId, name, existingFileId, tmp.length(), displayPath) { out ->
                    FileInputStream(tmp).use { it.copyTo(out, 256 * 1024) }
                }
                return uploaded to result
            } finally {
                tmp.delete()
            }
        }

        var blockResult: T? = null
        val uploaded = uploadViaSession(parentId, name, existingFileId, expectedBytes, displayPath) { out ->
            blockResult = block(out)
        }
        @Suppress("UNCHECKED_CAST")
        return uploaded to (blockResult as T)
    }

    private fun uploadViaSession(
        parentId: String,
        name: String,
        existingFileId: String?,
        totalBytes: Long,
        displayPath: String,
        writer: (OutputStream) -> Unit,
    ): CloudItem {
        val sessionEndpoint = if (existingFileId != null) {
            "$GRAPH_BASE/me/drive/items/$existingFileId/createUploadSession"
        } else {
            "${itemEndpoint(parentId)}:/${encodePathSegment(name)}:/createUploadSession"
        }
        val sessionBody = buildJsonObject {
            put("item", buildJsonObject {
                put("@microsoft.graph.conflictBehavior", "replace")
                put("name", name)
            })
        }.toString().toRequestBody(JSON_MEDIA)
        val initReq = Request.Builder()
            .url(sessionEndpoint)
            .header("Authorization", bearer())
            .post(sessionBody)
            .build()
        val uploadUrl = http.newCall(initReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
            json.parseToJsonElement(raw).jsonObject["uploadUrl"]?.jsonPrimitive?.content
                ?: throw IOException("OneDrive hat keine uploadUrl geliefert")
        }

        var uploadedObj: JsonObject? = null
        val chunkStream = ChunkedUploadOutputStream(CHUNK_SIZE) { bytes, len, offset, isFinal ->
            if (len == 0 && isFinal && offset == 0L) return@ChunkedUploadOutputStream
            val body = object : RequestBody() {
                override fun contentType() = OCTET_MEDIA
                override fun contentLength() = len.toLong()
                override fun writeTo(sink: BufferedSink) {
                    if (len > 0) sink.write(bytes, 0, len)
                }
            }
            val putReq = Request.Builder()
                .url(uploadUrl)
                .header("Content-Range", "bytes $offset-${offset + len - 1}/$totalBytes")
                .put(body)
                .build()
            http.newCall(putReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                when (resp.code) {
                    202 -> Unit // nächster Chunk
                    200, 201 -> uploadedObj = json.parseToJsonElement(raw).jsonObject
                    else -> throw httpError("OneDrive", resp.code, raw)
                }
            }
        }
        writer(chunkStream)
        chunkStream.finish()
        val obj = uploadedObj ?: throw IOException("OneDrive UploadSession wurde nicht abgeschlossen")
        return parseItem(obj, displayPath)
    }

    override fun openDownload(itemId: String): InputStream {
        val req = Request.Builder()
            .url("$GRAPH_BASE/me/drive/items/$itemId/content")
            .header("Authorization", bearer())
            .build()
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) {
            val raw = resp.body?.string().orEmpty()
            resp.close()
            throw httpError("OneDrive", resp.code, raw)
        }
        val body = resp.body ?: run {
            resp.close()
            throw IOException("OneDrive: leerer Download-Stream")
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
            .url(itemEndpoint(item.id))
            .header("Authorization", bearer())
            .patch(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
            val parentPath = item.displayPath.substringBeforeLast('/', "")
            return parseItem(json.parseToJsonElement(raw).jsonObject, joinDisplayPath(parentPath, newName))
        }
    }

    override fun move(
        item: CloudItem,
        fromParentId: String,
        toParentId: String,
        toParentDisplayPath: String,
        newName: String,
    ): CloudItem {
        val resolvedParentId = if (toParentId == "root" || toParentId.isEmpty()) resolveRootId() else toParentId
        val body = buildJsonObject {
            put("name", newName)
            put("parentReference", buildJsonObject { put("id", resolvedParentId) })
        }.toString().toRequestBody(JSON_MEDIA)
        val req = Request.Builder()
            .url(itemEndpoint(item.id))
            .header("Authorization", bearer())
            .patch(body)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
            return parseItem(json.parseToJsonElement(raw).jsonObject, joinDisplayPath(toParentDisplayPath, newName))
        }
    }

    override fun delete(itemId: String): Boolean {
        val req = Request.Builder()
            .url(itemEndpoint(itemId))
            .header("Authorization", bearer())
            .delete()
            .build()
        http.newCall(req).execute().use { resp ->
            return resp.isSuccessful || resp.code == 404
        }
    }

    override fun quota(): CloudQuota? = runCatching {
        val req = Request.Builder()
            .url("$GRAPH_BASE/me/drive?\$select=quota")
            .header("Authorization", bearer())
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val q = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject["quota"]?.jsonObject ?: return null
            val total = q["total"]?.jsonPrimitive?.longOrNull ?: return null
            val remaining = q["remaining"]?.jsonPrimitive?.longOrNull
                ?: (total - (q["used"]?.jsonPrimitive?.longOrNull ?: 0L))
            CloudQuota(freeBytes = remaining.coerceAtLeast(0L), totalBytes = total)
        }
    }.getOrNull()

    private fun resolveRootId(): String {
        val req = Request.Builder()
            .url("$GRAPH_BASE/me/drive/root?\$select=id")
            .header("Authorization", bearer())
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpError("OneDrive", resp.code, raw)
            return json.parseToJsonElement(raw).jsonObject["id"]?.jsonPrimitive?.content ?: "root"
        }
    }

    private fun parseItem(obj: JsonObject, displayPath: String): CloudItem {
        val id = obj["id"]?.jsonPrimitive?.content ?: throw IOException("OneDrive: fehlende Item-ID")
        val name = obj["name"]?.jsonPrimitive?.content ?: id
        val isDir = obj["folder"] != null
        val size = obj["size"]?.jsonPrimitive?.longOrNull ?: 0L
        return CloudItem(
            id = id,
            name = name,
            isDirectory = isDir,
            sizeBytes = size,
            displayPath = displayPath,
        )
    }

    private fun encodePathSegment(segment: String): String =
        URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    companion object {
        private const val GRAPH_BASE = "https://graph.microsoft.com/v1.0"
        private const val SIMPLE_UPLOAD_LIMIT = 4L * 1024 * 1024
        // Exaktes Vielfaches von 320 KiB (Microsoft Graph UploadSession-Anforderung): 16 * 320 KiB = 5 MiB
        private const val CHUNK_SIZE = 16 * 320 * 1024
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
    }
}
