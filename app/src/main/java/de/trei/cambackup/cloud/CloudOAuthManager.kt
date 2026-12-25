package de.trei.cambackup.cloud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import de.trei.cambackup.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * OAuth-2.0-PKCE-Anmeldung (RFC 7636) und automatischer Token-Refresh für
 * Google Drive, Microsoft OneDrive und Dropbox.
 */
object CloudOAuthManager {

    const val ONEDRIVE_REDIRECT_URI = "cambackup://oauth/onedrive"
    const val DROPBOX_REDIRECT_URI = "cambackup://oauth/dropbox"
    const val GDRIVE_LOOPBACK_DISPLAY = "http://127.0.0.1/callback"

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val refreshLocks = ConcurrentHashMap<String, Mutex>()

    @Volatile
    private var pendingCallback: CompletableDeferred<Uri>? = null

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(CloudNetworkGate.interceptor)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun onRedirectReceived(uri: Uri?) {
        if (uri != null) {
            pendingCallback?.complete(uri)
        }
    }

    fun cancelPendingAuth() {
        pendingCallback?.cancel()
        pendingCallback = null
    }

    /** Liefert die passende Redirect-URI-Anzeige für die Einrichtungsanleitung im UI. */
    fun redirectUriHint(provider: CloudProviderType, clientId: String = ""): String = when (provider) {
        CloudProviderType.ONEDRIVE -> ONEDRIVE_REDIRECT_URI
        CloudProviderType.DROPBOX -> DROPBOX_REDIRECT_URI
        CloudProviderType.GOOGLE_DRIVE -> {
            if (matchesBuildGDriveScheme(clientId)) {
                "com.googleusercontent.apps.${clientId.removeSuffix(".apps.googleusercontent.com")}:/oauth2redirect"
            } else {
                GDRIVE_LOOPBACK_DISPLAY
            }
        }
        CloudProviderType.WEBDAV -> ""
    }

    private fun matchesBuildGDriveScheme(clientId: String): Boolean {
        val baked = BuildConfig.CLOUD_GDRIVE_CLIENT_ID.trim()
        return baked.isNotEmpty() && baked == clientId.trim() && baked.endsWith(".apps.googleusercontent.com")
    }

    /**
     * Führt den vollständigen OAuth-2.0-PKCE-Flow über Chrome Custom Tabs durch, tauscht den Code
     * gegen Access- + Refresh-Token, liest das Nutzerprofil und speichert das Konto verschlüsselt.
     */
    suspend fun signIn(
        context: Context,
        provider: CloudProviderType,
        clientId: String,
        clientSecret: String = "",
    ): CloudAccount {
        if (!CloudNetworkGate.isEnabled(context)) CloudNetworkGate.requireEnabled()
        require(provider != CloudProviderType.WEBDAV) { "WebDAV uses Basic Auth" }
        val cleanId = clientId.trim()
        require(cleanId.isNotEmpty()) { "OAuth Client-ID fehlt" }

        val verifier = randomBase64Url(48)
        val challenge = sha256Base64Url(verifier)
        val state = randomBase64Url(24)

        val useLoopback = provider == CloudProviderType.GOOGLE_DRIVE && !matchesBuildGDriveScheme(cleanId)
        val loopbackSocket = if (useLoopback) {
            withContext(Dispatchers.IO) { ServerSocket(0, 1, InetAddress.getLoopbackAddress()) }
        } else null

        val redirectUri = when {
            loopbackSocket != null -> "http://127.0.0.1:${loopbackSocket.localPort}/callback"
            provider == CloudProviderType.GOOGLE_DRIVE ->
                "com.googleusercontent.apps.${cleanId.removeSuffix(".apps.googleusercontent.com")}:/oauth2redirect"
            provider == CloudProviderType.ONEDRIVE -> ONEDRIVE_REDIRECT_URI
            provider == CloudProviderType.DROPBOX -> DROPBOX_REDIRECT_URI
            else -> error("Unsupported provider")
        }

        val authUri = buildAuthUri(provider, cleanId, redirectUri, challenge, state)
        val deferred = CompletableDeferred<Uri>()
        pendingCallback = deferred

        try {
            withContext(Dispatchers.Main) {
                launchBrowser(context, authUri)
            }

            val callbackUri = withTimeout(5 * 60_000L) {
                if (loopbackSocket != null) {
                    waitForLoopbackCallback(loopbackSocket)
                } else {
                    deferred.await()
                }
            }

            val error = callbackUri.getQueryParameter("error")
            if (error != null) {
                val desc = callbackUri.getQueryParameter("error_description").orEmpty()
                throw IOException("Anmeldung abgebrochen: $error${if (desc.isNotBlank()) " ($desc)" else ""}")
            }
            val returnedState = callbackUri.getQueryParameter("state")
            if (returnedState != state) {
                throw IOException("OAuth-Status stimmt nicht überein (Sicherheitsprüfung fehlgeschlagen)")
            }
            val code = callbackUri.getQueryParameter("code")
                ?: throw IOException("Kein Autorisierungscode vom Anbieter erhalten")

            val tokens = exchangeCode(provider, cleanId, clientSecret.trim(), code, verifier, redirectUri)
            val label = fetchAccountLabel(provider, tokens.accessToken)
            val displayName = when (provider) {
                CloudProviderType.GOOGLE_DRIVE -> "Google Drive"
                CloudProviderType.ONEDRIVE -> "OneDrive"
                CloudProviderType.DROPBOX -> "Dropbox"
                CloudProviderType.WEBDAV -> "WebDAV"
            }

            val store = CloudAccountStore.get(context)
            val existing = store.list().firstOrNull {
                it.provider == provider && it.accountLabel.equals(label, ignoreCase = true)
            }
            val account = (existing ?: CloudAccount(
                provider = provider,
                displayName = displayName,
                accountLabel = label,
            )).copy(
                displayName = displayName,
                accountLabel = label,
                accessToken = tokens.accessToken,
                refreshToken = tokens.refreshToken.ifBlank { existing?.refreshToken.orEmpty() },
                expiresAtEpochSec = tokens.expiresAtEpochSec,
                oauthClientId = cleanId,
                oauthClientSecret = clientSecret.trim(),
            )
            store.upsert(account)
            return account
        } finally {
            pendingCallback = null
            runCatching { loopbackSocket?.close() }
        }
    }

