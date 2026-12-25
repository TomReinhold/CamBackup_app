package de.trei.cambackup.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import de.trei.cambackup.R
import de.trei.cambackup.util.AppError
import java.io.InputStream
import java.io.OutputStream

/**
 * Einheitliche Abstraktion für Dateien und Ordner auf beliebigen Backup-Zielen:
 * - Lokale Speichermedien & externe SAF-Provider ([SafStorageNode])
 * - Nativ integrierte Cloud-Anbieter (Google Drive, OneDrive, Dropbox, WebDAV)
 */
interface StorageNode {
    /** Eindeutige Adresse (content://... für SAF, cloud://<accountId>/... für Cloud). */
    val uri: Uri
    val name: String?
    val isDirectory: Boolean
    val length: Long
    val supportsMove: Boolean
    val supportsRename: Boolean

    /** true bei lokalen Blockgeräten (USB/SD über ExternalStorageProvider), false bei Cloud/Netzwerk. */
    val isLocalBlockStorage: Boolean

    fun exists(): Boolean
    fun findChild(name: String): StorageNode?
    fun listChildren(): List<StorageNode>
    fun createDirectory(name: String): StorageNode?
    fun createFile(name: String): StorageNode?
    fun openInputStream(): InputStream?

    /** Schreibt den kompletten Inhalt dieser Datei (inkl. fsync auf Blockgeräten). */
    fun <T> writeContent(expectedBytes: Long = -1L, block: (OutputStream) -> T): T

    /**
     * Erzeugt (oder ersetzt) [name] in diesem Ordner und streamt den Inhalt in einem Schritt.
     * Auf Cloud-Backends nutzt das Resumable/Chunked-Upload ohne 0-Byte-Vorabdatei.
     */
    fun <T> uploadFile(name: String, expectedBytes: Long = -1L, block: (OutputStream) -> T): Pair<StorageNode, T> {
        val file = createFile(name) ?: throw AppError(R.string.err_create_file, name)
        val result = try {
            file.writeContent(expectedBytes, block)
        } catch (t: Throwable) {
            runCatching { file.delete() }
            throw t
        }
        return file to result
    }

    /** Hängt [text] direkt an (nur unterstützt, wo natives Append existiert); liefert false für Fallback. */
    fun tryAppendText(text: String): Boolean = false

    /** Benennt diese Datei/diesen Ordner um und liefert den aktualisierten Knoten. */
    fun renameTo(newName: String): StorageNode?

    /** Verschiebt diese Datei aus [sourceParent] in [targetDir] (optional mit neuem Namen [newName]). */
    fun moveTo(sourceParent: StorageNode, targetDir: StorageNode, newName: String = name.orEmpty()): StorageNode?

    fun delete(): Boolean
}

/** SAF-Implementierung von [StorageNode] über [DocumentFile] und [SafIo]. */
class SafStorageNode(
    private val context: Context,
    private val resolver: ContentResolver,
    val doc: DocumentFile,
) : StorageNode {

    private val io = SafIo(resolver)

    override val uri: Uri get() = doc.uri
    override val name: String? get() = doc.name
    override val isDirectory: Boolean get() = doc.isDirectory
    override val length: Long get() = doc.length()
    override val isLocalBlockStorage: Boolean get() = doc.uri.authority == EXTERNAL_STORAGE_AUTHORITY
    override val supportsMove: Boolean
        get() = isLocalBlockStorage || io.supportsFlag(doc.uri, DocumentsContract.Document.FLAG_SUPPORTS_MOVE)
    override val supportsRename: Boolean
        get() = isLocalBlockStorage || io.supportsFlag(doc.uri, DocumentsContract.Document.FLAG_SUPPORTS_RENAME)

    private fun wrap(child: DocumentFile) = SafStorageNode(context, resolver, child)

    override fun exists(): Boolean = runCatching { doc.exists() }.getOrDefault(false)

    override fun findChild(name: String): StorageNode? = doc.findFile(name)?.let(::wrap)

    override fun listChildren(): List<StorageNode> = doc.listFiles().map(::wrap)

    override fun createDirectory(name: String): StorageNode? = doc.createDirectory(name)?.let(::wrap)

    override fun createFile(name: String): StorageNode? = doc.createFile(SafIo.OCTET_STREAM, name)?.let(::wrap)

    override fun openInputStream(): InputStream? = resolver.openInputStream(doc.uri)

    override fun <T> writeContent(expectedBytes: Long, block: (OutputStream) -> T): T =
        io.writeSynced(doc, "wt", block)

    override fun tryAppendText(text: String): Boolean {
        if (!isLocalBlockStorage) return false
        return try {
            io.writeSynced(doc, "wa") { it.write(text.encodeToByteArray()) }
            true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        }
    }

    override fun renameTo(newName: String): StorageNode? {
        val renamedUri = runCatching { DocumentsContract.renameDocument(resolver, doc.uri, newName) }.getOrNull()
        if (renamedUri != null) {
            val single = DocumentFile.fromSingleUri(context, renamedUri) ?: return null
            return wrap(single)
        }
        return if (doc.renameTo(newName) && doc.name == newName) this else null
    }

    override fun moveTo(sourceParent: StorageNode, targetDir: StorageNode, newName: String): StorageNode? {
        val srcParentDoc = (sourceParent as? SafStorageNode)?.doc ?: return null
        val dstDirDoc = (targetDir as? SafStorageNode)?.doc ?: return null
        var currentUri = doc.uri
        if (newName.isNotEmpty() && newName != doc.name) {
            currentUri = runCatching { DocumentsContract.renameDocument(resolver, currentUri, newName) }.getOrNull()
                ?: return null
        }
        val movedUri = runCatching {
            DocumentsContract.moveDocument(resolver, currentUri, srcParentDoc.uri, dstDirDoc.uri)
        }.getOrNull() ?: return null
        val movedDoc = DocumentFile.fromSingleUri(context, movedUri) ?: return null
        return wrap(movedDoc)
    }

    override fun delete(): Boolean = doc.delete()
}

