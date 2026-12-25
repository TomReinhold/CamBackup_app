package de.trei.cambackup.cloud

import android.content.Context
import de.trei.cambackup.settings.SettingsRepository
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Harte App-seitige Netzwerksperre: Solange Cloud-Speicher in den Einstellungen nicht explizit
 * aktiviert wurde, blockiert der [OkHttp]-Interceptor jeden ausgehenden Netzwerkzugriff noch vor
 * DNS-Auflösung und Verbindungsaufbau.
 */
object CloudNetworkGate {

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var initialized: Boolean = false

    fun init(context: Context) {
        val flag = runCatching {
            runBlocking { SettingsRepository(context.applicationContext).current().cloudStorageEnabled }
        }.getOrDefault(false)
        enabled = flag
        initialized = true
    }

    fun isEnabled(): Boolean = enabled

    fun isEnabled(context: Context): Boolean {
        if (!initialized) init(context)
        return enabled
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        initialized = true
    }

    fun requireEnabled() {
        if (!enabled) {
            throw IOException("Cloud-Speicher und Internetzugriff sind in den Einstellungen deaktiviert")
        }
    }

    /** OkHttp-Interceptor, der bei deaktiviertem Schalter jede Netzwerkverbindung blockiert. */
    val interceptor: Interceptor = Interceptor { chain ->
        requireEnabled()
        chain.proceed(chain.request())
    }
}
