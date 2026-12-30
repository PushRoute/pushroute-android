package pushroute

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle

/** What `Push.initialize(context)` reads from the manifest of the app. */
internal object ManifestConfig {
    const val APP_ID = "pushroute.app_id"
    const val APP_KEY = "pushroute.app_key"
    const val BASE_URL = "pushroute.base_url"
    const val TOKEN_ONLY_WHEN_ALLOWED = "pushroute.token_only_when_allowed"

    /** Null when an entry is missing; [quiet] says nothing then, for an app that calls `initialize` itself. */
    fun read(context: Context, quiet: Boolean = false): Pair<Config, PushOptions>? {
        val meta = metaData(context)
        val missing = listOf(APP_ID, APP_KEY, BASE_URL).filter { text(meta, it) == null }
        if (missing.isNotEmpty()) {
            if (!quiet) PushLog.error("initialize: the manifest has no ${missing.joinToString()}: nothing was started")
            return null
        }
        val options = PushOptions(tokenOnlyWhenAllowed = meta?.get(TOKEN_ONLY_WHEN_ALLOWED)?.toString().toBoolean())
        return Config(text(meta, APP_ID)!!, text(meta, APP_KEY)!!, text(meta, BASE_URL)!!) to options
    }

    /** As text whatever its kind: an id written as a number comes as a number. */
    @Suppress("DEPRECATION")
    private fun text(meta: Bundle?, name: String): String? = meta?.get(name)?.toString()?.trim()?.takeIf { it.isNotEmpty() }

    private fun metaData(context: Context): Bundle? = try {
        context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }
}
