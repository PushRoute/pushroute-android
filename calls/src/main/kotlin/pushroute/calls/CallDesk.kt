@file:OptIn(InternalPushApi::class)

package pushroute.calls

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import pushroute.Push
import pushroute.PushDoor
import pushroute.core.HttpAnswer
import pushroute.core.InternalPushApi
import pushroute.core.Json
import pushroute.core.replaceText
import pushroute.core.textOrNull

/** The server and the pictures, by the other library. Tests replace it. */
internal interface CallServer {
    /** False while the server does not know this device: at the first start, or because it lost it. */
    val isRegistered: Flow<Boolean>
    /** Which device, and which of its registrations. Null before the SDK starts. */
    suspend fun installation(): String?
    suspend fun ask(method: String, path: String, body: String?): HttpAnswer?
    fun picture(context: Context, address: String): Bitmap?

    object Live : CallServer {
        override val isRegistered get() = Push.state.map { it.isRegistered }
        override suspend fun installation(): String? = PushDoor.engine?.await()?.installation
        override suspend fun ask(method: String, path: String, body: String?): HttpAnswer? {
            val engine = PushDoor.engine?.await() ?: return null
            // Not before the server knows this device.
            return withTimeoutOrNull(30_000) { engine.confirmed(engine.mark()) }?.let { engine.live(method, path, body) }
        }
        override fun picture(context: Context, address: String) = PushDoor.picture(context, address)
    }
}

/** The calls that ring on this phone. It keeps the context of the app, never one of an activity: `shown` is let go as it closes. */
@SuppressLint("StaticFieldLeak")
internal object CallDesk {
    private class Ringing(val call: PushCall, val since: Long, val timer: Runnable)

    private const val DAY = 86_400_000L
    /** The phone rings without the picture rather than late. */
    private const val PICTURE_WAIT = 1_500L
    private const val SERVER_WAIT = 5_000L
    /** Of the thread of the messages, which come one after another: the end of this call may be the next. */
    private const val HOLD = 1_500L
    private const val REMEMBERED = 50

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val ringing = HashMap<String, Ringing>()
    /** The last ones that are over: the end may come before the call, and the call twice. */
    private val over = LinkedHashSet<String>()
    private var app: Context? = null
    private var listener: PushCallsListener? = null
    private var telling: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var screen: Class<out Activity>? = null
        private set
    /** The one of the SDK, to close it. */
    @Volatile var shown: CallActivity? = null

    // Changed only by tests.
    @Volatile var server: CallServer = CallServer.Live
    @Volatile var retries: List<Long> = listOf(2_000, 5_000, 15_000, 30_000, 60_000, 300_000)

    fun start(context: Context, listener: PushCallsListener, screen: Class<out Activity>?) {
        synchronized(lock) {
            app = context
            this.listener = listener
            this.screen = screen
            PushDoor.calls = ::arrived
            if (telling?.isActive == true) return
            // Each registration, and not only the first: one that the server lost has nothing of the calls.
            telling = scope.launch { server.isRegistered.distinctUntilChanged().collectLatest { if (it) tell(context) } }
        }
    }

    /** For tests: as a process that has just started. */
    fun reset() {
        synchronized(lock) {
            telling?.cancel()
            ringing.values.forEach { main.removeCallbacks(it.timer) }
            ringing.clear()
            over.clear()
            app = null
            listener = null
            PushDoor.calls = null
        }
    }

    fun isRinging(id: String): Boolean = synchronized(lock) { id in ringing }

    /** With the rest of what the SDK keeps, outside the backups: `Push.eraseData` deletes it. */
    fun notes(context: Context) = File(context.noBackupFilesDir, "pushroute/calls")

    /** Tells the server that this phone takes calls. Once a day, and for each installation and registration of it. */
    private suspend fun tell(context: Context) {
        val notes = notes(context)
        for (wait in listOf(0L) + retries) {
            delay(wait)
            // Before it is asked: if it is another one by then, the server hears it again.
            val device = server.installation()
            val told = notes.textOrNull().orEmpty()
            if (told.startsWith("$device ") && System.currentTimeMillis() - (told.substringAfter(' ').toLongOrNull() ?: 0) in 0 until DAY) return
            val answer = server.ask("PUT", "device/calls", "{}") ?: continue
            // Also a platform from before the calls, which has no such call: it is asked again tomorrow, and not all the time.
            if (answer.status !in 200..299) PushDoor.warn("the server did not take that this phone has calls: status ${answer.status}")
            // Not of a device that was erased meanwhile.
            if (device != null && server.installation() == device) notes.replaceText("$device ${System.currentTimeMillis()}")
            return
        }
    }

