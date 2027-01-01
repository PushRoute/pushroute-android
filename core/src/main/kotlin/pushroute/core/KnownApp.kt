package pushroute.core

import java.io.File
import java.io.IOException

/** The app that this phone is of. [appKey] is null in the notes of 0.6.0, which did not keep it. */
@InternalPushApi
public class KnownApp private constructor(public val appId: String, public val baseUrl: String, public val appKey: String?) {
    public companion object {
        /** Null when no server ever took this phone. Reads the disk. */
        public fun of(stateFile: File): KnownApp? {
            val notes = stateFile.textOrNull()?.let(Kept::of)?.takeIf { it.known } ?: return null
            return KnownApp(notes.appId ?: return null, notes.baseUrl ?: return null, notes.appKey)
        }

        /**
         * Asks a server whether it has an app with this key, as a device that it has never seen, which leaves nothing there. Empty: it does.
         * Otherwise why not. Null: it could not be asked, or what answered is not the platform. Blocks.
         */
        public fun refusal(transport: HttpTransport, baseUrl: String, appId: String, appKey: String): String? = try {
            val headers = PushEngine.identity(appKey, Kept.newDeviceId(), Kept.newSecret())
            val answer = transport.send(HttpRequest("GET", "${baseUrl.trimEnd('/')}/v1/apps/${PushEngine.encode(appId)}/device", headers, null))
            when (Json.parseObject(answer.body)?.get("code")) {
                "unknown_device" -> ""
                "unknown_app" -> "the server knows no app with this id"
                "bad_app_key" -> "the server refused the app key"
                else -> null
            }
        } catch (_: CannotSendException) {
            "the server cannot be called with this base URL and app key"
        } catch (_: IOException) {
            null
        }
    }
}
