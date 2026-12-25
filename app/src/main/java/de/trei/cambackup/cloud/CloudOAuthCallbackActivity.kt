package de.trei.cambackup.cloud

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Empfängt OAuth-2.0-Redirects aus Chrome Custom Tabs (`cambackup://oauth/...` und
 * `${gdriveRedirectScheme}:/oauth2redirect`) und reicht sie an [CloudOAuthManager] weiter.
 */
class CloudOAuthCallbackActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        CloudOAuthManager.onRedirectReceived(intent?.data)
        finish()
    }
}
