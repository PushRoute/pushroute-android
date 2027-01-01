package pushroute.core

import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.LoginStatus
import pushroute.PushNotification
import pushroute.TagValue

/** An app that had 0.6.0 and takes this version: what it kept on the phone. The texts were written by 0.6.0 itself. */
@OptIn(ExperimentalCoroutinesApi::class, InternalPushApi::class)
class From060Test {
    @TempDir lateinit var folder: Path
    private val server = FakeServer()
    private val secrets = MemorySecrets().apply { secret = "79843d6e1fa4298d7ced77165955a60fe7eb5892462396f28b6e9039b9c1dcb0" }
    private val device = "00a28d377b84750f515fdc123a5d920b"

    private val state = """{"deviceId":"$device","optedIn":true,"language":null,"tags":{"level":7,"plan":"pro","vip":true},"groups":["news","offers"],"user":"user-1","proof":"proof-1","queue":[""" +
        """{"op":"opened","seq":5,"message":"m1","button":null,"at":1800000000,"uptime":5000000,"boot":"7"},""" +
        """{"op":"opened","seq":6,"message":"m2","button":"buy","at":1800000000,"uptime":5000000,"boot":"7"},""" +
        """{"op":"outcome","seq":7,"name":"purchase","value":9.99,"message":"m2","id":"order-1","at":1800000000,"uptime":5000000,"boot":"7"},""" +
        """{"op":"event","seq":8,"name":"cart_updated","properties":{"items":2,"gift":true,"plan":"pro/año","total":9.5},"id":"45e67f515bf1cabb07ba1fa288499a5c","at":1800000000,"uptime":5000000,"boot":"7"},""" +
        """{"op":"event","seq":9,"name":"signup","properties":{},"id":"3d4847fb7090309b681a2fc2a044a6d2","at":1800000000,"uptime":5000000,"boot":"7"},""" +
        """{"op":"inApp","seq":10,"campaign":"c1","ticket":"t1","event":"pressed","button":"go"},""" +
        """{"op":"tags","seq":11,"set":{"plan":"max"},"remove":["level"]},{"op":"join","seq":12,"group":"vip"},{"op":"leave","seq":13,"group":"offers"}],"nextSeq":14,""" +
        """"report":{"token":"token-1","language":"en-US","appVersion":"1.2.3","allowed":true,"timezone":null},"reportedAt":1800000000,"blank":false,"lastOpened":"m2","lastOpenedAt":1800000000,""" +
        """"timezoneRefusedAt":0,"waitUntil":0,"removedAt":{"tag:level":1800000000,"group:offers":1800000000},"waitingUser":null,"appId":"app_1","baseUrl":"https://push.test","asked":true}"""

    /** The app, a minute after 0.6.0 wrote it. */
    private fun TestScope.updated(): PushEngine {
        val file = folder.resolve("state.json").toFile().apply { writeText(state) }
        return PushEngine(
            backgroundScope, server, FakeServer.HOST + "/", "app_1", "pk_test", file, secrets, FakePlatform(), "1.2.3",
            io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { 1_800_000_060L }, retryDelays = emptyList(), visible = { true }, jitter = { 0.0 },
        ).also { it.uptime = { 5_060_000L to "7" } }
    }

    private fun knows() {
        server.devices[device] = FakeServer.Device(secrets.secret!!)
        server.device.user = "user-1"
    }

    @Test fun `it is the same device, with the same person and what was chosen`() = runTest {
        val engine = updated()
        assertEquals(device, engine.deviceId)
        assertEquals("user-1", engine.userId)
        assertEquals(mapOf("plan" to TagValue.Text("max"), "vip" to TagValue.Bool(true)), engine.tags)
        assertEquals(setOf("news", "vip"), engine.groups)
        assertEquals(LoginStatus.LOGGED_IN, engine.statusNow.login)
        assertTrue(engine.statusNow.isRegistered)
        assertFalse(engine.isAnotherApp)
    }

    @Test fun `what waited goes up in its order, with its ids and how long ago it was`() = runTest {
        knows()
        val engine = updated()
        engine.refresh()
        runCurrent()
        val sent = server.requests.filter { it.call != "PUT device" }
        assertEquals(
            listOf(
                "POST messages/m1/opened", "POST messages/m2/opened", "POST device/outcomes", "POST device/events", "POST device/events", "POST in-app/c1/events",
                "PATCH device/tags", "PUT device/groups/vip", "DELETE device/groups/offers",
            ),
            sent.map { it.call },
        )
        assertEquals(List(5) { "60" }, sent.take(5).map { it.headers["X-Ago"] })
        assertEquals(List(4) { null }, sent.drop(5).map { it.headers["X-Ago"] })
        val event = Json.parseObject(sent[3].body!!)!!
        assertEquals("cart_updated", event["name"])
        assertEquals("45e67f515bf1cabb07ba1fa288499a5c", event["id"])
        assertEquals(mapOf("items" to 2L, "gift" to true, "plan" to "pro/año", "total" to 9.5), event["properties"])
        assertEquals("3d4847fb7090309b681a2fc2a044a6d2", Json.parseObject(sent[4].body!!)!!["id"])
        assertEquals("order-1", Json.parseObject(sent[2].body!!)!!["id"])
        assertEquals(0, engine.statusNow.pendingChanges)
        assertEquals(setOf(device), server.devices.keys)
    }

    @Test fun `a server that lost the device gets it back with the proof that 0_6_0 kept`() = runTest {
        server.validProofs += "proof-1"
        val engine = updated()
        engine.refresh()
        runCurrent()
        assertEquals("user-1", server.device.user)
        assertEquals(setOf("news", "vip"), server.device.groups)
        assertEquals(LoginStatus.LOGGED_IN, engine.statusNow.login)
    }

    @Test fun `a notification on the screen, and a tap nobody heard, are read`() {
        val kept = """{"id":"msg_1","title":"T","body":"B","subtitle":"S","url":"https://example.com/page","data":{"k":"v"},"image":"https://example.com/a.jpg","buttons":[""" +
            """{"id":"open","text":"Open","url":"https://example.com/x","reply":false,"placeholder":null,"destructive":false,"icon":null},""" +
            """{"id":"write","text":"Write","url":null,"reply":true,"placeholder":null,"destructive":false,"icon":null}],"group":"news","channel":"alerts","sound":null,"badge":null,""" +
            """"collapseId":null,"silent":false,"receipt":true,"video":null,"largeIcon":null,"color":"#1b7A43"}"""
        val read = PushNotification.fromJson(kept)!!
        assertEquals(listOf("msg_1", "T", "B", "S", "https://example.com/page", "https://example.com/a.jpg", "news", "alerts", "#1b7A43"),
            listOf(read.messageId, read.title, read.body, read.subtitle, read.url, read.image, read.group, read.channel, read.color))
        assertEquals(mapOf("k" to "v"), read.data)
        assertEquals(listOf("open" to "https://example.com/x", "write" to null), read.buttons.map { it.id to it.url })
        assertTrue(read.buttons[1].reply)
    }
}
