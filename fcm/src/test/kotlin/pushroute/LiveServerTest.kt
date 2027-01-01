package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pushroute.core.UrlConnectionTransport

/**
 * What the real server hands Firebase, through the receiver and the drawer. Only when a server is
 * named: `PUSH_SERVER=http://localhost:8081 ./gradlew :fcm:test`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveServerTest {
    private val server = System.getenv("PUSH_SERVER").orEmpty().trimEnd('/')
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private lateinit var backend: Backend

    @Before fun start() {
        assumeTrue("no server is named", server.isNotEmpty())
        Push.shutdown()
        backend = Backend(server)
        Push.start(app, backend.config, UrlConnectionTransport(), LivePlatform())
        assertTrue(runBlocking { Push.synced() })
    }

    @After fun stop() {
        MediaLoader.open = { it.openConnection() as java.net.HttpURLConnection }
        if (server.isEmpty()) return
        backend.erase(Push.deviceId!!)
        Push.shutdown()
    }

    private fun arrive(message: JSONObject): String {
        val (id, data) = backend.send(Push.deviceId!!, message)
        assertTrue(Receiver.handle(app, data, System.currentTimeMillis(), 600))
        return id
    }

    @Test fun `a message with everything is drawn as it was sent, and its tap counts once`() {
        manager.createNotificationChannel(NotificationChannel("offers", "Offers", NotificationManager.IMPORTANCE_LOW))
        val content = Backend.content("Hi", "there")
        content.getJSONObject("content").getJSONObject("en").put("subtitle", "For you")
        val id = arrive(
            content.put("data", JSONObject().put("k", "v")).put("url", "https://example.com/page").put("badge", 3).put("sound", "none")
                .put("buttons", JSONArray().put(JSONObject().put("id", "yes").put("text", "Yes"))).put("collapseId", "inbox").put("group", "news").put("androidChannel", "offers"),
        )
        val drawn = shadowOf(manager).getNotification("inbox", NotificationDrawer.ID)!!
        assertEquals("Hi", drawn.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("there", drawn.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("For you", drawn.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals("offers", drawn.channelId)
        assertEquals("news", drawn.group)
        assertEquals(3, drawn.number)
        assertEquals(listOf("Yes"), drawn.actions.map { it.title.toString() })

        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        repeat(2) { Robolectric.buildActivity(NotificationOpenActivity::class.java, shadowOf(drawn.contentIntent).savedIntent).create() }
        assertEquals(listOf(id, id), clicks.map { it.messageId })
        assertEquals(mapOf("k" to "v"), clicks[0].data)
        assertTrue(runBlocking { Push.synced() })
        assertEquals(1, backend.message(id).getInt("opened"))
    }

    // The third round: skipped, and told why, against a server that does not have it.

    private fun needsThirdRound() {
        val missing = backend.missing()
        if (missing != null) System.err.println("SKIPPED: $missing")
        assumeTrue(missing.orEmpty(), missing == null)
    }

    @Test fun `what the third round added is drawn, and each button does what it should`() {
        needsThirdRound()
        MediaServer().use { media ->
            MediaLoader.open = media.open
            val id = arrive(
                Backend.content("Hi", "there").put("video", "https://media.test/v.mp4").put("image", media.file("/a.png", "image/png", Pictures.png(400, 200)))
                    .put("largeIcon", media.file("/i.png", "image/png", Pictures.png(100, 100))).put("color", "#1B7A43").put("url", "https://example.com").put("androidUrl", "shop://orders/5")
                    .put(
                        "buttons",
                        JSONArray().put(JSONObject().put("id", "say").put("text", "Reply").put("reply", true).put("placeholder", "Your answer").put("icon", "pushroute_ic_notification"))
                            .put(JSONObject().put("id", "no").put("text", "No").put("destructive", true)).put(JSONObject().put("id", "go").put("text", "Go").put("url", "shop://x")),
                    ),
            )
            val drawn = shadowOf(manager).getNotification(id, NotificationDrawer.ID)!!
            assertTrue(drawn.extras.getString(Notification.EXTRA_TEMPLATE)!!.endsWith("BigPictureStyle"))
            assertEquals(0xFF1B7A43.toInt(), drawn.color)
            assertTrue(drawn.getLargeIcon() != null)
            assertEquals(listOf("Reply", "No", "Go"), drawn.actions.map { it.title.toString() })
            assertEquals("Your answer", drawn.actions[0].remoteInputs.single().label.toString())
            val read = PushNotification.fromJson(shadowOf(drawn.contentIntent).savedIntent.getStringExtra(NotificationDrawer.EXTRA_NOTIFICATION)!!)!!
            assertEquals("shop://orders/5", read.url)
            assertEquals("https://media.test/v.mp4", read.video)
            assertTrue(read.buttons[1].destructive)

            val clicks = ArrayList<ClickEvent>()
            Push.Notifications.addClickListener { clicks += it }
            val reply = Intent(shadowOf(drawn.actions[0].actionIntent).savedIntent)
            RemoteInput.addResultsToIntent(drawn.actions[0].remoteInputs, reply, Bundle().apply { putCharSequence(NotificationDrawer.REPLY, "words") })
            NotificationActionReceiver().onReceive(app, reply)
            assertEquals(listOf<String?>("words"), clicks.map { it.replyText })
            Push.trackOutcome("purchase", 12.5, "order-1")
            Push.trackOutcome("purchase", 12.5, "order-1")
            Push.trackOutcome("signup")
            assertTrue(runBlocking { Push.synced() })
            eventually("the server counts") { backend.stats(id).optJSONObject("outcomes")?.length() == 2 }
            val stats = backend.stats(id)
            assertEquals(1, stats.getInt("opened"))
            assertEquals(1, stats.getJSONObject("buttons").getInt("say"))
            assertEquals(1, stats.getJSONObject("outcomes").getJSONObject("purchase").getInt("count"))
            assertEquals(12.5, stats.getJSONObject("outcomes").getJSONObject("purchase").getDouble("value"), 0.0)
            assertEquals(1, stats.getJSONObject("outcomes").getJSONObject("signup").getInt("count"))
        }
    }

    @Test fun `events are counted, and one that is not declared holds nothing`() {
        Push.track("not_declared")
        Push.track("cart_updated", mapOf("items" to 2, "gift" to true, "plan" to "pro"))
        Push.track("cart_updated")
        assertTrue(runBlocking { Push.synced() })
        if (!backend.hasEvents) System.err.println("SKIPPED: the server has no events")
        assumeTrue("the server has no events", backend.hasEvents)
        eventually("the server counts") { backend.events().optInt("cart_updated") == 2 }
    }

    /** Whatever is in the outbox of the server, of any app: no body of it may make the SDK throw. */
    @Test fun `every body that left for Firebase is read and drawn`() {
        val bodies = Backend.outbox(server)
        assumeTrue("the outbox is empty", bodies.isNotEmpty())
        // No pictures: the ones of others are at addresses that a test does not call.
        MediaLoader.open = { throw java.io.IOException("not from a test") }
        for (data in bodies) {
            val read = PushNotification.parse(data)
            assertTrue("not read: ${data.keys}", read != null)
            if (read!!.isVisible) NotificationDrawer.show(app, read)
            assertEquals(read.toJson(), PushNotification.fromJson(read.toJson())!!.toJson())
        }
        println("read ${bodies.size} bodies of the outbox")
    }

    @Test fun `the least message, and a silent one`() {
        val least = arrive(Backend.content("Hi", "there"))
        assertEquals("Hi", shadowOf(manager).getNotification(least, NotificationDrawer.ID)!!.extras.getString(Notification.EXTRA_TITLE))

        val silent = ArrayList<PushNotification>()
        Push.Notifications.addSilentListener { silent += it }
        arrive(JSONObject().put("silent", true).put("data", JSONObject().put("k", "v")))
        assertEquals(mapOf("k" to "v"), silent.single().data)
        assertEquals(1, shadowOf(manager).size())
    }
}
