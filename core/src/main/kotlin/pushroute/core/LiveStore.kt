package pushroute.core

import java.io.File
import pushroute.LiveActivity
import pushroute.PushLog

/** What the server has still to be told of an activity. */
@InternalPushApi
public enum class LiveDebt { NONE, FOLLOW, LEAVE }

/** An activity as it is kept. It outlives what is on the screen: with it, nothing that is late brings the activity back. */
@InternalPushApi
public data class LiveRecord(
    val id: String,
    /** What the last push said of it, with the attributes of the first. Empty: asked for, and nothing is known yet. */
    val fields: Map<String, Any?> = emptyMap(),
    /** Seconds since 1970, when it appeared here. */
    val began: Long,
    val endedAt: Long? = null,
    /** It is not on the screen, and no push puts it there again: the person took it away, or it went at its end. */
    val gone: Boolean = false,
    /** Who used the app, of one that is only for that person. */
    val user: String? = null,
    val debt: LiveDebt = LiveDebt.NONE,
    /** How many times the server said that it does not know it, for one the app asked for. */
    val unknown: Int = 0,
) {
    public val timestamp: Long get() = fields.long("timestamp") ?: 0
    /** Where a shared one is heard. */
    public val topic: String? get() = fields.matching("topic", TOPIC)
    private val staleAt: Long? get() = fields.long("staleAt")
    private val expiresAt: Long get() = fields.long("expiresAt") ?: Long.MAX_VALUE

    /** When it goes by itself, if nothing else is heard. */
    public val leavesAt: Long
        get() = endedAt?.let { minOf(fields.long("dismissAt") ?: Long.MAX_VALUE, it + ENDED_FOR) } ?: minOf(expiresAt, began + LASTS)

    /** The next moment at which it looks otherwise without a push. */
    public fun nextChange(now: Long): Long = staleAt?.takeIf { endedAt == null && it > now }?.let { minOf(it, leavesAt) } ?: leavesAt

    /** The server may still send changes of it. */
    public fun goesOn(now: Long): Boolean = endedAt == null && expiresAt > now

    public fun shown(now: Long): LiveActivity? =
        if (gone || leavesAt <= now) null else LiveActivity.of(id, fields, isEnded = endedAt != null, isStale = endedAt == null && staleAt?.let { it <= now } == true)

    internal fun toMap(): Map<String, Any?> = mapOf(
        "id" to id, "fields" to fields, "began" to began, "endedAt" to endedAt, "gone" to gone, "user" to user, "debt" to debt.name, "unknown" to unknown,
    )

    internal companion object {
        private val TOPIC = Regex("[A-Za-z0-9_.~%-]{1,900}")
        /** As on iOS: up to twelve hours, and up to four at its end. */
        const val LASTS = 12 * 3_600L
        const val ENDED_FOR = 4 * 3_600L

        fun of(all: Map<String, Any?>): LiveRecord? {
            val id = all.string("id")?.takeIf(LiveActivity::isId) ?: return null
            return LiveRecord(
                id, Json.asObject(all["fields"]).orEmpty(), began = all.long("began") ?: return null,
                endedAt = all.long("endedAt"), gone = all["gone"] == true, user = all.string("user"),
                debt = LiveDebt.entries.firstOrNull { it.name == all["debt"] } ?: LiveDebt.NONE, unknown = (all.long("unknown") ?: 0).toInt(),
            )
        }
    }
}

/** Whether the backend may start activities of a type here, and what of it the server knows. */
@InternalPushApi
public data class LiveType(val name: String, val wanted: Boolean, val toldAt: Long = 0, val device: String? = null)

/**
 * The activities of this phone, on the disk: each push is judged by what the last one said, also in another run of the
 * app. The caller holds a lock around a change and what it draws, so that an old one is never drawn over a new one.
 */
@InternalPushApi
public class LiveStore(private val file: File) {
    private var types: Map<String, LiveType>
    private var records: Map<String, LiveRecord>

    init {
        val all = file.textOrNull()?.let(Json::parseObject).orEmpty()
        types = all.objects("types").mapNotNull { one ->
            one.string("name")?.let { LiveType(it, one["wanted"] == true, one.long("toldAt") ?: 0, one.string("device")) }
        }.associateBy { it.name }
        records = all.objects("records").mapNotNull(LiveRecord::of).associateBy { it.id }
    }

    public val all: Collection<LiveRecord> get() = records.values
    public val allTypes: Collection<LiveType> get() = types.values
    public operator fun get(id: String): LiveRecord? = records[id]

    /**
     * What a push says: `id`, `event`, `timestamp`, and how the activity is. Null when nothing changes on the screen.
     * Otherwise its record, which may be one that has just gone.
     */
    public fun push(fields: Map<String, Any?>, user: String?, now: Long): LiveRecord? {
        val id = fields.string("id")?.takeIf(LiveActivity::isId) ?: return null
        val was = records[id]
        if (was == null) {
            when (fields["event"]) {
                // Only of a type that the app follows: it may have stopped after the server sent this.
                "start" -> if (types[fields["type"]]?.wanted != true) return null
                // Another run lost it, or it was erased: the server stops sending it.
                "update" -> { put(LiveRecord(id, fields, now, gone = true, debt = LiveDebt.LEAVE)); return null }
                else -> return null
            }
        }
        if (fields["event"] == "start" && fields["forUser"] == true && user == null) return null
        return take(was ?: LiveRecord(id, began = now, debt = LiveDebt.FOLLOW), fields, fields["event"] == "end", user, now)
    }

