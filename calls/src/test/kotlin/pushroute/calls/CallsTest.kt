package pushroute.calls

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pushroute.core.HttpAnswer

private class FakeServer : CallServer {
    val calls = CopyOnWriteArrayList<String>()
    @Volatile var answer: HttpAnswer? = HttpAnswer(200, """{"state":"ringing"}""")
    @Volatile var installation = "device-1#0"
    /** How long it takes to answer. */
    @Volatile var slow = 0L
    override val isRegistered = MutableStateFlow(true)
    override suspend fun installation(): String? = installation
    override suspend fun ask(method: String, path: String, body: String?): HttpAnswer? {
        calls += "$method $path"
        delay(slow)
        return answer
    }
    override fun picture(context: Context, address: String): Bitmap? = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallsTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val server = FakeServer()
    private val told = ArrayList<String>()
    private val notes = java.io.File(app.noBackupFilesDir, "pushroute/calls")
    private fun kept() = notes.takeIf { it.exists() }?.readText()?.substringBefore(' ')
    private val listener = object : PushCallsListener {
        override fun onAnswered(activity: Activity, call: PushCall) { told += "answered ${call.id} ${call.data["room"]}" }
        override fun onEnded(call: PushCall, reason: PushCallEnd) { told += "$reason ${call.id}" }
    }

    @Before fun begin() {
        CallDesk.reset()
        CallDesk.server = server
        CallDesk.retries = listOf(5, 5, 5)
        notes.delete()
        PushCalls.start(app, listener)
        eventually { server.calls.isNotEmpty() }
    }

    @After fun end() {
        CallDesk.reset()
        CallDesk.server = CallServer.Live
    }

