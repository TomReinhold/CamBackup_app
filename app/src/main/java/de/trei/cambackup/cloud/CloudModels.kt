package de.trei.cambackup.cloud

import android.net.Uri
import kotlinx.serialization.Serializable
import java.util.UUID

/** Direkt in CamBackup integrierte Cloud-Speicheranbieter. */
@Serializable
enum class CloudProviderType {
    GOOGLE_DRIVE,
    ONEDRIVE,
    DROPBOX,
    WEBDAV,
}

/** Gespeichertes Cloud-Konto (wird verschlüsselt über Android Keystore abgelegt). */
@Serializable
data class CloudAccount(
    val id: String = "acc_" + UUID.randomUUID().toString().replace("-", "").take(12),
    val provider: CloudProviderType,
    /** Anzeigename des Anbieters/Kontos, z. B. "Google Drive", "OneDrive", "Nextcloud". */
    val displayName: String,
    /** Nutzerkonto / E-Mail / Benutzername, z. B. "name@example.com". */
    val accountLabel: String,
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAtEpochSec: Long = 0L,
    /** OAuth-Client-ID, mit der das Konto angemeldet wurde (wird für Token-Refresh benötigt). */
    val oauthClientId: String = "",
    /** Optionales Client-Secret (nur bei Google Desktop OAuth-Clients erforderlich). */
    val oauthClientSecret: String = "",
    /** Basis-URL für WebDAV (z. B. https://cloud.example.com/remote.php/dav/files/user). */
    val webDavUrl: String = "",
    val webDavUsername: String = "",
    val webDavPassword: String = "",
)

/** Optional in der App hinterlegte OAuth-Client-IDs (überschreiben/ergänzen BuildConfig). */
@Serializable
data class CloudOAuthCredentials(
    val gdriveClientId: String = "",
    val gdriveClientSecret: String = "",
    val onedriveClientId: String = "",
    val dropboxClientId: String = "",
)

/** Ein Ordner oder eine Datei in einem Cloud-Speicher. */
data class CloudItem(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    /** Lesbarer Pfad ab Root, z. B. "Backups/Pixel". */
    val displayPath: String,
)

/** Freier und gesamter Speicherplatz in der Cloud. */
data class CloudQuota(val freeBytes: Long, val totalBytes: Long)

/** Hilfsfunktionen für CamBackup-interne Cloud-URIs (`cloud://<accountId>/node?id=...&path=...`). */
object CloudUri {
    const val SCHEME = "cloud"

    fun isCloudUri(uri: Uri?): Boolean = uri?.scheme == SCHEME

    fun build(accountId: String, remoteId: String, displayPath: String): Uri =
        Uri.Builder()
            .scheme(SCHEME)
            .authority(accountId)
            .appendPath("node")
            .appendQueryParameter("id", remoteId)
            .appendQueryParameter("path", displayPath.trim('/'))
            .build()

    fun accountIdOf(uri: Uri): String? = uri.takeIf(::isCloudUri)?.host?.takeIf { it.isNotBlank() }

    fun remoteIdOf(uri: Uri): String = uri.getQueryParameter("id").orEmpty()

    fun displayPathOf(uri: Uri): String = uri.getQueryParameter("path").orEmpty().trim('/')
}
