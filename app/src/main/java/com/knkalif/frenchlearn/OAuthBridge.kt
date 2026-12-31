package com.knkalif.frenchlearn

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent

object OAuthBridge {
    private const val BRIDGE_URL = "https://knkalif-code.github.io/French-learn-/auth-bridge.html"

    fun launchGoogleAccountPicker(ctx: Context) {
        try {
            val customTabs = CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
            customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            customTabs.launchUrl(ctx, Uri.parse(BRIDGE_URL))
        } catch (_: Exception) {
            try {
                val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(BRIDGE_URL)).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                ctx.startActivity(fallback)
            } catch (e: Exception) { android.util.Log.w("TalqOAuth", e.message ?: "error") }
        }
    }

    fun extractCredentials(intent: Intent?): Pair<String, String>? {
        val data = intent?.data ?: return null
        if (data.scheme != "talq" || data.host != "auth") return null
        val idToken = data.getQueryParameter("id_token") ?: ""
        val accessToken = data.getQueryParameter("access_token") ?: ""
        if (idToken.isEmpty() && accessToken.isEmpty()) return null
        return Pair(idToken, accessToken)
    }
}
