package pushroute

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.util.LruCache
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.messaging.FirebaseMessaging
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pushroute.core.Json
import pushroute.core.LiveDebt
import pushroute.core.LiveRecord
import pushroute.core.LiveStore
import pushroute.core.LiveType
import pushroute.core.PushEngine

/** The person ended a live activity, or the time of one came. Only the SDK and the system call it. */
public class LiveActivityReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.pathSegments?.firstOrNull() ?: return
        Push.startFromManifest(context)
        val app = context.applicationContext
        goOn {
            if (intent.action == LiveDrawer.ACTION_STOP) LiveDesk.stopped(app, id) else LiveDesk.timeCame(app, id)
            LiveDesk.settleNow(app)
        }
    }
}

/** Where the changes of a shared activity come from. Firebase keeps what is asked of it, and tries again by itself. */
internal interface LiveTopics {
    fun join(topic: String)
    fun leave(topic: String)

    object OfFirebase : LiveTopics {
        override fun join(topic: String) { FirebaseMessaging.getInstance().subscribeToTopic(topic) }
        override fun leave(topic: String) { FirebaseMessaging.getInstance().unsubscribeFromTopic(topic) }
    }
}

/** The live activities of this phone: what a push, the app, the person and the clock do to each. */
internal object LiveDesk {
    /** The key of the data of a message that carries one. */
    const val KEY = "activity"
    private const val MAX_PAYLOAD = 64 * 1024
    private const val DAY = 86_400L
    /** For what a push or a receiver leaves to tell the server, before the system may stop the process. What was not told by then goes later. */
    private const val PUSH_WAIT = 5_000L
    private const val START_WAIT = 2_000L

    private val lock = Any()
    private var store: LiveStore? = null
    private val icons = LruCache<String, Bitmap>(4)
    private val turn = Mutex()
    /** One after the other: what the app asks for is done in the order it was asked. */
    private val inOrder = Dispatchers.IO.limitedParallelism(1)
    private var retry: Job? = null
    @Volatile var drawer: LiveActivityDrawer? = null

    // Changed only by tests.
    @Volatile var topics: LiveTopics = LiveTopics.OfFirebase
    @Volatile var now: () -> Long = { System.currentTimeMillis() / 1_000 }
    @Volatile var retries: List<Long> = listOf(2_000, 5_000, 15_000, 30_000, 60_000, 300_000)

    /** For tests: as a process that has just started. */
    fun reset() {
        synchronized(lock) { store = null }
        retry?.cancel()
        icons.evictAll()
        drawer = null
    }

    private fun store(app: Context): LiveStore = store ?: LiveStore(File(Runtime.folder(app), "live.json")).also { store = it }

    private fun <T> locked(app: Context, work: (LiveStore) -> T): T = synchronized(lock) { work(store(app)) }

    /** What the app asks for, once the files can be read and in the order it was asked. */
    private fun run(atOnce: Boolean = false, work: (Context, LiveStore) -> Unit) = Push.tell(atOnce) {
        val current = Push.runtime ?: return@tell
        current.scope.away(inOrder) {
            locked(current.app) { work(current.app, it) }
            started()
        }
    }

    // What the app says

    fun follow(type: String, wanted: Boolean) {
        // Neither "." nor "..", which an address loses on its way.
        if (!Regex("[A-Za-z0-9_.]{1,64}").matches(type) || type.all { it == '.' }) return PushLog.warn("ignored: the type of an activity has 1 to 64 letters, digits, \"_\" or \".\"")
        run { _, store ->
            val was = store.allTypes.firstOrNull { it.name == type }
            if (was?.wanted != wanted && (was != null || wanted)) store.type(LiveType(type, wanted))
        }
    }

    fun show(id: String) = run { _, store -> store.ask(id, now()) }

    fun stop(id: String) = run { app, _ -> takeAway(app, id, tell = true) }

    /** Somebody erased their data: nothing of it stays, and the server forgets by itself who follows what. */
    fun forget() = run(atOnce = true, ::wipe)

    /** The app is another one from here on. Reads the disk. */
    fun forgetNow(app: Context) = locked(app) { wipe(app, it) }

    private fun wipe(app: Context, store: LiveStore) {
        for (one in store.all) {
            clear(app, one.id)
            one.topic?.let(::leave)
        }
        store.clear()
    }

