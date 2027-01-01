package pushroute

import android.app.AlarmManager
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAlarmManager

/** Takes note of the topics, which in an app are asked of Google. */
internal class FakeTopics : LiveTopics {
    val calls = CopyOnWriteArrayList<String>()
    override fun join(topic: String) { calls += "join $topic" }
    override fun leave(topic: String) { calls += "leave $topic" }
}

/** The system of an app that has 500 alarms already. */
@Implements(AlarmManager::class)
class NoMoreAlarms : ShadowAlarmManager() {
    @Implementation override fun set(type: Int, triggerAtMs: Long, operation: android.app.PendingIntent?) { throw IllegalStateException("Maximum limit of concurrent alarms 500 reached") }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LiveActivitiesTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val transport = RecordingTransport()
    private val topics = FakeTopics()
    @Volatile private var now = 1_000L

    @Before fun start() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        LiveDesk.topics = topics
        LiveDesk.now = { now }
        LiveDesk.retries = listOf(20, 20, 20, 20, 20, 20)
        launch()
        Push.Activities.follow("Match")
        told("PUT device/activity-types/Match")
    }

    @After fun stop() {
        Push.shutdown()
        LiveDesk.topics = LiveTopics.OfFirebase
        LiveDesk.now = { System.currentTimeMillis() / 1_000 }
        LiveDesk.retries = listOf(2_000, 5_000, 15_000, 30_000, 60_000, 300_000)
    }

    private fun launch() = Push.start(app, testConfig, transport, FakePlatform())
    private fun told(call: String, times: Int = 1) = eventually("$call x$times, of ${transport.calls}") { transport.calls.count { it == call } >= times }
    private fun shown(id: String = "m1"): Notification? = shadowOf(manager).getNotification(LiveDrawer.tag(id), LiveDrawer.ID)
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()
    private fun Notification.actionTitles() = actions.orEmpty().map { it.title.toString() }

    private fun arrive(event: String, timestamp: Long, more: String = "", look: String = """{"title":"at $timestamp"}""", id: String = "m1") = Receiver.handle(
        app, mapOf("activity" to """{"id":"$id","type":"Match","event":"$event","timestamp":$timestamp,"state":{"goals":2},"android":$look,"expiresAt":90000$more}"""), 0, 0,
    )

    @Test fun `it starts, changes in silence and ends`() {
        assertTrue(arrive("start", 1, ""","alert":true"""))
        val first = shown()!!
        assertEquals("at 1", first.title())
        assertEquals(LiveDrawer.CHANNEL, first.channelId)
        assertTrue(first.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals("it makes its sound", 0, first.flags and Notification.FLAG_ONLY_ALERT_ONCE)
        assertEquals(listOf("Stop"), first.actionTitles())
        assertTrue("PUT device/activities/m1" in transport.calls)

        arrive("update", 3)
        arrive("update", 2)
        assertEquals("the older one does not take its place", "at 3", shown()!!.title())
        assertTrue(shown()!!.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, shown()!!.groupAlertBehavior)

        arrive("end", 4)
        val last = shown()!!
        assertEquals(0, last.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue(last.actionTitles().isEmpty())
        assertEquals(4 * 3_600_000L, last.timeoutAfter)
        arrive("update", 5)
        assertEquals("at 4", shown()!!.title())
        assertEquals(1, shadowOf(manager).size())
    }

    @Config(shadows = [NoMoreAlarms::class])
    @Test fun `it shows with no room for its alarm`() {
        Push.setLogLevel(LogLevel.WARN)
        val lines = CopyOnWriteArrayList<String>()
        Push.setLogListener { _, line -> lines += line }
        assertTrue(arrive("start", 1))
        assertEquals("at 1", shown()!!.title())
        assertTrue("$lines", lines.any { "does not go by itself" in it })
        assertTrue("the rest goes on", "PUT device/activities/m1" in transport.calls)
    }

    @Test fun `it draws all it is told`() {
        manager.createNotificationChannel(NotificationChannel("scores", "Scores", NotificationManager.IMPORTANCE_LOW))
        arrive(
            "start", 1, look = """{"title":"Reds 2 - 1 Blues","text":"Second half","progress":{"value":60,"max":90},"color":"#1B7A43","url":"app://match/1",
            "buttons":[{"text":"Line-ups","url":"app://lineups"}],"channel":"scores"}""",
        )
        val drawn = shown()!!
        assertEquals("Second half", drawn.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(60 to 90, drawn.extras.getInt(Notification.EXTRA_PROGRESS) to drawn.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(0xFF1B7A43.toInt(), drawn.color)
        assertEquals("scores", drawn.channelId)
        assertEquals(listOf("Line-ups", "Stop"), drawn.actionTitles())
        assertEquals("app://match/1", shadowOf(drawn.contentIntent).savedIntent.getStringExtra(LiveDrawer.EXTRA_LINK))
        assertEquals("app://lineups", shadowOf(drawn.actions[0].actionIntent).savedIntent.getStringExtra(LiveDrawer.EXTRA_LINK))
        Robolectric.buildActivity(NotificationOpenActivity::class.java, shadowOf(drawn.contentIntent).savedIntent).create()
        val opened = shadowOf(app).nextStartedActivity
        assertEquals("app://match/1" to app.packageName, opened.dataString to opened.`package`)
    }

    @Test fun `it goes by itself when the last push is lost, and says when it is out of date`() {
        arrive("start", 1, ""","staleAt":2000""")
        val alarms = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
        assertEquals(listOf(2_000_000L), alarms.scheduledAlarms.map { it.triggerAtMs })
        now = 2_000
        LiveDesk.timeCame(app, "m1")
        assertEquals("Out of date", shown()!!.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals(listOf(44_200_000L), alarms.scheduledAlarms.map { it.triggerAtMs })
        assertEquals((44_200 - 2_000) * 1_000L, shown()!!.timeoutAfter)
        now = 44_200
        LiveDesk.timeCame(app, "m1")
        assertNull(shown())
        runBlocking { LiveDesk.settle(app) }
        assertTrue("the server would go on until it expires", "DELETE device/activities/m1" in transport.calls)
    }

    @Test fun `who stops it does not see it again, and the server hears it later without a connection`() {
        arrive("start", 1)
        transport.offline = true
        LiveActivityReceiver().onReceive(app, shadowOf(shown()!!.deleteIntent).savedIntent)
        eventually("it goes") { shown() == null }
        arrive("update", 2)
        assertNull(shown())
        transport.offline = false
        Push.shutdown()
        LiveDesk.topics = topics
        launch()
        told("DELETE device/activities/m1")
        arrive("start", 1)
        assertNull("nor in another run", shown())
    }

    @Test fun `the app shows one by its id, and asks again while the server does not know it`() {
        transport.refused["PUT device/activities/m7"] = 404
        Push.Activities.show("m7")
        told("PUT device/activities/m7", 2)
        assertNull(shown("m7"))
        transport.answers["PUT device/activities/m7"] =
            """{"type":"Match","state":{},"attributes":{},"android":{"title":"now"},"timestamp":9,"ended":false,"expiresAt":90000,"topic":"pushroute.a.m7"}"""
        transport.refused.clear()
        eventually("it shows") { shown("m7") != null }
        eventually("it listens") { topics.calls == listOf("join pushroute.a.m7") }
        assertTrue(transport.bodies.contains("""{"follow":true}"""))
        Push.Activities.stop("m7")
        eventually("it goes") { shown("m7") == null }
        eventually("it stops listening") { topics.calls.last() == "leave pushroute.a.m7" }
    }

    @Test fun `a shared one listens to its topic and tells the server nothing`() {
        arrive("start", 1, ""","topic":"pushroute.a.m1"""")
        assertEquals(listOf("join pushroute.a.m1"), topics.calls)
        arrive("end", 2)
        assertEquals("leave pushroute.a.m1", topics.calls.last())
        assertFalse(transport.calls.any { "activities/" in it })
    }

    @Test fun `what is of a person goes when they leave`() {
        Push.login("ana", "proof")
        arrive("start", 1, ""","forUser":true""", id = "hers")
        arrive("start", 1, id = "all")
        assertNotNull(shown("hers"))
        Push.logout()
        eventually("hers goes") { shown("hers") == null }
        assertNotNull(shown("all"))
        arrive("start", 1, ""","forUser":true""", id = "late")
        assertNull(shown("late"))
        Push.eraseData()
        eventually("all of it goes") { shown("all") == null }
    }

    @Test fun `a new token is told for the ones that go by token`() {
        arrive("start", 1)
        arrive("start", 1, ""","topic":"pushroute.a.m2"""", id = "m2")
        PushFcm.onNewToken("token-2")
        told("PUT device/activities/m1", 2)
        assertFalse(transport.calls.any { "m2" in it })
    }

    @Test fun `a server that lost the device hears again of the ones that go by token`() {
        arrive("start", 1)
        arrive("start", 1, ""","topic":"pushroute.a.m2"""", id = "m2")
        told("PUT device/activities/m1")
        transport.unknown["PATCH device/tags"] = 1
        Push.User.addTag("plan", "gold")
        told("PUT device", 2)
        told("PUT device/activities/m1", 2)
        assertFalse(transport.calls.any { "m2" in it })
    }

    @Test fun `the app draws its own, and its failure shows the one of the SDK`() {
        Push.Activities.setDrawer { _, activity, builder -> builder.setContentTitle("mine ${activity.contentState["goals"]}").build() }
        arrive("start", 1)
        assertEquals("mine 2", shown()!!.title())
        Push.Activities.setDrawer { _, _, _ -> throw IllegalStateException("the app's") }
        arrive("update", 2)
        assertEquals("at 2", shown()!!.title())
        Push.Activities.setDrawer { _, _, _ -> null }
        arrive("update", 3)
        assertEquals("at 3", shown()!!.title())
    }

    @Test fun `what is not one of ours is left to the app, and nothing starts that was not asked for`() {
        for (text in listOf("walking", "{}", """{"id":"a"}""", """{"id":"a","event":"start","timestamp":"1"}""")) {
            assertFalse(text, Receiver.handle(app, mapOf("activity" to text), 0, 0))
        }
        Push.Activities.unfollow("Match")
        told("DELETE device/activity-types/Match")
        assertTrue(arrive("start", 1))
        assertNull(shown())
    }

    @Test fun `with the notifications off it is not kept`() {
        shadowOf(manager).setNotificationsEnabled(false)
        arrive("start", 1)
        assertNull(shown())
        told("DELETE device/activities/m1")
    }

    @Test @Config(sdk = [23, 26]) fun `it is drawn on old versions`() {
        arrive("start", 1, ""","alert":true""", look = """{"title":"a","text":"b","progress":{"indeterminate":true}}""")
        assertEquals("a", shown()!!.title())
        arrive("update", 2)
        assertEquals("at 2", shown()!!.title())
    }

    @Test @Config(sdk = [36]) fun `from Android 16 it asks to be raised`() {
        arrive("start", 1, look = """{"title":"a","text":"b","shortText":"2 - 1","progress":{"value":60,"max":90}}""")
        val drawn = shown()!!
        assertTrue(drawn.extras.getString(Notification.EXTRA_TEMPLATE)!!.endsWith("ProgressStyle"))
        assertEquals("2 - 1", drawn.shortCriticalText)
        assertTrue(drawn.extras.getBoolean(LiveDrawer.EXTRA_PROMOTED))
        arrive("end", 2)
        assertFalse(shown()!!.extras.getBoolean(LiveDrawer.EXTRA_PROMOTED))
    }
}
