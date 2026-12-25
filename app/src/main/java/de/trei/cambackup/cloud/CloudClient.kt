package de.trei.cambackup.cloud

import android.content.Context
import android.net.Uri
import de.trei.cambackup.R
import de.trei.cambackup.storage.StorageNode
import de.trei.cambackup.util.AppError
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Gemeinsame Schnittstelle für alle direkt in CamBackup integrierten Cloud-Protokolle
 * (Google Drive API v3, Microsoft Graph OneDrive, Dropbox API v2, WebDAV RFC 4918).
 */
interface CloudClient {
    val account: CloudAccount
    val supportsMove: Boolean get() = true
    val supportsRename: Boolean get() = true

    fun rootItem(): CloudItem
    fun getItem(remoteId: String, displayPath: String): CloudItem?
    fun listChildren(folderId: String, parentDisplayPath: String): List<CloudItem>
    fun findChild(folderId: String, parentDisplayPath: String, name: String): CloudItem? =
        listChildren(folderId, parentDisplayPath).firstOrNull { it.name == name }

    fun createDirectory(parentId: String, parentDisplayPath: String, name: String): CloudItem

    /**
     * Lädt eine Datei (neu oder überschreibend) in [parentId] hoch.
     * [block] schreibt die rohen Dateibytes in den bereitgestellten [OutputStream].
     */
    fun <T> uploadFile(
        parentId: String,
        parentDisplayPath: String,
        name: String,
        existingFileId: String?,
        expectedBytes: Long,
        block: (OutputStream) -> T,
    ): Pair<CloudItem, T>

    fun openDownload(itemId: String): InputStream
    fun rename(item: CloudItem, newName: String): CloudItem
    fun move(item: CloudItem, fromParentId: String, toParentId: String, toParentDisplayPath: String, newName: String): CloudItem
    fun delete(itemId: String): Boolean
    fun quota(): CloudQuota?
}

/**
 * [StorageNode]-Implementierung für einen Ordner oder eine Datei in einem [CloudClient].
 */
class CloudStorageNode(
    private val client: CloudClient,
    private var item: CloudItem,
    private val parentId: String? = null,
    private val parentDisplayPath: String = "",
) : StorageNode {

    override val uri: Uri
        get() = CloudUri.build(client.account.id, item.id, item.displayPath)

    override val name: String get() = item.name
    override val isDirectory: Boolean get() = item.isDirectory
    override val length: Long get() = item.sizeBytes
    override val supportsMove: Boolean get() = client.supportsMove
    override val supportsRename: Boolean get() = client.supportsRename
    override val isLocalBlockStorage: Boolean get() = false

    val remoteId: String get() = item.id
    val displayPath: String get() = item.displayPath

    override fun exists(): Boolean =
        runCatching { client.getItem(item.id, item.displayPath) != null }.getOrDefault(false)

    override fun findChild(name: String): StorageNode? {
        if (!item.isDirectory) return null
        return client.findChild(item.id, item.displayPath, name)?.let {
            CloudStorageNode(client, it, parentId = item.id, parentDisplayPath = item.displayPath)
        }
    }

    override fun listChildren(): List<StorageNode> {
        if (!item.isDirectory) return emptyList()
        return client.listChildren(item.id, item.displayPath).map {
            CloudStorageNode(client, it, parentId = item.id, parentDisplayPath = item.displayPath)
        }
    }

    override fun createDirectory(name: String): StorageNode? {
        if (!item.isDirectory) return null
        val created = client.createDirectory(item.id, item.displayPath, name)
        return CloudStorageNode(client, created, parentId = item.id, parentDisplayPath = item.displayPath)
    }

    override fun createFile(name: String): StorageNode? {
        if (!item.isDirectory) return null
        val (created, _) = client.uploadFile(item.id, item.displayPath, name, existingFileId = null, expectedBytes = 0L) { }
        return CloudStorageNode(client, created, parentId = item.id, parentDisplayPath = item.displayPath)
    }

    override fun openInputStream(): InputStream = client.openDownload(item.id)

    override fun <T> writeContent(expectedBytes: Long, block: (OutputStream) -> T): T {
        val pid = parentId ?: throw AppError(R.string.err_file_not_writable, item.name)
        val (updated, result) = client.uploadFile(pid, parentDisplayPath, item.name, existingFileId = item.id, expectedBytes = expectedBytes, block = block)
        item = updated
        return result
    }

    override fun <T> uploadFile(name: String, expectedBytes: Long, block: (OutputStream) -> T): Pair<StorageNode, T> {
        if (!item.isDirectory) throw AppError(R.string.err_not_a_folder, item.name)
        val existing = runCatching { client.findChild(item.id, item.displayPath, name) }.getOrNull()
        val (uploaded, result) = client.uploadFile(
            parentId = item.id,
            parentDisplayPath = item.displayPath,
            name = name,
            existingFileId = existing?.takeIf { !it.isDirectory }?.id,
            expectedBytes = expectedBytes,
            block = block,
        )
        return CloudStorageNode(client, uploaded, parentId = item.id, parentDisplayPath = item.displayPath) to result
    }

    override fun renameTo(newName: String): StorageNode? {
        val renamed = runCatching { client.rename(item, newName) }.getOrNull() ?: return null
        item = renamed
        return this
    }

    override fun moveTo(sourceParent: StorageNode, targetDir: StorageNode, newName: String): StorageNode? {
        val src = sourceParent as? CloudStorageNode ?: return null
        val dst = targetDir as? CloudStorageNode ?: return null
        val targetName = newName.ifBlank { item.name }
        val moved = runCatching { client.move(item, src.remoteId, dst.remoteId, dst.displayPath, targetName) }.getOrNull()
            ?: return null
        return CloudStorageNode(client, moved, parentId = dst.remoteId, parentDisplayPath = dst.displayPath)
    }

    override fun delete(): Boolean = runCatching { client.delete(item.id) }.getOrDefault(false)
}

