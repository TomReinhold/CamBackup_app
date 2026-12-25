package de.trei.cambackup.backup

import de.trei.cambackup.work.JobControl
import android.content.ContentResolver
import android.content.Context
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import de.trei.cambackup.index.BackupIndex
import de.trei.cambackup.index.IndexEntry
import de.trei.cambackup.media.MediaItem
import de.trei.cambackup.media.readUri
import de.trei.cambackup.storage.DeviceRegistry
import de.trei.cambackup.storage.DirCache
import de.trei.cambackup.storage.EXTERNAL_STORAGE_AUTHORITY
import de.trei.cambackup.storage.SafIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.Instant
import de.trei.cambackup.R
import de.trei.cambackup.util.AppError
import de.trei.cambackup.util.Msg
import de.trei.cambackup.util.msg
import de.trei.cambackup.util.toMsg

data class BackupProgress(
    val fileIndex: Int,
    val fileCount: Int,
    /** Bereits verarbeitete Bytes aller Dateien (Kopieren und Prüfen je zur Hälfte gewichtet). */
    val bytesDone: Long,
    val bytesTotal: Long,
    /** Geschätzte Restdauer in Sekunden, -1 solange noch keine Schätzung möglich ist. */
    val remainingSeconds: Long = -1,
    /** true: gesicherte Dateien werden in die neue Ordnerstruktur verschoben (fileIndex/fileCount zählen diese). */
    val moving: Boolean = false,
)

data class BackupFailure(val item: MediaItem, val reason: Msg)

data class BackupResult(
    val copied: Int,
    /** Dateien, die schon vollständig auf dem Medium lagen (z. B. nach einem Abbruch) und übernommen wurden. */
    val adopted: Int,
    val bytesCopied: Long,
    val failures: List<BackupFailure>,
    /** Gesetzt, wenn der Lauf vorzeitig endete (Medium getrennt, abgebrochen). */
    val abortReason: Msg?,
)

/**
 * Kopiert Originale bitgenau auf das Speichermedium:
 * 1. in `Metadata/_incoming` als "<name>.part" schreiben, dabei SHA-256 der Quelle berechnen, fsync
 * 2. Kopie vom Medium zurücklesen und SHA-256 + Größe vergleichen
 * 3. erst dann umbenennen, in den Zielordner verschieben und in den Index eintragen
 *    (Cloud-Anbieter ohne moveDocument/renameDocument schreiben geprüft direkt in den Zielordner)
 *
 * Wird das Medium während des Kopierens abgezogen, beendet Android die App (vold beendet alle
 * Prozesse mit offenen Dateien auf dem Datenträger). Ein späterer Lauf setzt dann sauber fort:
 * Reste liegen nur im Zwischenordner, fertige Dateien stehen bereits im Journal.
 */
class BackupEngine(private val context: Context) {

    private val resolver: ContentResolver = context.contentResolver
    private val io = SafIo(resolver)

    /**
     * Entfernt Reste abgebrochener Läufe aus dem Zwischenordner. Vor der Platzprüfung aufrufen,
     * damit halb kopierte Dateien den freien Platz nicht verfälschen.
     */
    suspend fun cleanupStaging(deviceDir: DocumentFile) = withContext(Dispatchers.IO) {
        deviceDir.findFile(DeviceRegistry.METADATA_DIR)?.findFile(STAGING_DIR)?.delete()
    }

    suspend fun run(
        deviceDir: DocumentFile,
        plan: BackupPlan,
        index: BackupIndex,
        /** Zielordner auf dem Medium je Datei (siehe backupDirFor). */
        targetDir: (MediaItem) -> String,
        /** Liefert einen Abbruchgrund (z. B. „Abgebrochen“), sobald der Lauf enden soll. */
        abortReason: () -> Msg?,
        onProgress: (BackupProgress) -> Unit,
    ): BackupResult = withContext(Dispatchers.IO) {
        val dirs = DirCache(deviceDir)
        val caps = capabilitiesOf(deviceDir)
        // Kopieren + Zurücklesen: jede Datei wird zweimal verarbeitet
        val total = plan.bytesToCopy * 2
        var doneBefore = 0L
        var copied = 0
        var adopted = 0
        var bytesCopied = 0L
        val failures = mutableListOf<BackupFailure>()
        var abortReason: Msg? = null
        var failedInRow = 0

        for ((i, item) in plan.toCopy.withIndex()) {
            JobControl.waitWhilePaused(JobControl.BACKUP) { abortReason() != null }
            val report = { bytes: Long ->
                // Wird während des Kopierens laufend aufgerufen – so greift ein Abbruch auch bei großen Videos zügig
                abortReason()?.let { throw Aborted(it) }
                onProgress(BackupProgress(i, plan.toCopy.size, doneBefore + bytes, total))
            }
            try {
                report(0)
                when (backupOne(item, dirs, index, targetDir(item), caps, report)) {
                    Outcome.COPIED -> { copied++; bytesCopied += item.sizeBytes }
                    Outcome.ADOPTED -> adopted++
                }
                failedInRow = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Aborted) {
                abortReason = e.reason
                break
            } catch (e: Exception) {
                if (!deviceDir.exists()) {
                    abortReason = MEDIUM_DISCONNECTED
                    break
                }
                failures += BackupFailure(item, e.toMsg())
                // Mehrere Fehler in Folge: das Medium antwortet nicht mehr (Wackelkontakt, Stromsparmodus) –
                // lieber sauber anhalten, als den Rest der Liste als fehlerhaft zu melden
                if (++failedInRow >= MAX_FAILURES_IN_ROW) {
                    abortReason = msg(R.string.abort_not_responding)
                    break
                }
            }
            doneBefore += item.sizeBytes * 2
        }
        onProgress(BackupProgress(plan.toCopy.size, plan.toCopy.size, doneBefore, total))
        BackupResult(copied, adopted, bytesCopied, failures, abortReason)
    }