    /** The app started, or came to the screen: what the server was not told goes now, of the widgets too. */
    fun started() {
        val current = Push.runtime ?: return
        current.scope.launch(Dispatchers.IO) {
            settle(current.app)
            WidgetDesk.settle(current.app, current.ready.await())
        }
    }

    /** Or the server lost the device, and who follows what with it. It has the new token once the engine has told it, which [settle] waits for. */
    fun tokenChanged() = run { _, store -> store.followAgain() }

    /** What was for somebody who has left goes at once. */
    fun personMayHaveChanged() {
        val current = Push.runtime ?: return
        // Without one yet, the start looks at it.
        val engine = current.engine ?: return
        current.scope.away {
            // Asked inside: two of these may run at once, and the last one has the newest.
            locked(current.app) { store -> for (one in store.ofOthers(engine.userId)) takeAway(current.app, one.id, tell = true) }
        }
    }

    // What comes from outside

    /** Blocks while it draws and while the server is told that it is here. */
    fun arrived(app: Context, text: String): Boolean {
        val fields = text.takeIf { it.length <= MAX_PAYLOAD }?.let(Json::parseObject)
        // The key is a common word: another message with it is the app's own.
        if (fields == null || fields["id"] !is String || fields["event"] !is String || fields["timestamp"] !is Long) return false
        val user = waitFor(START_WAIT) { Push.runtime?.ready?.await()?.userId }
        val record = locked(app) { it.push(fields, user, now()) }
        if (record != null) draw(app, record, sounds = fields["alert"] == true)
        // The process may be stopped as soon as this returns.
        settleNow(app)
        return true
    }

    /** The swipe, or the button. */
    fun stopped(app: Context, id: String) {
        synchronized(lock) {
            val record = store(app)[id] ?: return
            // The system also says it of one whose time is over.
            takeAway(app, id, tell = record.goesOn(now()))
        }
    }

    /** It is out of date from now on, or it is time for it to go. */
    fun timeCame(app: Context, id: String) {
        val record = locked(app) { it[id] } ?: return
        if (!record.gone) draw(app, record, sounds = false)
    }

    // The screen

    private fun draw(app: Context, record: LiveRecord, sounds: Boolean) {
        val address = record.shown(now())?.largeIcon
        // Not inside the lock: it can take seconds, and a newer change has not to wait for it.
        val icon = address?.let { icons.get(it) ?: MediaLoader.icon(app, it)?.also { bitmap -> icons.put(address, bitmap) } }
        synchronized(lock) {
            val current = store(app)[record.id] ?: return
            // Another change came meanwhile, and draws itself.
            if (current.timestamp != record.timestamp || current.endedAt != record.endedAt) return
            val at = now()
            val activity = current.shown(at)
            if (activity == null || !NotificationManagerCompat.from(app).areNotificationsEnabled()) {
                takeAway(app, record.id, tell = current.goesOn(at))
                clear(app, record.id)
                return
            }
            post(app, activity, icon, sounds, (current.leavesAt - at) * 1_000)
            // Not exact, which needs no permission. A phone that sleeps gets it when it wakes up, before somebody looks.
            try {
                alarms(app)?.set(AlarmManager.RTC, current.nextChange(at) * 1_000, LiveDrawer.time(app, record.id))
            } catch (error: RuntimeException) {
                // An app may have 500 at once, and no more.
                warn("a live activity does not go by itself when its time comes", error)
            }
        }
    }

    private fun post(app: Context, activity: LiveActivity, icon: Bitmap?, sounds: Boolean, leavesIn: Long) {
        val builder = { LiveDrawer.build(app, activity, icon, sounds, leavesIn) }
        val own = drawer?.let {
            try {
                it.draw(app, activity, builder())
            } catch (error: RuntimeException) {
                // The app's code: the activity shows all the same.
                PushLog.error("the drawer of live activities of the app threw ${error.javaClass.simpleName}")
                null
            }
        }
        val manager = app.notifications ?: return
        try {
            manager.notify(LiveDrawer.tag(activity.id), LiveDrawer.ID, own ?: builder().build())
        } catch (error: RuntimeException) {
            warn("a live activity could not be shown", error)
        }
    }

    /** Inside the lock. */
    private fun takeAway(app: Context, id: String, tell: Boolean) {
        if (store(app).remove(id, tell) != null) clear(app, id)
    }

