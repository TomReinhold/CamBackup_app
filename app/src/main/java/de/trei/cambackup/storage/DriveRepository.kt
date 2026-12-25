package de.trei.cambackup.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import de.trei.cambackup.R
import de.trei.cambackup.cloud.CloudAccountStore
import de.trei.cambackup.cloud.CloudProviderType
import de.trei.cambackup.cloud.CloudQuota
import de.trei.cambackup.cloud.CloudStorageFactory
import de.trei.cambackup.cloud.CloudUri
import de.trei.cambackup.util.AppError
import de.trei.cambackup.util.L10n
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class DriveSpace(val freeBytes: Long, val totalBytes: Long)

data class DriveInfo(
    val folderUri: Uri,
    /** Name des Datenträgers bzw. Cloud-Anbieters, z. B. "SanDisk USB-Laufwerk" oder "OneDrive". */
    val volumeLabel: String,
    /** Pfad des Backup-Ordners auf dem Datenträger bzw. Ordnerpfad in der Cloud. */
    val path: String,
    /** true, wenn der Ordner im internen Speicher des Smartphones liegt. */
    val isInternal: Boolean,
    val space: DriveSpace?,
    /** Dateisystem (z. B. "vfat", "exfat"), falls ermittelbar. */
    val fsType: String?,
    /** true, wenn der Ordner in einer Cloud (nativ oder per SAF-Provider) liegt. */
    val isCloud: Boolean = false,
    /** Gesetzter nativer Cloud-Anbieter, wenn direkt integriert (null bei USB/SD/SAF). */
    val cloudProvider: CloudProviderType? = null,
)

/** Ein eingehängter Wechseldatenträger (USB-Stick, SD-Karte). */
data class RemovableVolume(val id: String, val label: String) {
    /** Startpunkt der Ordnerauswahl direkt auf diesem Datenträger. */
    val pickerStart: Uri get() = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "$id:")
}

internal const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

/**
 * Verwaltet den Backup-Ordner dieses Smartphones – sowohl auf lokalen SAF-Medien (USB/SD/SAF-Cloud)
 * als auch auf direkt integrierten Cloud-Konten (Google Drive, OneDrive, Dropbox, WebDAV).
 */
class DriveRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences("drive", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver

    /** Aktiver Backup-Ordner (SAF-URI oder `cloud://`-URI). */
    val activeFolder: Uri?
        get() = prefs.getString(KEY_FOLDER, null)?.let(Uri::parse)

    /** Dauerhaftes Zugriffsrecht auf einen vom Nutzer gewählten SAF-Ordner (übersteht Neustarts). */
    fun takePermission(treeUri: Uri) {
        if (CloudUri.isCloudUri(treeUri)) return
        resolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    /** Gibt das SAF-Zugriffsrecht wieder ab, sofern nicht der aktive Ordner darin liegt. */
    fun releaseIfUnused(treeUri: Uri) {
        if (CloudUri.isCloudUri(treeUri)) return
        if (activeFolder?.let { if (CloudUri.isCloudUri(it)) null else treeOf(it) } == treeUri) return
        runCatching {
            resolver.releasePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    fun activate(folderUri: Uri) {
        prefs.edit().putString(KEY_FOLDER, folderUri.toString()).apply()
    }

    /** Löscht den aktiven Backup-Ordner (z. B. wenn das zugehörige Cloud-Konto entfernt wurde). */
    fun clearActiveIfAccount(accountId: String) {
        val active = activeFolder ?: return
        if (CloudUri.accountIdOf(active) == accountId) {
            prefs.edit().remove(KEY_FOLDER).apply()
        }
    }

    /** Alle freigegebenen SAF-Ordner (für die automatische Suche nach dem Backup-Ordner). */
    fun grantedTrees(): List<Uri> = resolver.persistedUriPermissions
        .filter { it.isReadPermission && it.isWritePermission }
        .map { it.uri }

    /** Öffnet einen Backup-Ordner (SAF oder native Cloud), wenn er erreichbar ist. */
    fun open(folderUri: Uri): StorageNode? {
        if (CloudUri.isCloudUri(folderUri)) {
            val node = runCatching { CloudStorageFactory.openNode(context, folderUri) }
                .onFailure { Log.w(TAG, "Cloud-Ordner nicht erreichbar: $folderUri", it) }
                .getOrNull()
            return node?.takeIf { it.isDirectory }
        }
        if (treeOf(folderUri) !in grantedTrees()) {
            Log.i(TAG, "Kein Zugriffsrecht für $folderUri")
            return null
        }
        val dir = DocumentFile.fromTreeUri(context, folderUri)
        val isDir = runCatching { dir?.isDirectory == true }.onFailure { Log.w(TAG, "Ordner nicht lesbar: $folderUri", it) }.getOrDefault(false)
        if (!isDir || dir == null) {
            Log.i(TAG, "Ordner nicht erreichbar: $folderUri (${dir?.uri})")
            return null
        }
        return SafStorageNode(context, resolver, dir)
    }

    /** Öffnet einen Backup-Ordner für Backup/Verkleinern – mit verständlicher Meldung, wenn das nicht geht. */
    fun requireFolder(folderUri: String): StorageNode {
        val dir = open(Uri.parse(folderUri)) ?: throw AppError(R.string.about_not_connected)
        if (dir.findChild(DeviceRegistry.METADATA_DIR) == null) throw AppError(R.string.err_no_metadata)
        return dir
    }

    /** Der aktive Backup-Ordner, oder null (nicht gewählt, Medium nicht eingesteckt, Cloud offline). */
    fun openActive(): StorageNode? = activeFolder?.let(::open)

    /** Eingehängte Wechseldatenträger. */
    fun removableVolumes(): List<RemovableVolume> =
        context.getSystemService(StorageManager::class.java).storageVolumes
            .filter { it.isRemovable && it.state == android.os.Environment.MEDIA_MOUNTED && it.uuid != null }
            .map { RemovableVolume(it.uuid!!, it.getDescription(context)) }

    /** Volume-ID lokaler Datenträger (USB/SD/intern), oder null bei Cloud-/Netzwerk-Speichern. */
    fun volumeIdOf(uri: Uri): String? =
        if (!CloudUri.isCloudUri(uri) && uri.authority == EXTERNAL_STORAGE_AUTHORITY) {
            documentIdOf(uri).substringBefore(':')
        } else null

    /** Gehört der eingehängte Pfad (z. B. "/storage/1234-ABCD") zum Medium des aktiven Backup-Ordners? */
    fun isActiveVolume(mountPath: String?): Boolean {
        val vol = activeFolder?.let(::volumeIdOf) ?: return false
        return mountPath?.trimEnd('/')?.substringAfterLast('/').equals(vol, ignoreCase = true)
    }

    fun info(folderUri: Uri): DriveInfo {
        if (CloudUri.isCloudUri(folderUri)) {
            val accountId = CloudUri.accountIdOf(folderUri)
            val account = accountId?.let { CloudAccountStore.get(context).get(it) }
            val label = account?.let { acc ->
                if (acc.accountLabel.isNotBlank() && !acc.displayName.equals(acc.accountLabel, ignoreCase = true)) {
                    "${acc.displayName} · ${acc.accountLabel}"
                } else {
                    acc.displayName
                }
            } ?: L10n.str(R.string.drive_cloud_default)
            val quota = account?.let { cachedQuota(it.id) }
            return DriveInfo(
                folderUri = folderUri,
                volumeLabel = label,
                path = CloudUri.displayPathOf(folderUri),
                isInternal = false,
                space = quota?.let { DriveSpace(it.freeBytes, it.totalBytes) },
                fsType = null,
                isCloud = true,
                cloudProvider = account?.provider,
            )
        }

        val isExternal = folderUri.authority == EXTERNAL_STORAGE_AUTHORITY
        val docId = documentIdOf(folderUri) // z. B. "1234-ABCD:Backups/Pixel"
        val volumeId = if (isExternal) docId.substringBefore(':') else ""
        val volume = if (isExternal) volumeById(volumeId) else null
        val space = if (isExternal) {
            volume?.directory?.let {
                runCatching { StatFs(it.path).let { s -> DriveSpace(s.availableBytes, s.totalBytes) } }.getOrNull()
            } ?: fileSpace(folderUri)
        } else {
            null
        }
        return DriveInfo(
            folderUri = folderUri,
            volumeLabel = if (isExternal) volume?.getDescription(context) ?: volumeId else providerLabel(folderUri.authority),
            path = if (isExternal) {
                docId.substringAfter(':', "")
            } else {
                runCatching { DocumentFile.fromTreeUri(context, folderUri)?.name }.getOrNull().orEmpty()
            },
            isInternal = isExternal && (volumeId == "primary" || volume?.isPrimary == true),
            space = space,
            fsType = if (isExternal && volume?.isPrimary == false) readFsType(volumeId) else null,
            isCloud = !isExternal,
            cloudProvider = null,
        )
    }

    private fun cachedQuota(accountId: String): CloudQuota? {
        val now = System.currentTimeMillis()
        quotaCache[accountId]?.let { (ts, q) -> if (now - ts < QUOTA_CACHE_MS) return q }
        val fresh = runCatching { CloudStorageFactory.clientFor(context, accountId)?.quota() }.getOrNull()
        quotaCache[accountId] = now to fresh
        return fresh
    }

    /** Lesbarer Name eines SAF-Dokumentenanbieters (z. B. "Nextcloud", "Round Sync"). */
    private fun providerLabel(authority: String?): String {
        if (authority.isNullOrBlank()) return L10n.str(R.string.drive_cloud_default)
        val pm = context.packageManager
        val info = runCatching { pm.resolveContentProvider(authority, 0) }.getOrNull()
        val label = info?.let { runCatching { it.loadLabel(pm).toString() }.getOrNull() }?.takeIf { it.isNotBlank() }
        val appLabel = info?.applicationInfo?.let { runCatching { pm.getApplicationLabel(it).toString() }.getOrNull() }?.takeIf { it.isNotBlank() }
        return label ?: appLabel ?: authority
    }

    private fun volumeById(volumeId: String): StorageVolume? =
        context.getSystemService(StorageManager::class.java).storageVolumes.firstOrNull {
            if (volumeId == "primary") it.isPrimary else it.uuid.equals(volumeId, ignoreCase = true)
        }

    /** Dokument-ID eines Ordners – auch für Unterordner innerhalb eines freigegebenen Ordners. */
    private fun documentIdOf(uri: Uri): String =
        if (DocumentsContract.isDocumentUri(context, uri)) DocumentsContract.getDocumentId(uri)
        else DocumentsContract.getTreeDocumentId(uri)

    /** Die freigegebene Baum-URI, zu der [folderUri] gehört (für den Abgleich mit persistedUriPermissions). */
    private fun treeOf(folderUri: Uri): Uri =
        DocumentsContract.buildTreeDocumentUri(folderUri.authority, DocumentsContract.getTreeDocumentId(folderUri))

    /** Liest den Dateisystemtyp des Mediums aus /proc/mounts (FAT32 hat ein 4-GB-Limit je Datei). */
    private fun readFsType(volumeId: String): String? = runCatching {
        File("/proc/mounts").useLines { lines ->
            lines.map { it.split(' ') }
                .firstOrNull { it.size >= 3 && it[1].endsWith("/$volumeId", ignoreCase = true) }
                ?.get(2)
        }
    }.getOrNull()

    /** Ausweichweg für freien Speicherplatz, wenn StorageVolume.directory nicht geliefert wird. */
    private fun fileSpace(folderUri: Uri): DriveSpace? = runCatching {
        resolver.openFileDescriptor(folderUri, "r")?.use { pfd ->
            val st = android.system.Os.fstatvfs(pfd.fileDescriptor)
            DriveSpace(st.f_bavail * st.f_frsize, st.f_blocks * st.f_frsize)
        }
    }.getOrNull()

    companion object {
        private const val TAG = "DriveRepository"
        private const val KEY_FOLDER = "active_folder_uri"
        private const val QUOTA_CACHE_MS = 60_000L
        private val quotaCache = ConcurrentHashMap<String, Pair<Long, CloudQuota?>>()
    }
}
