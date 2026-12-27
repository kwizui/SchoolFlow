package app.schoolflow.diary

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import androidx.browser.customtabs.CustomTabColorSchemeParams
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent

/**
 * Launches official OAuth authorization pages in Chrome Custom Tabs with fallback
 * to the default system browser. Never intercepts credentials or cookies.
 */
object DiaryCustomTabsLauncher {
    fun isCustomTabsSupported(context: Context): Boolean = runCatching {
        !CustomTabsClient.getPackageName(context, null).isNullOrBlank()
    }.getOrDefault(false)

    fun openOfficialPage(context: Context, url: String): Boolean = runCatching {
        val uri = Uri.parse(url)
        val darkScheme = CustomTabColorSchemeParams.Builder()
            .setToolbarColor(Color.BLACK)
            .setNavigationBarColor(Color.BLACK)
            .build()
        val customTabs = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setShareState(CustomTabsIntent.SHARE_STATE_OFF)
            .setColorScheme(CustomTabsIntent.COLOR_SCHEME_DARK)
            .setDefaultColorSchemeParams(darkScheme)
            .build()
        // Separate task avoids first-redirect drop on MIUI/HyperOS while DiaryOAuthRedirectActivity
        // returns cleanly to the host activity via FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP.
        customTabs.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        customTabs.launchUrl(context, uri)
        true
    }.getOrElse {
        runCatching {
            val fallback = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(fallback)
            true
        }.getOrDefault(false)
    }
}
