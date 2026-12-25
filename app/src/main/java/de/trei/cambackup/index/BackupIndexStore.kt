package de.trei.cambackup.index

import de.trei.cambackup.storage.StorageIo
import de.trei.cambackup.storage.StorageNode
import de.trei.cambackup.storage.metadataJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Index der gesicherten Dateien im Ordner `Metadata` des Geräteordners:
 * - `backup_index.json`: vollständiger Stand (wird am Ende eines Laufs neu geschrieben)
 * - `backup_journal.jsonl`: jede verifizierte Datei wird sofort als Zeile angehängt
 */
class BackupIndex private constructor(
    private val metadataDir: StorageNode,
    val state: IndexState,
) {
    /** Speichert einen neuen bzw. geänderten Eintrag dauerhaft im Journal. */
    suspend fun record(entry: IndexEntry) = withContext(Dispatchers.IO) {
        StorageIo.appendText(metadataDir, JOURNAL_FILE, encodeJournalLine(entry))
        state.put(entry)
    }

    /** Entfernt einen Eintrag dauerhaft (Vermerk im Journal). */
    suspend fun remove(entry: IndexEntry) = record(entry.copy(deleted = true))

    /** Schreibt den vollständigen Index und leert das Journal. */
    suspend fun compact() = withContext(Dispatchers.IO) {
        val file = BackupIndexFile(updatedAt = Instant.now().toString(), entries = state.entries.toList())
        StorageIo.replaceAtomically(metadataDir, INDEX_FILE, metadataJson.encodeToString(BackupIndexFile.serializer(), file))
        metadataDir.findChild(JOURNAL_FILE)?.delete()
        runCatching {
            StorageIo.replaceAtomically(metadataDir, FILE_LIST, fileListCsv(state.entries))
            metadataDir.findChild(LEGACY_FILE_LIST)?.delete()
        }
    }

    companion object {
        const val INDEX_FILE = "backup_index.json"
        const val JOURNAL_FILE = "backup_journal.jsonl"

        suspend fun open(metadataDir: StorageNode): BackupIndex = withContext(Dispatchers.IO) {
            val snapshot = StorageIo.readWithTmpFallback(metadataDir, INDEX_FILE)
                ?.let { metadataJson.decodeFromString(BackupIndexFile.serializer(), it).entries }
                .orEmpty()
            val journal = metadataDir.findChild(JOURNAL_FILE)?.let { decodeJournal(StorageIo.readText(it)) }.orEmpty()
            BackupIndex(metadataDir, IndexState(snapshot + journal))
        }
    }
}