    private fun clear(app: Context, id: String) {
        app.notifications?.cancel(LiveDrawer.tag(id), LiveDrawer.ID)
        alarms(app)?.cancel(LiveDrawer.time(app, id))
    }

    private fun alarms(app: Context) = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    // The server

    private fun join(topic: String) = quietly { topics.join(topic) }

    private fun leave(topic: String) = quietly { topics.leave(topic) }

    private fun quietly(work: () -> Unit) {
        try { work() } catch (error: RuntimeException) { warn("Firebase could not be asked for a topic", error) }
    }

    /** [settle], here, for as long as the system lets it. */
    fun settleNow(app: Context) { waitFor(PUSH_WAIT) { settle(app) } }

    /** Tells the server what it does not know yet, and tries again later what it did not take. */
    suspend fun settle(app: Context) {
        val current = Push.runtime ?: return
        val engine = current.ready.await()
        turn.withLock {
            if (pay(app, engine)) return
            if (retry?.isActive == true) return
            retry = current.scope.launch(Dispatchers.IO) {
                for (wait in retries) {
                    delay(wait)
                    if (turn.withLock { pay(app, engine) }) return@launch
                }
            }
        }
    }

    /** True when nothing is left. */
    private suspend fun pay(app: Context, engine: PushEngine): Boolean {
        val (types, records) = locked(app) { store ->
            val at = now()
            store.allTypes.filter { !it.wanted || it.device != engine.installation || at - it.toldAt !in 0 until DAY } to store.all.filter { it.debt != LiveDebt.NONE }
        }
        if (types.isEmpty() && records.isEmpty()) return true
        // A topic is between the phone and Google.
        for (one in records) {
            val topic = one.topic ?: continue
            if (one.debt == LiveDebt.FOLLOW) join(topic) else leave(topic)
            locked(app) { it.paid(one.id, one.debt) }
        }
        val calls = records.filter { it.topic == null }
        if (types.isEmpty() && calls.isEmpty()) return true
        // The registration, the token and who uses the app go before: the server judges by them.
        if (!engine.answers(30_000)) return false
        var all = true
        for (type in types) all = tell(app, engine, type) && all
        for (one in calls) all = tell(app, engine, one) && all
        return all
    }

    private suspend fun tell(app: Context, engine: PushEngine, type: LiveType): Boolean {
        val path = "device/activity-types/" + type.name
        val device = engine.installation
        val answer = engine.live(if (type.wanted) "PUT" else "DELETE", path, if (type.wanted) "{}" else null) ?: return false
        if (answer.status !in 200..299) PushLog.warn("the server did not take the type of activity ${type.name}: status ${answer.status}")
        locked(app) { store ->
            // Not if the app said otherwise meanwhile.
            if (store.allTypes.any { it == type }) {
                // One that is refused is asked again tomorrow, and not all the time.
                if (type.wanted) store.type(type.copy(toldAt = now(), device = device)) else store.forgetType(type.name)
            }
        }
        return true
    }

    private suspend fun tell(app: Context, engine: PushEngine, record: LiveRecord): Boolean {
        val leaves = record.debt == LiveDebt.LEAVE
        val answer = engine.live(if (leaves) "DELETE" else "PUT", "device/activities/" + record.id, if (leaves) null else """{"follow":true}""") ?: return false
        when {
            leaves -> {
                locked(app) { it.paid(record.id, LiveDebt.LEAVE) }
                return true
            }
            answer.status in 200..299 -> {
                val fields = Json.parseObject(answer.body).orEmpty()
                val changed = locked(app) { store ->
                    // The person stopped it meanwhile: the server is told next.
                    store.answer(record.id, fields, engine.userId, now()).also { store.paid(record.id, LiveDebt.FOLLOW) }
                }
                changed?.topic?.takeIf { !changed.gone }?.let(::join)
                if (changed != null) draw(app, changed, sounds = false)
                return locked(app) { it[record.id]?.debt != LiveDebt.LEAVE }
            }
            answer.status == 404 -> return locked(app) {
                val gone = it.unknown(record.id)
                if (gone) clear(app, record.id)
                gone
            }
            // No token yet.
            answer.status == 409 -> return false
            else -> {
                PushLog.warn("the server did not take the activity ${record.id}: status ${answer.status}")
                locked(app) { it.paid(record.id, LiveDebt.FOLLOW) }
                return true
            }
        }
    }
}
