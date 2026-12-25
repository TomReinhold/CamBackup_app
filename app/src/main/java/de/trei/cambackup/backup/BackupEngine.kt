package de.trei.cambackup.backup

import android.content.ContentResolver
import android.content.Context
import de.trei.cambackup.R
import de.trei.cambackup.index.BackupIndex
import de.trei.cambackup.index.IndexEntry
import de.trei.cambackup.media.MediaItem
import de.trei.cambackup.media.readUri
import de.trei.cambackup.storage.DeviceRegistry
import de.trei.cambackup.storage.StorageDirCache
import de.trei.cambackup.storage.StorageNode
import de.trei.cambackup.util.AppError
import de.trei.cambackup.util.Msg
import de.trei.cambackup.util.msg
import de.trei.cambackup.util.toMsg
import de.trei.cambackup.work.JobControl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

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
 * Kopiert Originale bitgenau auf das Speichermedium oder in die Cloud:
 * - Lokale Medien (USB/SD): in `Metadata/_incoming` als "<name>.part" schreiben (SHA-256 + fsync),
 *   zurücklesen & SHA-256 prüfen, umbenennen, in den Zielordner verschieben, in den Index eintragen.
 * - Cloud-Speicher (Google Drive, OneDrive, Dropbox, WebDAV, SAF-Cloud): atomarer/resumable Upload
 *   in den Zielordner, zurücklesen & SHA-256 bitgenau prüfen, erst dann in den Index eintragen.
 */
class BackupEngine(private val context: Context) {

    private val resolver: ContentResolver = context.contentResolver

    /** Entfernt Reste abgebrochener Läufe aus dem Zwischenordner. */
    suspend fun cleanupStaging(deviceDir: StorageNode) = withContext(Dispatchers.IO) {
        deviceDir.findChild(DeviceRegistry.METADATA_DIR)?.findChild(STAGING_DIR)?.delete()
    }

    suspend fun run(
        deviceDir: StorageNode,
        plan: BackupPlan,
        index: BackupIndex,
        targetDir: (MediaItem) -> String,
        abortReason: () -> Msg?,
        onProgress: (BackupProgress) -> Unit,
    ): BackupResult = withContext(Dispatchers.IO) {
        val dirs = StorageDirCache(deviceDir)
        val total = plan.bytesToCopy * 2
        var doneBefore = 0L
        var copied = 0
        var adopted = 0
        var bytesCopied = 0L
        val failures = mutableListOf<BackupFailure>()
        var abort: Msg? = null
        var failedInRow = 0

        for ((i, item) in plan.toCopy.withIndex()) {
            JobControl.waitWhilePaused(JobControl.BACKUP) { abortReason() != null }
            val report = { bytes: Long ->
                abortReason()?.let { throw Aborted(it) }
                onProgress(BackupProgress(i, plan.toCopy.size, doneBefore + bytes, total))
            }
            try {
                report(0)
                when (backupOne(item, dirs, index, targetDir(item), deviceDir.isLocalBlockStorage, report)) {
                    Outcome.COPIED -> { copied++; bytesCopied += item.sizeBytes }
                    Outcome.ADOPTED -> adopted++
                }
                failedInRow = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Aborted) {
                abort = e.reason
                break
            } catch (e: Exception) {
                if (!deviceDir.exists()) {
                    abort = MEDIUM_DISCONNECTED
                    break
                }
                failures += BackupFailure(item, e.toMsg())
                if (++failedInRow >= MAX_FAILURES_IN_ROW) {
                    abort = msg(R.string.abort_not_responding)
                    break
                }
            }
            doneBefore += item.sizeBytes * 2
        }
        onProgress(BackupProgress(plan.toCopy.size, plan.toCopy.size, doneBefore, total))
        BackupResult(copied, adopted, bytesCopied, failures, abort)
    }

    private enum class Outcome { COPIED, ADOPTED }

    private class Aborted(val reason: Msg) : Exception(reason.en)