    private fun eventually(what: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!what()) {
            assertTrue("it never came", System.nanoTime() < end)
            Thread.sleep(5)
        }
    }

    private fun ring(id: String = "c1") = CallDesk.arrived(
        app, """{"id":"$id","event":"ring","video":true,"ringSeconds":30,"data":{"room":"7"},"caller":{"name":"Luis","handle":"+598 1234","image":"https://shop.example/a.png"}}""",
    )
    private fun over(reason: String, id: String = "c1") = CallDesk.arrived(app, """{"id":"$id","event":"end","reason":"$reason"}""")
    private fun shown(id: String = "c1"): Notification? = shadowOf(manager).getNotification(CallDrawer.tag(id), CallDrawer.ID)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun `it rings as a call, with the full screen intent that the system asks for`() {
        assertTrue(ring())
        val call = shown()!!
        assertEquals(CallDrawer.CHANNEL, call.channelId)
        assertEquals(Notification.CATEGORY_CALL, call.category)
        assertEquals("android.app.Notification\$CallStyle", call.extras.getString(Notification.EXTRA_TEMPLATE))
        assertNotNull(call.fullScreenIntent)
        assertTrue(call.flags and Notification.FLAG_INSISTENT != 0)
        assertEquals(30_000, call.timeoutAfter)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(CallDrawer.CHANNEL).importance)
        assertTrue("GET device/calls/c1" in server.calls)
        assertEquals("CallActivity", shadowOf(call.fullScreenIntent).savedIntent.component!!.shortClassName.substringAfterLast('.'))
        // The same one again does nothing.
        ring()
        assertEquals(1, shadowOf(manager).size())
    }

    @Test @Config(sdk = [28]) fun `before Android 12 it has its two buttons`() {
        ring()
        assertEquals(2, shown()!!.actions.size)
        assertNotNull(shown()!!.fullScreenIntent)
    }

    @Test fun `who answers opens the screen of the app`() {
        ring()
        val answer = shown()!!.extras.getParcelable(NotificationCompat.EXTRA_ANSWER_INTENT, android.app.PendingIntent::class.java)
        Robolectric.buildActivity(CallAnswerActivity::class.java, shadowOf(answer).savedIntent).create()
        assertEquals(listOf("answered c1 7"), told)
        assertNull(shown())
        // Neither the end, nor the time, nor the notification that goes says anything more.
        over("ended")
        shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.SECONDS)
        assertEquals(1, told.size)
    }

    @Test fun `who declines, who takes it away and who does nothing`() {
        ring()
        val decline = shown()!!.extras.getParcelable(NotificationCompat.EXTRA_DECLINE_INTENT, android.app.PendingIntent::class.java)
        CallReceiver().onReceive(app, shadowOf(decline).savedIntent)
        ring("c2")
        CallReceiver().onReceive(app, shadowOf(shown("c2")!!.deleteIntent).savedIntent)
        ring("c3")
        shadowOf(Looper.getMainLooper()).idleFor(29, TimeUnit.SECONDS)
        assertNotNull(shown("c3"))
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
        assertEquals(listOf("DECLINED c1", "DECLINED c2", "UNANSWERED c3"), told)
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `the end stops it, also when it comes first`() {
        ring()
        over("answered")
        idle()
        assertNull(shown())
        over("ended", "c2")
        ring("c2")
        assertNull(shown("c2"))
        idle()
        assertEquals(listOf("ANSWERED c1"), told)
    }

    @Test fun `one that comes late asks, and stops`() {
        for ((id, answer, reason) in listOf(
            Triple("c1", HttpAnswer(200, """{"state":"ended","reason":"answered"}"""), "ANSWERED"),
            Triple("c2", HttpAnswer(200, """{"state":"expired"}"""), "UNANSWERED"),
            Triple("c3", HttpAnswer(404, "{}"), "ENDED"),
        )) {
            server.answer = answer
            ring(id)
            eventually { idle(); told.lastOrNull() == "$reason $id" }
            assertNull(shown(id))
        }
        server.answer = null
        ring("c4")
        assertNotNull("without a connection it goes on", shown("c4"))
    }

    @Test fun `without notifications it cannot ring`() {
        shadowOf(manager).setNotificationsEnabled(false)
        ring()
        idle()
        assertEquals(listOf("FAILED c1"), told)
    }

    @Test fun `a message that is no call is of the app`() {
        for (text in listOf("yes", "{}", """{"id":"a b","event":"ring"}""", """{"id":"c1","event":"ring","caller":{"name":" "}}""", """{"id":"c1"}""")) {
            assertFalse(text, CallDesk.arrived(app, text))
        }
        assertTrue("of a later platform", CallDesk.arrived(app, """{"id":"c1","event":"tomorrow"}"""))
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `the screen shows who calls, and closes when it is over`() {
        ring()
        val intent: Intent = shadowOf(shown()!!.fullScreenIntent).savedIntent
        val screen = Robolectric.buildActivity(CallActivity::class.java, intent).setup().get()
        assertEquals("c1", screen.call?.id)
        assertFalse(screen.isFinishing)
        over("ended")
        idle()
        assertTrue(screen.isFinishing)
        // One that is opened late shows nothing.
        assertTrue(Robolectric.buildActivity(CallActivity::class.java, intent).create().get().isFinishing)
    }

    @Test fun `the server hears once a day that this phone has calls`() {
        val puts = { server.calls.count { it == "PUT device/calls" } }
        eventually { kept() != null }
        assertEquals(1, puts())
        CallDesk.reset()
        PushCalls.start(app, listener)
        Thread.sleep(100)
        assertEquals(1, puts())
        CallDesk.reset()
        server.installation = "device-2#0"
        PushCalls.start(app, listener)
        eventually { puts() == 2 }
    }

    @Test fun `a server that lost the device hears of the calls again`() {
        val puts = { server.calls.count { it == "PUT device/calls" } }
        eventually { kept() == "device-1#0" }
        // While the app runs.
        server.isRegistered.value = false
        server.installation = "device-1#1"
        Thread.sleep(50)
        assertEquals("not before it is registered again", 1, puts())
        server.isRegistered.value = true
        eventually { puts() == 2 && kept() == "device-1#1" }
        // While it did not.
        CallDesk.reset()
        server.installation = "device-1#2"
        PushCalls.start(app, listener)
        eventually { puts() == 3 && kept() == "device-1#2" }
    }

    @Test fun `with a server that never knows the device it stops`() {
        val puts = { server.calls.count { it == "PUT device/calls" } }
        CallDesk.reset()
        server.calls.clear()
        // What the engine gives for one that the server does not know, which it introduces again once.
        server.answer = null
        notes.delete()
        PushCalls.start(app, listener)
        eventually { puts() > 0 }
        server.isRegistered.value = false
        server.installation = "device-1#1"
        server.isRegistered.value = true
        Thread.sleep(300)
        val before = puts()
        assertTrue("$before", before in 2..8)
        Thread.sleep(300)
        assertEquals(before, puts())
    }

    @Test fun `a platform that has no calls is asked once a day, not at each start`() {
        val puts = { server.calls.count { it == "PUT device/calls" } }
        CallDesk.reset()
        notes.delete()
        server.calls.clear()
        server.answer = HttpAnswer(404, "{}")
        repeat(3) {
            PushCalls.start(app, listener)
            eventually { puts() > 0 }
            Thread.sleep(100)
            CallDesk.reset()
        }
        assertEquals(1, puts())
        // Tomorrow.
        notes.writeText("device-1#0 ${System.currentTimeMillis() - 86_400_001}")
        PushCalls.start(app, listener)
        eventually { puts() == 2 }
    }

    @Test fun `what is kept is with the rest of the SDK, and not in the backups`() {
        eventually { kept() == "device-1#0" }
        assertFalse(java.io.File(app.dataDir, "shared_prefs/pushroute.calls.xml").exists())
        // An erase while the server answers: nothing of the device is written after it.
        CallDesk.reset()
        notes.delete()
        server.calls.clear()
        server.slow = 200
        PushCalls.start(app, listener)
        eventually { server.calls.isNotEmpty() }
        server.installation = "device-2#0"
        Thread.sleep(400)
        assertNull(kept())
    }

    @Test fun `a slow server does not hold the thread of the messages, and still ends it`() {
        server.slow = 3_000
        server.answer = HttpAnswer(200, """{"state":"ended","reason":"answered"}""")
        val start = System.nanoTime()
        ring()
        val took = (System.nanoTime() - start) / 1_000_000
        assertTrue("$took ms", took < 2_800)
        assertNotNull(shown())
        eventually { idle(); told.isNotEmpty() }
        assertEquals(listOf("ANSWERED c1"), told)
        assertNull(shown())
    }

    @Test @Config(sdk = [25]) fun `before Android 8 an alarm ends it in a process that has just started`() {
        val alarms = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager)
        ring()
        val alarm = alarms.scheduledAlarms.single()
        assertEquals(30_000.0, (alarm.triggerAtMs - android.os.SystemClock.elapsedRealtime()).toDouble(), 2_000.0)
        val intent = shadowOf(alarm.operation).savedIntent
        // The process died, and the app does not start the calls in the next.
        CallDesk.reset()
        assertNotNull(shown())
        CallReceiver().onReceive(app, intent)
        assertNull(shown())
        assertEquals(0, alarms.scheduledAlarms.size)
        PushCalls.start(app, listener)
        ring("c2")
        assertEquals(1, alarms.scheduledAlarms.size)
        // What the notification says when it goes is still whole.
        assertEquals("c2", CallDrawer.callOf(shadowOf(shown("c2")!!.deleteIntent).savedIntent)?.id)
        over("ended", "c2")
        assertEquals(0, alarms.scheduledAlarms.size)
    }

    @Test fun `from Android 8 the system ends it, without an alarm`() {
        ring()
        assertEquals(0, shadowOf(app.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).scheduledAlarms.size)
    }

    /** The permission that the store asks about comes with this library, and with no other of the SDK. */
    @Test fun `the permission is of this library`() {
        val asked = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions.orEmpty()
        assertTrue("android.permission.USE_FULL_SCREEN_INTENT" in asked)
        val fcm = generateSequence(java.io.File("").absoluteFile) { it.parentFile }.first { java.io.File(it, "settings.gradle.kts").exists() }
        assertFalse("FULL_SCREEN" in java.io.File(fcm, "fcm/src/main/AndroidManifest.xml").readText())
    }
}
