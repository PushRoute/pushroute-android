package pushroute

/** A message shown inside the app, as the app sees it. */
public class InAppMessage internal constructor(
    public val id: String,
    public val form: Form,
    /** Never empty, but when it [asksForReview]. */
    public val title: String,
    public val body: String,
    public val buttons: List<InAppButton>,
    /** The event it was waiting for, given to `Push.InApp.trigger`. Null: it shows when the app opens. */
    public val event: String?,
    /** Somebody tries it on this phone, from the console. */
    public val isTest: Boolean,
    /**
     * Nothing of ours shows: Google Play is asked for its card to review the app, and decides whether it does. Then there are no texts nor
     * buttons, and [form] is [Form.CARD].
     */
    public val asksForReview: Boolean,
) {
    public enum class Form {
        /** At one edge of the screen: the app goes on behind it. */
        BANNER,
        /** In the centre, over the app. */
        CARD,
        /** The whole screen. */
        FULL,
    }

    override fun toString(): String = "InAppMessage($id, $form)"
}

/** A button of an [InAppMessage]. Every button closes the message; [action] says what else it does. */
public class InAppButton internal constructor(
    public val id: String,
    public val text: String,
    public val action: Action,
    /** Only of [Action.LINK]. */
    public val url: String?,
) {
    public enum class Action {
        /** Only closes the message, as every button does. */
        CLOSE,
        /** Opens [url]. */
        LINK,
        /** Shows the system's question about notifications. */
        PERMISSION,
    }

    override fun toString(): String = "InAppButton($id, $action)"
}

/**
 * A button of a message inside the app was pressed. The message closes, and the SDK does what
 * the button says unless a listener calls [preventDefault] before it returns.
 */
public class InAppButtonEvent internal constructor(public val message: InAppMessage, public val button: InAppButton) {
    @Volatile internal var prevented = false
        private set

    /** The app does what the button says, in its own way: the SDK opens no link and asks for nothing. */
    public fun preventDefault() { prevented = true }
}
