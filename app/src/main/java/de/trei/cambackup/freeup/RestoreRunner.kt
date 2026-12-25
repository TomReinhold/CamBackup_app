package de.trei.cambackup.freeup

import de.trei.cambackup.work.JobControl
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import de.trei.cambackup.backup.RunSummary
import de.trei.cambackup.backup.copyWithSha256
import de.trei.cambackup.backup.sha256
import de.trei.cambackup.index.BackupIndex
import de.trei.cambackup.index.IndexCache
import de.trei.cambackup.media.MediaScanner
import de.trei.cambackup.media.originalUri
import de.trei.cambackup.settings.SettingsRepository
import de.trei.cambackup.storage.DeviceRegistry
import de.trei.cambackup.storage.DriveRepository
import de.trei.cambackup.storage.SafIo
import de.trei.cambackup.storage.StorageDirCache
import de.trei.cambackup.storage.StorageIo
import de.trei.cambackup.storage.StorageNode
import de.trei.cambackup.R
import de.trei.cambackup.util.AppError
import de.trei.cambackup.util.L10n
import de.trei.cambackup.util.Msg
import de.trei.cambackup.util.formatBytesEn
import de.trei.cambackup.util.msg
import de.trei.cambackup.util.toMsg

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.time.Instant

data class RestoreOverview(
    val candidates: List<RestoreCandidate>,
    /** Benötigter Platz auf dem Smartphone inkl. Reserve. */
    val spaceNeeded: Long,
    val phoneFree: Long,
) {
    val enoughSpace: Boolean get() = phoneFree >= spaceNeeded
}

@Serializable
data class RestoreSummary(
    val finishedAt: String,
    val restored: Int,
    /** Wieder belegter Platz auf dem Smartphone. */
    val bytesAdded: Long,
    val failures: List<RunSummary.Failure>,
    val abortReason: String?,
)

/** Letztes Ergebnis des Zurückholens (beobachtbar für die Oberfläche). */
class RestoreStore private constructor(context: Context) {
    private val file = File(context.filesDir, "restore_summary.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val _summary = MutableStateFlow(runCatching { json.decodeFromString(RestoreSummary.serializer(), file.readText()) }.getOrNull())
    val summary: StateFlow<RestoreSummary?> = _summary.asStateFlow()

    fun save(s: RestoreSummary?) {
        if (s == null) file.delete() else file.writeText(json.encodeToString(RestoreSummary.serializer(), s))
        _summary.value = s
    }

    companion object {
        @Volatile private var instance: RestoreStore? = null
        fun get(context: Context): RestoreStore =
            instance ?: synchronized(this) { instance ?: RestoreStore(context.applicationContext).also { instance = it } }
    }
}

/**
 * Holt die Originale verkleinerter Dateien vom Speichermedium zurück aufs Smartphone. Ersetzt wird
 * nur, was auf dem Smartphone bitgenau noch die verkleinerte Version ist (SHA-256), und erst nach
 * Zustimmung des Nutzers (MediaStore.createWriteRequest).
 */
class RestoreRunner(private val context: Context) {

    private val resolver = context.contentResolver
    private val drives = DriveRepository(context)
    private val io = SafIo(resolver)
    private val scanner = MediaScanner(resolver)
    private val settings = SettingsRepository(context)

    private suspend fun openIndex(folderUri: String): Pair<StorageNode, BackupIndex> =
        withContext(Dispatchers.IO) {
            val dir = drives.requireFolder(folderUri)
            dir to BackupIndex.open(dir.findChild(DeviceRegistry.METADATA_DIR)!!)
        }

    suspend fun overview(folderUri: String): RestoreOverview {
        val (_, index) = openIndex(folderUri)
        val candidates = restoreCandidates(scanner.scan(settings.current().mediaFolders), index.state)
        return RestoreOverview(candidates, restoreSpaceNeeded(candidates), phoneFreeBytes())
    }

