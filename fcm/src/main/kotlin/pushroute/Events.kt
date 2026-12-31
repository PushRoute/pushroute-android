package pushroute

/** Somebody tapped a notification, or one of its buttons. */
public class ClickEvent internal constructor(
    public val notification: PushNotification,
    /** The button tapped, or null for the notification itself. */
    public val button: PushButton?,
    /** What the person wrote, for a button that asks for a text. It goes to the app and nowhere else. */
    public val replyText: String? = null,
    /** The picture of the carousel that was tapped. Null when it was the notification itself, or a button. */
    public val picture: PushPicture? = null,
) {
    /** The id of [button]. */
    public val buttonId: String? get() = button?.id
    public val messageId: String get() = notification.messageId
    public val data: Map<String, String> get() = notification.data
    /**
     * Where the tap leads: the link of the button, or the one of the message for a tap on the
     * notification, or of the picture of a carousel. Null for a button with no link, which only answers; the link of the
     * message is still in [notification].
     */
    public val url: String? get() = if (button != null) button.url else picture?.url ?: notification.url
}

/**
 * Called on the main thread. Maybe with no screen of the app open, for a button that
 * only answers or a reply: Android lets no screen be opened from there.
 */
public fun interface ClickListener {
    public fun onClick(event: ClickEvent)
}

/** A message arrived while the app is on the screen. */
public class ForegroundEvent internal constructor(
    public val notification: PushNotification,
    private val show: (PushNotification) -> Unit,
) {
    private var prevented = false
    private var returned = false
    private var shown = false

    /** The notification is not drawn, unless [display] is called, now or later. */
    public fun preventDefault() {
        synchronized(this) { prevented = true }
    }

    /** The same as [preventDefault], with the name it has in the SDK for iOS. */
    public fun suppress(): Unit = preventDefault()

    /** Draws it after all. Once: a second call does nothing. */
    public fun display() {
        synchronized(this) {
            prevented = false
            // Still inside the listeners: it is drawn when they return.
            if (!returned || shown) return
            shown = true
        }
        show(notification)
    }

    /** The listeners have returned. True if the notification is to be drawn now. */
    internal fun settle(): Boolean = synchronized(this) {
        returned = true
        if (!prevented) shown = true
        !prevented
    }
}

/** Called on a background thread, the one the message arrived on: return soon. */
public fun interface ForegroundListener {
    public fun onForeground(event: ForegroundEvent)
}

/**
 * A message with nothing to show. Called on a background thread, maybe with no
 * screen of the app open: the system gives a few seconds, so start longer work elsewhere.
 */
public fun interface SilentListener {
    public fun onSilent(notification: PushNotification)
}

/** Asked on the main thread before a message shows inside the app. */
public fun interface InAppDisplayListener {
    /**
     * False holds it back: it does not count as shown, and may come up again the next time that
     * what it waits for happens.
     */
    public fun shouldShow(message: InAppMessage): Boolean
}

/** Called on the main thread. */
public fun interface InAppButtonListener {
    public fun onButton(event: InAppButtonEvent)
}

/** Called on the main thread. */
public fun interface PermissionCallback {
    public fun onResult(granted: Boolean)
}

/** Called on the main thread. */
public fun interface StateListener {
    public fun onState(state: PushState)
}

/** Called on the main thread. */
public fun interface RefusalListener {
    public fun onRefused(change: RefusedChange)
}

/** Called on the main thread, once. */
public fun interface SyncedCallback {
    /** True when the server has everything asked for before the call; see `Push.synced`. */
    public fun onSynced(synced: Boolean)
}

/** Called on the main thread, once. */
public fun interface DeviceIdCallback {
    public fun onDeviceId(deviceId: String)
}

/** Called on the thread that writes the line: return soon. */
public fun interface LogListener {
    public fun onLog(level: LogLevel, message: String)
}
