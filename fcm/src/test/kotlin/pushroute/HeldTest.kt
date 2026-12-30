package pushroute

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import java.io.File
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

/** What waits for a listener, also over the end of the process; and what shows as soon as a call returns. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HeldTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val transport = RecordingTransport()
    private val platform = FakePlatform()
    private val file = File(app.noBackupFilesDir, "pushroute/clicks")

    @Before fun begin() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        Push.Notifications.sealer = FakeSealer
        start()
    }

    @After fun stop() {
        Push.shutdown()
        Push.Notifications.sealer = KeystoreSealer
    }

    private fun start() {
        Push.start(app, testConfig, transport, platform)
        assertTrue(runBlocking { Push.synced() })
    }

    /** The system ends the app, and something starts it again. */
    private fun restart() {
        Push.shutdown()
        start()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun reply(id: String, text: String) {
        assertTrue(Receiver.handle(app, message("""{"id":"$id","data":{"chat":"7"},"buttons":[{"id":"say","text":"Reply","reply":true}]}"""), 0, 0))
        val action = shadowOf(manager).getNotification(id, NotificationDrawer.ID)!!.actions[0]
        val intent = Intent(shadowOf(action.actionIntent).savedIntent)
        RemoteInput.addResultsToIntent(action.remoteInputs, intent, Bundle().apply { putCharSequence(NotificationDrawer.REPLY, text) })
        NotificationActionReceiver().onReceive(app, intent)
    }

    @Test fun `a reply with no listener survives the end of the process, and is told once`() {
        reply("m1", "my words")
        eventually("it is kept") { file.exists() }
        assertFalse("never as it was written", "my words" in file.readText())
        restart()
        val before = file.length()
        reply("m2", "more")
        // The system does not end the app before the receiver says that it is done.
        eventually("so is the second") { file.length() > before }
        restart()

        val texts = ArrayList<String>()
        Push.Notifications.addClickListener { texts += it.messageId + " " + it.buttonId + " " + it.data["chat"] + " " + it.replyText }
        eventually("both come, in order") { idle(); texts == listOf("m1 say 7 my words", "m2 say 7 more") }
        eventually("nothing is left") { !file.exists() }
        restart()
        Push.Notifications.addClickListener { texts += "again" }
        idle()
        assertEquals(2, texts.size)
    }

    @Test fun `a listener that is already there leaves nothing on the disk`() {
        val texts = ArrayList<String?>()
        Push.Notifications.addClickListener { texts += it.replyText }
        reply("m1", "my words")
        assertTrue(runBlocking { Push.synced() })
        assertEquals(listOf<String?>("my words"), texts)
        assertFalse(file.exists())
    }

    @Test fun `with no keystore it waits in memory only`() {
        Push.Notifications.sealer = object : Sealer {
            override fun seal(text: String): String? = null
            override fun open(sealed: String): String? = null
        }
        reply("m1", "my words")
        Push.Notifications.saveEarly(app)
        assertFalse(file.exists())
        val texts = ArrayList<String?>()
        Push.Notifications.addClickListener { texts += it.replyText }
        idle()
        assertEquals(listOf<String?>("my words"), texts)
    }

    @Test fun `erasing forgets it, also before initialize`() {
        reply("m1", "my words")
        eventually("it is kept") { file.exists() }
        Push.eraseData()
        eventually("it is gone") { !file.exists() }

        reply("m2", "more")
        eventually("it is kept") { file.exists() }
        Push.shutdown()
        Push.eraseData()
        Push.start(app, testConfig, transport, platform)
        eventually("it is gone") { !file.exists() }
        var told = 0
        Push.Notifications.addClickListener { told++ }
        idle()
        assertEquals(0, told)
    }

    @Test fun `erasing takes the pictures of the messages inside the app with it`() {
        val pictures = File(app.cacheDir, "pushroute-inapp")
        pictures.mkdirs()
        File(pictures, "one").writeText("a picture")
        Push.eraseData()
        eventually("they are gone") { pictures.listFiles().isNullOrEmpty() }
    }

    @Test fun `a week later it is forgotten, and a file that is none is nothing`() {
        var now = 1_000_000_000_000L
        // Not the file of the SDK, which begins by tidying up its own.
        val file = File(app.cacheDir, "held")
        val held = HeldClicks(file, FakeSealer) { now }
        val notification = PushNotification.parse(message("""{"id":"m1","buttons":[{"id":"a","text":"A"}]}"""))!!
        held.write(listOf(HeldClick(ClickEvent(notification, null), now), HeldClick(ClickEvent(notification, notification.buttons[0], "x"), now + 10)))
        assertEquals(listOf(null, "x"), held.read().map { it.event.replyText })
        assertEquals(listOf(null, "a"), held.read().map { it.event.buttonId })
        now += 7 * 86_400_000L + 1
        assertEquals(1, held.read().size)
        now += 86_400_000L
        assertEquals(0, held.read().size)
        for (text in listOf("", "[", "[1]", "[{}]", "{}", """[{"at":1}]""", """[{"at":"x","notification":"{}"}]""", """[{"at":$now,"notification":"{\"id\":\"m\"}","button":"gone"}]""", "[".repeat(5_000))) {
            file.writeText(FakeSealer.seal(text))
            assertEquals(text.take(30), 0, held.read().size)
            file.writeText(text)
            assertEquals(0, held.read().size)
        }
    }

    // What shows when a call returns

    @Test fun `a change shows as soon as the call returns, in the state too`() {
        transport.offline = true
        repeat(50) {
            Push.User.joinGroup("g$it")
            Push.User.addTag("k$it", it)
            assertTrue("g$it" in Push.User.groups)
            assertEquals(TagValue.Number(it.toDouble()), Push.User.tags["k$it"])
            assertEquals(Push.runtime!!.engine!!.statusNow, Push.state.value)
        }
        Push.login("user-1", "p")
        assertEquals("user-1", Push.User.id)
        assertEquals(LoginStatus.LOGGING_IN, Push.state.value.login)
    }

    @Test fun `once synced, the state says the same`() {
        repeat(200) {
            Push.User.joinGroup("g$it")
            assertTrue(runBlocking { Push.synced() })
            assertEquals(0, Push.state.value.pendingChanges)
        }
    }

    @Test fun `asking for the permission after an erase starts again`() {
        val old = Push.deviceId
        Push.eraseData()
        assertTrue(runBlocking { Push.synced() })
        assertFalse(Push.state.value.isRegistered)
        transport.calls.clear()
        Push.refresh()
        assertTrue(runBlocking { Push.synced() })
        assertEquals(emptyList<String>(), transport.calls.toList())
        Push.Notifications.requestPermission(Robolectric.buildActivity(Activity::class.java).setup().get()) {}
        assertTrue(runBlocking { Push.synced() })
        assertEquals(listOf("PUT device"), transport.calls.toList())
        assertNotEquals(old, Push.deviceId)
    }

    // The time zone

    @Test fun `a change of the time zone is told when the system says so`() {
        platform.zone = "America/Sao_Paulo"
        eventually("the notice is asked for") { shadowOf(app).registeredReceivers.any { it.intentFilter.hasAction(Intent.ACTION_TIMEZONE_CHANGED) } }
        app.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
        idle()
        eventually("the zone goes up") { transport.bodies.any { """"timezone":"America/Sao_Paulo"""" in it } }
        Push.shutdown()
        assertFalse(shadowOf(app).registeredReceivers.any { it.intentFilter.hasAction(Intent.ACTION_TIMEZONE_CHANGED) })
    }

    @Test fun `the zone is the one of the device`() {
        val before = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Tokyo"))
            assertEquals("Asia/Tokyo", FirebasePlatform(app).timezone())
        } finally {
            TimeZone.setDefault(before)
        }
    }

    @Test fun `suppress is preventDefault`() {
        Push.Notifications.addForegroundListener { it.suppress() }
        Push.runtime!!.started = 1
        Receiver.handle(app, message("""{"id":"m1"}"""), 0, 0)
        assertNull(shadowOf(manager).getNotification("m1", NotificationDrawer.ID) as Notification?)
    }
}
