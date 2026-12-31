package pushroute

import pushroute.core.InternalPushApi
import pushroute.core.fieldsOf
import pushroute.core.list
import pushroute.core.long
import pushroute.core.matching
import pushroute.core.shown

/** What a locked phone shows of a notification. */
public enum class PushVisibility {
    /** All of it. */
    PUBLIC,

    /** That there is one, or [PushLook.publicText]. What Android does if nobody says. */
    PRIVATE,

    /** Nothing. */
    SECRET,
}

/**
 * What a message says about how Android shows it, for an app that draws its own notifications. The SDK
 * does all of it in the ones that it draws. What the message does not say is null, false or empty.
 */
public class PushLook internal constructor(
    public val visibility: PushVisibility,
    /** What a locked phone shows instead of the texts, with [PushVisibility.PRIVATE]. */
    public val publicText: String?,
    /** A swipe does not take it away, nor a tap. From Android 14 on a person may, with the phone unlocked. */
    public val ongoing: Boolean,
    /** It leaves the screen by itself after this long (Android 8 and later). */
    public val timeoutSeconds: Long?,
    /** Not on the watch. */
    public val localOnly: Boolean,
    /** The moment it shows, in seconds since 1970. */
    public val eventAt: Long?,
    /** Shown as a list once it is opened up. */
    public val lines: List<String>,
    /** The name of a drawable of the app, for the status bar. */
    public val smallIcon: String?,
    /** What a screen reader says when it arrives. */
    public val ticker: String?,
    /** Milliseconds: wait, vibrate, wait... Only Android 7.1 and older: after it, the channel decides. */
    public val vibration: List<Long>,
    /** The colour of the light, as in "#3366CC". Only Android 7.1 and older. */
    public val light: String?,
) {
    /** With the names of the payload, and only what is said. */
    @InternalPushApi
    public fun fields(): Map<String, Any?> = fieldsOf(
        "visibility" to visibility.takeIf { it != PushVisibility.PRIVATE }?.name?.lowercase(), "publicText" to publicText,
        "ongoing" to ongoing.takeIf { it }, "timeout" to timeoutSeconds, "localOnly" to localOnly.takeIf { it }, "eventAt" to eventAt,
        "lines" to lines.ifEmpty { null }, "smallIcon" to smallIcon, "ticker" to ticker, "vibration" to vibration.ifEmpty { null }, "light" to light,
    )

    internal companion object {
        private val drawable = Regex("[A-Za-z0-9_]{1,64}")
        private const val MAX_TEXT = 200
        private const val MAX_LINE = 100
        private const val MAX_LINES = 7
        private const val MAX_TIMEOUT = 2_419_200L
        private const val MAX_VIBRATION = 20
        private const val MAX_WAIT = 10_000L
        /** The year 2100: a larger one is not in seconds. */
        private const val LAST_MOMENT = 4_102_444_800L

        fun read(push: Map<String, Any?>): PushLook {
            val pattern = push.list("vibration")
            return PushLook(
                // One of a later platform hides it: it may ask for less than all to be seen.
                visibility = when (push["visibility"]) {
                    "public" -> PushVisibility.PUBLIC
                    "secret" -> PushVisibility.SECRET
                    else -> PushVisibility.PRIVATE
                },
                publicText = push.shown("publicText", MAX_TEXT),
                ongoing = push["ongoing"] == true,
                timeoutSeconds = push.long("timeout")?.takeIf { it in 1..MAX_TIMEOUT },
                localOnly = push["localOnly"] == true,
                eventAt = push.long("eventAt")?.takeIf { it in 0 until LAST_MOMENT },
                lines = push.list("lines").filterIsInstance<String>().filter(String::isNotBlank).take(MAX_LINES).map { it.take(MAX_LINE) },
                smallIcon = push.matching("smallIcon", drawable),
                ticker = push.shown("ticker", MAX_TEXT),
                // Half a pattern would be another one.
                vibration = pattern.filterIsInstance<Long>().takeIf { it.size == pattern.size && it.size in 2..MAX_VIBRATION && it.all { time -> time in 0..MAX_WAIT } }.orEmpty(),
                light = push.matching("light", PushNotification.rgb),
            )
        }
    }
}
