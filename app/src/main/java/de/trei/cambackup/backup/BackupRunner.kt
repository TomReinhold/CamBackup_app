package de.trei.cambackup.backup

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import de.trei.cambackup.cloud.CloudUri
import de.trei.cambackup.storage.StorageDirCache
import de.trei.cambackup.storage.StorageIo
import de.trei.cambackup.storage.StorageNode
import de.trei.cambackup.index.BackupIndex
import de.trei.cambackup.index.IndexCache
import de.trei.cambackup.media.MediaScanner
import de.trei.cambackup.settings.SettingsRepository
import de.trei.cambackup.storage.DeviceRegistry
import de.trei.cambackup.storage.DriveRepository
import de.trei.cambackup.util.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Instant
import de.trei.cambackup.R
import de.trei.cambackup.util.AppError
import de.trei.cambackup.util.Msg
import de.trei.cambackup.util.formatBytesEn
import de.trei.cambackup.util.msg
import de.trei.cambackup.util.toMsg

/** Planen und Ausführen eines Backups – gemeinsam genutzt von Oberfläche und Hintergrund-Job. */
class BackupRunner(private val context: Context) {

    private val drives = DriveRepository(context)
    private val scanner = MediaScanner(context.contentResolver)
    private val engine = BackupEngine(context)
    private val settings = SettingsRepository(context)
    private val registry = DeviceRegistry(context, DeviceRegistry.appVersion(context))

    class Prepared internal constructor(
        internal val deviceDir: StorageNode,
        internal val index: BackupIndex,
        val plan: BackupPlan,
        val space: SpaceCheck,
        val indexedCount: Int,
        /** Gesichert, aber auf dem Smartphone gelöscht – der Nutzer entscheidet, was damit geschieht. */
        val missing: List<MissingItem>,
        /** Adresse der jeweils neuesten Sicherung auf dem Medium (für Vorschaubilder), je Pfad. */
        val missingUris: Map<String, Uri>,
    )

