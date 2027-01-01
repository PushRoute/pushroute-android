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
 * When an opening, an outcome or an event happened: by the phone's time in seconds ([at]), and by the clock that keeps counting
 * while the phone sleeps ([uptime], milliseconds) together with which start of the phone that clock counts from ([boot]).
 * Null in what an earlier version kept.
 */
internal data class Happened(val at: Long, val uptime: Long?, val boot: String?)

/** A change the server has not taken yet. [seq] tells one from another. */
internal sealed class Op {
    abstract val seq: Long

    data class Tags(override val seq: Long, val set: Map<String, TagValue>, val remove: Set<String>) : Op()
    data class Join(override val seq: Long, val group: String) : Op()
    data class Leave(override val seq: Long, val group: String) : Op()
    data class Login(override val seq: Long, val user: String, val proof: String) : Op()
    data class Logout(override val seq: Long) : Op()
    /** [button]: the one pressed, or null for the notification itself. */
    data class Opened(override val seq: Long, val message: String, val button: String? = null, val happened: Happened? = null) : Op()
    /** [id] tells the server a repeat from another one; [message] is the one it is attributed to. */
    data class Outcome(
        override val seq: Long,
        val name: String,
        val value: Double?,
        val message: String?,
        val id: String,
        val happened: Happened? = null,
    ) : Op()
    /** Something that happened in the app, with its details. [id] is made here, so that a try after a lost answer counts once. */
    data class Event(
        override val seq: Long,
        val name: String,
        val properties: Map<String, TagValue>,
        val id: String,
        val happened: Happened? = null,
    ) : Op()
    /** The message arrived, at [at]: the server asked this device to say so. */
    data class Received(override val seq: Long, val message: String, val at: Long) : Op()
    /** What happened with a message inside the app. */
    data class InApp(override val seq: Long, val report: InAppReport) : Op()
    /** Erase what the server keeps of this device. What follows it belongs to a new one. */
    data class Erase(override val seq: Long) : Op()

    /** Something that happened and is only counted: no choice of the person, and nobody waits for it. */
    val isCount: Boolean get() = this is Opened || this is Received || this is Outcome || this is Event || this is InApp

    val kind: ChangeKind get() = when (this) {
        is Tags -> ChangeKind.TAGS
        is Join -> ChangeKind.JOIN_GROUP
        is Leave -> ChangeKind.LEAVE_GROUP
        is Login -> ChangeKind.LOGIN
        is Logout -> ChangeKind.LOGOUT
        // A kind of its own would break the apps whose `when` names them all; nobody is told of one anyway.
        is Opened, is Received, is Outcome, is Event, is InApp -> ChangeKind.OPENING
        is Erase -> ChangeKind.ERASE
    }

    /** The keys or the group it changes. Never the user. */
    val names: List<String> get() = when (this) {
        is Tags -> (set.keys + remove).toList()
        is Join -> listOf(group)
        is Leave -> listOf(group)
        else -> emptyList()
    }

    /** What it changes, to tell whether a refused change was made again. A count is nobody's choice. */
    val subjects: Set<String> get() = when (this) {
        is Tags -> names.mapTo(HashSet(), ::tag)
        is Join -> setOf(group(group))
        is Leave -> setOf(group(group))
        is Login, is Logout -> setOf(USER)
        is Opened, is Received, is Outcome, is Event, is InApp, is Erase -> emptySet()
    }

    companion object {
        const val USER = "user"
        fun tag(key: String): String = "tag:$key"
        fun group(name: String): String = "group:$name"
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
        is Op.Opened, is Op.Received, is Op.Outcome, is Op.Event, is Op.InApp -> this
        is Op.Erase -> Profile()
    }