    /** Freier Platz im internen Speicher des Smartphones. */
    fun phoneFreeBytes(): Long = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    /** Holt alle verkleinerten Dateien zurück – oder nur die mit den MediaStore-IDs in [only]. */
    suspend fun restoreAll(
        folderUri: String,
        keepOriginal: Boolean,
        only: Set<Long>? = null,
        abortReason: () -> Msg? = { null },
        onProgress: (done: Int, total: Int, name: String) -> Unit,
    ): RestoreSummary {
        val (dir, index) = openIndex(folderUri)
        val candidates = restoreCandidates(scanner.scan(settings.current().mediaFolders), index.state)
            .filter { only == null || it.item.id in only }
        if (phoneFreeBytes() < restoreSpaceNeeded(candidates)) {
            return RestoreSummary(Instant.now().toString(), 0, 0, emptyList(), L10n.str(R.string.restore_phone_full))
        }
        val dirs = StorageDirCache(dir)
        val caller = currentCoroutineContext()
        val stop = { abortReason() ?: if (!caller.isActive) msg(R.string.abort_cancelled) else null }

        return withContext(NonCancellable + Dispatchers.IO) {
            var restored = 0
            var added = 0L
            val failures = mutableListOf<Pair<String, Msg>>()
            var abort: Msg? = null
            for ((i, c) in candidates.withIndex()) {
                JobControl.waitWhilePaused(JobControl.RESTORE) { stop() != null }
                val stopReason = stop()
                if (stopReason != null) {
                    abort = stopReason
                    break
                }
                onProgress(i, candidates.size, c.item.displayName)
                try {
                    restoreOne(c, dirs, index, keepOriginal, stop)
                    restored++
                    added += c.extraBytes
                } catch (e: Aborted) {
                    abort = e.reason
                    break
                } catch (e: Exception) {
                    if (!dir.exists()) {
                        abort = msg(R.string.abort_disconnected)
                        break
                    }
                    failures += c.item.displayName to e.toMsg()
                }
            }
            if (dir.exists()) {
                index.compact()
                // Protokoll auf dem Medium: immer englisch
                val line = "${Instant.now()}  Originals restored: $restored (${formatBytesEn(added)} used again), ${failures.size} errors" +
                    (abort?.let { " – aborted: ${it.en}" } ?: "") + "\n" +
                    failures.joinToString("") { (name, reason) -> "    Error: $name: ${reason.en}\n" }
                runCatching { StorageIo.appendText(dir.findChild(DeviceRegistry.METADATA_DIR)!!, "backup_log.txt", line) }
            }
            IndexCache.get(context).update(index.state)
            RestoreSummary(Instant.now().toString(), restored, added, failures.map { RunSummary.Failure(it.first, it.second.ui) }, abort?.ui)
        }
    }

    private suspend fun restoreOne(
        c: RestoreCandidate,
        dirs: StorageDirCache,
        index: BackupIndex,
        keepOriginal: Boolean,
        stop: () -> Msg?,
    ) {
        val entry = c.entry
        val backup = dirs.files(entry.backupPath.substringBeforeLast('/', ""))[entry.backupPath.substringAfterLast('/')]
            ?: throw AppError(R.string.err_original_missing)
        if (backup.length != entry.originalSize) throw AppError(R.string.err_original_incomplete)
        val uri = c.item.uri
        // Sicherheitsregel: nur die unveränderte verkleinerte Version wird überschrieben
        if (entry.compressedSha256 != null && hashOf(uri) != entry.compressedSha256) {
            throw AppError(R.string.err_changed_after_compress)
        }
        // Erst vollständig vom Medium in den App-Speicher holen und prüfen: wird das Medium dabei
        // abgezogen, bleibt die Datei auf dem Smartphone unberührt (keine halb überschriebene Datei)
        if (phoneFreeBytes() < entry.originalSize + entry.originalSize - (entry.compressedSize ?: 0) + RESTORE_RESERVE) {
            throw AppError(R.string.err_phone_full_file)
        }
        val staged = File(context.cacheDir, "restore.tmp")
        try {
            val copy = (backup.openInputStream() ?: throw AppError(R.string.err_original_unreadable)).use { input ->
                staged.outputStream().use { out ->
                    copyWithSha256(input, out) { stop()?.let { reason -> throw Aborted(reason) } }
                }
            }
            if (copy.sha256 != entry.originalSha256) throw AppError(R.string.err_original_damaged)
            stop()?.let { throw Aborted(it) }

            // Bis zu zwei Versuche: ein abgebrochener Schreibvorgang wird sofort wiederholt
            var lastError: Exception? = null
            repeat(2) {
                try {
                    io.writeSynced(uri, c.item.displayName) { out -> staged.inputStream().use { it.copyTo(out, 1 shl 20) } }
                    if (hashOf(uri) == entry.originalSha256) {
                        index.record(entry.asVerifiedOnly().copy(keepOriginal = keepOriginal))
                        return
                    }
                    lastError = AppError(R.string.err_checksum_after_restore)
                } catch (e: Exception) {
                    lastError = e
                }
            }
            throw AppError(msg(R.string.err_restore_failed_retry, lastError?.toMsg() ?: Msg.Raw("?")))
        } finally {
            staged.delete()
        }
    }

    private suspend fun hashOf(uri: Uri): String =
        withContext(Dispatchers.IO) { (resolver.openInputStream(originalUri(uri)) ?: throw AppError(R.string.err_unreadable)).use { sha256(it).sha256 } }

    private class Aborted(val reason: Msg) : Exception(reason.en)
}
