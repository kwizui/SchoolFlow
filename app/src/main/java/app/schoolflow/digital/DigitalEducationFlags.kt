package app.schoolflow.digital

/**
 * Feature flags isolating Skull Flow 2.3.1 Alpha Digital Education capabilities.
 * Official МЭШ ЦДЗ answer saving and attempt completion are enabled ONLY via explicit
 * user action; `completeAttempt` always requires an explicit confirmation dialog.
 */
object DigitalEducationFlags {
    const val NATIVE_RUNNER_ENABLED: Boolean = true
    const val LIVE_MESH_CDZ_ENABLED: Boolean = true
    const val AI_HINTS_ENABLED: Boolean = true
    const val AI_FULL_REVIEW_ENABLED: Boolean = true
    const val IN_APP_WEBVIEW_ENABLED: Boolean = true
    const val PRACTICE_AUTO_APPLY_ENABLED: Boolean = true
    const val OFFICIAL_RESULT_SUBMIT_ENABLED: Boolean = true
}