/**
 * Gemeinsame Text- und atomare Schreibhilfen auf [StorageNode] (für USB/SD und Cloud identisch).
 */
object StorageIo {

    fun readText(file: StorageNode): String =
        file.openInputStream()?.use { it.readBytes().decodeToString() }
            ?: throw AppError(R.string.err_file_unreadable, file.name.orEmpty())

    fun appendText(dir: StorageNode, name: String, text: String) {
        if (dir.isLocalBlockStorage) {
            val file = dir.findChild(name) ?: dir.createFile(name) ?: throw AppError(R.string.err_create_file, name)
            if (file.tryAppendText(text)) return
        }
        val existing = dir.findChild(name)?.let { runCatching { readText(it) }.getOrDefault("") }.orEmpty()
        replaceAtomically(dir, name, existing + text)
    }

    fun replaceAtomically(dir: StorageNode, name: String, text: String) {
        val bytes = text.encodeToByteArray()
        if (!dir.isLocalBlockStorage) {
            // Cloud-Uploads sind pro Request atomar; erst .tmp schreiben sichert gegen Abbruch, danach Ziel ersetzen
            dir.uploadFile(name, bytes.size.toLong()) { it.write(bytes) }
            return
        }
        val tmpName = "$name.tmp"
        dir.findChild(tmpName)?.delete()
        val tmp = dir.createFile(tmpName) ?: throw AppError(R.string.err_create_file, tmpName)
        tmp.writeContent(bytes.size.toLong()) { it.write(bytes) }
        if (tmp.supportsRename) {
            dir.findChild(name)?.let { if (!it.delete()) throw AppError(R.string.err_replace_file, name) }
            val renamed = runCatching { tmp.renameTo(name) }.getOrNull()
            if (renamed != null) return
            throw AppError(R.string.err_rename_file, tmpName)
        }
        val target = dir.findChild(name) ?: dir.createFile(name) ?: throw AppError(R.string.err_create_file, name)
        target.writeContent(bytes.size.toLong()) { it.write(bytes) }
        runCatching { tmp.delete() }
    }

    fun readWithTmpFallback(dir: StorageNode, name: String): String? {
        dir.findChild(name)?.let { return readText(it) }
        return dir.findChild("$name.tmp")?.let(::readText)
    }
}

/**
 * Zwischenspeicher für Unterordner und Dateilisten auf [StorageNode] – vermeidet wiederholte
 * Verzeichnisabfragen (wichtig für große USB-Ordner und für Cloud-API-Limits).
 */
class StorageDirCache(private val base: StorageNode) {
    private val dirs = HashMap<String, StorageNode>()
    private val listings = HashMap<String, MutableMap<String, StorageNode>>()

    fun dir(subPath: String): StorageNode = dirs.getOrPut(subPath) {
        subPath.split('/').filter { it.isNotEmpty() }.fold(base) { parent, segment ->
            val existing = parent.findChild(segment)
            when {
                existing == null -> parent.createDirectory(segment)
                    ?: throw AppError(R.string.err_create_folder, segment)
                existing.isDirectory -> existing
                else -> throw AppError(R.string.err_not_a_folder, segment)
            }
        }
    }

    fun files(subPath: String): MutableMap<String, StorageNode> = listings.getOrPut(subPath) {
        dir(subPath).listChildren().filter { it.name != null }.associateByTo(HashMap()) { it.name!! }
    }
}