    private enum class Outcome { COPIED, ADOPTED }

    private data class ProviderCaps(val canRename: Boolean, val canMove: Boolean)

    private fun capabilitiesOf(deviceDir: DocumentFile): ProviderCaps {
        if (deviceDir.uri.authority == EXTERNAL_STORAGE_AUTHORITY) return ProviderCaps(canRename = true, canMove = true)
        val probe = deviceDir.findFile(DeviceRegistry.METADATA_DIR)?.findFile(DeviceRegistry.DEVICE_FILE)
            ?: return ProviderCaps(canRename = false, canMove = false)
        return ProviderCaps(
            canRename = io.supportsFlag(probe.uri, DocumentsContract.Document.FLAG_SUPPORTS_RENAME),
            canMove = io.supportsFlag(probe.uri, DocumentsContract.Document.FLAG_SUPPORTS_MOVE),
        )
    }

    private class Aborted(val reason: Msg) : Exception(reason.en)

    companion object {
        /** Zwischenordner für Dateien, die gerade geschrieben und geprüft werden. */
        const val STAGING_DIR = "_incoming"

        /** Abbruchgrund, wenn das Medium während des Laufs verschwindet. */
        val MEDIUM_DISCONNECTED: Msg get() = msg(R.string.abort_disconnected)
        private const val MAX_FAILURES_IN_ROW = 3
        private const val STAGING_PATH = "${DeviceRegistry.METADATA_DIR}/$STAGING_DIR"
    }

    private suspend fun backupOne(
        item: MediaItem,
        dirs: DirCache,
        index: BackupIndex,
        subPath: String,
        caps: ProviderCaps,
        report: (Long) -> Unit,
    ): Outcome {
        val dir = dirs.dir(subPath)
        val files = dirs.files(subPath)

        // Liegt die Datei schon vollständig dort (Abbruch nach dem Verschieben, vor dem Indexeintrag)?
        files[item.displayName]?.let { existing ->
            val backupPath = joinPath(subPath, item.displayName)
            if (!index.state.containsBackupPath(backupPath) && existing.length() == item.sizeBytes) {
                val src = hashSource(item) { report(it) }
                val dst = hashDocument(existing) { report(item.sizeBytes + it) }
                if (src == dst) {
                    index.record(entryFor(item, src, backupPath))
                    return Outcome.ADOPTED
                }
            }
        }

        val finalName = uniqueName(item.displayName) { it in files }

        // Lokale Medien und vollwertige Provider: im Zwischenordner schreiben, prüfen, umbenennen, verschieben.
        // Cloud-Provider ohne moveDocument/renameDocument schreiben als .part bzw. direkt geprüft in den Zielordner.
        val useStaging = caps.canMove && caps.canRename
        val writeDir = if (useStaging) dirs.dir(STAGING_PATH) else dir
        val tempName = if (caps.canRename) "$finalName.part" else finalName
        if (caps.canRename) {
            writeDir.findFile(tempName)?.delete()
            if (useStaging) writeDir.findFile(finalName)?.delete()
        }
        val part = io.createFile(writeDir, tempName)
        var committed = false
        try {
            val source = resolver.openInputStream(item.readUri) ?: throw AppError(R.string.err_source_unreadable)
            val copy = source.use { input ->
                io.writeSynced(part) { out -> copyWithSha256(input, out) { report(it) } }
            }
            val check = hashDocument(part) { report(copy.bytes + it) }
            if (check != copy) {
                throw AppError(R.string.err_copy_checksum)
            }
            val finalDoc = when {
                useStaging -> {
                    if (!part.renameTo(finalName) || part.name != finalName) {
                        throw AppError(R.string.err_rename_failed, finalName)
                    }
                    val target = DocumentsContract.moveDocument(resolver, part.uri, writeDir.uri, dir.uri)
                        ?: throw AppError(R.string.err_move_failed, subPath)
                    DocumentFile.fromSingleUri(context, target)!!
                }
                caps.canRename -> {
                    if (!part.renameTo(finalName) || part.name != finalName) {
                        throw AppError(R.string.err_rename_failed, finalName)
                    }
                    part
                }
                else -> part
            }
            committed = true
            files[finalName] = finalDoc
            index.record(entryFor(item, copy, joinPath(subPath, finalName)))
            return Outcome.COPIED
        } catch (e: Throwable) {
            // Unvollständige oder fehlerhafte Kopie nie liegen lassen. Eine bereits fertige Datei
            // bleibt stehen – sie ist geprüft und wird beim nächsten Lauf übernommen.
            if (!committed) runCatching { part.delete() }
            throw e
        }
    }

    private suspend fun hashSource(item: MediaItem, onBytes: (Long) -> Unit): StreamResult =
        (resolver.openInputStream(item.readUri) ?: throw AppError(R.string.err_source_unreadable)).use { sha256(it, onBytes) }

    private suspend fun hashDocument(file: DocumentFile, onBytes: (Long) -> Unit): StreamResult =
        (resolver.openInputStream(file.uri) ?: throw AppError(R.string.err_copy_unreadable)).use { sha256(it, onBytes) }

    private fun entryFor(item: MediaItem, hash: StreamResult, backupPath: String) = IndexEntry(
        phonePath = item.phonePath,
        mimeType = item.mimeType,
        dateTakenMillis = item.dateTakenMillis,
        originalSize = hash.bytes,
        originalSha256 = hash.sha256,
        backupPath = backupPath,
        backedUpAt = Instant.now().toString(),
    )
}
