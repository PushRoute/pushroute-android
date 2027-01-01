package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.os.UserManager
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReceiverTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val transport = RecordingTransport()
    private val now = System.currentTimeMillis()

    @Before fun start() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        Push.start(app, testConfig, transport, FakePlatform())
        eventually("the device registers") { "PUT device" in transport.calls }
    }

    @After fun stop() = Push.shutdown()

    private fun arrive(data: Map<String, String>, sentAt: Long = now, life: Int = 3_600) = Receiver.handle(app, data, sentAt, life)
    private fun shown(tag: String): Notification? = shadowOf(manager).getNotification(tag, NotificationDrawer.ID)
    private fun foreground() { Push.runtime!!.started = 1 }

    @Test fun `shows a message, once`() {
        assertTrue(arrive(message("""{"id":"m1"}""")))
        assertEquals("Hi", shown("m1")!!.extras.getString(Notification.EXTRA_TITLE))

        // The same one again, as Firebase may deliver it: it is ours, and it is not drawn again.
        manager.cancelAll()
        assertTrue(arrive(mapOf("title" to "Again", "push" to """{"id":"m1"}""")))
        assertEquals(0, shadowOf(manager).size())
    }

    /** A message may go to many phones, and none of them may ring. */
    @Test fun `a call is only what comes as one, and never a message with that in its data`() {
        val rung = ArrayList<String>()
        PushDoor.calls = { _, call -> rung.add(call) }
        try {
            arrive(message("""{"id":"m7"}""", "call" to "ring"))
            assertTrue(rung.isEmpty())
            assertEquals("Hi", shown("m7")!!.extras.getString(Notification.EXTRA_TITLE))
            assertTrue(arrive(mapOf("call" to "c")))
            assertEquals(listOf("c"), rung)
        } finally {
            PushDoor.calls = null
        }
        // Without the library of the calls it is a message of the app.
        assertFalse(arrive(mapOf("call" to "c")))
    }

    @Test fun `before the first unlock it is shown, once, and nothing waits for the server`() {
        shadowOf(app.getSystemService(Context.USER_SERVICE) as UserManager).setUserUnlocked(false)
        val data = message("""{"id":"m9","receipt":true}""")
        assertTrue(arrive(data))
        assertEquals("Hi", shown("m9")!!.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(File(app.createDeviceProtectedStorageContext().noBackupFilesDir, "pushroute/seen").readLines().contains("m9"))
        manager.cancelAll()
        assertTrue(arrive(data))
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `a message of somebody else is left to the app`() {
        assertFalse(arrive(mapOf("title" to "Hi", "body" to "there")))
        assertFalse(arrive(mapOf("push" to "{{{")))
        assertFalse(arrive(mapOf("push" to """{"id":7}""")))
        assertFalse(arrive(emptyMap()))
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `a message handed over after its time is not shown`() {
        assertTrue(arrive(message("""{"id":"m1"}"""), sentAt = now - 120_000, life = 60))
        assertEquals(0, shadowOf(manager).size())
    }

    /** The phone starts the SDK, and the platform says that it is [ahead] of it. */
    private fun startAgain(ahead: Long) {
        Push.shutdown()
        val transport = RecordingTransport().apply { date = now + ahead }
        Push.start(app, testConfig, transport, FakePlatform())
        Push.User.addTag("ahead", ahead.toDouble())
        eventually("the platform answers") { "PATCH device/tags" in transport.calls && Push.state.value.pendingChanges == 0 }
    }

    @Test fun `a phone six minutes ahead shows a message with a life of five`() {
        startAgain(ahead = -360_000)
        assertTrue(arrive(message("""{"id":"m1"}"""), sentAt = now - 360_000, life = 300))
        assertEquals("Hi", shown("m1")!!.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(arrive(message("""{"id":"m2"}"""), sentAt = now - 720_000, life = 300))
        assertNull(shown("m2"))
    }

    @Test fun `a phone two days behind does not show a message after its time, also with the SDK not started`() {
        startAgain(ahead = 2 * 86_400_000L)
        assertTrue(arrive(message("""{"id":"m1"}"""), sentAt = now, life = 3_600))
        Push.shutdown()
        assertTrue(arrive(message("""{"id":"m2"}"""), sentAt = now, life = 3_600))
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `a silent message goes to the app and shows nothing`() {
        val got = ArrayList<PushNotification>()
        Push.Notifications.addSilentListener { got += it }
        assertTrue(arrive(message("""{"id":"m1","data":{"k":"v"}}""", "silent" to "true")))
        // Nothing to draw is the same as silent.
        assertTrue(arrive(mapOf("push" to """{"id":"m2"}""")))
        assertEquals(listOf("m1", "m2"), got.map { it.messageId })
        assertEquals(mapOf("k" to "v"), got[0].data)
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `a silent message that started the app waits for its listener`() {
        arrive(message("""{"id":"m1"}""", "silent" to "true"))
        val got = java.util.concurrent.CopyOnWriteArrayList<String>()
        val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        // The thread first: the test reads it as soon as the message is there.
        Push.Notifications.addSilentListener { threads += Thread.currentThread(); got += it.messageId }
        eventually("the listener gets it") { got.isNotEmpty() }
        assertEquals(listOf("m1"), got)
        // On a background thread, as one that arrives later: the app may do work there that the main thread must not.
        assertFalse(threads.single() === android.os.Looper.getMainLooper().thread)
        // Once.
        Push.Notifications.addSilentListener { got += it.messageId }
        Thread.sleep(100)
        assertEquals(listOf("m1"), got)
    }

    @Test fun `with the app on the screen a listener can keep the notification from showing`() {
        val events = ArrayList<ForegroundEvent>()
        Push.Notifications.addForegroundListener { events += it; it.preventDefault() }
        foreground()
        arrive(message("""{"id":"m1"}"""))
        assertEquals("m1", events.single().notification.messageId)
        assertNull(shown("m1"))

        // And show it later after all, once.
        events.single().display()
        eventually("the notification is drawn") { shown("m1") != null }
        manager.cancelAll()
        events.single().display()
        Thread.sleep(100)
        assertNull(shown("m1"))
    }

    @Test fun `with the app on the screen it shows unless a listener says no`() {
        var seen = 0
        Push.Notifications.addForegroundListener { seen++ }
        Push.Notifications.addForegroundListener { it.preventDefault(); it.display() }
        Push.Notifications.addForegroundListener { error("the app's own bug") }
        foreground()
        arrive(message("""{"id":"m1"}"""))
        assertEquals(1, seen)
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun `with the app closed the foreground listeners are not asked`() {
        var seen = 0
        Push.Notifications.addForegroundListener { seen++; it.preventDefault() }
        arrive(message("""{"id":"m1"}"""))
        assertEquals(0, seen)
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun `confirms the arrival only when the message asks for it, and once`() {
        arrive(message("""{"id":"m1","receipt":true}"""))
        // By the time the message is handled: the process may be stopped right after.
        assertTrue("POST messages/m1/received" in transport.calls)
        arrive(message("""{"id":"m1","receipt":true}"""))
        arrive(message("""{"id":"m2","receipt":false}"""))
        arrive(message("""{"id":"m3"}"""))
        arrive(message("""{"id":"m4","receipt":"true"}"""))
        arrive(message("""{"id":"m5","receipt":true}""", "silent" to "true"))
        assertEquals(listOf("POST messages/m1/received", "POST messages/m5/received"), transport.calls.filter { it.startsWith("POST") })
    }

    @Test fun `without connection the message shows all the same`() {
        transport.offline = true
        arrive(message("""{"id":"m1","receipt":true}"""))
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun `a message that arrives before initialize is still shown`() {
        Push.shutdown()
        assertTrue(arrive(message("""{"id":"m1","receipt":true}""")))
        assertEquals(1, shadowOf(manager).size())
        assertTrue(arrive(message("""{"id":"m1"}""")))
        assertEquals(1, shadowOf(manager).size())
    }

    // Taps

    private fun tap(tag: String, button: Int? = null): Intent {
        val notification = shown(tag)!!
        val pending = if (button == null) notification.contentIntent else notification.actions[button].actionIntent
        val intent = shadowOf(pending).savedIntent
        Robolectric.buildActivity(NotificationOpenActivity::class.java, intent).create()
        return intent
    }

    @Test fun `a tap tells the app and the server, and opens the link`() {
        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        arrive(message("""{"id":"m1","url":"https://example.com/page","data":{"k":"v"},"buttons":[{"id":"yes","text":"Yes","url":"https://example.com/yes"},{"id":"no","text":"No"}]}"""))
        tap("m1")

        val click = clicks.single()
        assertEquals("m1", click.messageId)
        assertNull(click.buttonId)
        assertEquals("https://example.com/page", click.url)
        assertEquals(mapOf("k" to "v"), click.data)
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://example.com/page", opened.dataString)
        assertNull(opened.`package`)
        eventually("the opening is counted") { "POST messages/m1/opened" in transport.calls }
    }

    @Test fun `a button says which one it was, opens its own link and takes the notification away`() {
        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        arrive(message("""{"id":"m1","url":"https://example.com/page","group":"g","buttons":[{"id":"yes","text":"Yes","url":"https://example.com/yes"},{"id":"no","text":"No"}]}"""))
        tap("m1", button = 0)
        assertEquals("yes", clicks.single().buttonId)
        assertEquals("https://example.com/yes", clicks.single().url)
        assertEquals("https://example.com/yes", shadowOf(app).nextStartedActivity.dataString)
        // A button does not dismiss by itself, and the summary would be left alone.
        assertEquals(0, shadowOf(manager).size())

        eventually("the opening says which") { transport.sent("messages/m1/opened") == listOf("""{"button":"yes"}""") }
    }

    /** What the system does with a button that calls a receiver. */
    private fun press(tag: String, button: Int = 0, text: String? = null) {
        val action = shown(tag)!!.actions[button]
        val intent = Intent(shadowOf(action.actionIntent).savedIntent)
        if (text != null) RemoteInput.addResultsToIntent(action.remoteInputs, intent, Bundle().apply { putCharSequence(action.remoteInputs[0].resultKey, text) })
        NotificationActionReceiver().onReceive(app, intent)
    }

    private fun RecordingTransport.sent(path: String) = calls.indices.filter { calls[it] == "POST $path" }.map { bodies[it] }

    @Test fun `a button with no link tells the app and the server, opens nothing and takes the notification away`() {
        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        arrive(message("""{"id":"m1","url":"https://example.com/page","group":"g","buttons":[{"id":"yes","text":"Yes"},{"id":"no","text":"No","destructive":true}]}"""))
        press("m1", button = 1)
        val click = clicks.single()
        assertEquals("no", click.buttonId)
        assertTrue(click.button!!.destructive)
        // It leads nowhere, and an app that opens `url` must not be led elsewhere.
        assertNull(click.url)
        assertEquals("https://example.com/page", click.notification.url)
        assertNull(click.replyText)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(0, shadowOf(manager).size())
        eventually("the press is counted") { transport.sent("messages/m1/opened") == listOf("""{"button":"no"}""") }
    }

    @Test fun `a reply goes to the app and to nobody else, and the notification shows it was taken`() {
        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        arrive(message("""{"id":"m1","url":"https://example.com","buttons":[{"id":"say","text":"Reply","reply":true},{"id":"no","text":"No"}]}"""))
        press("m1", text = "My private words \uD83D\uDE00")
        assertEquals("My private words \uD83D\uDE00", clicks.single().replyText)
        assertEquals("say", clicks.single().buttonId)
        assertNull(clicks.single().url)
        assertNull(shadowOf(app).nextStartedActivity)

        val after = shown("m1")!!
        assertEquals("Hi", after.extras.getString(Notification.EXTRA_TITLE))
        // Android shows what was written only next to a button that asks.
        assertEquals(listOf("Reply"), after.actions.map { it.title.toString() })
        assertEquals(listOf("My private words \uD83D\uDE00"), after.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)!!.map { it.toString() })
        assertTrue(after.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertTrue(shadowOf(after.contentIntent).isActivityIntent)

        // And once more: the newest first.
        press("m1", text = "More private words")
        assertEquals(2, shown("m1")!!.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY)!!.size)
        assertEquals("More private words", clicks.last().replyText)

        assertTrue(runBlocking { Push.synced() })
        assertEquals(List(2) { """{"button":"say"}""" }, transport.sent("messages/m1/opened"))
        assertFalse(transport.bodies.any { "private" in it })
        assertFalse(File(app.noBackupFilesDir, "pushroute").walk().filter { it.isFile }.any { "private" in it.readText() })
    }

    @Test fun `a reply with no connection reaches the app, and is counted later`() {
        transport.offline = true
        val texts = ArrayList<String?>()
        arrive(message("""{"id":"m1","buttons":[{"id":"say","text":"Reply","reply":true}]}"""))
        press("m1", text = "ok")
        // The listener came later, as in an activity opened after it.
        Push.Notifications.addClickListener { texts += it.replyText }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf<String?>("ok"), texts)
        transport.offline = false
        Push.refresh()
        eventually("the press is counted") { transport.sent("messages/m1/opened") == listOf("""{"button":"say"}""") }
    }

    @Test fun `an intent that is not of a button does nothing`() {
        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        for (intent in listOf(Intent(), Intent().putExtra(NotificationDrawer.EXTRA_NOTIFICATION, "{no"), Intent().putExtra(NotificationDrawer.EXTRA_NOTIFICATION, """{"id":"m1"}""").putExtra(NotificationDrawer.EXTRA_BUTTON, "x"))) {
            NotificationActionReceiver().onReceive(app, intent)
        }
        assertEquals(0, clicks.size)
    }

    @Test fun `a video opens in an app that plays it, unless there is a link`() {
        arrive(message("""{"id":"m1","video":"https://example.com/v.mp4"}"""))
        tap("m1")
        val played = shadowOf(app).nextStartedActivity
        assertEquals("https://example.com/v.mp4", played.dataString)
        assertEquals("video/mp4", played.type)

        arrive(message("""{"id":"m2","video":"https://example.com/v.mp4","url":"https://example.com/page"}"""))
        tap("m2")
        val opened = shadowOf(app).nextStartedActivity
        assertEquals("https://example.com/page", opened.dataString)
        assertNull(opened.type)
    }

    @Test fun `told not to, a tap opens no link and no video`() {
        Push.shutdown()
        Push.start(app, testConfig, transport, FakePlatform(), PushOptions(opensLinks = false))
        val clicks = ArrayList<String?>()
        Push.Notifications.addClickListener { clicks += it.url }
        arrive(message("""{"id":"m1","url":"shop://orders/5"}"""))
        tap("m1")
        arrive(message("""{"id":"m2","video":"https://example.com/v.mp4"}"""))
        tap("m2")
        assertEquals(listOf("shop://orders/5", null), clicks)
        // This app has no screen of its own to open instead.
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun `a dangerous link opens nothing, and the app does not get it`() {
        val clicks = ArrayList<String?>()
        Push.Notifications.addClickListener { clicks += it.url }
        for ((at, url) in listOf("intent:#Intent;component=a/.B;end", "file:///data/x", "content://x/1", "JAVASCRIPT:alert(1)").withIndex()) {
            arrive(message("""{"id":"m$at","url":"$url"}"""))
            tap("m$at")
        }
        assertEquals(List(4) { null }, clicks)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test fun `an outcome goes with the message tapped, and not with one taken away or an app that just opens`() {
        arrive(message("""{"id":"m1"}"""))
        manager.cancelAll()
        Robolectric.buildActivity(android.app.Activity::class.java).setup()
        Push.trackOutcome("before")
        assertTrue(runBlocking { Push.synced() })
        assertFalse(transport.calls.any { it.endsWith("/opened") })

        Push.login("user-1", "proof-1")
        arrive(message("""{"id":"m2"}"""))
        tap("m2")
        Push.trackOutcome("purchase", 12, "order-1")
        Push.logout()
        Push.trackOutcome("after")
        assertTrue(runBlocking { Push.synced() })
        val (before, bought, after) = transport.sent("device/outcomes")
        assertFalse("message" in before)
        assertEquals("""{"name":"purchase","value":12,"message":"m2","id":"order-1"}""", bought)
        assertFalse("message" in after)
    }

    @Test fun `what is odd, huge or from another version of the server never throws, and what can be shown is`() {
        val odd = listOf(
            """{"id":"m1","image":5,"video":[],"largeIcon":{},"color":"#zz","buttons":[null,1,{"id":"a","text":"A","reply":{}}]}""",
            """{"id":"m1","carousel":[{"image":"x"}],"buttons":[{"id":"a","text":"A","kind":"later","menu":[1]}],"v":9}""",
            """{"id":"m1","group":"${"g".repeat(20_000)}","channel":"${"c".repeat(20_000)}"}""",
            """{"id":"m1","image":"https://","largeIcon":"https://\\u0007"}""",
        )
        for (push in odd) {
            File(app.noBackupFilesDir, "pushroute/seen").delete()
            manager.cancelAll()
            assertTrue(arrive(message(push, "body" to "x".repeat(500_000), "badge" to "many")))
            assertEquals(push.take(60), "Hi", shown("m1")!!.extras.getString(Notification.EXTRA_TITLE))
        }
    }

    @Test fun `a tap that started the app waits for the first listener`() {
        arrive(message("""{"id":"m1"}"""))
        tap("m1")
        val clicks = ArrayList<String>()
        Push.Notifications.addClickListener { clicks += it.messageId }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("m1"), clicks)
    }

    @Test fun `a link that is not of the web stays inside the app`() {
        arrive(message("""{"id":"m1","url":"myapp://orders/5"}"""))
        tap("m1")
        val opened = shadowOf(app).nextStartedActivity
        assertEquals("myapp://orders/5", opened.dataString)
        assertEquals(app.packageName, opened.`package`)
    }

    @Test fun `a listener that throws does not stop the tap`() {
        Push.Notifications.addClickListener { error("the app's own bug") }
        arrive(message("""{"id":"m1","url":"https://example.com/page"}"""))
        tap("m1")
        assertEquals("https://example.com/page", shadowOf(app).nextStartedActivity.dataString)
    }

    @Test fun `an intent that is not a notification of ours opens nothing odd`() {
        Robolectric.buildActivity(NotificationOpenActivity::class.java, Intent().putExtra(NotificationDrawer.EXTRA_NOTIFICATION, "{not json")).create()
        Robolectric.buildActivity(NotificationOpenActivity::class.java, Intent()).create()
        assertNull(shadowOf(app).nextStartedActivity)
        assertFalse(transport.calls.any { it.endsWith("/opened") })
    }
}