    companion object {
        const val STAGING_DIR = "_incoming"
        val MEDIUM_DISCONNECTED: Msg get() = msg(R.string.abort_disconnected)
        private const val MAX_FAILURES_IN_ROW = 3
        private const val STAGING_PATH = "${DeviceRegistry.METADATA_DIR}/$STAGING_DIR"
    }

    private suspend fun backupOne(
        item: MediaItem,
        dirs: StorageDirCache,
        index: BackupIndex,
        subPath: String,
        useLocalStaging: Boolean,
        report: (Long) -> Unit,
    ): Outcome {
        val dir = dirs.dir(subPath)
        val files = dirs.files(subPath)

        // Liegt die Datei schon vollständig dort (Abbruch nach dem Schreiben, vor dem Indexeintrag)?
        files[item.displayName]?.let { existing ->
            val backupPath = joinPath(subPath, item.displayName)
            if (!index.state.containsBackupPath(backupPath) && existing.length == item.sizeBytes) {
                val src = hashSource(item) { report(it) }
                val dst = hashNode(existing) { report(item.sizeBytes + it) }
                if (src == dst) {
                    index.record(entryFor(item, src, backupPath))
                    return Outcome.ADOPTED
                }
            }
        }

        val finalName = uniqueName(item.displayName) { it in files }

        if (useLocalStaging) {
            val stagingDir = dirs.dir(STAGING_PATH)
            val tempName = "$finalName.part"
            stagingDir.findChild(tempName)?.delete()
            stagingDir.findChild(finalName)?.delete()
            val part = stagingDir.createFile(tempName) ?: throw AppError(R.string.err_create_file, tempName)
            var committed = false
            try {
                val source = resolver.openInputStream(item.readUri) ?: throw AppError(R.string.err_source_unreadable)
                val copy = source.use { input ->
                    part.writeContent(item.sizeBytes) { out -> copyWithSha256Sync(input, out) { report(it) } }
                }
                val check = hashNode(part) { report(copy.bytes + it) }
                if (check != copy) throw AppError(R.string.err_copy_checksum)
                val moved = part.moveTo(stagingDir, dir, finalName)
                    ?: throw AppError(R.string.err_move_failed, subPath)
                committed = true
                files[finalName] = moved
                index.record(entryFor(item, copy, joinPath(subPath, finalName)))
                return Outcome.COPIED
            } catch (e: Throwable) {
                if (!committed) runCatching { part.delete() }
                throw e
            }
        } else {
            // Cloud-/Netzwerk-Speicher: direkt per Resumable/Streaming-Upload schreiben, dann SHA-256 rückprüfen
            var uploadedNode: StorageNode? = null
            var committed = false
            try {
                val source = resolver.openInputStream(item.readUri) ?: throw AppError(R.string.err_source_unreadable)
                val (node, copy) = source.use { input ->
                    dir.uploadFile(finalName, item.sizeBytes) { out -> copyWithSha256Sync(input, out) { report(it) } }
                }
                uploadedNode = node
                val check = hashNode(node) { report(copy.bytes + it) }
                if (check != copy) throw AppError(R.string.err_copy_checksum)
                committed = true
                files[finalName] = node
                index.record(entryFor(item, copy, joinPath(subPath, finalName)))
                return Outcome.COPIED
            } catch (e: Throwable) {
                if (!committed) runCatching { uploadedNode?.delete() }
                throw e
            }
        }
    }

    private suspend fun hashSource(item: MediaItem, onBytes: (Long) -> Unit): StreamResult =
        (resolver.openInputStream(item.readUri) ?: throw AppError(R.string.err_source_unreadable)).use { sha256(it, onBytes) }

    private suspend fun hashNode(file: StorageNode, onBytes: (Long) -> Unit): StreamResult =
        (file.openInputStream() ?: throw AppError(R.string.err_copy_unreadable)).use { sha256(it, onBytes) }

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
