package app.schoolflow

import android.content.res.Resources
import androidx.annotation.StringRes
import java.util.Locale

internal object SchoolCopy {
    val locale: Locale = Locale.forLanguageTag("ru-RU")
    lateinit var resources: Resources
    val isReady: Boolean get() = ::resources.isInitialized
}

internal fun copyText(@StringRes id: Int, vararg arguments: Any?): String =
    if (arguments.isEmpty()) SchoolCopy.resources.getString(id)
    else SchoolCopy.resources.getString(id, *arguments)

internal fun safeCopyText(@StringRes id: Int, fallback: String, vararg arguments: Any?): String =
    if (SchoolCopy.isReady) copyText(id, *arguments) else fallback

internal val appVersionLabel: String get() = "${safeCopyText(R.string.app_name, "SchoolFlow")} ${BuildConfig.VERSION_NAME}"