    /** Liefert ein gültiges Access-Token (erneuert abgelaufene Tokens automatisch über refresh_token). */
    suspend fun validAccessToken(context: Context, accountId: String): String {
        val store = CloudAccountStore.get(context)
        val current = store.get(accountId) ?: throw IOException("Cloud-Konto nicht gefunden")
        val nowSec = System.currentTimeMillis() / 1000L
        if (current.accessToken.isNotBlank() && current.expiresAtEpochSec > nowSec + 90L) {
            return current.accessToken
        }
        val mutex = refreshLocks.computeIfAbsent(accountId) { Mutex() }
        return mutex.withLock {
            val fresh = store.get(accountId) ?: throw IOException("Cloud-Konto nicht gefunden")
            val now2 = System.currentTimeMillis() / 1000L
            if (fresh.accessToken.isNotBlank() && fresh.expiresAtEpochSec > now2 + 90L) {
                return@withLock fresh.accessToken
            }
            if (fresh.refreshToken.isBlank()) {
                throw IOException("Cloud-Sitzung abgelaufen – bitte neu anmelden")
            }
            val clientId = fresh.oauthClientId.ifBlank { store.effectiveClientId(fresh.provider) }
            val secret = fresh.oauthClientSecret.ifBlank {
                if (fresh.provider == CloudProviderType.GOOGLE_DRIVE) store.effectiveGDriveClientSecret() else ""
            }
            val refreshed = refreshAccessToken(fresh.provider, clientId, secret, fresh.refreshToken)
            val updated = fresh.copy(
                accessToken = refreshed.accessToken,
                refreshToken = refreshed.refreshToken.ifBlank { fresh.refreshToken },
                expiresAtEpochSec = refreshed.expiresAtEpochSec,
            )
            store.upsert(updated)
            updated.accessToken
        }
    }

    private fun launchBrowser(context: Context, uri: Uri) {
        try {
            val intent = CustomTabsIntent.Builder().build()
            intent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.launchUrl(context, uri)
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(fallback)
        }
    }

    private suspend fun waitForLoopbackCallback(server: ServerSocket): Uri = withContext(Dispatchers.IO) {
        server.soTimeout = 5 * 60_000
        server.accept().use { sock ->
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val requestLine = reader.readLine().orEmpty()
            val path = requestLine.split(' ').getOrNull(1) ?: "/callback"
            val html = """
                <!doctype html><html><head><meta charset="utf-8"><title>CamBackup</title>
                <style>body{font-family:sans-serif;background:#16171B;color:#F3F4F6;display:flex;align-items:center;justify-content:center;height:100vh;margin:0}
                .box{background:#1F2127;border:2px solid #F97316;border-radius:16px;padding:24px 32px;text-align:center}
                h2{color:#F97316;margin:0 0 8px}</style></head>
                <body><div class="box"><h2>Anmeldung abgeschlossen</h2><p>Du kannst dieses Fenster schließen und zu CamBackup zurückkehren.</p></div></body></html>
            """.trimIndent().encodeToByteArray()
            val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${html.size}\r\nConnection: close\r\n\r\n"
            sock.getOutputStream().apply {
                write(header.toByteArray())
                write(html)
                flush()
            }
            Uri.parse("http://127.0.0.1:${server.localPort}$path")
        }
    }

    private fun buildAuthUri(
        provider: CloudProviderType,
        clientId: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
    ): Uri = when (provider) {
        CloudProviderType.GOOGLE_DRIVE -> Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", "https://www.googleapis.com/auth/drive")
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .build()

        CloudProviderType.ONEDRIVE -> Uri.parse("https://login.microsoftonline.com/common/oauth2/v2.0/authorize").buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("scope", "Files.ReadWrite offline_access User.Read")
            .appendQueryParameter("prompt", "select_account")
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .build()

        CloudProviderType.DROPBOX -> Uri.parse("https://www.dropbox.com/oauth2/authorize").buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirectUri)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("token_access_type", "offline")
            .appendQueryParameter("code_challenge", codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", state)
            .build()

        CloudProviderType.WEBDAV -> error("WebDAV does not use OAuth")
    }

