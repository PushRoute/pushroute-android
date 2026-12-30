package pushroute

import android.content.Context
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import pushroute.core.Inbox

/**
 * Receives the messages and the new tokens. The manifest of the library declares
 * it; an app with a messaging service of its own removes it there and calls
 * [PushFcm] from that one.
 */
public class PushMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        Push.startFromManifest(this)
        PushFcm.onNewToken()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        PushFcm.onMessageReceived(this, message)
    }
}

/** For an app that has its own `FirebaseMessagingService`: Android delivers to one only. */
public object PushFcm {
    /** Call it from `onNewToken`. The SDK asks Firebase for the token itself. */
    @JvmStatic
    public fun onNewToken() {
        Push.refresh()
    }

    /**
     * The same, with the token Firebase gives `onNewToken`: the SDK does not need it, and takes it so
     * that `onNewToken(token)` can be passed on as it comes.
     */
    @JvmStatic
    @Suppress("UNUSED_PARAMETER")
    public fun onNewToken(token: String) {
        Push.refresh()
    }

    /**
     * Call it from `onMessageReceived`, on the thread it was called on. False when
     * the message is not one of this platform, and so is the app's to handle.
     */
    @JvmStatic
    public fun onMessageReceived(context: Context, message: RemoteMessage): Boolean =
        Receiver.handle(context.applicationContext, message.data, message.sentTime, message.ttl)
}

internal object Receiver {
    /** [sentAt] in milliseconds and [life] in seconds, as Firebase gives them. Blocks while it draws. */
    fun handle(app: Context, data: Map<String, String>, sentAt: Long, life: Int): Boolean {
        // Nothing here may end the process: a message is not worth a crash of the app.
        return try {
            // Only one of ours makes the SDK start: the app's own messages cost it nothing.
            if (Push.runtime == null && PushNotification.parse(data) != null) Push.startFromManifest(app)
            arrived(app, data, sentAt, life)
        } catch (error: RuntimeException) {
            PushLog.error("a message could not be handled: ${error.javaClass.simpleName}")
            true
        }
    }

    private fun arrived(app: Context, data: Map<String, String>, sentAt: Long, life: Int): Boolean {
        val start = System.nanoTime()
        val notification = PushNotification.parse(data) ?: return false
        val runtime = Push.runtime
        if (runtime == null) PushLog.warn("a message arrived before Push.initialize: call it in Application.onCreate")
        val inbox = runtime?.inbox ?: Inbox(File(Runtime.folder(app), "seen"))
        if (!inbox.accept(notification, sentAt, life)) {
            PushLog.debug("message ${notification.messageId} came again or too late: not shown")
            return true
        }

        // Meanwhile, not after: fetching a picture can take most of the time the system gives.
        val receipt = runtime?.countArrival(notification)

        when {
            // Somebody tries a message inside the app on this phone. It is for the SDK alone.
            !notification.isVisible && InAppScreen.REFRESH in notification.data -> Push.InApp.refresh()
            !notification.isVisible -> Push.Notifications.arrivedSilent(notification)
            runtime?.isForeground == true && Push.Notifications.hasForegroundListeners -> {
                val event = ForegroundEvent(notification) { late -> runtime.scope.launch(Dispatchers.IO) { NotificationDrawer.show(app, late) } }
                Push.Notifications.arrivedInForeground(event)
                if (event.settle()) NotificationDrawer.show(app, notification)
            }
            else -> NotificationDrawer.show(app, notification)
        }

        // The process may be stopped as soon as this returns.
        val left = TOTAL_WAIT - (System.nanoTime() - start) / 1_000_000
        if (receipt != null) runBlocking { withTimeoutOrNull(left.coerceIn(0, RECEIPT_WAIT)) { receipt.join() } }
        return true
    }

    private const val RECEIPT_WAIT = 5_000L
    /** With the pictures: Android 6 gives a message 10 seconds, and later versions 20. */
    private const val TOTAL_WAIT = 9_000L
}
