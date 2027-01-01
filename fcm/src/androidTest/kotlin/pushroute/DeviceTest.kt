package pushroute

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.service.notification.StatusBarNotification
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedReader
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import pushroute.core.CannotSendException
import pushroute.core.HttpRequest
import pushroute.core.UrlConnectionTransport

/**
 * What only Android itself can show: its HTTP client, its keystore and its notifications.
 * `./gradlew :fcm:connectedDebugAndroidTest`, and with a real server
 * `-Pandroid.testInstrumentationRunnerArguments.pushServer=http://10.0.2.2:8081`, which is how an
 * emulator calls the machine it runs on.
 */
@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext.applicationContext
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val server = InstrumentationRegistry.getArguments().getString("pushServer").orEmpty().trimEnd('/')

    @Before fun clean() {
        Push.shutdown()
        File(app.noBackupFilesDir, "pushroute").deleteRecursively()
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.POST_NOTIFICATIONS")
        manager.cancelAll()
        eventually("the screen is clean") { manager.activeNotifications.isEmpty() }
    }

    @After fun stop() {
        Push.shutdown()
        manager.cancelAll()
    }

    /** One call, read byte by byte off the socket, so that no HTTP library hides what was sent. */
    @Test fun the_client_of_Android_sends_PATCH_as_PATCH_with_its_body() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket ->
            val request = FutureTask {
                socket.accept().use { client ->
                    val reader = client.getInputStream().bufferedReader()
                    val head = generateSequence(reader::readLine).takeWhile { it.isNotEmpty() }.toList()
                    val length = head.first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim().toInt()
                    val body = reader.read(length)
                    client.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray())
                    head to body
                }
            }
            thread { request.run() }
            val body = """{"set":{"a":"1"}}"""
            val answer = UrlConnectionTransport().send(HttpRequest("PATCH", "http://127.0.0.1:${socket.localPort}/v1/apps/a/device/tags", mapOf("X-App-Key" to "k"), body))
            val (head, sent) = request.get()
            assertEquals("PATCH /v1/apps/a/device/tags HTTP/1.1", head.first())
            assertEquals(body, sent)
            assertFalse(head.any { "override" in it.lowercase() })
            assertEquals(200, answer.status)
            assertEquals("{}", answer.body)
        }
        // And a method it does not know is one that can never be sent.
        assertThrows(CannotSendException::class.java) { UrlConnectionTransport().send(HttpRequest("BREW", "http://127.0.0.1:1/", emptyMap(), null)) }
    }

    private fun BufferedReader.read(length: Int): String = CharArray(length).also { var at = 0; while (at < length) at += read(it, at, length - at) }.concatToString()

    @Test fun a_reply_waits_on_the_disk_under_the_keystore_of_this_device() {
        val file = File(app.noBackupFilesDir, "pushroute/clicks")
        val notification = PushNotification.parse(mapOf("title" to "Hi", "push" to """{"id":"m1","buttons":[{"id":"say","text":"Reply","reply":true}]}"""))!!
        HeldClicks(file, KeystoreSealer).write(listOf(HeldClick(ClickEvent(notification, notification.buttons[0], "my words"), System.currentTimeMillis())))
        assertFalse("my words" in file.readText())
        // Sealed, it is letters and digits that may spell "m1" by chance; the plain form is JSON, with quotes.
        assertFalse("what is on the disk is not plain JSON", '"' in file.readText())
        assertEquals("my words", HeldClicks(file, KeystoreSealer).read().single().event.replyText)

        // And the SDK hands it over in another start of the app.
        Push.start(app, Config("a", "k", "http://127.0.0.1:1"), { throw java.io.IOException("no server") }, LivePlatform())
        val texts = CopyOnWriteArrayList<String?>()
        Push.Notifications.addClickListener { texts += it.replyText }
        eventually("the reply comes") { texts.toList() == listOf("my words") }
        eventually("nothing is left") { !file.exists() }
    }

    @Test fun the_summary_of_a_group_follows_what_is_swiped_away() {
        fun message(id: String) = PushNotification.parse(mapOf("title" to id, "body" to "b", "push" to """{"id":"$id","group":"news"}"""))!!
        for (id in listOf("m1", "m2")) {
            NotificationDrawer.show(app, message(id))
            try {
                eventually("$id shows") { shown(id) != null }
            } catch (error: AssertionError) {
                throw AssertionError("${error.message}; on the screen: ${screen()}")
            }
        }
        val summary = NotificationDrawer.summaryTag("news")
        // Before Android 7 a phone shows a group as its summary alone: there each message is on its own, and both show.
        assumeTrue("before Android 7 there is no group", Build.VERSION.SDK_INT >= 24)
        eventually("the summary is of the newest") { shown(summary)?.title == "m2" }
        // What the system does with a swipe: it goes, and its intent is sent.
        for ((gone, next) in listOf("m2" to "m1", "m1" to null)) {
            val intent = shown(gone)!!.notification.deleteIntent
            manager.cancel(gone, NotificationDrawer.ID)
            eventually("$gone goes") { shown(gone) == null }
            intent.send()
            eventually("the summary is of $next") { shown(summary)?.title == next }
        }
    }

    /** As many as Android groups by itself, one right after another, as they come to a phone that was without connection. */
    @Test fun several_with_no_group_open_the_newest_when_tapped_together() {
        assumeTrue("before Android 7 there is no group", Build.VERSION.SDK_INT >= 24)
        Push.start(app, Config("a", "k", "http://127.0.0.1:1"), { throw java.io.IOException("no server") }, LivePlatform())
        val clicks = CopyOnWriteArrayList<String>()
        Push.Notifications.addClickListener { clicks += it.messageId }
        val ids = List(NotificationDrawer.many) { "m$it" }
        for (id in ids) NotificationDrawer.show(app, PushNotification.parse(mapOf("title" to id, "body" to "b", "push" to """{"id":"$id"}"""))!!)
        val summary = NotificationDrawer.summaryTag(NotificationDrawer.LOOSE)
        eventually("the summary is of the newest") { shown(summary)?.title == ids.last() }
        // The system looks again after a while, and groups what has no group or no summary.
        Thread.sleep(4_000)
        assertEquals("only ours: ${screen()}", ids.toSet() + summary, manager.activeNotifications.map { it.tag }.toSet())
        for ((opened, next) in ids.reversed().zip(ids.reversed().drop(1) + null)) {
            shown(summary)!!.notification.contentIntent.send()
            eventually("the tap opens $opened") { clicks.lastOrNull() == opened }
            eventually("only that one goes") { shown(opened) == null && shown(summary)?.title == next }
        }
        assertEquals(ids.reversed(), clicks)
    }

    @Test fun a_change_of_the_time_zone_reaches_the_SDK() {
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes().toString(Charsets.UTF_8) }
        val before = java.util.TimeZone.getDefault().id
        // Before Android 7 the shell has no command for it, only the call to the alarm service by its number.
        fun setZone(zone: String) = shell(if (Build.VERSION.SDK_INT >= 24) "cmd alarm set-timezone $zone" else "service call alarm 3 s16 $zone")
        val sent = CopyOnWriteArrayList<String>()
        val platform = object : pushroute.core.Platform by LivePlatform() { override fun timezone(): String? = FirebasePlatform(app).timezone() }
        try {
            Push.start(app, Config("a", "k", "http://127.0.0.1:1"), { request -> sent += request.body.orEmpty(); pushroute.core.HttpAnswer(200, "{}") }, platform)
            eventually("the zone goes up") { sent.any { "\"timezone\":\"$before\"" in it } }
            val other = if (before == "Asia/Tokyo") "Europe/Madrid" else "Asia/Tokyo"
            // The notice is asked for after the first registration may have left.
            Thread.sleep(500)
            setZone(other)
            eventually("the new one goes up by itself") { sent.any { "\"timezone\":\"$other\"" in it } }
        } finally {
            setZone(before)
        }
    }

    private fun start(): Backend {
        assumeTrue("no server is named", server.isNotEmpty())
        return Backend(server).also {
            Push.start(app, it.config, UrlConnectionTransport(), LivePlatform())
            assertTrue(runBlocking { Push.synced() })
        }
    }

    @Test fun changes_reach_a_real_server() {
        val backend = start()
        assertTrue(Push.state.value.isRegistered && Push.state.value.isTokenRegistered)
        Push.User.addTags(mapOf("text" to "ñ", "number" to 2, "yes" to true, "list" to listOf("a", "b")))
        Push.User.joinGroup("año nuevo/1+1 %20")
        // Names with dots that are not the two that mean something in a path.
        Push.User.joinGroup("...")
        Push.User.joinGroup("a/../b")
        Push.User.joinGroup("last")
        Push.User.setLanguage("es-MX")
        assertTrue(runBlocking { Push.synced() })
        val device = backend.device(Push.deviceId!!)
        assertEquals("""{"list":["a","b"],"number":2,"text":"ñ","yes":true}""", device.getJSONObject("tags").let { tags ->
            org.json.JSONObject(tags.keys().asSequence().sorted().associateWith { tags.get(it) }).toString().replace("2.0", "2")
        })
        val groups = device.getJSONArray("groups").let { all -> List(all.length(), all::getString) }.toSet()
        assertEquals(Push.User.groups, groups)
        assertTrue(groups.containsAll(setOf("año nuevo/1+1 %20", "...", "a/../b", "last")))
        assertEquals("es-MX", device.getString("language"))

        // The secret went through the keystore of this device, and the next start reads it back.
        assertTrue(File(app.noBackupFilesDir, "pushroute/secret").readText().startsWith("k1:"))
        val id = Push.deviceId
        Push.shutdown()
        Push.start(app, backend.config, UrlConnectionTransport(), LivePlatform())
        assertTrue(runBlocking { Push.synced() })
        assertEquals(id, Push.deviceId)
        Push.eraseData()
        assertTrue(runBlocking { Push.synced() })
        assertFalse(Push.state.value.isRegistered)
    }

    private fun screen() = manager.activeNotifications.joinToString { "${it.tag} in ${it.notification.group}" }

    private fun shown(tag: String): StatusBarNotification? = manager.activeNotifications.firstOrNull { it.tag == tag }
    private val StatusBarNotification.title get() = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    @Test fun the_summary_of_a_group_is_its_newest_notification() {
        val backend = start()
        val clicks = CopyOnWriteArrayList<String>()
        Push.Notifications.addClickListener { clicks += it.messageId }
        val ids = listOf("First", "Second", "Third").map { title ->
            val (id, data) = backend.send(Push.deviceId!!, Backend.content(title, "Text of $title").put("group", "news"))
            assertTrue(Receiver.handle(app, data, System.currentTimeMillis(), 600))
            eventually("$title shows") { shown(id) != null }
            id
        }
        val summary = NotificationDrawer.summaryTag("news")
        eventually("the summary is of the newest") { shown(summary)?.title == "Third" }
        assertEquals("Text of Third", shown(summary)!!.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())

        // Two taps on the summary: each opens the newest there is and leaves the rest.
        for ((opened, next) in listOf(ids[2] to "Second", ids[1] to "First")) {
            shown(summary)!!.notification.contentIntent.send()
            eventually("the tap opens $opened") { clicks.lastOrNull() == opened }
            eventually("only that one goes") { shown(opened) == null && shown(summary)?.title == next }
        }
        assertTrue(shown(ids[0]) != null)
        shown(summary)!!.notification.contentIntent.send()
        eventually("the summary goes with the last one") { shown(ids[0]) == null && shown(summary) == null }
        assertEquals(ids.reversed(), clicks)
        assertTrue(runBlocking { Push.synced() })
        for (id in ids) assertEquals(1, backend.message(id).getInt("opened"))
        backend.erase(Push.deviceId!!)
    }
}
