package de.trei.cambackup.cloud

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import de.trei.cambackup.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
private data class StoredCloudState(
    val accounts: List<CloudAccount> = emptyList(),
    val oauth: CloudOAuthCredentials = CloudOAuthCredentials(),
)

/**
 * Speichert Cloud-Konten (OAuth-Tokens, WebDAV-Zugangsdaten) und optionale OAuth-Client-IDs
 * AES-256-GCM-verschlüsselt mit einem im Android Keystore erzeugten Schlüssel.
 */
class CloudAccountStore private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, FILE_NAME)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private var state: StoredCloudState = loadInitial()
    private val _accounts = MutableStateFlow(state.accounts)
    val accounts: StateFlow<List<CloudAccount>> = _accounts.asStateFlow()

    fun list(): List<CloudAccount> = synchronized(lock) { state.accounts }

    fun get(accountId: String): CloudAccount? = synchronized(lock) {
        state.accounts.firstOrNull { it.id == accountId }
    }

    fun upsert(account: CloudAccount) = synchronized(lock) {
        val next = state.accounts.filterNot { it.id == account.id } + account
        persistLocked(state.copy(accounts = next))
    }

    fun remove(accountId: String) = synchronized(lock) {
        val next = state.accounts.filterNot { it.id == accountId }
        persistLocked(state.copy(accounts = next))
    }

    fun oauthCredentials(): CloudOAuthCredentials = synchronized(lock) { state.oauth }

    fun saveOAuthCredentials(creds: CloudOAuthCredentials) = synchronized(lock) {
        persistLocked(state.copy(oauth = creds))
    }

    /** Liefert die effektive Client-ID (zuerst App-Einstellung, sonst BuildConfig aus local.properties). */
    fun effectiveClientId(provider: CloudProviderType): String {
        val saved = oauthCredentials()
        return when (provider) {
            CloudProviderType.GOOGLE_DRIVE -> saved.gdriveClientId.ifBlank { BuildConfig.CLOUD_GDRIVE_CLIENT_ID }
            CloudProviderType.ONEDRIVE -> saved.onedriveClientId.ifBlank { BuildConfig.CLOUD_ONEDRIVE_CLIENT_ID }
            CloudProviderType.DROPBOX -> saved.dropboxClientId.ifBlank { BuildConfig.CLOUD_DROPBOX_CLIENT_ID }
            CloudProviderType.WEBDAV -> ""
        }.trim()
    }

    fun effectiveGDriveClientSecret(): String =
        oauthCredentials().gdriveClientSecret.ifBlank { BuildConfig.CLOUD_GDRIVE_CLIENT_SECRET }.trim()

    private fun persistLocked(next: StoredCloudState) {
        val plain = json.encodeToString(StoredCloudState.serializer(), next).encodeToByteArray()
        val encrypted = encrypt(plain)
        val tmp = File(appContext.filesDir, "$FILE_NAME.tmp")
        tmp.writeBytes(encrypted)
        if (!tmp.renameTo(file)) {
            file.writeBytes(encrypted)
            tmp.delete()
        }
        state = next
        _accounts.value = next.accounts
    }

    private fun loadInitial(): StoredCloudState {
        if (!file.exists()) return StoredCloudState()
        return runCatching {
            val plain = decrypt(file.readBytes()).decodeToString()
            json.decodeFromString(StoredCloudState.serializer(), plain)
        }.getOrDefault(StoredCloudState())
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain)
        return ByteArray(1 + iv.size + body.size).apply {
            this[0] = iv.size.toByte()
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(body, 0, this, 1 + iv.size, body.size)
        }
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > 1 + 12) { "Encrypted blob too short" }
        val ivLen = blob[0].toInt() and 0xFF
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val body = blob.copyOfRange(1 + ivLen, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(body)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "cambackup_cloud_accounts_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val FILE_NAME = "cloud_accounts.enc"

        @Volatile
        private var instance: CloudAccountStore? = null

        fun get(context: Context): CloudAccountStore =
            instance ?: synchronized(this) {
                instance ?: CloudAccountStore(context.applicationContext).also { instance = it }
            }
    }
}