    /** Lädt Index und Mediendateien und berechnet, was zu sichern ist. */
    suspend fun prepare(folderUri: String): Prepared {
        val deviceDir = withContext(Dispatchers.IO) { drives.requireFolder(folderUri) }
        val metadata = withContext(Dispatchers.IO) { deviceDir.findChild(DeviceRegistry.METADATA_DIR) }
            ?: throw AppError(R.string.err_no_metadata)
        val index = BackupIndex.open(metadata)
        withContext(Dispatchers.IO) { flushPendingLog(deviceDir, metadata) }
        IndexCache.get(context).update(index.state)
        // Reste abgebrochener Läufe vor der Platzprüfung entfernen
        engine.cleanupStaging(deviceDir)
        withContext(Dispatchers.IO) { registry.ensureNoMedia(deviceDir) }
        val info = withContext(Dispatchers.IO) { drives.info(deviceDir.uri) }
        val folders = settings.current().mediaFolders
        val items = scanner.scan(folders)
        val s = settings.current()
        // Wurde die Ablage geändert (Einstellung oder weiterer Medienordner), werden bereits gesicherte
        // Dateien beim Backup in die neue Struktur verschoben – wo sie liegen, steht im Index
        val plan = planBackup(items, index.state, info.fsType).copy(
            toMove = planRelocation(index.state, s.folderLayout, s.separateFolders),
            currentLayout = detectLayout(index.state),
        )
        val missing = findMissing(items, index.state, folders)
        val uris = if (CloudUri.isCloudUri(deviceDir.uri)) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                val dirs = StorageDirCache(deviceDir)
                missing.mapNotNull { m -> MissingRunner.backupFile(dirs, m.latest)?.let { m.phonePath to it.uri } }.toMap()
            }
        }
        return Prepared(
            deviceDir, index, plan, checkSpace(plan.bytesToCopy, info.space?.freeBytes), index.state.size,
            missing = missing,
            missingUris = uris,
        )
    }

    /**
     * Führt das Backup aus. Ein Abbruch (über [abortReason] oder durch Abbrechen der Coroutine)
     * beendet nur die laufende Datei; Index, Protokoll und Zusammenfassung werden trotzdem geschrieben.
     */
    suspend fun execute(
        prepared: Prepared,
        /** Grund für einen vorzeitigen Abbruch (Nutzer, Medium wird ausgeworfen) oder null. */
        abortReason: () -> Msg?,
        onProgress: (BackupProgress) -> Unit,
    ): RunSummary {
        if (prepared.space is SpaceCheck.NotEnough) {
            return summaryOf(null, msg(R.string.abort_drive_full))
        }
        val caller = currentCoroutineContext()
        // NonCancellable: das Ende des Laufs wird immer sauber abgeschlossen; der Abbruch wird
        // stattdessen zwischen den Datenblöcken über abortReason abgefragt.
        val s = settings.current()
        val cache = IndexCache.get(context)
        var lastShown = 0L
        return withContext(NonCancellable) {
            val stop = { abortReason() ?: if (!caller.isActive) msg(R.string.abort_cancelled) else null }
            // Erst umsortieren (schnell, nur Verschieben auf dem Medium), dann neue Dateien kopieren
            val relocation = if (prepared.plan.toMove.isEmpty()) null else {
                Relocator(context).run(prepared.deviceDir, prepared.index, prepared.plan.toMove, stop) { done, total ->
                    onProgress(BackupProgress(done, total, 0, 0, moving = true))
                }
            }
            val plan = if (relocation?.abortReason != null) prepared.plan.copy(toCopy = emptyList()) else prepared.plan
            val result = engine.run(
                prepared.deviceDir, plan, prepared.index,
                targetDir = { backupDirFor(it.relativePath, it.dateTakenMillis, s.folderLayout, s.separateFolders) },
                abortReason = stop,
                onProgress = { p ->
                    // Übersicht und Galerie zeigen den Fortschritt live (etwa alle 2 Sekunden)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastShown >= LIVE_INTERVAL_MS) {
                        lastShown = now
                        cache.show(prepared.index.state)
                    }
                    onProgress(p)
                },
            )
            val merged = relocation?.let { r ->
                result.copy(abortReason = r.abortReason ?: result.abortReason)
            } ?: result
            val finishError = runCatching { finish(prepared, merged, relocation) }.exceptionOrNull()
            summaryOf(merged, finishError?.let { msg(R.string.abort_finish_failed, it.toMsg()) }, relocation)
        }
    }

    private suspend fun finish(p: Prepared, result: BackupResult, relocation: RelocationResult?) = withContext(Dispatchers.IO) {
        val now = Instant.now()
        val line = logLine(now, result, relocation)
        if (!p.deviceDir.exists()) {
            // Medium schon getrennt: Protokollzeile merken und beim nächsten Lauf nachtragen
            pendingLog(p.deviceDir).appendText(line)
            return@withContext
        }
        p.index.compact()
        IndexCache.get(context).update(p.index.state)
        engine.cleanupStaging(p.deviceDir)
        if (result.copied + result.adopted + (relocation?.moved ?: 0) > 0) registry.markBackup(p.deviceDir, now)
        val written = runCatching {
            StorageIo.appendText(p.deviceDir.findChild(DeviceRegistry.METADATA_DIR) ?: throw AppError(R.string.err_no_metadata), LOG_FILE, line)
        }
        if (written.isFailure) pendingLog(p.deviceDir).appendText(line)
    }

    /** Protokollzeilen von Läufen, die nach dem Trennen des Mediums nicht mehr geschrieben werden konnten. */
    private fun pendingLog(deviceDir: StorageNode) = File(context.filesDir, "pending_log_${deviceDir.uri.toString().hashCode()}.txt")

    private fun flushPendingLog(deviceDir: StorageNode, metadata: StorageNode) {
        val pending = pendingLog(deviceDir).takeIf { it.exists() } ?: return
        runCatching { StorageIo.appendText(metadata, LOG_FILE, pending.readText()) }.onSuccess { pending.delete() }
    }

    private fun logLine(now: Instant, result: BackupResult, relocation: RelocationResult?) = buildString {
        append("$now  Backup: ${result.copied} copied (${formatBytesEn(result.bytesCopied)})")
        if (result.adopted > 0) append(", ${result.adopted} taken over")
        relocation?.let { append(", ${it.moved} moved to the new folder structure") }
        append(", ${result.failures.size + (relocation?.failures?.size ?: 0)} errors")
        result.abortReason?.let { append(" – aborted: ${it.en}") }
        append("\n")
        relocation?.failures?.forEach { (name, reason) -> append("    Error while moving: $name: ${reason.en}\n") }
        result.failures.forEach { append("    Error: ${it.item.phonePath}: ${it.reason.en}\n") }
    }

    private fun summaryOf(result: BackupResult?, extraAbort: Msg?, relocation: RelocationResult? = null) = RunSummary(
        finishedAt = Instant.now().toString(),
        copied = result?.copied ?: 0,
        adopted = result?.adopted ?: 0,
        bytesCopied = result?.bytesCopied ?: 0,
        failures = relocation?.failures.orEmpty().map { (name, reason) -> RunSummary.Failure(name, reason.ui) } +
            result?.failures.orEmpty().map { RunSummary.Failure(it.item.displayName, it.reason.ui) },
        abortReason = (result?.abortReason ?: extraAbort)?.ui,
        moved = relocation?.moved ?: 0,
    )

    companion object {
        private const val LOG_FILE = "backup_log.txt"
        private const val LIVE_INTERVAL_MS = 2_000L

        /**
         * Nur ein Lauf gleichzeitig: Nach einem Abbruch schließt der alte Job seine aktuelle Datei
         * noch ab – ein sofort neu gestarteter Job wartet so lange, statt parallel in den Index zu schreiben.
         */
        val lock = Mutex()
    }
}