/** Hilfsfunktionen für OAuth-Clients und Chunked-Uploads. */
internal fun Context.validBearerToken(accountId: String): String =
    runBlocking { CloudOAuthManager.validAccessToken(this@validBearerToken, accountId) }

internal fun joinDisplayPath(parent: String, child: String): String =
    listOf(parent.trim('/'), child.trim('/')).filter { it.isNotEmpty() }.joinToString("/")

/**
 * OutputStream, der Daten blockweise in fester Chunk-Größe an einen Cloud-Upload-Callback liefert.
 * Hält immer höchstens [chunkSize] Bytes im RAM – auch bei mehrgigabytegroßen Videos.
 */
internal class ChunkedUploadOutputStream(
    private val chunkSize: Int,
    private val sendChunk: (bytes: ByteArray, length: Int, offset: Long, isFinal: Boolean) -> Unit,
) : OutputStream() {
    private val buffer = ByteArray(chunkSize)
    private var buffered = 0
    private var offset = 0L
    private var finished = false

    override fun write(b: Int) {
        if (buffered == chunkSize) flushChunk(isFinal = false)
        buffer[buffered++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var pos = off
        var rem = len
        while (rem > 0) {
            if (buffered == chunkSize) flushChunk(isFinal = false)
            val take = minOf(rem, chunkSize - buffered)
            System.arraycopy(b, pos, buffer, buffered, take)
            buffered += take
            pos += take
            rem -= take
        }
    }

    fun finish() {
        if (finished) return
        finished = true
        flushChunk(isFinal = true)
    }

    private fun flushChunk(isFinal: Boolean) {
        if (!isFinal && buffered == 0) return
        sendChunk(buffer, buffered, offset, isFinal)
        offset += buffered
        buffered = 0
    }
}

/** Spoolt einen Upload-Stream unbekannter Größe temporär in den App-Cache, wenn das API Content-Length verlangt. */
internal inline fun <T> spoolToTempFile(cacheDir: File, block: (OutputStream) -> T): Pair<File, T> {
    val tmp = File.createTempFile("cloud_up_", ".tmp", cacheDir)
    try {
        val result = FileOutputStream(tmp).use(block)
        return tmp to result
    } catch (t: Throwable) {
        tmp.delete()
        throw t
    }
}

/** Liest kleine Uploads direkt in ein ByteArray. */
internal inline fun <T> captureSmallBytes(block: (OutputStream) -> T): Pair<ByteArray, T> {
    val out = ByteArrayOutputStream()
    val result = block(out)
    return out.toByteArray() to result
}

/** Factory zum Öffnen eines [CloudClient] bzw. [CloudStorageNode] aus Konto-ID oder `cloud://`-URI. */
object CloudStorageFactory {

    fun clientFor(context: Context, account: CloudAccount): CloudClient = when (account.provider) {
        CloudProviderType.GOOGLE_DRIVE -> GoogleDriveClient(context.applicationContext, account)
        CloudProviderType.ONEDRIVE -> OneDriveClient(context.applicationContext, account)
        CloudProviderType.DROPBOX -> DropboxClient(context.applicationContext, account)
        CloudProviderType.WEBDAV -> WebDavClient(context.applicationContext, account)
    }

    fun clientFor(context: Context, accountId: String): CloudClient? {
        val account = CloudAccountStore.get(context).get(accountId) ?: return null
        return clientFor(context, account)
    }

    fun openNode(context: Context, uri: Uri): CloudStorageNode? {
        if (!CloudNetworkGate.isEnabled(context)) return null
        val accountId = CloudUri.accountIdOf(uri) ?: return null
        val client = clientFor(context, accountId) ?: return null
        val remoteId = CloudUri.remoteIdOf(uri)
        val displayPath = CloudUri.displayPathOf(uri)
        val item = if (remoteId.isEmpty() && displayPath.isEmpty()) {
            client.rootItem()
        } else {
            runCatching { client.getItem(remoteId, displayPath) }.getOrNull() ?: return null
        }
        return CloudStorageNode(client, item)
    }
}

/** Hilfs-Exception mit klarer HTTP-Fehlerbeschreibung für Nutzer und Logs. */
internal fun httpError(provider: String, code: Int, body: String): IOException =
    IOException("$provider HTTP $code${body.take(180).takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()}")
