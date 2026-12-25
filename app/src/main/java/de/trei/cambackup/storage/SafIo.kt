package de.trei.cambackup.storage

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.io.FileOutputStream
import java.io.SyncFailedException
import java.io.OutputStream
import de.trei.cambackup.util.AppError
import de.trei.cambackup.R

/**
 * Datei-Hilfen für das Storage Access Framework (lokale Speichermedien und Cloud-/Netzwerk-Anbieter).
 *
 * Neue Dateien werden mit MIME-Typ application/octet-stream angelegt: nur so lässt der
 * Provider den Namen unverändert (bei anderen Typen hängt er ggf. eine Endung an).
 */
class SafIo(@PublishedApi internal val resolver: ContentResolver) {

    fun readText(file: DocumentFile): String =
        resolver.openInputStream(file.uri)?.use { it.readBytes().decodeToString() }
            ?: throw AppError(R.string.err_file_unreadable, file.name.orEmpty())

    fun createFile(dir: DocumentFile, name: String): DocumentFile =
        dir.createFile(OCTET_STREAM, name) ?: throw AppError(R.string.err_create_file, name)

    /** Prüft, ob ein SAF-Dokument das angegebene Capability-Flag (z. B. FLAG_SUPPORTS_MOVE) meldet. */
    fun supportsFlag(uri: Uri, flag: Int): Boolean = runCatching {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_FLAGS), null, null, null)?.use { c ->
            c.moveToFirst() && (c.getInt(0) and flag) != 0
        } ?: false
    }.getOrDefault(false)

    @PublishedApi
    internal fun openForWrite(uri: Uri, mode: String): ParcelFileDescriptor? {
        val primary = try {
            resolver.openFileDescriptor(uri, mode)
        } catch (e: RuntimeException) {
            if (mode == "wt") null else throw e
        }
        if (primary != null || mode != "wt") return primary
        // Manche Cloud-Provider akzeptieren nur "w" statt "wt"
        return resolver.openFileDescriptor(uri, "w")
    }

    /**
     * Öffnet [file] zum Schreiben und führt [block] aus; danach werden die Daten per fsync
     * auf das Medium geschrieben, bevor die Datei als fertig gilt (Cloud-Pipes überspringen fsync).
     */
    inline fun <T> writeSynced(file: DocumentFile, mode: String = "wt", block: (OutputStream) -> T): T =
        writeSynced(file.uri, file.name ?: "file", mode, block)

    /** Wie oben, für beliebige URIs (z. B. MediaStore-Einträge auf dem Smartphone). */
    inline fun <T> writeSynced(uri: Uri, name: String, mode: String = "wt", block: (OutputStream) -> T): T {
        val pfd = openForWrite(uri, mode) ?: throw AppError(R.string.err_file_not_writable, name)
        return pfd.use {
            FileOutputStream(it.fileDescriptor).use { out ->
                val result = block(out)
                out.flush()
                // USB/SD: fsync sichert das Schreiben aufs Medium; Cloud-/Netzwerk-Provider liefern
                // Pipes/Sockets ohne fsync-Unterstützung (SyncFailedException).
                try {
                    out.fd.sync()
                } catch (_: SyncFailedException) {
                    // Kein Blockgerät – flush() genügt
                }
                result
            }
        }
    }

    /**
     * Hängt [text] an die Datei [name] in [dir] an (legt sie bei Bedarf an).
     * Auf lokalen Datenträgern direkt im Append-Modus ("wa"); bei Cloud-Providern (die "wa" oft
     * nicht unterstützen oder stillschweigend überschreiben) per vollständigem Neu-Schreiben.
     */
    fun appendText(dir: DocumentFile, name: String, text: String) {
        if (dir.uri.authority == EXTERNAL_STORAGE_AUTHORITY) {
            val file = dir.findFile(name) ?: createFile(dir, name)
            try {
                writeSynced(file, "wa") { it.write(text.encodeToByteArray()) }
                return
            } catch (_: IllegalArgumentException) {
                // Fallback unten
            } catch (_: UnsupportedOperationException) {
                // Fallback unten
            }
        }
        val existing = dir.findFile(name)?.let { runCatching { readText(it) }.getOrDefault("") }.orEmpty()
        replaceAtomically(dir, name, existing + text)
    }

    /**
     * Ersetzt [name] in [dir] möglichst atomar: erst "<name>.tmp" vollständig schreiben,
     * dann altes Original löschen und umbenennen. Bricht der Vorgang dazwischen ab, bleibt
     * die .tmp-Datei vollständig erhalten (siehe [readWithTmpFallback]).
     * Unterstützt ein Cloud-Provider kein Umbenennen, wird [name] direkt neu geschrieben.
     */
    fun replaceAtomically(dir: DocumentFile, name: String, text: String) {
        val isExternal = dir.uri.authority == EXTERNAL_STORAGE_AUTHORITY
        val tmpName = "$name.tmp"
        dir.findFile(tmpName)?.delete()
        val tmp = createFile(dir, tmpName)
        writeSynced(tmp) { it.write(text.encodeToByteArray()) }
        val canRename = isExternal || supportsFlag(tmp.uri, DocumentsContract.Document.FLAG_SUPPORTS_RENAME)
        if (canRename) {
            dir.findFile(name)?.let { if (!it.delete()) throw AppError(R.string.err_replace_file, name) }
            val renamed = runCatching { tmp.renameTo(name) }.getOrDefault(false)
            if (renamed) return
            if (isExternal) throw AppError(R.string.err_rename_file, tmpName)
        }
        // Fallback für Cloud-Provider ohne renameDocument: Datei direkt schreiben und .tmp aufräumen
        val target = dir.findFile(name) ?: createFile(dir, name)
        writeSynced(target) { it.write(text.encodeToByteArray()) }
        runCatching { tmp.delete() }
    }

    /** Liest [name]; fehlt die Datei nach einem Abbruch in [replaceAtomically], wird "<name>.tmp" gelesen. */
    fun readWithTmpFallback(dir: DocumentFile, name: String): String? {
        dir.findFile(name)?.let { return readText(it) }
        return dir.findFile("$name.tmp")?.let(::readText)
    }

    companion object {
        const val OCTET_STREAM = "application/octet-stream"
    }
}

/**
 * Zwischenspeicher für Unterordner und deren Dateilisten. DocumentFile.findFile listet bei
 * jedem Aufruf den ganzen Ordner – bei tausenden Fotos pro Monat wäre das zu langsam.
 */
class DirCache(private val base: DocumentFile) {
    private val dirs = HashMap<String, DocumentFile>()
    private val listings = HashMap<String, MutableMap<String, DocumentFile>>()

    /** Liefert (und erzeugt bei Bedarf) den Unterordner [subPath], z. B. "2026/01". */
    fun dir(subPath: String): DocumentFile = dirs.getOrPut(subPath) {
        subPath.split('/').filter { it.isNotEmpty() }.fold(base) { parent, segment ->
            val existing = parent.findFile(segment)
            when {
                existing == null -> parent.createDirectory(segment)
                    ?: throw AppError(R.string.err_create_folder, segment)
                existing.isDirectory -> existing
                else -> throw AppError(R.string.err_not_a_folder, segment)
            }
        }
    }

    /** Dateien in [subPath] nach Namen; wird von Aufrufern bei Änderungen aktualisiert. */
    fun files(subPath: String): MutableMap<String, DocumentFile> = listings.getOrPut(subPath) {
        dir(subPath).listFiles().filter { it.name != null }.associateByTo(HashMap()) { it.name!! }
    }
}