    /** What the server answers when it is asked how an activity is. As [push]. */
    public fun answer(id: String, fields: Map<String, Any?>, user: String?, now: Long): LiveRecord? {
        val was = records[id] ?: return null
        return take(was, fields, fields["ended"] == true, user, now)
    }

    private fun take(was: LiveRecord, new: Map<String, Any?>, ended: Boolean, user: String?, now: Long): LiveRecord? {
        val timestamp = new.long("timestamp") ?: return null
        // The newest stays, whatever comes first; and nothing brings back what the person took away.
        if (was.gone || was.endedAt != null || timestamp <= was.timestamp) return null
        val fields = new.filterKeys { it !in NOT_KEPT } + ("attributes" to (new["attributes"] ?: was.fields["attributes"])) +
            ("topic" to (new["topic"] ?: was.fields["topic"]))
        val next = was.copy(
            fields = fields, endedAt = if (ended) now else null, // Whoever it was for, while nobody is known: the app may not have read its files yet.
            user = if (new["forUser"] == true) user ?: was.user else null, unknown = 0,
            // Over: the server forgets who follows it, but a topic is left by who listens.
            debt = if (ended && fields["topic"] != null) LiveDebt.LEAVE else if (ended) LiveDebt.NONE else was.debt,
        )
        return next.copy(gone = next.shown(now) == null).also(::put)
    }

    /** The app asks for one, also one that had been taken away. */
    public fun ask(id: String, now: Long) {
        if (!LiveActivity.isId(id)) return PushLog.warn("ignored: the id of an activity has 1 to 64 letters, digits, \"_\" or \"-\"")
        val was = records[id]
        put(if (was == null || was.gone) LiveRecord(id, began = now, debt = LiveDebt.FOLLOW) else was.copy(debt = LiveDebt.FOLLOW))
    }

    /** It leaves the screen and does not come back. [tell]: the server does not know it yet. Null: it was not there. */
    public fun remove(id: String, tell: Boolean): LiveRecord? {
        val was = records[id]?.takeUnless { it.gone } ?: return null
        return was.copy(gone = true, debt = if (tell || was.topic != null) LiveDebt.LEAVE else LiveDebt.NONE).also(::put)
    }

    /** What the server was to be told, it knows. Not if it is another thing by now. */
    public fun paid(id: String, debt: LiveDebt) {
        records[id]?.takeIf { it.debt == debt }?.let { put(it.copy(debt = LiveDebt.NONE)) }
    }

    /** The server does not know one the app asked for: it may be about to. True when it was the last try. */
    public fun unknown(id: String): Boolean {
        val was = records[id] ?: return true
        val last = was.fields.isNotEmpty() || was.unknown + 1 >= UNKNOWN_TRIES
        put(was.copy(unknown = was.unknown + 1, gone = last, debt = if (!last) LiveDebt.FOLLOW else if (was.topic != null) LiveDebt.LEAVE else LiveDebt.NONE))
        return last
    }

    /** The phone has another push token: the server has the old one with each activity that it follows. */
    public fun followAgain() {
        for (one in records.values) if (!one.gone && one.endedAt == null && one.topic == null) put(one.copy(debt = LiveDebt.FOLLOW))
    }

    /** The ones that are of somebody who does not use the app now. */
    public fun ofOthers(user: String?): List<LiveRecord> = records.values.filter { !it.gone && it.user != null && it.user != user }

    public fun type(type: LiveType) {
        types = types + (type.name to type)
        save()
    }

    public fun forgetType(name: String) {
        types = types - name
        save()
    }

    public fun clear() {
        types = emptyMap()
        records = emptyMap()
        file.delete()
    }

    private fun put(record: LiveRecord) {
        // The ones that went first, and a day after nothing can come for them.
        val others = records.values.filter { it.id != record.id && !(it.gone && it.debt == LiveDebt.NONE && record.began - it.began > KEPT_FOR) }
        val room = others.sortedBy { !it.gone }.drop(maxOf(0, others.size + 1 - MAX_RECORDS))
        records = (room + record).associateBy { it.id }
        save()
    }

    private fun save() {
        val all = mapOf(
            "types" to types.values.map { mapOf("name" to it.name, "wanted" to it.wanted, "toldAt" to it.toldAt, "device" to it.device) },
            "records" to records.values.map { it.toMap() },
        )
        file.replaceText(Json.write(all))
    }

    private companion object {
        val NOT_KEPT = setOf("event", "alert", "id", "ended")
        const val UNKNOWN_TRIES = 5
        const val MAX_RECORDS = 50
        /** The longest an activity lives is seven days. */
        const val KEPT_FOR = 8 * 86_400L
    }
}
