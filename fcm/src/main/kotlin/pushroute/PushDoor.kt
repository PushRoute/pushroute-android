package pushroute

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Deferred
import pushroute.core.InternalPushApi
import pushroute.core.PushEngine

/** What `pushroute-calls` needs of this library, and as little as it can be: every app has it. Not for apps: it changes without notice. */
@InternalPushApi
public object PushDoor {
    /**
     * Gets the call of a message, on its thread, which the system may stop once this returns. False: it is not one of the platform. Null
     * in an app without that library: a message with that key is then the app's own.
     */
    @JvmField @Volatile public var calls: ((Context, String) -> Boolean)? = null

    /** Null before the SDK starts. */
    public val engine: Deferred<PushEngine>? get() = Push.runtime?.ready

    public fun icon(context: Context): Int = NotificationDrawer.icon(context)

    /** Blocks while it downloads it. */
    public fun picture(context: Context, address: String): Bitmap? = MediaLoader.icon(context, address)

    public fun warn(line: String) { PushLog.warn(line) }
}
