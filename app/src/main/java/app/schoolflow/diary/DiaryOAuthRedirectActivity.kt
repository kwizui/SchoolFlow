package app.schoolflow.diary

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import app.schoolflow.MainActivity
import dagger.hilt.android.EntryPointAccessors

/**
 * Lightweight transparent OAuth 2.0 redirect trampoline for МЭШ / «Моя школа».
 *
 * Receives custom-scheme callbacks (`dnevnik-mes://oauth2redirect`, `diary-po://oauth2redirect`,
 * and `schoolflow://oauth/...`) from Chrome Custom Tabs or external browser and forwards them
 * cleanly to [MainActivity] with `FLAG_ACTIVITY_CLEAR_TOP | FLAG_ACTIVITY_SINGLE_TOP`.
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
        // Suppress premature onHostActivityResumed cancellation before MainActivity receives the forwarded URI.
        runCatching {
            EntryPointAccessors.fromApplication(applicationContext, DiarySyncEntry::class.java)
                .diaryCoordinator()
                .markOAuthCallbackArriving()
        }
        val forward = Intent(this, MainActivity::class.java).apply {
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
}
