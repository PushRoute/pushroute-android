package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import java.io.File
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Whatever a message carries, the app goes on, nothing odd is opened or counted, and nothing is written in the log. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HostileTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val transport = RecordingTransport()
    private val lines = ArrayList<String>()
    // Saved once Push is loaded: before that it is not yet the sink Push puts there, the one setLogListener needs.
    private lateinit var sink: (LogLevel, String) -> Unit

    @Before fun start() {
        Push.shutdown()
        sink = PushLog.sink
        PushLog.sink = { _, line -> synchronized(lines) { lines += line } }
        Push.setLogLevel(LogLevel.VERBOSE)
        MediaLoader.open = { throw java.io.IOException("not from a test") }
        Push.start(app, testConfig, transport, FakePlatform())
        eventually("the device registers") { "PUT device" in transport.calls }
    }

    @After fun stop() {
        Push.shutdown()
        MediaLoader.open = { it.openConnection() as java.net.HttpURLConnection }
        PushLog.sink = sink
        Push.setLogLevel(LogLevel.WARN)
    }

    private val long = "secret words \u00f1\uD83C\uDF89".repeat(2_500)
    private val values = listOf(
        "null", "0", "-1", "1.5", "1e300", "true", "false", "\"\"", "\" \"", "\"\\u0000\"", "\"\\u202Esecret words\"", "\"../../etc\"", "\"%00\"", "\"123456789\"", "\"${"9".repeat(400)}\"",
        "\"$long\"", "\"a${"\u0301".repeat(30_000)}\"", "[]", "[null]", "[[[]]]", "{}", "{\"a\":null}", "{\"x\":".repeat(25) + "\"secret words\"" + "}".repeat(25),
        "[" + "\"secret words\",".repeat(3_000) + "1]", "\"javascript:secret\"", "\"https://\"", "\"https:///x\"", "\"http://secret words\"", "\"intent:#Intent;end\"", "\"#GGGGGG\"", "\"\\uD800\"",
    )

    private fun arrive(data: Map<String, String>): Boolean {
        File(app.noBackupFilesDir, "pushroute/seen").delete()
        return Receiver.handle(app, data, 0, 0)
    }

    @Test fun `every field, with every kind of value`() {
        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        Push.Notifications.addSilentListener { }
        val fields = listOf("receipt", "url", "data", "image", "video", "audio", "largeIcon", "color", "buttons", "group", "channel", "unknown")
        val parts = listOf("id", "text", "url", "reply", "placeholder", "destructive", "icon")
        var shown = 0
        fun check(push: String) {
            manager.cancelAll()
            if (!arrive(message(push))) throw AssertionError("not read: ${push.take(80)}")
            val drawn = shadowOf(manager).getNotification("m1", NotificationDrawer.ID) ?: throw AssertionError("not drawn: ${push.take(80)}")
            assertEquals("Hi", drawn.extras.getString(Notification.EXTRA_TITLE))
            val read = PushNotification.parse(message(push))!!
            for (address in listOfNotNull(read.image, read.video, read.largeIcon)) assertTrue(address.startsWith("https://"))
            for (button in read.buttons) assertTrue(button.text.length <= 4_096)
            assertEquals(read.toJson(), PushNotification.fromJson(read.toJson())!!.toJson())
            for (action in drawn.actions.orEmpty()) if (shadowOf(action.actionIntent).isBroadcast) NotificationActionReceiver().onReceive(app, shadowOf(action.actionIntent).savedIntent)
            shown++
        }
        for (value in values) {
            for (field in fields) check("""{"id":"m1","$field":$value}""")
            for (part in parts) check("""{"id":"m1","buttons":[{${(listOf("id" to "\"b\"", "text" to "\"B\"").toMap() + (part to value)).entries.joinToString(",") { "\"${it.key}\":${it.value}" }}}]}""")
            // As the id, or the whole: not a message of this platform.
            assertFalse(value.take(40), arrive(message("""{"id":$value}""")) && value != "\"123456789\"")
            assertFalse(value.take(40), arrive(message(value)))
            // The texts beside it, which Firebase gives as texts whatever they say.
            for (key in listOf("title", "body", "subtitle", "sound", "badge", "collapseId", "silent")) arrive(message("""{"id":"m1"}""", key to value))
            NotificationActionReceiver().onReceive(app, Intent().putExtra(NotificationDrawer.EXTRA_NOTIFICATION, value).putExtra(NotificationDrawer.EXTRA_BUTTON, value))
        }
        assertEquals(values.size * 19, shown)
        for (click in clicks) assertFalse(click.url.orEmpty(), click.url.orEmpty().substringBefore(':') in setOf("javascript", "intent"))
        // `true` is the only value that asks for a confirmation.
        assertEquals(1, transport.calls.count { it.endsWith("/received") })
        val log = synchronized(lines) { lines.joinToString("\n") }
        assertTrue(log.isNotEmpty())
        for (hidden in listOf("secret words", "token-1", "pk_test", KeystoreSecretStore(File(app.noBackupFilesDir, "pushroute/secret")).read()!!)) assertFalse(hidden, hidden in log)
    }

    @Test fun `a message changed by chance never throws`() {
        // The same numbers each time: a failure can be seen again.
        val random = Random(42)
        val whole = """{"id":"m1","receipt":true,"url":"https://e.com/a","data":{"k":"v"},"image":"https://e.com/a.jpg","buttons":[{"id":"a","text":"A","reply":true,"placeholder":"n"}],"group":"g"}"""
        var read = 0
        repeat(20_000) {
            val text = StringBuilder(whole)
            repeat(random.nextInt(1, 5)) {
                val at = random.nextInt(maxOf(1, text.length - 1))
                when (random.nextInt(4)) {
                    0 -> if (text.isNotEmpty()) text.setCharAt(at, random.nextInt(0x250).toChar())
                    1 -> text.delete(at, at + random.nextInt(20))
                    2 -> text.insert(at, text.substring(at, minOf(text.length, at + random.nextInt(30))))
                    else -> text.insert(at, "[{\"\\u".random(random))
                }
            }
            val message = PushNotification.parse(mapOf("title" to "t", "push" to text.toString())) ?: return@repeat
            read++
            assertEquals(message.toJson(), PushNotification.fromJson(message.toJson())!!.toJson())
        }
        assertTrue("$read were still messages", read > 1_000)
    }

    @Test fun `a nested or endless text is not a message, and takes no time`() {
        val start = System.nanoTime()
        for (text in listOf("[".repeat(60_000), "{\"a\":".repeat(12_000), "{\"id\":\"m\",\"x\":" + "[".repeat(30_000) + "]".repeat(30_000) + "}", "{\"id\":\"m\",\"x\":\"" + "x".repeat(5_000_000) + "\"}", "\\".repeat(60_000))) {
            assertNull(PushNotification.parse(mapOf("push" to text)))
        }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
    }
}
