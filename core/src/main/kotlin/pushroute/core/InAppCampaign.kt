package pushroute.core

import java.io.File
import pushroute.InAppButton
import pushroute.InAppMessage
import pushroute.PushNotification

/**
 * A message shown inside the app, as the server describes it. The description is data: the SDK
 * draws it, and nothing of it runs.
 *
 * What this version does not know how to draw is not one: a form or an action of a later server
 * makes the whole message be left out, and never the others.
 */
@InternalPushApi
public class InAppCampaign private constructor(
    /** As it came, to be kept. */
    internal val fields: Map<String, Any?>,
    public val message: InAppMessage,
    /** Says to the server that it gave the message to this device. It goes with what is counted. */
    internal val ticket: String,
    /** Of a banner. */
    public val atBottom: Boolean,
    public val image: String?,
    /** Null: the picture only decorates. */
    public val imageAlt: String?,
    public val light: Palette,
    public val dark: Palette,
    internal val after: Long,
    internal val priority: Long,
    internal val startsAt: Long?,
    internal val endsAt: Long?,
    internal val times: Long,
    internal val hoursApart: Long,
    /** Somebody tries it on this phone since then: it shows at once, once, and counts nothing. */
    internal val test: Long?,
) {
    /** Each a colour as Android takes it, with no transparency. */
    public class Palette internal constructor(public val background: Int, public val text: Int, public val button: Int, public val buttonText: Int)

    public val id: String get() = message.id
    /** Under which it is remembered here. */
    internal val key: String get() = if (test == null) id else "$id@$test"
    internal val asksForPermission: Boolean get() = message.buttons.any { it.action == InAppButton.Action.PERMISSION }

    override fun equals(other: Any?): Boolean = other is InAppCampaign && other.fields == fields
    override fun hashCode(): Int = fields.hashCode()

    internal companion object {
        /** Far more than the server takes. */
        private const val MAX_TEXT = 16 * 1024

        fun of(value: Any?): InAppCampaign? {
            val fields = Json.asObject(value) ?: return null
            fun text(key: String): String? = fields.string(key)?.takeIf { it.length <= MAX_TEXT }
            fun number(key: String, default: Long?, range: LongRange): Long? = (fields[key] as? Number)?.toLong()?.coerceIn(range) ?: default
            // The window of the store: the rest of the fields come with nothing in them.
            val isReview = fields["form"] == "review"
            val form = when (fields["form"]) {
                "banner" -> InAppMessage.Form.BANNER
                "card", "review" -> InAppMessage.Form.CARD
                "full" -> InAppMessage.Form.FULL
                else -> return null
            }
            val atBottom = when (if ("position" in fields) fields["position"] else "top") {
                "top" -> false
                "bottom" -> true
                else -> return null
            }
            val event = if ("event" in fields) fields.matching("event", PushEngine.messageIds) ?: return null else null
            val buttons = fields.list("buttons").map { button(it) ?: return null }
            if (buttons.size > 2 || buttons.distinctBy { it.id }.size != buttons.size) return null
            val test = number("test", null, 0L..100_000_000_000)
            return InAppCampaign(
                fields,
                InAppMessage(
                    fields.matching("id", PushEngine.messageIds) ?: return null, form,
                    text("title")?.takeIf { it.isNotEmpty() || isReview } ?: return null, text("body") ?: return null, buttons, event, test != null, isReview,
                ),
                ticket = fields.matching("ticket", PushEngine.messageIds) ?: return null,
                atBottom = atBottom,
                // Without its picture it still says what it says.
                image = PushNotification.secure(fields["image"]), imageAlt = text("imageAlt")?.takeIf(String::isNotBlank),
                light = palette(fields["light"]) ?: return null, dark = palette(fields["dark"]) ?: return null,
                after = number("after", 0, 0L..3_600)!!, priority = number("priority", 5, 0L..100)!!,
                startsAt = number("startsAt", null, 0L..Long.MAX_VALUE), endsAt = number("endsAt", null, 0L..Long.MAX_VALUE),
                times = number("times", 1, 1L..1_000)!!, hoursApart = number("hoursApart", 0, 0L..24 * 365)!!, test = test,
            )
        }

        private fun button(value: Any?): InAppButton? {
            val fields = Json.asObject(value) ?: return null
            val action = when (fields["action"]) {
                "close" -> InAppButton.Action.CLOSE
                "link" -> InAppButton.Action.LINK
                "permission" -> InAppButton.Action.PERMISSION
                else -> return null
            }
            val url = if (action == InAppButton.Action.LINK) PushNotification.link(fields["url"]) ?: return null else null
            return InAppButton(
                fields.matching("id", PushEngine.messageIds) ?: return null,
                fields.string("text")?.takeIf { it.isNotEmpty() && it.length <= MAX_TEXT } ?: return null, action, url,
            )
        }

        private fun palette(value: Any?): Palette? {
            val fields = Json.asObject(value) ?: return null
            fun part(key: String): Int? = fields.matching(key, PushNotification.rgb)?.let { it.drop(1).toInt(16) or (0xFF shl 24) }
            return Palette(part("background") ?: return null, part("text") ?: return null, part("button") ?: return null, part("buttonText") ?: return null)
        }
    }
}

