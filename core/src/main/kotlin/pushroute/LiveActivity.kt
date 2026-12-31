package pushroute

import pushroute.core.Json
import pushroute.core.long
import pushroute.core.matching
import pushroute.core.objects
import pushroute.core.shown
import pushroute.core.string

/** The bar of a [LiveActivity]: [value] of [max]. */
public class LiveActivityProgress internal constructor(
    public val value: Int,
    public val max: Int,
    /** Something is under way, and nobody knows how much is left. */
    public val isIndeterminate: Boolean,
)

/** One of the buttons of a [LiveActivity], which opens [url]. */
public class LiveActivityButton internal constructor(
    public val text: String,
    public val url: String,
)

/**
 * Something under way that the backend of the app changes by push, as a match, an order or a trip: how it is now.
 * The SDK shows it as a notification that stays.
 */
public class LiveActivity internal constructor(
    /** The id the backend gave it. */
    public val id: String,
    /** The name of its type, as in `Push.Activities.follow`. */
    public val type: String,
    /** What does not change, as the backend wrote it. Numbers are [Long] or [Double], objects [Map] and arrays [List]. */
    public val attributes: Map<String, Any?>,
    /** What changes: the `contentState` of the backend. */
    public val contentState: Map<String, Any?>,
    /** Seconds since 1970, of this change. */
    public val timestamp: Long,
    public val title: String,
    public val text: String?,
    /** For the chip of the status bar, as "2 - 1". */
    public val shortText: String?,
    public val progress: LiveActivityProgress?,
    public val largeIcon: String?,
    /** As in "#3366CC". */
    public val color: String?,
    /** What a tap opens. Null: the app. */
    public val url: String?,
    public val buttons: List<LiveActivityButton>,
    /** The channel the backend asked for. */
    public val channel: String?,
    /** It is over: this is the last thing it shows. */
    public val isEnded: Boolean,
    /** The backend said that what it shows is out of date by now. */
    public val isStale: Boolean,
) {
    internal companion object {
        private val name = Regex("[A-Za-z0-9_-]{1,64}")
        private const val MAX_BUTTONS = 2
        private const val MAX_TEXT = 4_096
        private const val MAX_TYPE = 128

        fun isId(id: String): Boolean = name.matches(id)

        fun isType(type: String): Boolean = type.isNotBlank() && type.length <= MAX_TYPE

        /** Null for what cannot be shown. Whatever else is wrong in it is left out. */
        fun of(id: String, fields: Map<String, Any?>, isEnded: Boolean, isStale: Boolean): LiveActivity? {
            val look = Json.asObject(fields["android"]) ?: return null
            val bar = Json.asObject(look["progress"])
            val max = (bar?.long("max") ?: 100).coerceIn(1, 1_000_000).toInt()
            return LiveActivity(
                id = id, type = fields.string("type")?.takeIf(::isType) ?: return null,
                attributes = Json.asObject(fields["attributes"]).orEmpty(), contentState = Json.asObject(fields["state"]).orEmpty(),
                timestamp = fields.long("timestamp") ?: return null,
                title = look.shown("title", MAX_TEXT) ?: return null, text = look.shown("text", MAX_TEXT), shortText = look.shown("shortText", MAX_TEXT),
                progress = bar?.let { LiveActivityProgress((it.long("value") ?: 0).coerceIn(0, max.toLong()).toInt(), max, it["indeterminate"] == true) },
                largeIcon = PushNotification.secure(look["largeIcon"]), color = look.matching("color", PushNotification.rgb), url = PushNotification.link(look["url"]),
                buttons = look.objects("buttons").mapNotNull { button ->
                    LiveActivityButton(button.shown("text", MAX_TEXT) ?: return@mapNotNull null, PushNotification.link(button["url"]) ?: return@mapNotNull null)
                }.take(MAX_BUTTONS),
                channel = look.shown("channel", MAX_TEXT), isEnded = isEnded, isStale = isStale,
            )
        }
    }
}
