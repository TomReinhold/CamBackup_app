package de.trei.cambackup.backup

import android.content.Context
import de.trei.cambackup.R
import de.trei.cambackup.index.BackupIndex
import de.trei.cambackup.index.IndexEntry
import de.trei.cambackup.index.IndexState
import de.trei.cambackup.settings.FolderLayout
import de.trei.cambackup.storage.StorageDirCache
import de.trei.cambackup.storage.StorageNode
import de.trei.cambackup.util.AppError
import de.trei.cambackup.util.Msg
import de.trei.cambackup.util.msg
import de.trei.cambackup.util.toMsg
import de.trei.cambackup.work.JobControl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.ZoneId

/** Eine gesicherte Datei, die in einen anderen Ordner auf dem Medium gehört. */
data class Relocation(val entry: IndexEntry, val targetDir: String) {
    val currentDir: String get() = entry.backupPath.substringBeforeLast('/', "")
    val name: String get() = entry.backupPath.substringAfterLast('/')
}

/** Ordner, in dem eine Sicherung bei dieser Ablage liegen soll. */
fun targetDirOf(entry: IndexEntry, layout: FolderLayout, separateFolders: Boolean, zone: ZoneId = ZoneId.systemDefault()): String =
    backupDirFor(folderOf(entry.phonePath), entry.dateTakenMillis, layout, separateFolders, zone)

/**
 * Liegt [entry] schon passend zu dieser Ablage? Jahr und Monat werden mit ±14 Stunden Spielraum
 * verglichen.
 */
fun placedFor(entry: IndexEntry, layout: FolderLayout, separateFolders: Boolean, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    val current = entry.backupPath.substringBeforeLast('/', "")
    return ZONE_SLACK_MS.any { d ->
        current == backupDirFor(folderOf(entry.phonePath), entry.dateTakenMillis + d, layout, separateFolders, zone)
    }
}

private val ZONE_SLACK_MS = listOf(0L, -14 * 3_600_000L, 14 * 3_600_000L)

/** Alle Sicherungen, die für die eingestellte Ablage verschoben werden müssen. */
fun planRelocation(index: IndexState, layout: FolderLayout, separateFolders: Boolean, zone: ZoneId = ZoneId.systemDefault()): List<Relocation> =
    index.entries
        .filter { !placedFor(it, layout, separateFolders, zone) }
        .map { Relocation(it, targetDirOf(it, layout, separateFolders, zone)) }
        .sortedBy { it.entry.backupPath }

/** Ablage, die auf dem Medium tatsächlich vorliegt – erkannt aus den Pfaden im Index. */
data class DetectedLayout(val layout: FolderLayout, val separateFolders: Boolean)

/** Welche Ablage passt zu den meisten Sicherungen? null, wenn der Index leer ist. */
fun detectLayout(index: IndexState, zone: ZoneId = ZoneId.systemDefault()): DetectedLayout? {
    if (index.size == 0) return null
    val options = FolderLayout.entries.flatMap { l -> listOf(DetectedLayout(l, false), DetectedLayout(l, true)) }
    return options.maxBy { o -> index.entries.count { placedFor(it, o.layout, o.separateFolders, zone) } }
}

data class RelocationResult(val moved: Int, val failures: List<Pair<String, Msg>>, val abortReason: Msg?)

/**
 * Verschiebt Sicherungen innerhalb des Mediums oder Cloud-Speichers in die eingestellte Ordnerstruktur.
 */
class Relocator(@Suppress("UNUSED_PARAMETER") private val context: Context) {

    suspend fun run(
        deviceDir: StorageNode,
        index: BackupIndex,
        moves: List<Relocation>,
        abortReason: () -> Msg?,
        onProgress: (done: Int, total: Int) -> Unit,
    ): RelocationResult = withContext(Dispatchers.IO) {
        val dirs = StorageDirCache(deviceDir)
        val touched = linkedSetOf<String>()
        val failures = mutableListOf<Pair<String, Msg>>()
        var moved = 0
        var abort: Msg? = null
        var failedInRow = 0
        for ((i, m) in moves.withIndex()) {
            JobControl.waitWhilePaused(JobControl.BACKUP) { abortReason() != null }
            val stopReason = abortReason()
            if (stopReason != null) {
                abort = stopReason
                break
            }
            onProgress(i, moves.size)
            try {
                if (!index.state.containsBackupPath(m.entry.backupPath)) continue
                if (moveOne(m, dirs, index)) moved++
                touched += m.currentDir
                failedInRow = 0
            } catch (e: Exception) {
                if (!deviceDir.exists()) {
                    abort = BackupEngine.MEDIUM_DISCONNECTED
                    break
                }
                failures += m.name to e.toMsg()
                if (++failedInRow >= 3) {
                    abort = msg(R.string.abort_not_responding)
                    break
                }
            }
        }
        onProgress(moves.size, moves.size)
        if (deviceDir.exists()) removeEmptyDirs(deviceDir, touched)
        RelocationResult(moved, failures, abort)
    }

