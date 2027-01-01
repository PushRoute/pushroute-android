package pushroute

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Deferred
import pushroute.core.PushEngine

/** What the module `calls` needs of this library. Nobody else can name it. */
internal object PushDoor {
    /**
     * Gets the call of a message, on its thread, which the system may stop once this returns. False: it is not one of the platform. Null
     * in an app without that library: a message with that key is then the app's own.
     */
    @Volatile var calls: ((Context, String) -> Boolean)? = null

    /** Null before the SDK starts. */
    val engine: Deferred<PushEngine>? get() = Push.runtime?.ready

    fun icon(context: Context): Int = NotificationDrawer.icon(context)

    /** Blocks while it downloads it. */
    fun picture(context: Context, address: String): Bitmap? = MediaLoader.icon(context, address)

    fun warn(line: String) { PushLog.warn(line) }
}
