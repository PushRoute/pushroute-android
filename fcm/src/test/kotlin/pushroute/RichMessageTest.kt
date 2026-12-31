package pushroute

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** Every field of a message, as the real server writes it for Firebase. See [LiveServerTest] for how to run it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RichMessageTest {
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
        if (server.isEmpty()) return
        backend.erase(Push.deviceId!!)
        Push.shutdown()
    }

    /** What leaves for Firebase, whole. */
    private fun sent(message: JSONObject): JSONObject =
        backend.sent(JSONObject().put("devices", JSONArray().put(Push.deviceId)), message).second.single()

    private fun texts(fields: JSONObject) = fields.keys().asSequence().associateWith { fields.getString(it) }

    @Test fun `every field reaches the notification, and those of iOS do not travel`() {
        val whole = sent(
            JSONObject(
                """{"content":{"en":{"title":"Hello","subtitle":"You","body":"there"}},"audio":"https://example.com/a.mp3","image":"https://example.com/a.png",
                "sound":"chime.caf","badge":3,"collapseId":"inbox","group":"offers","category":"OFFER","androidChannel":"offers","color":"#112233",
                "iosInterruptionLevel":"timeSensitive","iosRelevanceScore":0.5,"priority":"normal","iosUrl":"other://x","url":"https://example.com/p",
                "buttons":[{"id":"no","text":"No","destructive":true}]}""",
            ),
        )
        assertEquals("NORMAL", whole.getJSONObject("android").getString("priority"))
        assertTrue(whole.getJSONObject("android").getString("ttl").removeSuffix("s").toInt() in 540..600)
        assertFalse("the SDK draws it, and not the system", whole.has("notification"))
        val data = texts(whole.getJSONObject("data"))
        assertEquals(setOf("title", "subtitle", "body", "sound", "badge", "collapseId", "silent", "push"), data.keys)
        val push = JSONObject(data["push"]!!)
        for (name in listOf("audio", "category", "iosUrl", "iosInterruptionLevel", "iosRelevanceScore")) assertFalse(name, push.has(name))

        val read = PushNotification.parse(data)!!
        assertEquals(listOf("Hello", "You", "there"), listOf(read.title, read.subtitle, read.body))
        assertEquals(listOf("chime.caf", 3, "inbox", "offers", "offers", "#112233"), listOf(read.sound, read.badge, read.collapseId, read.group, read.channel, read.color))
        assertEquals("https://example.com/p", read.url)
        assertTrue(read.buttons.single().destructive)
    }

    @Test fun `the least one is urgent, and lasts a day`() {
        val message = Backend.content("Hi", "there")
        val least = backend.sent(JSONObject().put("devices", JSONArray().put(Push.deviceId)), message, seconds = null).second.single()
        assertEquals("HIGH", least.getJSONObject("android").getString("priority"))
        assertTrue(least.getJSONObject("android").getString("ttl").removeSuffix("s").toInt() in 86_300..86_400)
        val read = PushNotification.parse(texts(least.getJSONObject("data")))!!
        assertEquals("default", read.sound)
        assertEquals(read.messageId, read.tag)
        assertNull(read.badge)
    }

    @Test fun `a silent one shows nothing, and is never urgent`() {
        val whole = sent(JSONObject("""{"silent":true,"data":{"k":"v"},"priority":"high"}"""))
        assertEquals("NORMAL", whole.getJSONObject("android").getString("priority"))
        val heard = ArrayList<PushNotification>()
        Push.Notifications.addSilentListener { heard += it }
        assertTrue(Receiver.handle(app, texts(whole.getJSONObject("data")), System.currentTimeMillis(), 600))
        assertEquals(listOf(mapOf("k" to "v")), heard.map { it.data })
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `one that comes after its time is not shown`() {
        val data = texts(sent(Backend.content("Hi", "there")).getJSONObject("data"))
        assertTrue(Receiver.handle(app, data, System.currentTimeMillis() - 601_000, 600))
        assertEquals(0, shadowOf(manager).size())
        assertTrue(Receiver.handle(app, data, System.currentTimeMillis() - 599_000, 600))
        assertEquals(1, shadowOf(manager).size())
    }
}
