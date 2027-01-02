package pushroute.core

import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pushroute.ChangeKind
import pushroute.LoginProofProvider
import pushroute.PushLog
import pushroute.PushState
import pushroute.RefusedChange
import pushroute.TagValue
import pushroute.TestDeviceCode
import pushroute.TestDeviceCodeException
import pushroute.TestDeviceCodeException.Reason

/** What only the device can say. */
@InternalPushApi
public interface Platform {
    /** The push token, or null if there is none yet. */
    public suspend fun token(): String?
    /** The system lets this app show notifications. */
    public fun notificationsAllowed(): Boolean
    /** As in "es-MX". */
    public fun language(): String
    /** The name the system gives the time zone of the device, or null when it has none. */
    public fun timezone(): String? = null
}

/**
 * This installation as the server knows it: its registration, tags, groups and user.
 *
 * Every change shows at once, is kept on the device, and goes up to the server
 * when it can, in the order it was made: a change made without connection is sent
 * later. The constructor reads the disk, so call it off the main thread.
 */
@InternalPushApi
public class PushEngine(
    /** Of whoever owns the engine: cancelling it stops everything here. */
    private val scope: CoroutineScope,
    private val transport: HttpTransport,
    baseUrl: String,
    appId: String,
    private val appKey: String,
    /** Outside any backup: two devices must never share an identity. */
    private val stateFile: File,
    private val secrets: SecretStore,
    private val platform: Platform,
    private val appVersion: String,
    private val io: CoroutineContext = Dispatchers.IO,
    /** Seconds since 1970. */
    private val now: () -> Long = { System.currentTimeMillis() / 1_000 },
    /** How long to wait before each new try after the server gave no answer; the last one repeats. */
    private val retryDelays: List<Long> = listOf(15_000, 60_000, 300_000, 900_000),
    /** Asks for no push token while notifications are not allowed. */
    private val tokenOnceAllowed: Boolean = false,
    /** 0 to 1: spreads the phones that wait for the same time, each up to half as long again. */
    private val jitter: () -> Double = Math::random,
    /** What is shown inside the app. Null: nobody shows it, and it is not asked for. */
    private val inApp: InAppStore? = null,
    /** A screen of the app is showing. A message starts the app too, with nobody there. */
    private val visible: () -> Boolean = { true },
    /** Keeps what the last apps have still to be told, with the secrets that takes. Null: they are told only in this run. */
    farewells: SecretStore? = null,
) {
    /**
     * Milliseconds of the clock that keeps counting while the phone sleeps and does not move when its time is changed,
     * and an id of the start of the phone it counts from. Null: there is none, and the phone's time is used. Set before
     * the first change.
     */
    @Volatile public var uptime: () -> Pair<Long, String>? = { null }

    private val base = root(baseUrl.trimEnd('/'), appId)
    /** Only touched inside a [sync], from the start on. */
    private val farewells = Farewells(farewells, now)
    /** What was kept here was of another app: nothing of it is of this one. */
    public val isAnotherApp: Boolean
    private val state: MutableStateFlow<Kept>
    private val kept: Kept get() = state.value
    /** How many times [state] changed, for [status]. */
    private val changes = MutableStateFlow(0L)
    @Volatile private var secret: String

    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** Counts the calls of [mark]; [settled] is the last one whose changes the server has all answered. */
    private val marks = AtomicLong()
    private val settled = MutableStateFlow(0L)
    /** The app itself is refused: nothing more is sent in this run. */
    @Volatile private var halted = false
    // Only touched inside a [sync], and there is one at a time.
    private var written: Kept? = null
    private var refused = false
    private var strikes = 0
    /** When a call that nothing waits for last said that the server does not know the device. */
    @Volatile private var forgottenAt = -HOUR
    private var askedProofFor = 0L
    private var attempt = 0
    private var retry: Job? = null
    @Volatile private var parting: Job? = null
    @Volatile private var partingWait = 0L
    /** Once in each run, and again when the app gives a new way to get a proof. */
    @Volatile private var retriedLogin = false

    /** Asked for a new proof when the server refuses the one it has. */
    @Volatile public var proofProvider: LoginProofProvider? = null
        set(value) {
            field = value
            retriedLogin = false
            if (value != null) wake.trySend(Unit)
        }

    /** Told of each change the server will not take, on a background thread. */
    @Volatile public var onRefused: ((RefusedChange) -> Unit)? = null

    init {
        val place = baseUrl.trimEnd('/')
        val notes = stateFile.textOrNull()?.let(Kept::of)
        // Notes of another app are not this one's: it starts from nothing, as a new device. Notes of a version
        // from before the app id was kept are taken as this app's.
        val read = notes?.takeIf { it.appId == null || it.appId == appId }
        isAnotherApp = notes != null && read == null
        val last = secrets.read()
        // At another address, as a build moved to another environment, that server has not heard of the device: it gets all again.
        val moved = read != null && read.baseUrl != null && read.baseUrl != place && read.report != null
        // An erase that the server of before has not heard is still for that one. Here the phone is another device.
        val erased = moved && read!!.queue.any { it is Op.Erase }
        if (erased && last != null) this.farewells.add(root(read!!.baseUrl!!, appId), read.appKey ?: appKey, read.deviceId, last)
        val saved = last.takeIf { read != null && !erased }
        if (notes != null && isAnotherApp) {
            // Before its secret is written over. One its server never heard of has nothing there.
            if (last != null && notes.appId != null && notes.baseUrl != null && notes.appKey != null && (notes.report != null || notes.asked)) {
                this.farewells.add(root(notes.baseUrl, notes.appId), notes.appKey, notes.deviceId, last)
            }
            inApp?.forget()
        }
        if (read != null && saved != null) {
            // Whether the registration is up to date is not known until the first look.
            state = MutableStateFlow((if (moved) everything(read) else read.copy(due = !read.blank)).copy(appId = appId, baseUrl = place, appKey = appKey))
            secret = saved
        } else {
            // The first run, the secret can no longer be read, or another app: a new device, with what was chosen here.
            secret = Kept.newSecret()
            secrets.write(secret)
            state = MutableStateFlow(everything(read ?: Kept()).copy(deviceId = Kept.newDeviceId(), appId = appId, baseUrl = place, appKey = appKey))
        }
        noticePerson()
        // One at a time: a change made meanwhile goes right after.
        scope.launch { for (signal in wake) sync() }
    }

    private fun root(place: String, app: String): String = place + "/v1/apps/" + encode(app) + "/"

    // What the app reads

    public val deviceId: String get() = kept.deviceId
    /** Which installation this is, and which of its registrations: with another one the server knows nothing of what a part of the SDK told it before. */
    public val installation: String get() = kept.let { "${it.deviceId}#${it.registration}" }
    public val tags: Map<String, TagValue> get() = kept.wanted.tags
    public val groups: Set<String> get() = kept.wanted.groups
    public val userId: String? get() = kept.wanted.user
    public val optedIn: Boolean get() = kept.optedIn
    /** The server of this app took this phone at least once, in this run or before: the app exists, and its key is right. */
    public val isKnown: Boolean get() = kept.known
    /** As the app set it. Null: the language of the device. */
    public val language: String? get() = kept.language

    /**
     * Now, and after each change or several together. It may be equal to the last one: a flow that left those out would say
     * nothing of a change that the server took before the collector looked, and who read [statusNow] meanwhile would stay with it.
     */
    public val status: Flow<PushState> get() = changes.map { kept.status }
    public val statusNow: PushState get() = kept.status

    /** Everything asked for up to now, for [confirmed]. It also looks at the token and the permission again. */
    public fun mark(): Long = marks.incrementAndGet().also { wake.trySend(Unit) }

    /**
     * Waits until the server has answered all that was asked for before [mark]. True
     * when it has all of it: a change it refused counts until it is made again
     * or undone. It waits for as long as there is no answer.
     */
    public suspend fun confirmed(mark: Long): Boolean {
        settled.first { it >= mark }
        return !halted && kept.refused.isEmpty()
    }

    // What the app changes

    public fun setTags(tags: Map<String, TagValue>) {
        val valid = tags.filter { named("tag key", it.key) && fits(it.value) }
        var tooMany = false
        change(valid.keys.map(Op::tag)) { old ->
            val have = old.wanted.tags
            val new = valid.filter { have[it.key] != it.value }
            tooMany = new.isNotEmpty() && (have.keys + new.keys).size > MAX_TAGS
            if (new.isEmpty() || tooMany) old else old.withTags(new, emptySet())
        }
        if (tooMany) PushLog.warn("tags ignored: a device has at most $MAX_TAGS")
    }

    /** One the server would refuse takes nothing else with it. */
    private fun fits(value: TagValue): Boolean {
        val problem = when (value) {
            is TagValue.Text -> if (length(value.value) > MAX_TEXT) "a text has at most $MAX_TEXT characters" else return true
            is TagValue.Number -> if (value.value.isNaN() || value.value.isInfinite()) "a number must be finite" else return true
            is TagValue.Bool -> return true
            is TagValue.TextList -> if (value.value.size > MAX_LIST || value.value.any { length(it) > MAX_TEXT }) "a list has at most $MAX_LIST texts of up to $MAX_TEXT characters" else return true
        }
        PushLog.warn("tag ignored: $problem")
        return false
    }

    public fun removeTags(keys: Collection<String>) {
        val valid = keys.filter { named("tag key", it) }
        change(valid.map(Op::tag)) { old ->
            val have = old.wanted.tags
            val gone = valid.filterTo(LinkedHashSet()) { it in have || old.mayStillHave(Op.tag(it)) }
            if (gone.isEmpty()) old else old.withTags(emptyMap(), gone).noting(gone.map(Op::tag))
        }
    }

    public fun joinGroup(group: String) {
        if (!named("group name", group)) return
        if (group == "." || group == "..") {
            // However they are written, Android's HTTP client takes them out of the path, and the call becomes another one.
            PushLog.warn("ignored: \".\" and \"..\" cannot be the name of a group")
            return
        }
        change(listOf(Op.group(group))) { old ->
            val last = old.mergeable()
            when {
                group in old.wanted.groups -> old
                // It was about to leave: now nothing has to be said.
                last is Op.Leave && last.group == group -> old.copy(queue = old.queue.dropLast(1))
                else -> old.plus { Op.Join(it, group) }
            }
        }
    }

    public fun leaveGroup(group: String) {
        if (!named("group name", group) || group == "." || group == "..") return
        val subject = Op.group(group)
        change(listOf(subject)) { old ->
            val last = old.mergeable()
            when {
                group !in old.wanted.groups && !old.mayStillHave(subject) -> old
                last is Op.Join && last.group == group -> old.copy(queue = old.queue.dropLast(1))
                else -> old.plus { Op.Leave(it, group) }.noting(listOf(subject))
            }
        }
    }

    /**
     * Whether to ask the server to take away something that does not show here. Once a day
     * for each: some apps say at every start all that the person is not in.
     */
    private fun Kept.mayStillHave(subject: String): Boolean =
        !blank && queue.none { subject in it.subjects } && now() - (removedAt[subject] ?: -DAY) !in 0 until DAY

    private fun Kept.noting(subjects: Collection<String>): Kept {
        val at = now()
        val recent = removedAt.filterValues { at - it in 0 until DAY }
        return copy(removedAt = (if (recent.size + subjects.size > MAX_REMOVED) emptyMap() else recent) + subjects.take(MAX_REMOVED).associateWith { at })
    }

    /** [proof] is made by the app's backend; here it is only carried. */
    public fun login(userId: String, proof: String) {
        if (length(userId) !in 1..MAX_USER || proof.isEmpty()) {
            PushLog.warn("login ignored: it needs a user id of 1 to $MAX_USER characters and a proof")
            return
        }
        change(listOf(Op.USER)) { old ->
            // Somebody else from here on: what they do does not come from what the one before opened.
            val from = if (old.wanted.user == null || old.wanted.user == userId) old else old.copy(lastOpened = null, lastOpenedAt = 0)
            val base = from.withoutPendingUser().copy(proof = proof, waitingUser = null)
            // Already this user, or about to be: only the proof is newer.
            if (base.wanted.user == userId) base else base.plus { Op.Login(it, userId, proof) }
        }
        noticePerson()
    }

    public fun logout() {
        change(listOf(Op.USER)) { before ->
            // Whoever comes next did not open it. With nobody logged in nothing ends: many apps call this at every start.
            val ends = before.wanted.user != null || before.waitingUser != null
            val old = if (ends) before.copy(lastOpened = null, lastOpenedAt = 0, waitingUser = null) else before
            val base = old.withoutPendingUser()
            when {
                base.wanted.user != null -> base.copy(proof = null).plus { Op.Logout(it) }
                base.queue.size != old.queue.size || old.proof != null -> base.copy(proof = null)
                else -> old
            }
        }
        noticePerson()
    }

    /**
     * Somebody else may be who uses the app: because it says so, because the server does, because a
     * login was refused, or since the last run. What was for the last person goes then at once.
     */
    private fun noticePerson() { inApp?.use(kept.wanted.user) }

    /** Null, or a blank one, goes back to the language of the device. */
    public fun setLanguage(language: String?) {
        val new = language?.takeIf(String::isNotBlank)
        if (new != null && length(new) > MAX_LANGUAGE) {
            PushLog.warn("language ignored: it has at most $MAX_LANGUAGE characters")
            return
        }
        edit { if (it.language == new) it else it.copy(language = new, due = !it.blank) }
        inApp?.judgedAgain()
        wake.trySend(Unit)
    }

    public fun optIn() {
        edit { if (it.optedIn && !it.blank) it else it.copy(optedIn = true, blank = false, due = true) }
        wake.trySend(Unit)
    }

    /** The person wants something of this again: what ends the silence after an erase, and changes nothing else. */
    public fun startAgain() {
        edit { if (it.blank) it.copy(blank = false, due = true) else it }
        wake.trySend(Unit)
    }

    /** The server keeps the device and stops sending to it. */
    public fun optOut() {
        edit { if (it.optedIn) it.copy(optedIn = false, due = !it.blank) else it }
        wake.trySend(Unit)
    }

    /**
     * Forgets everything here at once, and asks the server to erase the device as
     * soon as it answers. The server then hears nothing more until the person
     * chooses something again, and that is a new device.
     */
    public fun erase() {
        inApp?.forget()
        edit { old ->
            Kept(
                deviceId = old.deviceId, queue = listOf(Op.Erase(old.nextSeq)), nextSeq = old.nextSeq + 1,
                report = old.report, reportedAt = old.reportedAt, blank = true, asked = old.asked,
                appId = old.appId, baseUrl = old.baseUrl, appKey = old.appKey, known = old.known,
            )
        }
        wake.trySend(Unit)
    }

    /** Somebody opened the notification of this message, or pressed its [button]. Kept until the server hears it. */
    public fun opened(messageId: String, button: String? = null) {
        if (!messageIds.matches(messageId)) return
        val pressed = button?.takeIf(messageIds::matches)
        edit { old -> if (old.blank) old else old.copy(lastOpened = messageId, lastOpenedAt = now()).counting { Op.Opened(it, messageId, pressed, happened()) } }
        wake.trySend(Unit)
    }

    /**
     * Something the app cares about happened. It goes with the last message opened here
     * in the last day, as it is now: what is opened later did not bring it. Kept until
     * the server hears it. [id] makes a repeated one count once; without one each call
     * counts, and gets an id here so that a try after a lost answer does not count again.
     */
    public fun outcome(name: String, value: Double? = null, id: String? = null) {
        if (!messageIds.matches(name)) {
            PushLog.warn("outcome ignored: its name has 1 to $MAX_NAME letters, digits, \"_\" or \"-\"")
            return
        }
        if (value != null && !(Math.abs(value) <= MAX_VALUE)) {
            PushLog.warn("outcome ignored: its value is a number up to 1e9, either way")
            return
        }
        if (id != null && !named("id of an outcome", id)) return
        val known = id ?: Kept.newOutcomeId()
        edit { old ->
            if (old.blank) return@edit old
            val from = old.lastOpened.takeIf { now() - old.lastOpenedAt in 0 until DAY }
            old.counting { Op.Outcome(it, name, value, from, known, happened()) }
        }
        wake.trySend(Unit)
    }

    /**
     * Something happened in the app, with its details: a text, a number, a boolean or a [TagValue] of one of them; one that is
     * null is left out. Kept until the server hears it, with an id made here so that a try after a lost answer does not
     * count again. One the server would refuse is ignored.
     */
    public fun event(name: String, properties: Map<String, Any?> = emptyMap()) {
        val known = LinkedHashMap<String, TagValue>()
        for ((key, value) in properties) known[key] = TagValue.of(value ?: continue) ?: return ignoredEvent(NOT_A_PROPERTY)
        eventProblem(name, known)?.let { return ignoredEvent(it) }
        val id = Kept.newEventId()
        edit { old -> if (old.blank) old else old.counting { Op.Event(it, name, known, id, happened()) } }
        wake.trySend(Unit)
    }

    private fun ignoredEvent(why: String) = PushLog.warn("event ignored: $why")

    /** Null when the event is fine, or why it is not. */
    private fun eventProblem(name: String, properties: Map<String, TagValue>): String? = when {
        !messageIds.matches(name) -> "its name has 1 to $MAX_NAME letters, digits, \"_\" or \"-\""
        properties.size > MAX_PROPERTIES -> "it has at most $MAX_PROPERTIES properties"
        !properties.keys.all(messageIds::matches) -> "the name of a property has 1 to $MAX_NAME letters, digits, \"_\" or \"-\""
        properties.values.any { it is TagValue.TextList } -> NOT_A_PROPERTY
        properties.values.any { it is TagValue.Number && (it.value.isNaN() || it.value.isInfinite()) } -> "a number in a property must be finite"
        properties.values.any { it is TagValue.Text && length(it.value) > MAX_TEXT } -> "a text in a property has at most $MAX_TEXT characters"
        Json.write(properties.mapValues { it.value.raw }).toByteArray(Charsets.UTF_8).size > MAX_PROPERTY_BYTES -> "its properties have at most $MAX_PROPERTY_BYTES bytes in all"
        else -> null
    }

    /** Something happened with a message inside the app. Kept until the server hears it. */
    public fun inApp(report: InAppReport) {
        edit { old -> if (old.blank) old else old.counting { Op.InApp(it, report, happened()) } }
        wake.trySend(Unit)
    }

    /** Asks for the messages inside the app now, whatever was said before. */
    public fun refreshInApp() {
        inApp?.want()
        wake.trySend(Unit)
    }

    /**
     * The message arrived. Call it only when the message asks for a receipt: the
     * server picks a share of the devices. It waits with the rest, once for each message: the system may end the
     * process soon after a message, so a caller that can wait a moment waits for [confirmed] of a [mark].
     */
    public suspend fun received(messageId: String) {
        if (!messageIds.matches(messageId)) return
        edit { old ->
            if (old.blank || old.queue.any { it is Op.Received && it.message == messageId }) old
            else old.counting { Op.Received(it, messageId, now()) }
        }
        wake.trySend(Unit)
    }

    /** Call it when the app comes to the front, and when the token or the permission changes. */
    public fun refresh() {
        wake.trySend(Unit)
    }

    // Changes, before they are sent

    /** The one place that changes [state]. A function of its own, as the loop inside `update` would go in each of its thirty places. */
    private fun edit(make: (Kept) -> Kept) {
        // After the change, so that whoever it wakes up reads the newest.
        if (state.getAndUpdate(make) !== state.value) changes.update { it + 1 }
    }

    /** [subjects]: what it is about, as [Op.subjects]. A refusal of before counts no more. */
    private fun change(subjects: Collection<String>, make: (Kept) -> Kept) {
        edit { before ->
            val old = if (subjects.none { it in before.refused }) before else before.copy(refused = before.refused - subjects.toSet())
            // Choosing something is what ends the silence after an erase.
            make(old).let { if (it === old) old else it.copy(blank = false, due = it.due || old.blank) }
        }
        wake.trySend(Unit)
    }

    private fun named(what: String, name: String): Boolean {
        val fits = length(name) in 1..MAX_NAME
        if (!fits) PushLog.warn("ignored: a $what has 1 to $MAX_NAME characters")
        return fits
    }

    /** In characters, as the server counts: an emoji is one, and two for `length`. */
    private fun length(text: String): Int = text.codePointCount(0, text.length)

    private fun Kept.plus(op: (Long) -> Op): Kept = copy(queue = queue + op(nextSeq), nextSeq = nextSeq + 1)

    /** A phone with no connection for weeks must not fill its disk with counts: the oldest goes. */
    private fun happened(): Happened {
        val clock = uptime()
        return Happened(now(), clock?.first, clock?.second)
    }

    /**
     * `X-Ago`: how many whole seconds ago it happened, worked out again at each try. By the clock that keeps counting
     * when the phone has not started again since, else by the phone's time. None when it was just now, or cannot be right.
     */
    private fun ago(happened: Happened?): Map<String, String> {
        happened ?: return emptyMap()
        val clock = uptime()
        val seconds = if (clock != null && happened.uptime != null && !happened.boot.isNullOrEmpty() && happened.boot == clock.second &&
            clock.first >= happened.uptime
        ) {
            (clock.first - happened.uptime) / 1_000
        } else {
            now() - happened.at
        }
        return if (seconds in 1..MAX_AGO) mapOf("X-Ago" to seconds.toString()) else emptyMap()
    }

    private fun Kept.counting(op: (Long) -> Op): Kept {
        val all = plus(op)
        // Events, which an app may say all day long, have a limit of their own: they never take the place of an opening or an outcome.
        val isEvent = all.queue.last() is Op.Event
        val alike = queue.filter { it is Op.Count && (it is Op.Event) == isEvent }
        if (alike.size < MAX_COUNTS) return all
        PushLog.warn("too many ${if (isEvent) "events" else "openings and outcomes"} wait for a connection: the oldest is dropped")
        return all.copy(queue = all.queue - alike.first())
    }

    /** The last change waiting, unless it is already on its way. */
    private fun Kept.mergeable(): Op? = queue.lastOrNull()?.takeIf { it.seq != sending }

    /** Two changes of tags in a row go up as one. */
    private fun Kept.withTags(set: Map<String, TagValue>, remove: Set<String>): Kept {
        val last = mergeable()
        if (last !is Op.Tags) return plus { Op.Tags(it, set, remove) }
        // A tag that only ever existed in this waiting change needs no removal.
        val before = queue.dropLast(1).fold(confirmed) { profile, op -> profile.after(op) }.tags
        val merged = Op.Tags(last.seq, last.set - remove + set, (last.remove - set.keys + remove.filter { it in before || it !in last.set }).toCollection(LinkedHashSet()))
        val rest = queue.dropLast(1)
        return copy(queue = if (merged.set.isEmpty() && merged.remove.isEmpty()) rest else rest + merged)
    }

    /** A login or a logout that has not left yet is replaced by the next one. */
    private fun Kept.withoutPendingUser(): Kept {
        val last = mergeable()
        return if (last is Op.Login || last is Op.Logout) copy(queue = queue.dropLast(1)) else this
    }

    /** As a device the server has never seen, with all that was chosen waiting to go up again. */
    private fun everything(old: Kept): Kept {
        val wanted = old.wanted
        var seq = old.nextSeq
        val queue = ArrayList<Op>()
        if (wanted.tags.isNotEmpty()) queue += Op.Tags(seq++, wanted.tags, emptySet())
        for (group in wanted.groups) queue += Op.Join(seq++, group)
        if (wanted.user != null) {
            val proof = old.queue.filterIsInstance<Op.Login>().lastOrNull { it.user == wanted.user }?.proof?.ifEmpty { null } ?: old.proof
            // With no proof at hand, the app is asked for one when its turn comes.
            queue += Op.Login(seq++, wanted.user, proof.orEmpty())
        }
        queue += old.queue.filter { it is Op.Count }
        return old.copy(confirmed = Profile(), queue = queue, nextSeq = seq, report = null, reportedAt = 0, asked = false, due = !old.blank, registration = old.registration + 1)
    }

    // Keeping the server up to date

    private enum class Outcome { DONE, LATER, SLOW_DOWN, GIVE_UP, HALT }
    private class Stop(val outcome: Outcome) : Exception()

    private suspend fun sync() {
        // Before anything is read: what is asked for from here on may not be in this run.
        val mark = marks.get()
        // Also before the server hears the identity: it must be here if the app is closed now.
        persist()
        if (halted) return
        // On every wake of the app, and in the next run too.
        if (!kept.blank || kept.queue.isNotEmpty()) kept.hold().let { left ->
            if (left > 0) return comeBackIn(left * 1_000)
        }
        tryLoginAgain()
        val outcome = try {
            flush()
            askForInApp()
            Outcome.DONE
        } catch (_: IOException) {
            Outcome.LATER
        } catch (stop: Stop) {
            stop.outcome
        }
        persist()
        retry?.cancel()
        when (outcome) {
            Outcome.DONE -> {
                attempt = 0
                strikes = 0
                settled.value = mark
            }
            Outcome.LATER, Outcome.SLOW_DOWN -> tryLater()
            // The next change, or the next time the app opens.
            Outcome.GIVE_UP -> strikes = 0
            Outcome.HALT -> { halted = true; settled.value = Long.MAX_VALUE }
        }
        // After the rest, and apart: that server may be gone, and nobody waits for it. Only once the server of this app has the
        // phone: with a wrong app id or key, the device of before is the only one there is.
        if (farewells.left.isNotEmpty() && (kept.report != null || kept.blank) && parting?.isActive != true) {
            partingWait = 30_000
            parting = after(0) { part() }
        }
    }

    /** With waits of its own, from half a minute to six hours. */
    private fun part() {
        for (one in farewells.left) if (scope.isActive) farewells.say(transport, one)
        if (farewells.left.isEmpty() || retryDelays.isEmpty()) return
        parting = after((partingWait * (1 + jitter() / 2)).toLong()) { part() }
        partingWait = minOf(partingWait * 2, 6 * 3_600_000L)
    }

    private suspend fun flush() {
        // The changes of tags wait for the next run, and the rest go on without them.
        var tagsWait = false
        while (true) {
            // Marked in the same step that reads it: a change made right now is either in what is sent, or waits its turn.
            val marked = state.updateAndGet { old -> old.copy(sending = old.queue.firstOrNull { !(tagsWait && it is Op.Tags) }?.seq ?: 0) }
            val op = marked.queue.firstOrNull { it.seq == marked.sending } ?: break
            if (op is Op.Erase) {
                erase(op)
                continue
            }
            register()
            try {
                send(op)
            } catch (error: Exception) {
                // They go by PATCH, which some networks block while the rest of the calls pass, and no other change depends on them.
                if (op !is Op.Tags || !(error is IOException || error is Stop && error.outcome == Outcome.LATER)) throw error
                tagsWait = true
            }
        }
        if (!kept.blank) register()
        if (tagsWait) throw Stop(Outcome.LATER)
    }

    /**
     * Asks which messages inside the app are for this device, when it is time: once in an hour at
     * most, and only of an app that has some. Nothing else waits for them, so a failure is only
     * for the next time.
     */
    private suspend fun askForInApp() {
        val store = inApp ?: return
        if (kept.blank) return
        noticePerson()
        val turn = store.turnToAsk() ?: return
        val answer = try { call(Call("GET", "in-app")) } catch (_: IOException) { return }
        when {
            answer.status == 200 -> InAppAnswer.of(answer.body)?.let { store.take(it, turn) }
            slowsDown(answer) -> later(answer)
            // A server from before them.
            answer.status == 404 && code(answer) != "unknown_device" -> store.take(InAppAnswer(), turn)
        }
    }

    /**
     * A code that adds this device to the test devices of the app (`POST device/test-code`). Only once the server knows
     * the device: before, it throws [TestDeviceCodeException.Reason.NOT_REGISTERED] and sends nothing. The caller decides
     * whether this build may ask at all.
     */
    public suspend fun testDeviceCode(): TestDeviceCode {
        val now = kept
        if (halted || now.blank || now.report == null) throw TestDeviceCodeException(Reason.NOT_REGISTERED)
        now.hold().takeIf { it > 0 }?.let { throw TestDeviceCodeException(Reason.TOO_MANY_REQUESTS, it) }
        PushLog.debug("POST device/test-code")
        val answer = try { call(Call("POST", "device/test-code")) } catch (_: IOException) {
            throw TestDeviceCodeException(Reason.OFFLINE)
        }
        if (answer.status in 200..299) {
            val body = Json.parseObject(answer.body).orEmpty()
            val code = body.matching("code", testCodes)
            val expiresAt = (body["expiresAt"] as? Number)?.toLong()
            if (code == null || expiresAt == null) throw TestDeviceCodeException(Reason.REFUSED, status = answer.status)
            return TestDeviceCode(code, expiresAt)
        }
        if (slowsDown(answer)) {
            holdOff(answer)
            throw TestDeviceCodeException(Reason.TOO_MANY_REQUESTS, seconds(answer.retryAfter))
        }
        val code = code(answer)
        if (code == "unknown_device") throw TestDeviceCodeException(Reason.NOT_REGISTERED)
        throw TestDeviceCodeException(Reason.REFUSED, status = answer.status, code = code)
    }

    /**
     * One call about a live activity, which nothing else waits for. Null: it could not be made now, and may be later.
     * What was asked for before has to be at the server first: see [mark] and [confirmed].
     */
    public suspend fun live(method: String, path: String, body: String?): HttpAnswer? {
        val now = kept
        if (halted || now.blank || now.report == null || now.hold() > 0) return null
        PushLog.debug("$method $path")
        val answer = try { call(Call(method, path, body?.let(Json::parseObject))) } catch (_: IOException) { return null }
        if (slowsDown(answer)) holdOff(answer)
        if (code(answer) == "unknown_device") forgotten(now)
        return answer.takeUnless { slowsDown(it) || it.status >= 500 || code(it) == "unknown_device" }
    }

    /**
     * The server said it to a call that nothing waits for, made as [then]: it hears of the device again now. Once in an hour: each part
     * tells again what it told before, and with a server that never knows the device that would go on without end.
     */
    private fun forgotten(then: Kept) {
        // Another call was told the same, and the device is on its way already.
        if (kept.registration != then.registration || kept.deviceId != then.deviceId) return
        if (now() - forgottenAt in 0 until HOUR) return
        forgottenAt = now()
        introduceAgain()
        wake.trySend(Unit)
    }

    private fun introduceAgain() {
        PushLog.info("the server does not know this device: introducing it again")
        // Not over an erase asked for meanwhile, which comes next and leaves another identity.
        edit { old -> if (old.queue.any { it is Op.Erase }) old else everything(old) }
    }

    private fun tryLater() {
        if (retryDelays.isEmpty()) return
        // Spread as the waits a server asks for: the phones a server lost at the same moment would
        // otherwise all come back at the same moment, and take it down again.
        val wait = (retryDelays[minOf(attempt, retryDelays.lastIndex)] * (1 + jitter() / 2)).toLong()
        attempt++
        comeBackIn(maxOf(wait, kept.hold() * 1_000))
    }

    private fun comeBackIn(millis: Long) {
        if (retryDelays.isEmpty()) return
        retry?.cancel()
        retry = after(millis) { wake.trySend(Unit) }
    }

    /** [work] may block. */
    private fun after(millis: Long, work: () -> Unit): Job = scope.launch(io) {
        delay(millis)
        work()
    }

    // A server that asks for less

    /** The seconds it has still to be left alone, or 0. A clock set back does not make them more. */
    private fun Kept.hold(): Long = (waitUntil - now()).takeIf { it in 1..DAY } ?: 0

    private fun slowsDown(answer: HttpAnswer): Boolean = answer.status == 429 || answer.status == 503 && answer.retryAfter != null

    /**
     * At least what it asks for, and a day at most: a proxy may say a year. Every phone it told
     * at once would come back at once, so each waits up to half as much again.
     */
    private fun holdOff(answer: HttpAnswer) {
        val asked = maxOf(seconds(answer.retryAfter) ?: 60, 1)
        val wait = Math.ceil(asked * (1 + jitter() / 2)).toLong().coerceIn(1, DAY)
        edit { it.copy(waitUntil = now() + wait) }
        PushLog.info("the server asked to slow down (status ${answer.status}): nothing is sent for $wait seconds")
    }

    /** The header has a number or a date. Null without one that can be read. */
    private fun seconds(header: String?): Long? {
        val text = header?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return null
        if (text.all { it in '0'..'9' }) return (text.toLongOrNull() ?: DAY).coerceAtMost(DAY)
        // Not `java.time`, which Android has only since 8.
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        return try { format.parse(text)?.let { (it.time / 1_000 - now()).coerceIn(0, DAY) } } catch (_: ParseException) { null }
    }

    /** A login whose proof was refused, perhaps because the app's backend was down: the app may have a new one now. */
    private fun tryLoginAgain() {
        if (retriedLogin || proofProvider == null || kept.waitingUser == null) return
        retriedLogin = true
        edit { old ->
            val user = old.waitingUser
            if (user == null || old.queue.any { Op.USER in it.subjects }) old.copy(waitingUser = null)
            else old.copy(waitingUser = null, refused = old.refused - Op.USER).plus { Op.Login(it, user, "") }
        }
    }

    private suspend fun register() {
        val device = kept
        val last = device.report
        val allowed = device.optedIn && platform.notificationsAllowed()
        val report = Report(
            token = if (!tokenOnceAllowed || allowed) platform.token()?.takeIf(::isToken) else null,
            language = (device.language ?: platform.language()).take(MAX_LANGUAGE).ifBlank { "und" },
            appVersion = appVersion.take(MAX_NAME).ifBlank { "0" },
            allowed = allowed,
            timezone = if (now() - device.timezoneRefusedAt in 0 until DAY) null else platform.timezone()?.takeIf(::isTimezone),
        )
        // Without a token the rest is compared with the one already sent.
        val comparable = report.copy(token = report.token ?: last?.token)
        // Once a day is enough when nothing changed, and only with somebody there: the server takes it
        // for the app being used, and a message that wakes the app up is not that.
        // Asked after the token, which takes a moment: a start begins before its first screen shows.
        val open = visible()
        if (comparable == last && (now() - device.reportedAt in 0 until DAY || !open)) {
            edit { it.copy(due = it.saysOtherThan(device)) }
            return
        }
        if (comparable != last) edit { it.copy(due = !it.blank) }

        var said = comparable
        val opening = mapOf("X-App-Open" to if (open) "1" else "0")
        val isFirst = device.report == null && !device.asked
        if (isFirst) {
            // Before it leaves: its answer may be lost, or the app closed, and an erase has to reach the server all the same.
            edit { it.copy(asked = true) }
            persist()
        }
        val answer = try {
            val first = introduce(report, opening)
            // A server from before the time zones refuses the field, and one that has them may not
            // know this one. Neither is worth a device that does not register.
            if (report.timezone != null && first.status == 400 && code(first).let { it == null || it == "invalid" }) {
                said = comparable.copy(timezone = null)
                introduce(report.copy(timezone = null), opening)
            } else {
                first
            }
        } catch (_: CannotSendException) {
            halt("the server cannot be called: check the base URL and the app key", 0, null)
        } catch (error: IOException) {
            // Without a connection it did not leave.
            if (isFirst && (error is ConnectException || error is UnknownHostException || error is NoRouteToHostException)) edit { it.copy(asked = false) }
            throw error
        }
        when (kind(answer)) {
            Kind.OK -> {
                val profile = Profile.of(answer.body)
                // An erase asked for meanwhile wins: the identity it erases is the one that just registered.
                val zoneRefused = said.timezone != comparable.timezone
                if (zoneRefused) PushLog.info("the server does not take the time zone: not sent for a day")
                edit { old ->
                    val confirmed = profile ?: old.confirmed
                    val reportedAt = if (open) now() else old.reportedAt
                    val timezoneRefusedAt = if (zoneRefused) now() else old.timezoneRefusedAt
                    old.copy(confirmed = confirmed, report = said, reportedAt = reportedAt, due = old.saysOtherThan(device), timezoneRefusedAt = timezoneRefusedAt, waitUntil = 0, known = true)
                }
                refused = false
                noticePerson()
                hearInApp(answer)
                PushLog.debug("registered device ${device.deviceId}")
            }
            Kind.UNAUTHORIZED -> {
                unauthorized(answer)
                // Now as the new device. A second refusal ends the run.
                register()
            }
            Kind.NOT_THIS_APP, Kind.LOST -> wrongApp(answer)
            Kind.INVALID, Kind.BAD_PROOF -> halt("the server refused the registration with status ${answer.status}", answer.status, code(answer))
            Kind.LATER -> later(answer)
        }
    }

    private suspend fun introduce(report: Report, opening: Map<String, String>): HttpAnswer = call(
        Call(
            "PUT", "device",
            fieldsOf(
                "platform" to "android", "token" to report.token, "language" to report.language, "appVersion" to report.appVersion,
                "allowed" to report.allowed, "timezone" to report.timezone,
            ),
            opening,
        ),
    )

    private fun later(answer: HttpAnswer): Nothing {
        if (!slowsDown(answer)) throw Stop(Outcome.LATER)
        holdOff(answer)
        throw Stop(Outcome.SLOW_DOWN)
    }

    /** The language or the switch changed since [then]: there is more to say than what was just said. */
    private fun Kept.saysOtherThan(then: Kept): Boolean = !blank && (language != then.language || optedIn != then.optedIn)

    private class Call(val method: String, val path: String, val body: Map<String, Any?>? = null, val headers: Map<String, String> = emptyMap())

    /** How the server is told of [op]. */
    private fun callFor(op: Op): Call = when (op) {
        is Op.Tags -> Call("PATCH", "device/tags", fieldsOf("set" to Op.raw(op.set).ifEmpty { null }, "remove" to op.remove.ifEmpty { null }))
        is Op.Join -> Call("PUT", "device/groups/" + encode(op.group))
        is Op.Leave -> Call("DELETE", "device/groups/" + encode(op.group))
        is Op.Login -> Call("PUT", "device/user", mapOf("user" to op.user, "proof" to op.proof))
        is Op.Logout -> Call("DELETE", "device/user")
        is Op.Opened -> Call("POST", "messages/${op.message}/opened", op.button?.let { mapOf("button" to it) }, ago(op.happened))
        is Op.Received -> Call("POST", "messages/${op.message}/received")
        is Op.Outcome -> Call(
            "POST", "device/outcomes", fieldsOf("name" to op.outcome, "value" to op.value, "message" to op.message, "id" to op.id),
            ago(op.happened),
        )
        is Op.Event -> Call(
            "POST", "device/events", fieldsOf("name" to op.event, "properties" to Op.raw(op.properties).ifEmpty { null }, "id" to op.id),
            ago(op.happened),
        )
        is Op.InApp -> Call(
            "POST", "in-app/" + encode(op.report.campaign) + "/events",
            fieldsOf("event" to op.report.event, "ticket" to op.report.ticket, "button" to op.report.button), ago(op.happened),
        )
        is Op.Erase -> Call("DELETE", "device")
    }

    private suspend fun send(next: Op) {
        // One that waits without a proof, after a start, takes the one that the app gave since.
        val op = if (next is Op.Login && next.proof.isEmpty() && kept.wanted.user == next.user) Op.Login(next.seq, next.user, kept.proof.orEmpty()) else next
        // Too late to say anything about the message.
        if (op is Op.Received && now() - op.at !in 0 until MAX_RECEIPT_AGE) return edit { it.without(op).copy(sending = 0) }
        try {
            // Null: a login with no proof, which the server need not refuse.
            val answer = if (op is Op.Login && op.proof.isEmpty()) null else call(callFor(op))
            val said = answer?.let(::kind) ?: Kind.BAD_PROOF
            // With no code, the same call just registered with this secret, so it is the proof that is refused.
            if (op is Op.Login && (said == Kind.BAD_PROOF || said == Kind.UNAUTHORIZED && answer?.let(::code) == null)) return proofRefused(op, answer)
            if (answer == null) return
            when (said) {
                Kind.OK -> {
                    // Every change answers the device as the server now has it; a count answers nothing.
                    val profile = if (op is Op.Count) null else Profile.of(answer.body)
                    if (op !is Op.Count) {
                        noticePerson()
                        hearInApp(answer)
                        // The server may judge otherwise who this device is for.
                        inApp?.judgedAgain()
                    }
                    // If it is gone meanwhile, somebody erased their data, and this answer is about what was erased.
                    edit { old -> if (op in old) old.without(op).copy(confirmed = profile ?: old.confirmed.after(op)) else old }
                }
                // With no code it is a server from before the events, and introducing the device again would not give it them.
                Kind.LOST -> if (op is Op.Event && code(answer) == null) drop(op, answer) else lost()
                Kind.UNAUTHORIZED -> unauthorized(answer)
                Kind.NOT_THIS_APP -> wrongApp(answer)
                Kind.INVALID, Kind.BAD_PROOF -> drop(op, answer)
                // The device said all the events of its day, and is refused until the day ends: to wait for that would hold
                // everything else too.
                Kind.LATER -> if (op is Op.Event && answer.status == 429 && code(answer) == "slow_down") drop(op, answer) else later(answer)
            }
        } catch (_: CannotSendException) {
            // First in the queue for ever, it would keep everything behind it here.
            drop(op, null)
        } finally {
            edit { it.copy(sending = 0) }
        }
    }

    private operator fun Kept.contains(op: Op): Boolean = queue.any { it.seq == op.seq }

    private fun Kept.without(op: Op): Kept = copy(queue = queue.filterNot { it.seq == op.seq })

    private fun Kept.replacing(op: Op, other: Op): Kept = copy(queue = queue.map { if (it.seq == op.seq) other else it })

    /** Every answer about the device says whether the app has any message to show inside it. */
    private fun hearInApp(answer: HttpAnswer) {
        val device = Json.parseObject(answer.body) ?: return
        inApp?.heard(InAppAnswer.refreshAfter(Json.asObject(device["inApp"])))
    }

    /** The server will never take it. [answer] is null when the request could not even be made. */
    private fun drop(op: Op, answer: HttpAnswer?) {
        edit { old ->
            // Not if it was erased meanwhile.
            if (op in old) old.without(op).copy(refused = old.refused + op.subjects) else old
        }
        when (op) {
            is Op.Outcome -> PushLog.warn("the outcome ${op.outcome} is dropped: ${why(answer)}")
            is Op.Event -> PushLog.warn("the event ${op.event} is dropped: ${why(answer)}")
            is Op.Received -> PushLog.warn("the arrival of ${op.message} is dropped: ${why(answer)}")
            is Op.InApp -> PushLog.warn("what happened with a message inside the app is dropped: ${why(answer)}")
            else -> report(op.kind, op.names, answer)
        }
    }

    private fun why(answer: HttpAnswer?): String = if (answer == null) "it could not be sent" else "status ${answer.status}, code ${code(answer) ?: "none"}"

    private fun report(kind: ChangeKind, names: List<String>, answer: HttpAnswer?) {
        PushLog.warn("a change was refused and is dropped: $kind, ${why(answer)}")
        onRefused?.invoke(RefusedChange(kind, names, answer?.status ?: 0, answer?.let(::code)))
    }

    /** A proof lasts an hour at most: the app may have a newer one. Asked once for each login. */
    private suspend fun proofRefused(op: Op.Login, answer: HttpAnswer?) {
        val provider = proofProvider
        if (provider != null && askedProofFor != op.seq) {
            askedProofFor = op.seq
            // Not again in this run, unless the app gives another way.
            retriedLogin = true
            val fresh = away {
                try {
                    provider.proof(op.user)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // The app's code: whatever it throws, there is no proof now.
                    null
                }
            }
            if (!fresh.isNullOrEmpty()) return edit { old ->
                val proof = if (old.proof == op.proof || old.proof == null) fresh else old.proof
                old.replacing(op, Op.Login(op.seq, op.user, fresh)).copy(proof = proof)
            }
        }
        PushLog.warn("no good login proof: the device stays logged out until the next login")
        edit { old ->
            if (op !in old) return@edit old
            // Somebody else is still logged in there, and it is not who uses the app now.
            val out = old.confirmed.user != null && old.confirmed.user != op.user
            // Somebody logged in or out while this one was on its way: that is the last word.
            val isLast = old.queue.none { it.seq > op.seq && Op.USER in it.subjects }
            val next = if (out) old.replacing(op, Op.Logout(op.seq)) else old.without(op)
            val told = if (isLast) next.copy(refused = old.refused + op.subjects, waitingUser = op.user) else next
            if (old.proof == op.proof) told.copy(proof = null) else told
        }
        report(op.kind, op.names, answer)
    }

    /** The server lost this device: introduce it again, with everything. */
    private fun lost() {
        strikes++
        // A server that forgets the device as soon as it registers: not a loop worth running.
        if (strikes > MAX_STRIKES) throw Stop(Outcome.GIVE_UP)
        introduceAgain()
    }

    /**
     * The server knows this id with another secret: only a new identity settles it.
     * A server that gives no code answers the same to a wrong app key. If the new
     * identity is refused too it is the key, and nothing more is sent in this run.
     */
    private fun unauthorized(answer: HttpAnswer) {
        if (refused) halt("the server refused a new device too: check the app key", answer.status, code(answer))
        refused = true
        PushLog.warn("the server refused this device: starting again as a new one")
        newIdentity { everything(it) }
    }

    private fun wrongApp(answer: HttpAnswer): Nothing {
        val why = if (answer.status == 401) "the server refused the app key: check the app key" else "the server knows no app with this id: check the app id and the base URL"
        halt(why, answer.status, code(answer))
    }

    private fun halt(why: String, status: Int, code: String?): Nothing {
        PushLog.error("$why. Nothing more is sent until the app starts again.")
        onRefused?.invoke(RefusedChange(ChangeKind.REGISTRATION, emptyList(), status, code))
        throw Stop(Outcome.HALT)
    }

    private fun newIdentity(with: (Kept) -> Kept) {
        secret = Kept.newSecret()
        secrets.write(secret)
        val id = Kept.newDeviceId()
        edit { with(it).copy(deviceId = id) }
    }

    private suspend fun erase(op: Op.Erase) {
        // A device the server never took has nothing there to erase.
        if (kept.report != null || kept.asked) {
            val answer = call(callFor(op))
            when (kind(answer)) {
                // Erased, or never known.
                Kind.OK, Kind.LOST -> {}
                Kind.LATER -> later(answer)
                // The right key will erase it.
                Kind.NOT_THIS_APP -> wrongApp(answer)
                // Not this one's to erase.
                Kind.UNAUTHORIZED, Kind.BAD_PROOF, Kind.INVALID -> report(op.kind, op.names, answer)
            }
        }
        newIdentity { old -> old.without(op).copy(confirmed = Profile(), report = null, reportedAt = 0, asked = false) }
    }

    private enum class Kind { OK, UNAUTHORIZED, BAD_PROOF, NOT_THIS_APP, LOST, INVALID, LATER }

    /** The server's own word for a refusal. Null from an older server, or from a machine in between. */
    private fun code(answer: HttpAnswer): String? = Json.parseObject(answer.body)?.get("code") as? String

    private fun kind(answer: HttpAnswer): Kind = when (answer.status) {
        in 200..299 -> Kind.OK
        401 -> when (code(answer)) {
            "bad_app_key" -> Kind.NOT_THIS_APP
            "bad_proof" -> Kind.BAD_PROOF
            else -> Kind.UNAUTHORIZED
        }
        404 -> when (code(answer)) {
            "unknown_app" -> Kind.NOT_THIS_APP
            // The server has no such call: introducing the device again would not give it one.
            "not_found" -> Kind.INVALID
            else -> Kind.LOST
        }
        in FINAL -> Kind.INVALID
        // Anything else is some machine in between, or the server having a bad time: nothing is dropped for it.
        else -> Kind.LATER
    }

    private suspend fun call(call: Call): HttpAnswer {
        val headers = call.headers + identity(appKey, kept.deviceId, secret)
        val request = HttpRequest(call.method, base + call.path, headers, call.body?.let(Json::write))
        val answer = away { transport.send(request) }
        // The platform answers nothing or JSON. A page, as a proxy's or a sign-in page, is not its answer: the same as
        // no connection, so that nothing is taken as done.
        if (answer.status in 200..299 && !isPlatformBody(answer.body)) throw IOException("an answer that is not the platform's")
        return answer
    }

    // The file

    /** What blocks: the disk, the network and the code of the app. The one lambda that suspends, as each brings a class of its own. */
    private suspend fun <T> away(work: () -> T): T = withContext(io) { work() }

    private suspend fun persist() {
        noticePerson()
        away(::write)
    }

    private fun write() {
        inApp?.save()
        val current = kept.lasting
        if (current != written && stateFile.replaceText(current.toJson())) written = current
    }

    /** Writes what no [sync] came to write. Only once the scope has ended, and before another reads the same files. Blocks. */
    public fun close(): Unit = write()

    internal companion object {
        /** What the server answers to a change it will never take. */
        val FINAL = listOf(400, 401, 404, 409, 413, 422)

        fun identity(appKey: String, deviceId: String, secret: String): Map<String, String> =
            mapOf("X-App-Key" to appKey, "X-Device-Id" to deviceId, "X-Device-Secret" to secret, "Accept" to "application/json")

        fun isPlatformBody(body: String): Boolean = body.isBlank() || try {
            Json.parse(body)
            true
        } catch (_: Json.Malformed) {
            false
        }

        private const val HOUR = 3_600L
        const val DAY = 86_400L
        const val MAX_NAME = 64
        const val MAX_USER = 128
        const val MAX_LANGUAGE = 35
        const val MAX_STRIKES = 2
        const val MAX_COUNTS = 500
        const val MAX_TAGS = 100
        const val MAX_PROPERTIES = 20
        const val MAX_PROPERTY_BYTES = 2_048
        const val NOT_A_PROPERTY = "a property is a text, a number, true or false"
        const val MAX_TEXT = 256
        const val MAX_LIST = 50
        const val MAX_TOKEN = 512
        const val MAX_REMOVED = 500
        const val MAX_VALUE = 1e9
        private val testCodes = Regex("[A-Za-z0-9]{0,32}")
        val messageIds = Regex("[A-Za-z0-9_-]{1,64}")

        /**
         * Whether a name looks like one of the IANA list: "America/Sao_Paulo", "UTC", and not
         * "GMT+03:00", which is what a system says when it only knows the difference.
         */
        private val timezones = Regex("[A-Za-z0-9]+(-[A-Za-z]+)?|[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)+")
        fun isTimezone(name: String): Boolean = name.length <= MAX_NAME && timezones.matches(name)

        /** The server takes no other, and refuses the whole registration with it. */
        fun isToken(token: String): Boolean = (token.length in 1..MAX_TOKEN && token.all { it in '!'..'~' })
            .also { if (!it) PushLog.warn("Firebase gave a token the server does not take: ${token.length} characters") }

        /** For one part of a path: everything but the plain characters goes as %XX. */
        fun encode(part: String): String {
            val out = StringBuilder()
            for (byte in part.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt().toChar()
                if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~') out.append(c)
                else out.append('%').append("%02X".format(byte.toInt() and 0xFF))
            }
            return out.toString()
        }
    }
}

/** An arrival older than this, in seconds, is dropped instead of said. */
private const val MAX_RECEIPT_AGE = 7 * 86_400L

/** The most the platform takes for `X-Ago`: the 90 days a message lives. */
private const val MAX_AGO = 90 * 86_400L
