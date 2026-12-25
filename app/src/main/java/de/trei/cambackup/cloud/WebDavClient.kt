package de.trei.cambackup.cloud

import android.content.Context
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.w3c.dom.Element
import org.xml.sax.InputSource
import javax.xml.parsers.DocumentBuilderFactory
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.StringReader
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Nativer WebDAV-Client (RFC 4918) über HTTPS – funktioniert sofort ohne OAuth-Client-ID
 * mit Nextcloud, ownCloud, MagentaCLOUD, GMX/WEB.DE, Strato HiDrive und eigenem NAS.
 */
class WebDavClient(
    private val context: Context,
    override val account: CloudAccount,
) : CloudClient {

    private val http = CloudOAuthManager.httpClient
    private val baseUrl: HttpUrl = normalizeBaseUrl(account.webDavUrl)
    private val authHeader: String? =
        if (account.webDavUsername.isNotBlank() || account.webDavPassword.isNotBlank()) {
            Credentials.basic(account.webDavUsername, account.webDavPassword, Charsets.UTF_8)
        } else null

    private fun Request.Builder.withAuth(): Request.Builder = apply {
        authHeader?.let { header("Authorization", it) }
    }

    private fun urlFor(relativePath: String, trailingSlash: Boolean = false): HttpUrl {
        val builder = baseUrl.newBuilder()
        val segments = relativePath.trim('/').split('/').filter { it.isNotEmpty() }
        for (seg in segments) {
            if (seg == "." || seg == "..") throw IOException("Ungültiges WebDAV-Pfadsegment: $seg")
            builder.addPathSegment(seg)
        }
        val built = builder.build()
        return if (trailingSlash && !built.toString().endsWith("/")) {
            (built.toString() + "/").toHttpUrl()
        } else built
    }

    override fun rootItem(): CloudItem = CloudItem(
        id = "",
        name = account.displayName,
        isDirectory = true,
        sizeBytes = 0L,
        displayPath = "",
    )

    override fun getItem(remoteId: String, displayPath: String): CloudItem? {
        val clean = remoteId.trim('/')
        if (clean.isEmpty()) return rootItem()
        val url = urlFor(clean)
        val req = Request.Builder()
            .url(url)
            .withAuth()
            .header("Depth", "0")
            .method("PROPFIND", PROPFIND_ITEM_BODY.toRequestBody(XML_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code == 404) return null
            val raw = resp.body?.string().orEmpty()
            if (resp.code !in 200..299) throw httpError("WebDAV", resp.code, raw)
            return parsePropfind(raw, baseUrl.encodedPath, clean, includeSelf = true).firstOrNull()
        }
    }

    override fun listChildren(folderId: String, parentDisplayPath: String): List<CloudItem> {
        val clean = folderId.trim('/')
        val url = urlFor(clean, trailingSlash = true)
        val req = Request.Builder()
            .url(url)
            .withAuth()
            .header("Depth", "1")
            .method("PROPFIND", PROPFIND_LIST_BODY.toRequestBody(XML_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code !in 200..299) throw httpError("WebDAV", resp.code, raw)
            return parsePropfind(raw, baseUrl.encodedPath, clean, includeSelf = false)
                .sortedWith(compareByDescending<CloudItem> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }

    override fun findChild(folderId: String, parentDisplayPath: String, name: String): CloudItem? {
        val childPath = joinDisplayPath(folderId, name)
        return getItem(childPath, childPath)
    }

    override fun createDirectory(parentId: String, parentDisplayPath: String, name: String): CloudItem {
        val rel = joinDisplayPath(parentId, name)
        val req = Request.Builder()
            .url(urlFor(rel, trailingSlash = true))
            .withAuth()
            .method("MKCOL", null)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code !in 200..299 && resp.code != 405) throw httpError("WebDAV", resp.code, raw)
        }
        return CloudItem(id = rel, name = name, isDirectory = true, sizeBytes = 0L, displayPath = rel)
    }

    override fun <T> uploadFile(
        parentId: String,
        parentDisplayPath: String,
        name: String,
        existingFileId: String?,
        expectedBytes: Long,
        block: (OutputStream) -> T,
    ): Pair<CloudItem, T> {
        val rel = joinDisplayPath(parentId, name)
        val targetUrl = urlFor(rel)

        // Kleine Dateien direkt im Speicher hochladen
        if (expectedBytes in 0..SMALL_PUT_LIMIT) {
            val (bytes, result) = captureSmallBytes(block)
            val req = Request.Builder()
                .url(targetUrl)
                .withAuth()
                .put(bytes.toRequestBody(OCTET_MEDIA))
                .build()
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw httpError("WebDAV", resp.code, raw)
            }
            return CloudItem(id = rel, name = name, isDirectory = false, sizeBytes = bytes.size.toLong(), displayPath = rel) to result
        }

        // Große Dateien per Pipe direkt an OkHttp streamen (konstanter RAM-Verbrauch)
        val pipeIn = PipedInputStream(64 * 1024)
        val pipeOut = PipedOutputStream(pipeIn)
        var writtenBytes = 0L
        val countingOut = object : OutputStream() {
            override fun write(b: Int) { pipeOut.write(b); writtenBytes++ }
            override fun write(b: ByteArray, off: Int, len: Int) { pipeOut.write(b, off, len); writtenBytes += len }
            override fun flush() = pipeOut.flush()
            override fun close() = pipeOut.close()
        }

        val body = object : RequestBody() {
            override fun contentType() = OCTET_MEDIA
            override fun contentLength() = if (expectedBytes >= 0) expectedBytes else -1L
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                val buf = ByteArray(64 * 1024)
                pipeIn.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                    }
                }
            }
        }

        val req = Request.Builder().url(targetUrl).withAuth().put(body).build()
        val uploadFuture: Future<Unit> = uploadExecutor.submit<Unit> {
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw httpError("WebDAV", resp.code, raw)
            }
        }

        val result = try {
            countingOut.use(block)
        } catch (t: Throwable) {
            runCatching { pipeIn.close() }
            uploadFuture.cancel(true)
            throw t
        }
        try {
            uploadFuture.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause ?: e)
        }
        return CloudItem(id = rel, name = name, isDirectory = false, sizeBytes = writtenBytes, displayPath = rel) to result
    }

    override fun openDownload(itemId: String): InputStream {
        val req = Request.Builder().url(urlFor(itemId)).withAuth().get().build()
        val resp = http.newCall(req).execute()
        if (!resp.isSuccessful) {
            val raw = resp.body?.string().orEmpty()
            resp.close()
            throw httpError("WebDAV", resp.code, raw)
        }
        val body = resp.body ?: run {
            resp.close()
            throw IOException("WebDAV: leerer Download-Stream")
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
        val destRel = joinDisplayPath(toParentId, newName)
        val req = Request.Builder()
            .url(urlFor(item.id, trailingSlash = item.isDirectory))
            .withAuth()
            .header("Destination", urlFor(destRel, trailingSlash = item.isDirectory).toString())
            .header("Overwrite", "T")
            .method("MOVE", null)
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code !in 200..299) throw httpError("WebDAV", resp.code, raw)
        }
        return item.copy(id = destRel, name = newName, displayPath = destRel)
    }

    override fun delete(itemId: String): Boolean {
        val req = Request.Builder().url(urlFor(itemId)).withAuth().delete().build()
        http.newCall(req).execute().use { resp ->
            return resp.isSuccessful || resp.code == 404
        }
    }

    override fun quota(): CloudQuota? = runCatching {
        val req = Request.Builder()
            .url(urlFor("", trailingSlash = true))
            .withAuth()
            .header("Depth", "0")
            .method("PROPFIND", PROPFIND_QUOTA_BODY.toRequestBody(XML_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            if (resp.code !in 200..299) return null
            parseQuota(resp.body?.string().orEmpty())
        }
    }.getOrNull()

    /** Testet Verbindung und Zugangsdaten gegen die WebDAV-Basis-URL (für den Login-Dialog). */
    fun testConnection() {
        val req = Request.Builder()
            .url(urlFor("", trailingSlash = true))
            .withAuth()
            .header("Depth", "0")
            .method("PROPFIND", PROPFIND_ITEM_BODY.toRequestBody(XML_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.code !in 200..299) throw httpError("WebDAV", resp.code, raw)
        }
    }

    companion object {
        private const val SMALL_PUT_LIMIT = 4L * 1024 * 1024
        private val XML_MEDIA = "application/xml; charset=utf-8".toMediaType()
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
        private val uploadExecutor = Executors.newCachedThreadPool()

        private const val PROPFIND_LIST_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:displayname/></d:prop></d:propfind>"""

        private const val PROPFIND_ITEM_BODY = PROPFIND_LIST_BODY

        private const val PROPFIND_QUOTA_BODY = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:quota-available-bytes/><d:quota-used-bytes/></d:prop></d:propfind>"""

        fun normalizeBaseUrl(rawUrl: String): HttpUrl {
            val trimmed = rawUrl.trim().trimEnd('/')
            require(trimmed.startsWith("https://", ignoreCase = true)) {
                "Aus Sicherheitsgründen unterstützt WebDAV nur verschlüsselte https://-Adressen"
            }
            return trimmed.toHttpUrl()
        }

        private fun parseXmlSecurely(xml: String): org.w3c.dom.Document {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            return dbf.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        }

        internal fun parsePropfind(
            xml: String,
            baseEncodedPath: String,
            queriedRelPath: String,
            includeSelf: Boolean,
        ): List<CloudItem> {
            val doc = parseXmlSecurely(xml)
            val baseNorm = decodePath(baseEncodedPath).trim('/')
            val queriedNorm = queriedRelPath.trim('/')
            val items = mutableListOf<CloudItem>()

            val responses = doc.getElementsByTagNameNS("*", "response")
            for (i in 0 until responses.length) {
                val resp = responses.item(i) as? Element ?: continue
                val href = resp.getElementsByTagNameNS("*", "href").item(0)?.textContent?.trim().orEmpty()
                if (href.isBlank()) continue
                val isCollection = resp.getElementsByTagNameNS("*", "collection").length > 0 || href.endsWith("/")
                val contentLength = resp.getElementsByTagNameNS("*", "getcontentlength")
                    .item(0)?.textContent?.trim()?.toLongOrNull() ?: 0L

                val pathPart = runCatching { URI(href).rawPath }.getOrNull() ?: href
                val decoded = decodePath(pathPart).trim('/')
                val rel = when {
                    baseNorm.isEmpty() -> decoded
                    decoded == baseNorm -> ""
                    decoded.startsWith("$baseNorm/") -> decoded.removePrefix("$baseNorm/")
                    else -> null
                }
                if (rel != null && (includeSelf || rel != queriedNorm)) {
                    val name = rel.substringAfterLast('/')
                    if (name.isNotEmpty() || includeSelf) {
                        items += CloudItem(
                            id = rel,
                            name = name.ifEmpty { "/" },
                            isDirectory = isCollection,
                            sizeBytes = if (isCollection) 0L else contentLength,
                            displayPath = rel,
                        )
                    }
                }
            }
            return items
        }

        internal fun parseQuota(xml: String): CloudQuota? {
            val doc = parseXmlSecurely(xml)
            val avail = doc.getElementsByTagNameNS("*", "quota-available-bytes")
                .item(0)?.textContent?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
            val used = doc.getElementsByTagNameNS("*", "quota-used-bytes")
                .item(0)?.textContent?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: 0L
            val total = avail + used
            return if (total > 0) CloudQuota(freeBytes = avail, totalBytes = total) else null
        }

        private fun decodePath(encoded: String): String =
            runCatching { URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8") }.getOrDefault(encoded)
    }
}
