package pushroute

import pushroute.core.InternalPushApi
import pushroute.core.Json
import pushroute.core.list
import pushroute.core.long
import pushroute.core.matching
import pushroute.core.objects
import pushroute.core.shown
import pushroute.core.string

/** One of the buttons under a notification. */
public class PushButton @JvmOverloads constructor(
    public val id: String,
    public val text: String,
    /** Never with [reply]. */
    public val url: String?,
    /** The button asks for a text, which the app gets in its click listener. */
    public val reply: Boolean = false,
    /** What the empty field of a [reply] says. */
    public val placeholder: String? = null,
    /** What it does cannot be undone. Android has no look for it, so it only tells the app. */
    public val destructive: Boolean = false,
    /** The name of a drawable of the app. */
    public val icon: String? = null,
)

/**
 * A message as it reached the device. Everything but [messageId] may be missing.
 * Keys the SDK does not know are ignored, and a key with the wrong kind of value
 * counts as missing: no payload can make the SDK throw.
 */
public class PushNotification internal constructor(
    public val messageId: String,
    public val title: String?,
    public val body: String?,
    public val subtitle: String?,
    public val url: String?,
    /** The message's own data. A value that was not a text comes as its JSON. */
    public val data: Map<String, String>,
    public val image: String?,
    public val buttons: List<PushButton>,
    public val group: String?,
    public val channel: String?,
    /** Null and "default" are the default sound; "none" is no sound; anything else names a sound of the app. */
    public val sound: String?,
    public val badge: Int?,
    public val collapseId: String?,
    /** Sent to be handed to the app, with nothing to show. */
    public val silent: Boolean,
    /** The server asked this device to confirm the arrival. */
    public val receipt: Boolean,
    /** An MP4. Android plays none inside a notification: it shows [image] with a play mark, and the tap opens it. */
    public val video: String? = null,
    /** The small picture beside the texts: an avatar, a crest. */
    public val largeIcon: String? = null,
    /** The accent of the notification, as in "#3366CC". */
    public val color: String? = null,
    /** The rest of how Android shows it. */
    public val look: PushLook = PushLook.read(emptyMap()),
    /** 2 to 5 pictures to go through inside the notification, or none. */
    public val carousel: List<PushPicture> = emptyList(),
    /** Who writes, in a message of a chat. */
    public val conversation: PushConversation? = null,
) {
    /**
     * A later message with the same one takes the place of this one on the screen. The messages of a conversation
     * share it, and each goes under the one before.
     */
    public val tag: String get() {
        // The platform sends the id of the message when it was given none.
        val own = collapseId?.takeIf { it != messageId }
        return own ?: conversation?.let { "pushroute.conversation.${it.id}" } ?: messageId
    }

    /** True when there is a notification to draw. */
    public val isVisible: Boolean get() = !silent && (title != null || body != null)

    /** As one text, to travel inside the intent of a notification. */
    @InternalPushApi
    public fun toJson(): String = Json.write(
        mapOf(
            "id" to messageId, "title" to title, "body" to body, "subtitle" to subtitle, "url" to url, "data" to data,
            "image" to image, "buttons" to buttons.map { mapOf("id" to it.id, "text" to it.text, "url" to it.url, "reply" to it.reply, "placeholder" to it.placeholder, "destructive" to it.destructive, "icon" to it.icon) },
            "group" to group, "channel" to channel, "sound" to sound, "badge" to badge, "collapseId" to collapseId,
            "silent" to silent, "receipt" to receipt, "video" to video, "largeIcon" to largeIcon, "color" to color,
            "carousel" to carousel.map { it.fields() }, "conversation" to conversation?.fields(),
        ) + look.fields(),
    )

    public companion object {
        private val id = Regex("[A-Za-z0-9_-]{1,64}")
        private val drawable = Regex("[A-Za-z0-9_.-]{1,64}")
        internal val rgb = Regex("#[0-9A-Fa-f]{6}")
        private val scheme = Regex("([A-Za-z][A-Za-z0-9+.-]*):.*")

        /**
         * A link with one of these could run code, read a file of the app or start a screen
         * that is not exported, and `http` goes in the clear. The server refuses them; a message may come from an older one.
         */
        private val dangerous = setOf("http", "javascript", "data", "file", "content", "intent", "android-app", "blob", "about")

        /** The data of a Firebase message. Null when it is not a message of this platform. */
        @JvmStatic
        public fun parse(data: Map<String, String>): PushNotification? = parse(data) { _, _ -> null }

        /** [say] answers the text that the app has for a key, with its arguments, or null: then the one of the message stays. */
        @InternalPushApi
        public fun parse(data: Map<String, String>, say: (String, List<String>) -> String?): PushNotification? {
            // Firebase carries 4 KB: far more than that is no message, and reading it could end the memory.
            val push = data["push"]?.takeIf { it.length <= MAX_PAYLOAD }?.let(Json::parseObject) ?: return null
            return read(
                push,
                title = own(push, "title", say) ?: data["title"], body = own(push, "body", say) ?: data["body"],
                subtitle = own(push, "subtitle", say) ?: data["subtitle"], sound = data["sound"],
                badge = data["badge"]?.trim()?.toIntOrNull(), collapseId = data["collapseId"],
                silent = data["silent"]?.trim().equals("true", ignoreCase = true),
            )
        }

        private fun own(push: Map<String, Any?>, text: String, say: (String, List<String>) -> String?): String? {
            val key = push.string("${text}Key").filled()?.takeIf { it.length <= MAX_KEY } ?: return null
            val args = push.list("${text}Args")
            // With one missing, the rest would go in the place of another.
            return if (args.size <= MAX_ARGS && args.all { it is String }) say(key, args.map { it as String }).filled() else null
        }

        /** What [toJson] wrote. */
        @InternalPushApi
        public fun fromJson(text: String): PushNotification? {
            val all = Json.parseObject(text) ?: return null
            return read(
                all,
                title = all.string("title"), body = all.string("body"), subtitle = all.string("subtitle"),
                sound = all.string("sound"), badge = all.long("badge")?.toInt(), collapseId = all.string("collapseId"),
                silent = all["silent"] == true,
            )
        }

        private fun read(
            push: Map<String, Any?>, title: String?, body: String?, subtitle: String?, sound: String?, badge: Int?, collapseId: String?, silent: Boolean,
        ): PushNotification? {
            val messageId = push.matching("id", id) ?: return null
            return PushNotification(
                messageId = messageId,
                title = title.shown(), body = body.shown(), subtitle = subtitle.shown(),
                url = link(push["url"]),
                data = Json.asObject(push["data"])?.let(::texts).orEmpty(),
                // Only over TLS: the picture is fetched by the SDK itself.
                image = secure(push["image"]), video = secure(push["video"]), largeIcon = secure(push["largeIcon"]),
                color = push.matching("color", rgb),
                // Two with one id could not be told apart, here nor by the app.
                buttons = push.objects("buttons").mapNotNull(::button).distinctBy { it.id }.take(MAX_BUTTONS),
                group = push.string("group").filled(), channel = push.string("channel").filled(),
                sound = sound.filled(), badge = badge?.takeIf { it in 0..MAX_BADGE }, collapseId = collapseId.filled(),
                silent = silent,
                // Only a plain true: a text or a number here is a server this SDK does not know.
                receipt = push["receipt"] == true,
                look = PushLook.read(push),
                carousel = readCarousel(push), conversation = readConversation(push["conversation"]),
            )
        }

        private fun String?.filled(): String? = this?.takeIf { it.isNotBlank() }

        /** A text to draw: the system shows much less than this, and refuses a notification that is too large. */
        private fun String?.shown(): String? = filled()?.take(MAX_TEXT)

        internal fun secure(value: Any?): String? =
            (value as? String)?.takeIf { it.startsWith("https://", ignoreCase = true) && it.length <= MAX_URL && it.none(::isBreak) }

        /** Null for a link that nobody should follow, so that the app does not get it either. */
        internal fun link(value: Any?): String? {
            val url = (value as? String).filled()?.takeIf { it.length <= MAX_URL } ?: return null
            // Some readers of links skip these, and "java\nscript:" becomes something else.
            if (url.any(::isBreak)) return null
            return url.takeUnless { scheme.matchEntire(it)?.groupValues?.get(1)?.lowercase() in dangerous }
        }

        private fun isBreak(c: Char): Boolean = c.isWhitespace() || c.isISOControl()

        private fun button(fields: Map<String, Any?>): PushButton? {
            val buttonId = fields.matching("id", id) ?: return null
            val text = fields.shown("text", MAX_TEXT) ?: return null
            val reply = fields["reply"] == true
            return PushButton(
                buttonId, text, if (reply) null else link(fields["url"]), reply,
                placeholder = if (reply) fields.shown("placeholder", MAX_PLACEHOLDER) else null,
                destructive = fields["destructive"] == true,
                icon = fields.matching("icon", drawable),
            )
        }

        private fun texts(fields: Map<String, Any?>): Map<String, String> {
            val result = LinkedHashMap<String, String>()
            for ((key, value) in fields) {
                if (value == null) continue
                result[key] = value as? String ?: Json.write(value)
            }
            return result
        }

        private const val MAX_KEY = 128
        private const val MAX_ARGS = 10
        private const val MAX_URL = 2_048
        private const val MAX_PAYLOAD = 64 * 1024
        private const val MAX_TEXT = 4_096
        private const val MAX_PLACEHOLDER = 100
        private const val MAX_BUTTONS = 3
        private const val MAX_BADGE = 99_999
    }
}