    private data class TokenResponse(
        val accessToken: String,
        val refreshToken: String,
        val expiresAtEpochSec: Long,
    )

    private suspend fun exchangeCode(
        provider: CloudProviderType,
        clientId: String,
        clientSecret: String,
        code: String,
        verifier: String,
        redirectUri: String,
    ): TokenResponse = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("code_verifier", verifier)
            .apply {
                if (clientSecret.isNotBlank()) add("client_secret", clientSecret)
                if (provider == CloudProviderType.ONEDRIVE) add("scope", "Files.ReadWrite offline_access User.Read")
            }
            .build()
        postTokenRequest(tokenEndpoint(provider), form)
    }

    private suspend fun refreshAccessToken(
        provider: CloudProviderType,
        clientId: String,
        clientSecret: String,
        refreshToken: String,
    ): TokenResponse = withContext(Dispatchers.IO) {
        val form = FormBody.Builder()
            .add("client_id", clientId)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .apply {
                if (clientSecret.isNotBlank()) add("client_secret", clientSecret)
                if (provider == CloudProviderType.ONEDRIVE) add("scope", "Files.ReadWrite offline_access User.Read")
            }
            .build()
        postTokenRequest(tokenEndpoint(provider), form)
    }

    private fun tokenEndpoint(provider: CloudProviderType): String = when (provider) {
        CloudProviderType.GOOGLE_DRIVE -> "https://oauth2.googleapis.com/token"
        CloudProviderType.ONEDRIVE -> "https://login.microsoftonline.com/common/oauth2/v2.0/token"
        CloudProviderType.DROPBOX -> "https://api.dropboxapi.com/oauth2/token"
        CloudProviderType.WEBDAV -> error("WebDAV has no token endpoint")
    }

    private fun postTokenRequest(url: String, body: FormBody): TokenResponse {
        val req = Request.Builder().url(url).post(body).build()
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = runCatching {
                    val obj = json.parseToJsonElement(raw).jsonObject
                    obj["error_description"]?.jsonPrimitive?.content
                        ?: obj["error"]?.jsonPrimitive?.content
                }.getOrNull()
                throw IOException("OAuth-Tokenfehler (HTTP ${resp.code}): ${msg ?: raw.take(200)}")
            }
            val obj = json.parseToJsonElement(raw).jsonObject
            val access = obj["access_token"]?.jsonPrimitive?.content
                ?: throw IOException("Antwort enthält kein access_token")
            val refresh = obj["refresh_token"]?.jsonPrimitive?.content.orEmpty()
            val expiresIn = obj["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
            return TokenResponse(
                accessToken = access,
                refreshToken = refresh,
                expiresAtEpochSec = (System.currentTimeMillis() / 1000L) + expiresIn,
            )
        }
    }

    private suspend fun fetchAccountLabel(provider: CloudProviderType, accessToken: String): String = withContext(Dispatchers.IO) {
        runCatching {
            when (provider) {
                CloudProviderType.GOOGLE_DRIVE -> {
                    val req = Request.Builder()
                        .url("https://www.googleapis.com/drive/v3/about?fields=user(displayName,emailAddress)")
                        .header("Authorization", "Bearer $accessToken")
                        .build()
                    val obj = executeJson(req)
                    val user = obj["user"]?.jsonObject
                    user?.get("emailAddress")?.jsonPrimitive?.content
                        ?: user?.get("displayName")?.jsonPrimitive?.content
                        ?: "Google Drive"
                }
                CloudProviderType.ONEDRIVE -> {
                    val req = Request.Builder()
                        .url("https://graph.microsoft.com/v1.0/me?\$select=displayName,userPrincipalName,mail")
                        .header("Authorization", "Bearer $accessToken")
                        .build()
                    val obj = executeJson(req)
                    obj["mail"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                        ?: obj["userPrincipalName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                        ?: obj["displayName"]?.jsonPrimitive?.content
                        ?: "OneDrive"
                }
                CloudProviderType.DROPBOX -> {
                    val req = Request.Builder()
                        .url("https://api.dropboxapi.com/2/users/get_current_account")
                        .header("Authorization", "Bearer $accessToken")
                        .post("null".toRequestBody("application/json".toMediaType()))
                        .build()
                    val obj = executeJson(req)
                    obj["email"]?.jsonPrimitive?.content
                        ?: obj["name"]?.jsonObject?.get("display_name")?.jsonPrimitive?.content
                        ?: "Dropbox"
                }
                CloudProviderType.WEBDAV -> "WebDAV"
            }
        }.getOrElse { provider.name }
    }

    private fun executeJson(req: Request): JsonObject {
        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${raw.take(200)}")
            return json.parseToJsonElement(raw).jsonObject
        }
    }

    private fun randomBase64Url(bytes: Int): String {
        val buf = ByteArray(bytes)
        random.nextBytes(buf)
        return Base64.encodeToString(buf, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun sha256Base64Url(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }
}
