package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pushroute.core.UrlConnectionTransport

/** Live activities from the backend to the screen, with a real server in between: see [LiveServerTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveActivityServerTest {
    private val server = System.getenv("PUSH_SERVER").orEmpty().trimEnd('/')
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val platform = LivePlatform()
    private val topics = FakeTopics()
    private lateinit var backend: Backend

    @Before fun start() {
        assumeTrue("no server is named", server.isNotEmpty())
        Push.shutdown()
        LiveDesk.topics = topics
        backend = Backend(server)
        Push.start(app, backend.config, UrlConnectionTransport(), platform)
        assertTrue(runBlocking { Push.synced() })
        // Asked of this server only once: one from before does not take the call.
        assumeTrue("the server has no live activities for Android yet", backend.takesAndroidActivities())
        Push.Activities.follow("Match")
        eventually("the server knows the type") { backend.device(Push.deviceId!!).optJSONArray("activityTypes")?.length() == 1 }
    }

    @After fun stop() {
        LiveDesk.topics = LiveTopics.OfFirebase
        if (server.isEmpty()) return
        backend.erase(Push.deviceId!!)
        Push.shutdown()
    }

    private fun shown(id: String): Notification? = shadowOf(manager).getNotification(LiveDrawer.tag(id), LiveDrawer.ID)
    private fun title(id: String) = shown(id)?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
    private fun look(title: String) = JSONObject().put("title", title)

    private fun match(id: String, shared: Boolean): JSONObject = JSONObject().put("id", id).put("type", "Match").put("shared", shared)
        .put("audience", if (shared) JSONObject().put("all", true) else JSONObject().put("devices", JSONArray().put(Push.deviceId!!)))
        .put("attributes", JSONObject().put("home", "Reds")).put("contentState", JSONObject().put("goals", 0))
        .put("alert", JSONObject().put("title", "It begins").put("body", "0 - 0")).put("android", look("Reds 0 - 0 Blues"))

    /** What the server sent to [target] at Google, handed to the SDK as Firebase would. The last one. */
    private fun deliver(target: String, count: Int): Map<String, String> {
        eventually("$count pushes to $target") { backend.activityPushes(target).size >= count }
        return backend.activityPushes(target).first().also { assertTrue(Receiver.handle(app, it, 0, 0)) }
    }

    @Test fun `a match by token, from its start to its end`() {
        backend.activity("POST", "/activities", match("m1", shared = false))
        val start = deliver(platform.token, 1)
        assertEquals("Reds 0 - 0 Blues", title("m1"))

        // The phone said it follows it: the update comes by its token.
        backend.activity("PATCH", "/activities/m1", JSONObject().put("contentState", JSONObject().put("goals", 1)).put("android", look("Reds 1 - 0 Blues")))
        deliver(platform.token, 2)
        assertEquals("Reds 1 - 0 Blues", title("m1"))
        Receiver.handle(app, start, 0, 0)
        assertEquals("Reds 1 - 0 Blues", title("m1"))

        backend.activity("POST", "/activities/m1/end", JSONObject().put("android", look("Full time")))
        deliver(platform.token, 3)
        assertEquals("Full time", title("m1"))
        assertEquals(0, shown("m1")!!.flags and Notification.FLAG_ONGOING_EVENT)
    }

    @Test fun `a shared one, that the person asks for`() {
        backend.activity("POST", "/activities", match("m2", shared = true))
        Push.Activities.show("m2")
        eventually("it shows") { title("m2") == "Reds 0 - 0 Blues" }
        val topic = "pushroute.${backend.appId}.m2"
        eventually("it listens") { "join $topic" in topics.calls }
        backend.activity("PATCH", "/activities/m2", JSONObject().put("contentState", JSONObject()).put("android", look("Reds 1 - 0 Blues")))
        deliver(topic, 1)
        assertEquals("Reds 1 - 0 Blues", title("m2"))
    }

    @Test fun `who stops it is sent no more`() {
        backend.activity("POST", "/activities", match("m3", shared = false))
        deliver(platform.token, 1)
        Push.Activities.stop("m3")
        eventually("the server knows") {
            backend.activity("PATCH", "/activities/m3", JSONObject().put("contentState", JSONObject())).getInt("partsExpected") == 0
        }
        assertNull(shown("m3"))
    }
}
