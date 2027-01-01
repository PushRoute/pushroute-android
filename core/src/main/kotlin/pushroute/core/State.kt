package pushroute.core

import java.security.SecureRandom
import pushroute.ChangeKind
import pushroute.LoginStatus
import pushroute.PushState
import pushroute.TagValue

/** Keeps the device secret. The Android side encrypts it; a test keeps it in memory. */
@InternalPushApi
public interface SecretStore {
    /** Null when there is none, or it can no longer be read. */
    public fun read(): String?
    public fun write(secret: String)
    /** There is nothing to keep any more. */
    public fun clear(): Unit = write("")
}

/** What the server is told when the device introduces itself. */
internal data class Report(
    val token: String?,
    val language: String,
    val appVersion: String,
    val allowed: Boolean,
    /** As in "America/Sao_Paulo". Null: the device has none the server would take, or the server takes none. */
    val timezone: String? = null,
)

/**
 * When an opening, an outcome, an event or something with a message inside the app happened: by the phone's time in seconds
 * ([at]), and by the clock that keeps counting while the phone sleeps ([uptime], milliseconds) together with which start of the phone that
 * clock counts from ([boot]).
 * Null in what an earlier version kept.
 */
internal class Happened(val at: Long, val uptime: Long?, val boot: String?) {
    fun fields(): Map<String, Any?> = mapOf("at" to at, "uptime" to uptime, "boot" to boot)
}

/**
 * A change the server has not taken yet. [seq] tells one from another.
 *
 * Plain classes and not data classes, on purpose: nobody compares two by what they hold, and each `data` brings five
 * functions to the app.
 */
internal sealed class Op(
    val seq: Long,
    /** How the file calls it. */
    val name: String,
    val kind: ChangeKind,
    /** The group it changes, or the keys of its tags. Never the user. */
    val names: List<String> = emptyList(),
    /** What it changes, to tell whether a refused change was made again. A count is nobody's choice. */
    val subjects: Set<String> = emptySet(),
) {
    /** The rest of it, for the file. */
    open fun fields(): Map<String, Any?> = emptyMap()

    class Tags(seq: Long, val set: Map<String, TagValue>, val remove: Set<String>) :
        Op(seq, "tags", ChangeKind.TAGS, (set.keys + remove).toList(), (set.keys + remove).mapTo(HashSet(), ::tag)) {
        override fun fields() = mapOf("set" to raw(set), "remove" to remove)
    }

    class Join(seq: Long, val group: String) : Op(seq, "join", ChangeKind.JOIN_GROUP, listOf(group), setOf(group(group))) {
        override fun fields() = mapOf("group" to group)
    }

    class Leave(seq: Long, val group: String) : Op(seq, "leave", ChangeKind.LEAVE_GROUP, listOf(group), setOf(group(group))) {
        override fun fields() = mapOf("group" to group)
    }

    class Login(seq: Long, val user: String, val proof: String) : Op(seq, "login", ChangeKind.LOGIN, subjects = setOf(USER)) {
        override fun fields() = mapOf("user" to user, "proof" to proof)
    }

    class Logout(seq: Long) : Op(seq, "logout", ChangeKind.LOGOUT, subjects = setOf(USER))

    /** Erase what the server keeps of this device. What follows it belongs to a new one. */
    class Erase(seq: Long) : Op(seq, "erase", ChangeKind.ERASE)

    /**
     * Something that happened and is only counted: no choice of the person, and nobody waits for it. A kind of its own
     * would break the apps whose `when` names them all; nobody is told of one anyway.
     */
    sealed class Count(seq: Long, name: String) : Op(seq, name, ChangeKind.OPENING)

    /** [button]: the one pressed, or null for the notification itself. */
    class Opened(seq: Long, val message: String, val button: String?, val happened: Happened?) : Count(seq, "opened") {
        override fun fields() = mapOf("message" to message, "button" to button) + happened?.fields().orEmpty()
    }

    /** [id] tells the server a repeat from another one; [message] is the one it is attributed to. */
    class Outcome(seq: Long, val outcome: String, val value: Double?, val message: String?, val id: String, val happened: Happened?) : Count(seq, "outcome") {
        override fun fields() = mapOf("name" to outcome, "value" to value, "message" to message, "id" to id) + happened?.fields().orEmpty()
    }

    /** Something that happened in the app, with its details. [id] is made here, so that a try after a lost answer counts once. */
    class Event(seq: Long, val event: String, val properties: Map<String, TagValue>, val id: String, val happened: Happened?) : Count(seq, "event") {
        override fun fields() = mapOf("name" to event, "properties" to raw(properties), "id" to id) + happened?.fields().orEmpty()
    }

    /** The message arrived, at [at]: the server asked this device to say so. */
    class Received(seq: Long, val message: String, val at: Long) : Count(seq, "received") {
        override fun fields() = mapOf("message" to message, "at" to at)
    }

    /** What happened with a message inside the app. */
    class InApp(seq: Long, val report: InAppReport, val happened: Happened?) : Count(seq, "inApp") {
        override fun fields() = mapOf("campaign" to report.campaign, "ticket" to report.ticket, "event" to report.event, "button" to report.button) + happened?.fields().orEmpty()
    }

    companion object {
        const val USER = "user"
        fun tag(key: String): String = "tag:$key"
        fun group(name: String): String = "group:$name"

        fun raw(tags: Map<String, TagValue>): Map<String, Any?> = tags.mapValues { it.value.raw }

        /** For the file. A version of the SDK that does not know one of them leaves it out, and reads the rest. */
        fun json(op: Op): Map<String, Any?> = mapOf("op" to op.name, "seq" to op.seq) + op.fields()

        private fun happened(fields: Map<String, Any?>): Happened? = fields.long("at")?.let { Happened(it, fields.long("uptime"), fields.string("boot")) }

        /** What [json] wrote. Null when it cannot be read. */
        fun of(value: Any?): Op? {
            val fields = Json.asObject(value) ?: return null
            val seq = fields.long("seq") ?: return null
            return when (fields["op"]) {
                "tags" -> Tags(seq, Profile.tags(fields["set"]), fields.strings("remove"))
                "join" -> Join(seq, fields.string("group") ?: return null)
                "leave" -> Leave(seq, fields.string("group") ?: return null)
                "login" -> Login(seq, fields.string("user") ?: return null, fields.string("proof") ?: return null)
                "logout" -> Logout(seq)
                "erase" -> Erase(seq)
                "opened" -> Opened(seq, fields.string("message") ?: return null, fields.string("button"), happened(fields))
                "outcome" -> Outcome(
                    seq, fields.string("name") ?: return null, (fields["value"] as? Number)?.toDouble(), fields.string("message"),
                    fields.string("id") ?: return null, happened(fields),
                )
                "event" -> Event(
                    seq, fields.string("name") ?: return null, Profile.tags(fields["properties"]), fields.string("id") ?: return null, happened(fields),
                )
                "received" -> Received(seq, fields.string("message") ?: return null, fields.long("at") ?: return null)
                "inApp" -> InApp(
                    seq,
                    InAppReport(
                        fields.string("campaign") ?: return null, fields.string("ticket") ?: return null,
                        fields.string("event") ?: return null, fields.string("button"),
                    ),
                    happened(fields),
                )
                else -> null
            }
        }
    }
}

