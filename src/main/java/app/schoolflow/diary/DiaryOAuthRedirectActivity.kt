package app.schoolflow.diary

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * Callback hook implemented by the closed SchoolFlow host application to suppress
 * premature browser-return cancellation before the forwarded redirect Intent arrives.
 */
interface OAuthCallbackHost {
    fun markOAuthCallbackArriving()
    fun hostActivityClass(): Class<out Activity>
}

/**
 * Lightweight transparent OAuth 2.0 redirect trampoline for МЭШ / «Моя школа».
 *
 * Receives custom-scheme callbacks (`dnevnik-mes://oauth2redirect`, `diary-po://oauth2redirect`,
 * and `schoolflow://oauth/...`) from Chrome Custom Tabs or external browser and forwards them
 * cleanly to the host activity with `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`.
 */
class DiaryOAuthRedirectActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        forwardRedirect(intent)
        finish()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        forwardRedirect(intent)
        finish()
    }

    private fun forwardRedirect(incoming: Intent?) {
        val uri = incoming?.data ?: return
        if (!DiaryOAuthManager.isSupportedOAuthRedirect(uri)) return
        val host = resolveHost(applicationContext) ?: return
        runCatching { host.markOAuthCallbackArriving() }
        val forward = Intent(this, host.hostActivityClass()).apply {
            action = Intent.ACTION_VIEW
            data = uri
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        runCatching { startActivity(forward) }
    }

    private fun resolveHost(context: Context): OAuthCallbackHost? =
        context as? OAuthCallbackHost
}