    companion object {
        /** From a device as the server answers it. Null when the answer is not one. */
        fun of(answer: String): Profile? {
            val device = Json.parseObject(answer) ?: return null
            val tags = LinkedHashMap<String, TagValue>()
            for ((key, value) in Json.asObject(device["tags"]).orEmpty()) tags[key] = TagValue.of(value) ?: continue
            val groups = (device["groups"] as? List<*>).orEmpty().filterIsInstance<String>().toSet()
            return Profile(tags, groups, device["user"] as? String)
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
) {
    /** Only what goes to the file. */
    val lasting: Kept get() = copy(sending = 0, due = false, refused = emptySet())

    val status: PushState get() {
        val user = wanted.user
        return PushState(
            isRegistered = report != null,
            isTokenRegistered = report?.token != null,
            pendingChanges = queue.count { !it.isCount } + if (due) 1 else 0,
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
        linkedMapOf(
            "deviceId" to deviceId, "optedIn" to optedIn, "language" to language,
            "tags" to confirmed.tags.mapValues { it.value.raw }, "groups" to confirmed.groups.toList(), "user" to confirmed.user,
            "proof" to proof, "queue" to queue.map(::opJson), "nextSeq" to nextSeq,
            "report" to report?.let { linkedMapOf("token" to it.token, "language" to it.language, "appVersion" to it.appVersion, "allowed" to it.allowed, "timezone" to it.timezone) },
            "reportedAt" to reportedAt, "blank" to blank, "lastOpened" to lastOpened, "lastOpenedAt" to lastOpenedAt,
            // What follows is not known to 0.2.0, which leaves it out.
            "timezoneRefusedAt" to timezoneRefusedAt, "waitUntil" to waitUntil, "removedAt" to removedAt, "waitingUser" to waitingUser,
            "appId" to appId, "baseUrl" to baseUrl, "asked" to asked,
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
            val deviceId = all["deviceId"] as? String ?: return null
            val tags = LinkedHashMap<String, TagValue>()
            for ((key, value) in Json.asObject(all["tags"]).orEmpty()) tags[key] = TagValue.of(value) ?: continue
            val report = Json.asObject(all["report"])?.let {
                Report(it["token"] as? String, it["language"] as? String ?: return null, it["appVersion"] as? String ?: return null, it["allowed"] == true, it["timezone"] as? String)
            }
            return Kept(
                deviceId = deviceId,
                optedIn = all["optedIn"] != false,
                language = all["language"] as? String,
                confirmed = Profile(tags, (all["groups"] as? List<*>).orEmpty().filterIsInstance<String>().toSet(), all["user"] as? String),
                proof = all["proof"] as? String,
                queue = (all["queue"] as? List<*>).orEmpty().mapNotNull(::op),
                nextSeq = all["nextSeq"] as? Long ?: 1,
                report = report,
                reportedAt = all["reportedAt"] as? Long ?: 0,
                asked = all["asked"] == true,
                blank = all["blank"] == true,
                lastOpened = all["lastOpened"] as? String,
                lastOpenedAt = all["lastOpenedAt"] as? Long ?: 0,
                timezoneRefusedAt = all["timezoneRefusedAt"] as? Long ?: 0,
                waitUntil = all["waitUntil"] as? Long ?: 0,
                removedAt = Json.asObject(all["removedAt"]).orEmpty().mapNotNull { (key, at) -> (at as? Long)?.let { key to it } }.toMap(),
                waitingUser = all["waitingUser"] as? String,
                appId = all["appId"] as? String,
                baseUrl = all["baseUrl"] as? String,
            )
        }

        private fun opJson(op: Op): Map<String, Any?> = when (op) {
            is Op.Tags -> linkedMapOf("op" to "tags", "seq" to op.seq, "set" to op.set.mapValues { it.value.raw }, "remove" to op.remove.toList())
            is Op.Join -> linkedMapOf("op" to "join", "seq" to op.seq, "group" to op.group)
            is Op.Leave -> linkedMapOf("op" to "leave", "seq" to op.seq, "group" to op.group)
            is Op.Login -> linkedMapOf("op" to "login", "seq" to op.seq, "user" to op.user, "proof" to op.proof)
            is Op.Logout -> linkedMapOf("op" to "logout", "seq" to op.seq)
            is Op.Opened -> linkedMapOf<String, Any?>("op" to "opened", "seq" to op.seq, "message" to op.message, "button" to op.button) + happenedJson(op.happened)
            // A version of the SDK that does not know it leaves it out, and reads the rest.
            is Op.Received -> linkedMapOf("op" to "received", "seq" to op.seq, "message" to op.message, "at" to op.at)
            // A version of the SDK that does not know it leaves it out, and reads the rest.
            is Op.Outcome -> linkedMapOf<String, Any?>("op" to "outcome", "seq" to op.seq, "name" to op.name, "value" to op.value, "message" to op.message, "id" to op.id) +
                happenedJson(op.happened)
            // A version of the SDK that does not know it leaves it out, and reads the rest.
            is Op.Event -> linkedMapOf<String, Any?>("op" to "event", "seq" to op.seq, "name" to op.name, "properties" to op.properties.mapValues { it.value.raw }, "id" to op.id) +
                happenedJson(op.happened)
            is Op.InApp -> linkedMapOf("op" to "inApp", "seq" to op.seq, "campaign" to op.report.campaign, "ticket" to op.report.ticket, "event" to op.report.event, "button" to op.report.button)
            is Op.Erase -> linkedMapOf("op" to "erase", "seq" to op.seq)
        }

        private fun happenedJson(happened: Happened?): Map<String, Any?> =
            happened?.let { linkedMapOf("at" to it.at, "uptime" to it.uptime, "boot" to it.boot) }.orEmpty()

        private fun happened(fields: Map<String, Any?>): Happened? =
            (fields["at"] as? Long)?.let { Happened(it, fields["uptime"] as? Long, fields["boot"] as? String) }

        private fun op(value: Any?): Op? {
            val fields = Json.asObject(value) ?: return null
            val seq = fields["seq"] as? Long ?: return null
            return when (fields["op"]) {
                "tags" -> {
                    val set = LinkedHashMap<String, TagValue>()
                    for ((key, item) in Json.asObject(fields["set"]).orEmpty()) set[key] = TagValue.of(item) ?: continue
                    Op.Tags(seq, set, (fields["remove"] as? List<*>).orEmpty().filterIsInstance<String>().toSet())
                }
                "join" -> Op.Join(seq, fields["group"] as? String ?: return null)
                "leave" -> Op.Leave(seq, fields["group"] as? String ?: return null)
                "login" -> Op.Login(seq, fields["user"] as? String ?: return null, fields["proof"] as? String ?: return null)
                "logout" -> Op.Logout(seq)
                "opened" -> Op.Opened(seq, fields["message"] as? String ?: return null, fields["button"] as? String, happened(fields))
                "received" -> Op.Received(seq, fields["message"] as? String ?: return null, fields["at"] as? Long ?: return null)
                "outcome" -> Op.Outcome(seq, fields["name"] as? String ?: return null, (fields["value"] as? Number)?.toDouble(), fields["message"] as? String, fields["id"] as? String ?: return null, happened(fields))
                "event" -> {
                    val properties = LinkedHashMap<String, TagValue>()
                    for ((key, item) in Json.asObject(fields["properties"]).orEmpty()) properties[key] = TagValue.of(item) ?: continue
                    Op.Event(seq, fields["name"] as? String ?: return null, properties, fields["id"] as? String ?: return null, happened(fields))
                }
                "inApp" -> Op.InApp(
                    seq,
                    InAppReport(
                        fields["campaign"] as? String ?: return null, fields["ticket"] as? String ?: return null,
                        fields["event"] as? String ?: return null, fields["button"] as? String,
                    ),
                )
                "erase" -> Op.Erase(seq)
                else -> null
            }
        }
    }
}
