package pushroute

import android.annotation.SuppressLint
import android.content.Context
import java.util.IllegalFormatException

/** The texts that the app has in its own languages, for a message that names one instead of saying it. */
internal object AppTexts {
    private val notInNames = Regex("[^A-Za-z0-9_.]")

    /** Null when the app does not have it, or when it cannot take these [args]. */
    @SuppressLint("DiscouragedApi")
    fun say(context: Context, key: String, args: List<String>): String? {
        // On iOS a key may be any text. Here, one with a colon or a slash would name a text of the system.
        val name = key.replace(notInNames, "_")
        val id = if (name[0] in '0'..'9') 0 else context.resources.getIdentifier(name, "string", context.packageName)
        if (id == 0) {
            PushLog.warn("the app has no text $name: the notification shows the one of the message")
            return null
        }
        return try {
            if (args.isEmpty()) context.getString(id) else context.getString(id, *args.toTypedArray())
        } catch (_: IllegalFormatException) {
            PushLog.warn("the text $name takes other values than the ${args.size} of the message, or not as %s: the notification shows the one of the message")
            null
        }
    }
}
