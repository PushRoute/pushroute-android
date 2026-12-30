package pushroute

/** What an app may choose when it calls [Push.initialize]. */
public class PushOptions @JvmOverloads constructor(
    /**
     * True: Firebase is not asked for a push token, and the server gets none, until
     * notifications are allowed. The device registers all the same, as one that
     * cannot be sent to. A token already registered stays if the person changes
     * their mind later.
     */
    public val tokenOnlyWhenAllowed: Boolean = false,
    /**
     * True: a tap opens the link of the message or of the button by itself, or the video if
     * there is no link. False: it opens the app, and the click listener does the rest. The
     * entry `pushroute.open_urls` of the manifest, set to false, says the same, whatever is given here.
     * It is kept for the next start, and counts at once also when the SDK had started from the manifest.
     */
    public val opensLinks: Boolean = true,
)
