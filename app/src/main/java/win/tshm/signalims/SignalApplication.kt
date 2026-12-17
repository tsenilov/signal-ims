package win.tshm.signalims

import android.app.Application
import android.content.res.Resources
import androidx.annotation.StringRes

// Shared by Compose, notifications and background workers. Never retain an Activity.
class SignalApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        appResources = resources
    }
}

@Volatile private var appResources: Resources? = null

internal fun appLanguage(): String = appResources?.configuration?.locales?.get(0)?.language ?: "ru"

// Pure JVM tests and standalone radio tools have no Application.
internal fun localized(@StringRes id: Int, fallback: String, vararg args: Any?): String {
    val resources = appResources ?: return fallback
    return if (args.isEmpty()) resources.getString(id) else resources.getString(id, *args)
}