/** Tags, groups and user: as the server has them, or as the person sees them. */
internal data class Profile(
    val tags: Map<String, TagValue> = emptyMap(),
    val groups: Set<String> = emptySet(),
    val user: String? = null,
) {
    fun after(op: Op): Profile = when (op) {
        is Op.Tags -> copy(tags = tags - op.remove + op.set)
        is Op.Join -> copy(groups = groups + op.group)
        is Op.Leave -> copy(groups = groups - op.group)
        is Op.Login -> copy(user = op.user)
        is Op.Logout -> copy(user = null)
        is Op.Count -> this
        is Op.Erase -> Profile()
    }

    companion object {
        /** From a device as the server answers it. Null when the answer is not one. */
        fun of(answer: String): Profile? = Json.parseObject(answer)?.let(::of)

        fun of(device: Map<String, Any?>) = Profile(tags(device["tags"]), device.strings("groups"), device.string("user"))

        /** What is not one is left out. */
        fun tags(value: Any?): Map<String, TagValue> {
            val tags = LinkedHashMap<String, TagValue>()
            for ((key, one) in Json.asObject(value).orEmpty()) tags[key] = TagValue.of(one) ?: continue
            return tags
        }
    }
}

/** Everything the device keeps between two runs, but the secret. */
internal data class Kept(
    val deviceId: String = newDeviceId(),
    /** The person's own switch, apart from the permission of the system. */
    val optedIn: Boolean = true,
    /** Set by the app. Null: the language of the device. */
    val language: String? = null,
    /** As the server last answered. */
    val confirmed: Profile = Profile(),
    /** The last proof given for the user, to log in again if the server loses the device. */
    val proof: String? = null,
    val queue: List<Op> = emptyList(),
    val nextSeq: Long = 1,
    /** The last thing the server heard of this device. */
    val report: Report? = null,
    /** Of the last registration with a screen showing: the ones without do not put off the next. */
    val reportedAt: Long = 0,
    /** A registration left, and may have arrived even with no [report] of it here. */
    val asked: Boolean = false,
    /** Data erased, and nothing chosen since: the server must not hear of this device. */
    val blank: Boolean = false,
    /** The last message opened here, and when, in seconds: what an outcome is attributed to. */
    val lastOpened: String? = null,
    val lastOpenedAt: Long = 0,
    /** When the server refused the time zone, which it is then not told for a day. */
    val timezoneRefusedAt: Long = 0,
    /** The server asked to be left alone until then, in seconds. */
    val waitUntil: Long = 0,
    /**
     * Groups left and tags removed lately, as [Op.subjects] names them, and when: what the app's
     * backend added does not show here for up to a day, so one that does not show is asked for too.
     */
    val removedAt: Map<String, Long> = emptyMap(),
    /** Whose login was refused, to try again with another proof in the next run. */
    val waitingUser: String? = null,
    /** The change on its way right now, which a new one must not be merged into. Not kept between runs. */
    val sending: Long = 0,
    /** The server may not have heard the last of the token, the language, the switch or the permission. Not kept between runs. */
    val due: Boolean = false,
    /** What the server refused and nobody changed since, as [Op.subjects] names it. Not kept between runs. */
    val refused: Set<String> = emptySet(),
    /** The app and the address these notes are of. Null in notes of a version from before them. */
    val appId: String? = null,
    val baseUrl: String? = null,
    /** The public key of that app. With it the device can still be taken away from the app once there is another. */
    val appKey: String? = null,
    /** How many times the server had to be introduced to this device again: it then has nothing of what was told it before. */
    val registration: Long = 0,
    /** The server of that app took this phone at least once. */
    val known: Boolean = false,
) {
    /** Only what goes to the file. */
    val lasting: Kept get() = copy(sending = 0, due = false, refused = emptySet())

    val status: PushState get() {
        val user = wanted.user
        return PushState(
            isRegistered = report != null,
            isTokenRegistered = report?.token != null,
            pendingChanges = queue.count { it !is Op.Count } + if (due) 1 else 0,
            login = when {
                Op.USER in refused -> LoginStatus.REFUSED
                user != null -> if (queue.any { it is Op.Login }) LoginStatus.LOGGING_IN else LoginStatus.LOGGED_IN
                confirmed.user != null -> LoginStatus.LOGGING_OUT
                else -> LoginStatus.LOGGED_OUT
            },
        )
    }

    /** What the person sees: what the server has, plus the changes on their way. */
    val wanted: Profile get() = queue.fold(confirmed) { profile, op -> profile.after(op) }

    fun toJson(): String = Json.write(
        mapOf(
            "deviceId" to deviceId, "optedIn" to optedIn, "language" to language,
            "tags" to Op.raw(confirmed.tags), "groups" to confirmed.groups, "user" to confirmed.user,
            "proof" to proof, "queue" to queue.map(Op::json), "nextSeq" to nextSeq,
            "report" to report?.let { mapOf("token" to it.token, "language" to it.language, "appVersion" to it.appVersion, "allowed" to it.allowed, "timezone" to it.timezone) },
            "reportedAt" to reportedAt, "blank" to blank, "lastOpened" to lastOpened, "lastOpenedAt" to lastOpenedAt,
            // What follows is not known to 0.2.0, which leaves it out.
            "timezoneRefusedAt" to timezoneRefusedAt, "waitUntil" to waitUntil, "removedAt" to removedAt, "waitingUser" to waitingUser,
            "appId" to appId, "baseUrl" to baseUrl, "appKey" to appKey, "asked" to asked, "registration" to registration, "known" to known,
        ),
    )

    companion object {
        private val random = SecureRandom()

        /** 32 characters of the 16 to 64 the server takes. */
        fun newDeviceId(): String = hex(16)

        /** 64 characters, twice what the server asks for. */
        fun newSecret(): String = hex(32)

        fun newOutcomeId(): String = hex(16)

        fun newEventId(): String = hex(16)

        private fun hex(bytes: Int): String = ByteArray(bytes).also(random::nextBytes).joinToString("") { "%02x".format(it) }

        /** Null when the text is not what [toJson] writes: the device then starts again. */
        fun of(text: String): Kept? {
            val all = Json.parseObject(text) ?: return null
            return Kept(
                deviceId = all.string("deviceId") ?: return null,
                optedIn = all["optedIn"] != false,
                language = all.string("language"),
                confirmed = Profile.of(all),
                proof = all.string("proof"),
                queue = all.list("queue").mapNotNull(Op::of),
                nextSeq = all.long("nextSeq") ?: 1,
                report = Json.asObject(all["report"])?.let {
                    Report(it.string("token"), it.string("language") ?: return null, it.string("appVersion") ?: return null, it["allowed"] == true, it.string("timezone"))
                },
                reportedAt = all.long("reportedAt") ?: 0,
                asked = all["asked"] == true,
                blank = all["blank"] == true,
                lastOpened = all.string("lastOpened"),
                lastOpenedAt = all.long("lastOpenedAt") ?: 0,
                timezoneRefusedAt = all.long("timezoneRefusedAt") ?: 0,
                waitUntil = all.long("waitUntil") ?: 0,
                removedAt = Json.asObject(all["removedAt"]).orEmpty().mapNotNull { (key, at) -> (at as? Long)?.let { key to it } }.toMap(),
                waitingUser = all.string("waitingUser"),
                appId = all.string("appId"),
                baseUrl = all.string("baseUrl"), appKey = all.string("appKey"),
                registration = all.long("registration") ?: 0,
                // Notes of 0.6.0 do not say it. Only what an app had is erased.
                known = all["known"] == true || all["report"] != null || all["blank"] == true,
            )
        }
    }
}