    private suspend fun moveOne(m: Relocation, dirs: StorageDirCache, index: BackupIndex): Boolean {
        val entry = m.entry
        val source = dirs.files(m.currentDir)[m.name]
        if (source == null) {
            repair(m, dirs, index)
            return false
        }
        if (source.length != entry.originalSize) throw AppError(R.string.err_size_mismatch)

        val targetFiles = dirs.files(m.targetDir)
        val currentFiles = dirs.files(m.currentDir)
        val finalName = uniqueName(m.name) { it in targetFiles || (it != m.name && it in currentFiles) }

        if (source.supportsMove && (finalName == m.name || source.supportsRename)) {
            val moved = source.moveTo(dirs.dir(m.currentDir), dirs.dir(m.targetDir), finalName)
            if (moved != null) {
                currentFiles.remove(m.name)
                targetFiles[finalName] = moved
                index.record(entry.copy(backupPath = joinPath(m.targetDir, finalName)))
                index.remove(entry)
                return true
            }
            if (source.isLocalBlockStorage) throw AppError(R.string.err_move_failed, m.targetDir.ifEmpty { "/" })
        }

        // Fallback für SAF-Cloud-Provider ohne moveDocument: geprüft kopieren, Index umhängen, erst dann Quelle löschen
        val destDir = dirs.dir(m.targetDir)
        var copiedNode: StorageNode? = null
        var indexed = false
        try {
            val (node, copy) = (source.openInputStream() ?: throw AppError(R.string.err_backup_unreadable)).use { input ->
                destDir.uploadFile(finalName, entry.originalSize) { out -> copyWithSha256Sync(input, out) }
            }
            copiedNode = node
            val check = (node.openInputStream() ?: throw AppError(R.string.err_copy_unreadable)).use { sha256(it) }
            if (copy.sha256 != entry.originalSha256 || check != copy) {
                throw AppError(R.string.err_copy_checksum)
            }
            targetFiles[finalName] = node
            index.record(entry.copy(backupPath = joinPath(m.targetDir, finalName)))
            index.remove(entry)
            indexed = true
            runCatching { source.delete() }
            currentFiles.remove(m.name)
            return true
        } catch (e: Throwable) {
            if (!indexed) runCatching { copiedNode?.delete() }
            throw e
        }
    }

    private suspend fun repair(m: Relocation, dirs: StorageDirCache, index: BackupIndex) {
        val entry = m.entry
        if (index.state.forPhonePath(entry.phonePath).any { it.backupPath != entry.backupPath && it.originalSha256 == entry.originalSha256 }) {
            index.remove(entry)
            return
        }
        val files = dirs.files(m.targetDir)
        val dot = m.name.lastIndexOf('.').takeIf { it > 0 }
        val base = dot?.let { m.name.substring(0, it) } ?: m.name
        val ext = dot?.let { m.name.substring(it) } ?: ""
        val names = listOf(m.name) + (1..50).map { "$base ($it)$ext" }
        for (name in names) {
            val candidate = files[name] ?: continue
            val path = joinPath(m.targetDir, name)
            if (index.state.containsBackupPath(path) || candidate.length != entry.originalSize) continue
            val hash = (candidate.openInputStream() ?: continue).use { sha256(it) }
            if (hash.sha256 == entry.originalSha256) {
                index.record(entry.copy(backupPath = path))
                index.remove(entry)
                return
            }
        }
        throw AppError(R.string.err_backup_missing_path, entry.backupPath)
    }

    private fun removeEmptyDirs(deviceDir: StorageNode, dirs: Set<String>) {
        val candidates = dirs.flatMap { d ->
            val parts = d.split('/').filter { it.isNotEmpty() }
            (parts.size downTo 1).map { parts.take(it).joinToString("/") }
        }.distinct().sortedByDescending { it.count { c -> c == '/' } }
        for (path in candidates) {
            val dir = path.split('/').fold<String, StorageNode?>(deviceDir) { p, seg -> p?.findChild(seg) } ?: continue
            if (dir.isDirectory && dir.listChildren().isEmpty()) runCatching { dir.delete() }
        }
    }
}
