package pushroute

import android.content.Context
import android.os.Bundle
import java.io.File
import pushroute.core.replaceText
import pushroute.core.textOrNull

/** What `Push.initialize(context)` reads from the manifest of the app, and what the code of the app said instead. */
internal object ManifestConfig {
    /**
     * What the code of the app gave last, when it is not what the manifest says. A message or a tap may start the app with only the
     * manifest, before that code runs again: going back to the app of the manifest then would make another device each time.
     * Only one that its server takes stays here.
     */
    private fun chosen(context: Context) = File(Runtime.folder(context), "chosen-app")

    /** Reads and writes the disk. */
    fun choose(context: Context, config: Config) {
        val manifest = inManifest(context.metaData)
        val file = chosen(context)
        if (manifest == null || manifest == config) file.delete() else file.replaceText(
            // With what the manifest said then: when it says something else, that is newer.
            listOf(manifest.appId, manifest.appKey, manifest.baseUrl, config.appId, config.appKey, config.baseUrl).joinToString("\n"),
        )
    }

    /** The next start goes by the manifest. */
    fun forget(context: Context) { chosen(context).delete() }

    fun inManifest(context: Context): Config? = inManifest(context.metaData)

    private fun inManifest(meta: Bundle?): Config? {
        return Config(meta.text(APP_ID) ?: return null, meta.text(APP_KEY) ?: return null, meta.text(BASE_URL) ?: return null).trimmed()
    }

    /** What an entry of the manifest means now: what the code gave last, if the manifest still says the same. Reads the disk. */
    fun lastOf(context: Context): Config? {
        val manifest = inManifest(context) ?: return null
        val lines = chosen(context).textOrNull()?.split("\n")?.takeIf { it.size == 6 && Config(it[0], it[1], it[2]).trimmed() == manifest }
        return lines?.let { Config(it[3], it[4], it[5]).trimmed() } ?: manifest
    }

    const val APP_ID = "pushroute.app_id"
    const val APP_KEY = "pushroute.app_key"
    const val BASE_URL = "pushroute.base_url"
    const val TOKEN_ONLY_WHEN_ALLOWED = "pushroute.token_only_when_allowed"

    /** Only the manifest: it reads no file. Null when an entry is missing; [quiet] says nothing then, for an app that calls `initialize` itself. */
    fun read(context: Context, quiet: Boolean = false): Pair<Config, PushOptions>? {
        val meta = context.metaData
        val config = inManifest(meta)
        if (config == null) {
            val missing = listOf(APP_ID, APP_KEY, BASE_URL).filter { meta.text(it) == null }
            if (!quiet) PushLog.error("initialize: the manifest has no ${missing.joinToString()}: nothing was started")
            return null
        }
        return config to PushOptions(tokenOnlyWhenAllowed = meta.text(TOKEN_ONLY_WHEN_ALLOWED).toBoolean())
    }
}