    /** Blocks while it shows, and a moment more for the server to say whether it still rings. */
    fun arrived(context: Context, text: String): Boolean {
        // The key is a common word: another message with it is the app's own.
        val fields = PushCall.fields(text) ?: return false
        val id = fields["id"] as String
        when (fields["event"]) {
            "end" -> finish(id, PushCallEnd.of(fields["reason"]))
            "ring" -> {
                val call = PushCall.of(text) ?: return false
                ring(context, call)
            }
            // Of a later platform.
            else -> return fields["event"] is String
        }
        return true
    }

    private fun ring(context: Context, call: PushCall) {
        val timer = Runnable { finish(call.id, PushCallEnd.UNANSWERED) }
        synchronized(lock) {
            if (call.id in over || call.id in ringing) return
            ringing[call.id] = Ringing(call, SystemClock.elapsedRealtime(), timer)
        }
        // Meanwhile, not after. A slow server does not hold the thread, and what it says later still counts.
        val asked = scope.launch { ask(call.id) }
        // Once and not again: a notification that changes would stop its own sound.
        val picture = call.callerImage?.let { picture(context, it) }
        // It ended meanwhile.
        if (!isRinging(call.id)) return
        if (!CallDrawer.show(context, call, picture, screen ?: CallActivity::class.java)) {
            return finish(call.id, PushCallEnd.FAILED)
        }
        main.postDelayed(timer, call.ringSeconds * 1_000)
        // Between both lines above.
        if (!isRinging(call.id)) CallDrawer.clear(context, call.id)
        // The process may be stopped as soon as this returns.
        runBlocking { withTimeoutOrNull(HOLD) { asked.join() } }
    }

    private fun picture(context: Context, address: String): Bitmap? {
        val task = FutureTask { server.picture(context, address) }
        Thread(task, "pushroute-call").start()
        return try { task.get(PICTURE_WAIT, TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
    }

    /** It may have come late. */
    private suspend fun ask(id: String) {
        val answer = withTimeoutOrNull(SERVER_WAIT) { server.ask("GET", "device/calls/$id", null) } ?: return
        when (answer.status) {
            404 -> finish(id, PushCallEnd.ENDED)
            200 -> {
                val now = Json.parseObject(answer.body) ?: return
                when (now["state"]) {
                    "ended" -> finish(id, PushCallEnd.of(now["reason"]))
                    "expired" -> finish(id, PushCallEnd.UNANSWERED)
                }
            }
        }
    }

    /**
     * It rings no more. [reason] is what the listener is told; null: nothing. [call] is for a process that started after it rang, which
     * knows it only by what the notification carries.
     */
    fun finish(id: String, reason: PushCallEnd?, call: PushCall? = null) {
        val (told, context) = synchronized(lock) {
            if (!isNew(id)) return
            val was = ringing.remove(id)
            was?.let { main.removeCallbacks(it.timer) }
            (was?.call ?: call) to app
        }
        context?.let { CallDrawer.clear(it, id) }
        close(id)
        if (told != null && reason != null) main.post { listener?.let { say { it.onEnded(told, reason) } } }
    }

    /** The notification went without a button: its time passed, or the person took it away. */
    fun gone(call: PushCall) {
        val since = synchronized(lock) { ringing[call.id]?.since }
        val inTime = since != null && SystemClock.elapsedRealtime() - since < call.ringSeconds * 1_000 - 500
        finish(call.id, if (inTime) PushCallEnd.DECLINED else PushCallEnd.UNANSWERED, call)
    }

    fun answer(activity: Activity, call: PushCall) {
        synchronized(lock) {
            if (!isNew(call.id)) return
            ringing.remove(call.id)?.let { main.removeCallbacks(it.timer) }
        }
        CallDrawer.clear(activity, call.id)
        // Before it closes: from an activity that is on the screen another one may open.
        listener?.let { say { it.onAnswered(activity, call) } } ?: PushDoor.warn("a call was answered before PushCalls.start: call it in Application.onCreate")
        close(call.id)
    }

    /** Inside the lock. False when it was over already. */
    private fun isNew(id: String): Boolean {
        if (!over.add(id)) return false
        if (over.size > REMEMBERED) over.remove(over.first())
        return true
    }

    private fun close(id: String) { main.post { shown?.takeIf { it.call?.id == id }?.finish() } }

    /** The app's code: what it throws must not take the call with it. */
    private fun say(tell: () -> Unit) {
        try { tell() } catch (error: RuntimeException) { PushDoor.warn("the listener of the calls threw ${error.javaClass.simpleName}") }
    }
}
