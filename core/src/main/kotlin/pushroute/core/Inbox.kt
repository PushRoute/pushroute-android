package pushroute.core

import java.io.File
import java.io.IOException
import pushroute.PushNotification

/** Says which of the messages that reach the device are new. */
@InternalPushApi
public class Inbox(
    /** The ids of the last messages taken: the same one can come twice, also across two runs of the app. */
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * False for a message already taken, or one whose time has passed. [sentAt] is in
     * milliseconds and [life] in seconds, both as Firebase gives them, and 0 when it does not.
     */
    @Synchronized
    public fun accept(message: PushNotification, sentAt: Long = 0, life: Int = 0): Boolean {
        // Firebase keeps to the time, but the system may take long to hand the message over.
        if (sentAt > 0 && life > 0 && now() > sentAt + life * 1_000L) return false
        val seen = try { file.readLines() } catch (_: IOException) { emptyList() }
        if (message.messageId in seen) return false
        try {
            file.parentFile?.mkdirs()
            file.writeText((seen + message.messageId).takeLast(KEPT).joinToString("\n"))
        } catch (_: IOException) {
            // A full disk: better twice than never.
        }
        return true
    }

    public fun clear() { file.delete() }

    private companion object { const val KEPT = 100 }
}