/** What the server answers to `GET in-app`. */
internal class InAppAnswer(
    val campaigns: List<InAppCampaign> = emptyList(),
    /** Null: the app has none, and it is not asked again until it says otherwise. In seconds. */
    val refreshAfter: Long? = null,
) {
    companion object {
        /** Null when the answer is of something in between. */
        fun of(body: String): InAppAnswer? {
            if (body.length > 1 shl 20) return null
            val fields = Json.parseObject(body) ?: return null
            val list = fields["campaigns"] as? List<*> ?: return null
            return InAppAnswer(list.take(50).mapNotNull(InAppCampaign::of), refreshAfter(fields))
        }

        /** Also of the answers about the device, under `inApp`. */
        fun refreshAfter(fields: Map<String, Any?>?): Long? = (fields?.get("refreshAfter") as? Number)?.toLong()?.coerceIn(60, 86_400)
    }
}

/** What the server is told that happened with a message. */
@InternalPushApi
@ConsistentCopyVisibility
public data class InAppReport internal constructor(val campaign: String, val ticket: String, val event: String, val button: String?)

/**
 * The messages that the server gave this device, and what was shown of them, in a file. It
 * decides nothing of when: that is [InAppCenter]. The constructor reads the disk.
 */
@InternalPushApi
public class InAppStore(
    private val file: File,
    /** Seconds since 1970. */
    private val now: () -> Long = { System.currentTimeMillis() / 1_000 },
) {
    private class Past(val times: Long, val last: Long, val said: Set<String>)

    private var campaigns: List<InAppCampaign> = emptyList()
    private var fetchedAt = 0L
    private var refreshAfter: Long? = null
    /** Whose the messages are: their texts may name them. */
    private var person: String? = null
    private val past = LinkedHashMap<String, Past>()

    private companion object {
        /** When any message asked for a review. No id has a `#`. */
        private const val REVIEW = "#review"
    }

    /** Asked for whatever the last answer said. */
    private var wanted = false
    /** Something changed that the server may judge by, as a tag. */
    private var stale = false
    /** Grows when what an answer on its way says is no longer of who uses the app. */
    private var generation = 0
    private var dirty = false

    /** Told, on any thread, when there are other messages. */
    @Volatile public var onChange: (() -> Unit)? = null
    /** Told, on any thread, when somebody else uses the app. */
    @Volatile public var onAnotherPerson: (() -> Unit)? = null

    /**
     * How many times somebody else began to use the app, in this run. Who hears of it on another thread compares it with
     * what it has already seen: a notice of a change it caught up with is old news, and would take away what is already
     * for the one who came.
     */
    @Volatile public var personChanges: Int = 0
        private set

    init {
        val all = file.textOrNull()?.let(Json::parseObject)
        if (all != null) {
            campaigns = all.list("campaigns").mapNotNull(InAppCampaign::of)
            fetchedAt = all.long("fetchedAt") ?: 0
            refreshAfter = InAppAnswer.refreshAfter(all)
            person = all.string("person")
            for ((key, value) in Json.asObject(all["past"]).orEmpty()) {
                val one = Json.asObject(value) ?: continue
                past[key] = Past(one.long("times") ?: 0, one.long("last") ?: 0, one.strings("said"))
            }
        }
    }

    // What the server says

    /** The answers about the device say whether the app has any. */
    internal fun heard(refreshAfter: Long?): Unit = tellingChange {
        if (this.refreshAfter != refreshAfter) dirty = true
        this.refreshAfter = refreshAfter
        if (refreshAfter == null) put(emptyList())
    }

    @Synchronized public fun want() { wanted = true }

    @Synchronized internal fun judgedAgain() { stale = true }

    /** Which answer to wait for, or null when it is not time to ask. */
    @Synchronized internal fun turnToAsk(): Int? {
        if (wanted) return generation
        val after = refreshAfter ?: return null
        val age = now() - fetchedAt
        return if (age in 0 until after && !(stale && age >= 60)) null else generation
    }

    internal fun take(answer: InAppAnswer, asked: Int): Unit = tellingChange {
        if (asked != generation) return@tellingChange
        wanted = false
        stale = false
        refreshAfter = answer.refreshAfter
        fetchedAt = now()
        put(answer.campaigns)
        dirty = true
    }

    /** Who uses the app now. If it is another, what was for the last one goes, and is asked again. */
    internal fun use(person: String?) {
        var another = false
        tellingChange {
            if (this.person == person) return@tellingChange
            another = true
            personChanges++
            this.person = person
            generation++
            if (refreshAfter != null) wanted = true
            put(emptyList())
            dirty = true
        }
        if (another) onAnotherPerson?.invoke()
    }

    internal fun forget(): Unit = tellingChange {
        generation++
        wanted = false
        stale = false
        refreshAfter = null
        fetchedAt = 0
        past.clear()
        put(emptyList())
        dirty = true
    }

    private var changed = false

    private fun put(new: List<InAppCampaign>) {
        if (new == campaigns) return
        campaigns = new
        dirty = true
        changed = true
    }

    private fun tellingChange(body: () -> Unit) {
        val tells = synchronized(this) {
            body()
            changed.also { changed = false }
        }
        if (tells) onChange?.invoke()
    }

    // What may show

    internal val all: List<InAppCampaign> @Synchronized get() = campaigns

    /** Whether this phone may show it now, by its dates and by what it showed before. */
    @Synchronized internal fun isDue(campaign: InAppCampaign): Boolean {
        val now = now()
        val before = past[campaign.key]?.takeIf { it.times > 0 }
        if (campaign.test != null) return before == null
        if (campaign.startsAt != null && now < campaign.startsAt || campaign.endsAt != null && now >= campaign.endsAt) return false
        // Whichever message it was that asked.
        val asked = past[REVIEW]?.takeIf { campaign.message.asksForReview }
        if (asked != null && now - asked.last in 0 until campaign.hoursApart * 3_600) return false
        if (before == null) return true
        // A clock that was set back does not hide it for ever.
        val since = now - before.last
        return before.times < campaign.times && (since < 0 || since >= campaign.hoursApart * 3_600)
    }

    @Synchronized internal fun shown(campaign: InAppCampaign) {
        val now = now()
        // As long as the server remembers a device.
        past.values.removeAll { now - it.last >= 400L * 86_400 }
        val before = past[campaign.key]
        past[campaign.key] = Past((before?.times ?: 0) + 1, now, before?.said.orEmpty())
        if (campaign.message.asksForReview && campaign.test == null) past[REVIEW] = Past(1, now, emptySet())
        dirty = true
    }

    /** What to tell the server of it, or null when it knows already. */
    @Synchronized internal fun report(campaign: InAppCampaign, event: String, button: String? = null): InAppReport? {
        if (campaign.test != null) return null
        val what = if (button == null) event else "$event.$button"
        val before = past[campaign.key] ?: Past(0, now(), emptySet())
        // The server counts a review once too, and has to know when the last one was.
        if (what in before.said && !campaign.message.asksForReview) return null
        past[campaign.key] = Past(before.times, before.last, before.said + what)
        dirty = true
        return InAppReport(campaign.id, campaign.ticket, event, button)
    }

    /** Writes the file, whole or not at all, if there is something new. Never on the main thread. */
    public fun save() {
        // One at a time from the text on: a second one would write its newer text first, and lose it.
        synchronized(file) {
            val text = synchronized(this) {
                if (!dirty) return
                dirty = false
                Json.write(
                    linkedMapOf(
                        "campaigns" to campaigns.map { it.fields }, "fetchedAt" to fetchedAt, "refreshAfter" to refreshAfter, "person" to person,
                        "past" to past.mapValues { (_, one) -> linkedMapOf("times" to one.times, "last" to one.last, "said" to one.said.toList()) },
                    ),
                )
            }
            if (!file.replaceText(text)) synchronized(this) { dirty = true }
        }
    }
}
