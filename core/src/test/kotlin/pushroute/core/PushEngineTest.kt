package pushroute.core

import java.io.File
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.ChangeKind
import pushroute.LogLevel
import pushroute.LoginProofProvider
import pushroute.LoginStatus
import pushroute.PushLog
import pushroute.PushState
import pushroute.RefusedChange
import pushroute.TagValue

@OptIn(ExperimentalCoroutinesApi::class)
class PushEngineTest {
    @TempDir lateinit var folder: Path
    private val server = FakeServer()
    private val secrets = MemorySecrets()
    private val platform = FakePlatform()
    private var time = 1_000_000L
    /** The clock that keeps counting while the phone sleeps, in milliseconds, and which start of the phone. */
    private var uptime: Pair<Long, String>? = 5_000L to "1"

    /** Time passes: on both clocks. */
    private fun pass(seconds: Long) {
        time += seconds
        uptime = uptime?.let { (it.first + seconds * 1_000) to it.second }
    }
    private var appKey = "pk_test"
    private val refusals = ArrayList<RefusedChange>()
    private val file: File get() = folder.resolve("state.json").toFile()

    /** A screen of the app is showing. */
    private var visible = true

    /** A new one over the same files is the app started again. */
    private fun TestScope.engine(retry: List<Long> = emptyList(), tokenOnceAllowed: Boolean = false) = PushEngine(
        backgroundScope, server, FakeServer.HOST + "/", "app_1", appKey, file, secrets, platform, "1.2.3",
        io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { time }, retryDelays = retry, tokenOnceAllowed = tokenOnceAllowed, visible = { visible }, jitter = { 0.0 },
    ).also {
        it.onRefused = refusals::add
        it.uptime = { uptime }
    }

    /** Started, and everything it had to say already said. */
    private fun TestScope.started(): PushEngine = engine().also {
        it.refresh()
        runCurrent()
        server.requests.clear()
    }

    private fun text(value: String) = TagValue.Text(value)

    // Registration

    @Test fun `introduces the device with its body and headers`() = runTest {
        val engine = engine()
        engine.refresh()
        runCurrent()

        val request = server.requests.single()
        assertEquals("PUT device", request.call)
        assertEquals("""{"platform":"android","token":"token-1","language":"en-US","appVersion":"1.2.3","allowed":true}""", request.body)
        assertEquals("pk_test", request.headers["X-App-Key"])
        assertEquals(engine.deviceId, request.headers["X-Device-Id"])
        assertTrue(Regex("[0-9a-f]{32}").matches(engine.deviceId))
        assertEquals(secrets.secret, request.headers["X-Device-Secret"])
        assertTrue(Regex("[0-9a-f]{64}").matches(secrets.secret!!))
        assertEquals("token-1", server.device.token)
    }

    @Test fun `without a token or the permission it still registers, and says so`() = runTest {
        platform.token = null
        platform.allowed = false
        engine().refresh()
        runCurrent()
        assertEquals("""{"platform":"android","language":"en-US","appVersion":"1.2.3","allowed":false}""", server.requests.single().body)
    }

    @Test fun `the secret is not in the file of the state, and the identity survives a restart`() = runTest {
        val first = started()
        first.setTags(mapOf("plan" to text("pro")))
        runCurrent()
        assertFalse(secrets.secret!! in file.readText())

        val second = engine()
        assertEquals(first.deviceId, second.deviceId)
        assertEquals(mapOf("plan" to text("pro")), second.tags)
    }

    @Test fun `registers at most once a day when nothing changed`() = runTest {
        val engine = started()
        engine.refresh()
        runCurrent()
        time += 86_399
        engine.refresh()
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)

        time += 1
        engine.refresh()
        runCurrent()
        assertEquals(listOf("PUT device"), server.calls)
    }

    @Test fun `a message that wakes the app up does not count as using it`() = runTest {
        val engine = started()
        visible = false
        time += 3 * 86_400
        engine.refresh()
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
        assertEquals(true, engine.statusNow.isRegistered)

        // What changed is said all the same: without the new token nothing would reach the phone.
        platform.token = "token-2"
        engine.refresh()
        runCurrent()
        assertEquals(listOf("PUT device"), server.calls)

        time += 86_400
        visible = true
        engine.refresh()
        runCurrent()
        assertEquals(listOf("PUT device", "PUT device"), server.calls)
    }

    private fun openings() = server.requests.filter { it.call == "PUT device" }.map { it.headers["X-App-Open"] }

    @Test fun `a normal day has one registration, the first with a screen`() = runTest {
        // The first ever begins before its screen shows.
        visible = false
        engine().refresh()
        runCurrent()
        visible = true
        var engine = engine()
        engine.refresh()
        runCurrent()
        assertEquals(listOf("0", "1"), openings())
        server.requests.clear()
        // The next day: messages start the process, and then somebody does, ten times.
        time += 86_400
        visible = false
        repeat(3) { engine = engine(); engine.refresh(); runCurrent(); time += 3_600 }
        assertEquals(emptyList<String>(), server.calls)
        visible = true
        repeat(10) { engine.refresh(); runCurrent(); time += 3_600 }
        assertEquals(listOf("PUT device"), server.calls)
        assertEquals(listOf("1"), openings())
    }

    @Test fun `one with nobody there does not put off the next`() = runTest {
        val engine = started()
        time += 80_000
        visible = false
        platform.token = "token-2"
        engine.refresh()
        runCurrent()
        // A day after somebody was there, and not after the last registration.
        time += 7_000
        visible = true
        engine.refresh()
        runCurrent()
        engine.refresh()
        runCurrent()
        assertEquals(listOf("0", "1"), openings())
    }

    @Test fun `the try without the time zone says it too, and no other call does`() = runTest {
        platform.timezone = "America/Sao_Paulo"
        server.hasTimezones = false
        val engine = engine()
        engine.joinGroup("a")
        engine.refresh()
        runCurrent()
        assertEquals(listOf("1", "1"), openings())
        assertNull(server.requests.last().headers["X-App-Open"])
    }

    @Test fun `a new token, language, version or permission registers at once`() = runTest {
        val engine = started()
        platform.token = "token-2"
        engine.refresh()
        runCurrent()
        platform.allowed = false
        engine.refresh()
        runCurrent()
        engine.setLanguage("pt-BR")
        runCurrent()
        assertEquals(3, server.requests.size)
        assertEquals("token-2", server.device.token)
        assertEquals("pt-BR", server.device.language)
        assertFalse(server.device.allowed)

        // Back to the language of the device.
        engine.setLanguage(null)
        runCurrent()
        assertEquals("en-US", server.device.language)
    }

    @Test fun `a clock that went back registers again`() = runTest {
        val engine = started()
        time -= 10
        engine.refresh()
        runCurrent()
        assertEquals(listOf("PUT device"), server.calls)
    }

    // Tags and groups

    @Test fun `tags go up typed`() = runTest {
        val engine = started()
        engine.setTags(
            linkedMapOf(
                "name" to text("a \"b\""), "level" to TagValue.Number(3.0), "ratio" to TagValue.Number(0.5),
                "paid" to TagValue.Bool(true), "likes" to TagValue.TextList(listOf("x", "y")),
            ),
        )
        runCurrent()
        val request = server.requests.single()
        assertEquals("PATCH device/tags", request.call)
        assertEquals("""{"set":{"name":"a \"b\"","level":3,"ratio":0.5,"paid":true,"likes":["x","y"]}}""", request.body)
        assertEquals(TagValue.Number(3.0), engine.tags["level"])
        assertEquals(TagValue.TextList(listOf("x", "y")), engine.tags["likes"])
    }

    @Test fun `changes of tags made in a row go up as one`() = runTest {
        val engine = started()
        server.offline = true
        engine.setTags(mapOf("a" to text("1"), "b" to text("2")))
        engine.removeTags(listOf("a"))
        engine.setTags(mapOf("c" to text("3")))
        engine.setTags(mapOf("b" to text("4")))
        runCurrent()
        assertEquals(mapOf("b" to text("4"), "c" to text("3")), engine.tags)

        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals("""{"set":{"b":"4","c":"3"}}""", server.requests.single().body)
        assertEquals(mapOf("b" to "4", "c" to "3"), server.device.tags)
    }

    @Test fun `a change made while another is on its way is not lost in it`() = runTest {
        val engine = started()
        server.during = {
            engine.setTags(mapOf("b" to text("2")))
            engine.removeTags(listOf("a"))
        }
        engine.setTags(mapOf("a" to text("1")))
        runCurrent()
        assertEquals(listOf("""{"set":{"a":"1"}}""", """{"set":{"b":"2"},"remove":["a"]}"""), server.requests.map { it.body })
        assertEquals(mapOf("b" to "2"), server.device.tags)
        assertEquals(mapOf("b" to text("2")), engine.tags)
    }

    @Test fun `data erased while a change is on its way stays erased`() = runTest {
        val engine = started()
        server.during = { engine.erase() }
        engine.setTags(mapOf("a" to text("1")))
        runCurrent()
        assertEquals(listOf("PATCH device/tags", "DELETE device"), server.calls)
        assertEquals(emptyMap<String, TagValue>(), engine.tags)
        assertEquals(0, server.devices.size)
    }

    @Test fun `a tag that is already there, or a removal of one that is not, calls nobody`() = runTest {
        val engine = started()
        engine.setTags(mapOf("a" to text("1")))
        runCurrent()
        engine.setTags(mapOf("a" to text("1")))
        engine.removeTags(listOf(""))
        runCurrent()
        assertEquals(listOf("PATCH device/tags"), server.calls)

        engine.removeTags(listOf("a"))
        runCurrent()
        assertEquals("""{"remove":["a"]}""", server.requests.last().body)
        assertEquals(emptyMap<String, TagValue>(), engine.tags)
    }

    @Test fun `groups are joined and left, with any name`() = runTest {
        val engine = started()
        engine.joinGroup("offers")
        engine.joinGroup("año nuevo/1+1")
        engine.joinGroup("offers")
        runCurrent()
        assertEquals(listOf("PUT device/groups/offers", "PUT device/groups/a%C3%B1o%20nuevo%2F1%2B1"), server.calls)
        assertEquals(setOf("offers", "año nuevo/1+1"), server.device.groups)
        assertEquals(setOf("offers", "año nuevo/1+1"), engine.groups)

        engine.leaveGroup("offers")
        runCurrent()
        assertEquals("DELETE device/groups/offers", server.calls.last())
        assertEquals(3, server.requests.size)
        assertEquals(setOf("año nuevo/1+1"), engine.groups)
    }

    @Test fun `joining and leaving before anything is sent says nothing`() = runTest {
        val engine = started()
        server.offline = true
        engine.joinGroup("a")
        engine.leaveGroup("a")
        engine.joinGroup("b")
        runCurrent()
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("PUT device/groups/b"), server.calls)
    }

    @Test fun `what the server changed by itself shows after the next registration`() = runTest {
        val engine = started()
        server.device.tags["plan"] = "pro"
        server.device.groups += "vip"
        time += 86_400
        engine.refresh()
        runCurrent()
        assertEquals(mapOf("plan" to text("pro")), engine.tags)
        assertEquals(setOf("vip"), engine.groups)
    }

    @Test fun `a change the server will never take is dropped, and the tags go back`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        server.failures += 400
        engine.setTags(mapOf("note" to text("x")))
        engine.joinGroup("a")
        runCurrent()
        assertEquals(listOf("PATCH device/tags", "PUT device/groups/a"), server.calls)
        assertEquals(emptyMap<String, TagValue>(), engine.tags)
        assertEquals(setOf("a"), engine.groups)
        PushLog.level = LogLevel.WARN
    }

    // How long ago

    private fun ago() = server.requests.filter { it.call == "POST messages/m1/opened" || it.call == "POST device/outcomes" }
        .map { "${it.call} ${it.headers["X-Ago"] ?: "-"}" }

    @Test fun `what waited says how long ago it happened, worked out at each try`() = runTest {
        val engine = started()
        engine.outcome("now", id = "o0")
        runCurrent()
        assertEquals(listOf("POST device/outcomes -"), ago())
        server.requests.clear()

        server.offline = true
        engine.opened("m1")
        engine.outcome("bought", 5.0, "o1")
        runCurrent()
        pass(3 * 3_600)
        engine.refresh()
        runCurrent()
        pass(3_600)
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("POST messages/m1/opened 14400", "POST device/outcomes 14400"), ago())
        assertEquals("o1", Json.asObject(Json.parse(server.requests.last { it.call == "POST device/outcomes" }.body!!))!!["id"])
    }

    @Test fun `the time of the phone is not trusted, and after a restart of the phone it is the only one`() = runTest {
        val engine = started()
        server.offline = true
        engine.opened("m1")
        runCurrent()
        pass(600)
        // Somebody puts the phone a day ahead: the other clock does not move.
        time += 86_400
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("POST messages/m1/opened 600"), ago())

        server.requests.clear()
        server.offline = true
        engine.opened("m1")
        runCurrent()
        pass(7_200)
        uptime = 1_000L to "2"
        server.offline = false
        engine()
            .also { it.refresh() }
        runCurrent()
        assertEquals(listOf("POST messages/m1/opened 7200"), ago())
    }

    @Test fun `nothing when it cannot be right`() = runTest {
        val engine = started()
        server.offline = true
        engine.opened("m1")
        runCurrent()
        pass(91 * 86_400)
        server.offline = false
        engine.refresh()
        runCurrent()
        // The time put back before it happened, after a restart.
        server.offline = true
        engine.opened("m1")
        runCurrent()
        uptime = 1_000L to "2"
        time -= 3_600
        server.offline = false
        engine.refresh()
        runCurrent()
        // And a phone with no such clock, sent at once.
        uptime = null
        engine.opened("m1")
        runCurrent()
        assertEquals(listOf("POST messages/m1/opened -", "POST messages/m1/opened -", "POST messages/m1/opened -"), ago())
    }

    @Test fun `what an earlier version kept goes as before`() = runTest {
        val engine = started()
        server.offline = true
        engine.opened("m1")
        runCurrent()
        assertTrue(file.readText().contains(""""uptime":"""))
        // As 0.4 wrote it: no time.
        file.writeText(file.readText().replace(Regex(""","at":\d+,"uptime":\d+,"boot":"1""""), ""))
        assertFalse(file.readText().contains("uptime"))
        pass(600)
        server.offline = false
        engine().also { it.refresh() }
        runCurrent()
        assertEquals(listOf("POST messages/m1/opened -"), ago())
    }

    @Test fun `what happened with a message inside the app says how long ago too`() = runTest {
        fun said() = server.requests.filter { it.call == "POST in-app/c1/events" }.map { it.headers["X-Ago"] }
        fun report(event: String) = InAppReport("c1", "t1", event, null)
        val engine = started()
        engine.inApp(report("shown"))
        runCurrent()
        assertEquals(listOf<String?>(null), said())
        server.requests.clear()
        server.offline = true
        engine.inApp(report("closed"))
        runCurrent()
        pass(3_600)
        engine.refresh()
        runCurrent()
        pass(60)
        server.offline = false
        // In another run too.
        engine().also { it.refresh() }
        runCurrent()
        assertEquals(listOf<String?>("3660"), said())

        // As an earlier version kept it, and one that waited for longer than the platform takes.
        server.requests.clear()
        server.offline = true
        val next = engine()
        next.inApp(report("pressed"))
        runCurrent()
        val kept = file.readText()
        file.writeText(kept.replace(Regex(""","at":\d+,"uptime":\d+,"boot":"1""""), ""))
        assertFalse(file.readText().contains("uptime"))
        pass(600)
        server.offline = false
        engine().also { it.refresh() }
        runCurrent()
        file.writeText(kept)
        pass(7_776_001)
        engine().also { it.refresh() }
        runCurrent()
        assertEquals(listOf<String?>(null, null), said())
    }

    // Without connection

    @Test fun `changes made without connection go up later, in the order they were made`() = runTest {
        val engine = started()
        server.offline = true
        engine.setTags(mapOf("a" to text("1")))
        engine.joinGroup("g1")
        engine.setTags(mapOf("b" to text("2")))
        engine.leaveGroup("g1")
        engine.joinGroup("g2")
        engine.opened("m1")
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
        // What the person chose shows meanwhile.
        assertEquals(setOf("a", "b"), engine.tags.keys)
        assertEquals(setOf("g2"), engine.groups)

        // The app is closed and opened again, still with no connection, and then it comes back.
        val again = engine()
        assertEquals(setOf("g2"), again.groups)
        server.offline = false
        again.refresh()
        runCurrent()
        assertEquals(
            listOf("PATCH device/tags", "PUT device/groups/g1", "PATCH device/tags", "DELETE device/groups/g1", "PUT device/groups/g2", "POST messages/m1/opened"),
            server.calls,
        )
        assertEquals(mapOf("a" to "1", "b" to "2"), server.device.tags)
        assertEquals(setOf("g2"), server.device.groups)
        assertEquals(listOf("m1"), server.opened)
    }

    @Test fun `a server that fails stops the queue, and nothing is lost or sent twice`() = runTest {
        val engine = started()
        server.failures += 503
        engine.setTags(mapOf("a" to text("1")))
        runCurrent()
        assertEquals(listOf("PATCH device/tags"), server.calls)

        engine.joinGroup("g")
        runCurrent()
        assertEquals(listOf("PATCH device/tags", "PATCH device/tags", "PUT device/groups/g"), server.calls)
        assertEquals(mapOf("a" to "1"), server.device.tags)
    }

    @Test fun `an answer of some machine in between drops nothing`() = runTest {
        val engine = started()
        server.failures += listOf(403, 502, 408)
        engine.joinGroup("g")
        runCurrent()
        repeat(2) { engine.refresh(); runCurrent() }
        assertEquals(emptySet<String>(), server.device.groups)
        engine.refresh()
        runCurrent()
        assertEquals(setOf("g"), server.device.groups)
    }

    @Test fun `tries again by itself after a while`() = runTest {
        val engine = engine(retry = listOf(1_000, 5_000))
        server.offline = true
        engine.joinGroup("g")
        runCurrent()
        advanceTimeBy(1_001)
        server.offline = false
        // The second wait is the longer one.
        advanceTimeBy(4_000)
        assertEquals(emptyList<String>(), server.calls)
        advanceTimeBy(1_001)
        assertEquals(listOf("PUT device", "PUT device/groups/g"), server.calls)
    }

    // Login

    @Test fun `logs in with the proof it was given, and out`() = runTest {
        server.validProofs += "proof-1"
        val engine = started()
        engine.login("user-1", "proof-1")
        runCurrent()
        val request = server.requests.single()
        assertEquals("PUT device/user", request.call)
        assertEquals("""{"user":"user-1","proof":"proof-1"}""", request.body)
        assertEquals("user-1", server.device.user)
        assertEquals("user-1", engine.userId)

        // The same login on every start of the app calls nobody.
        engine.login("user-1", "proof-newer")
        runCurrent()
        assertEquals(1, server.requests.size)

        engine.logout()
        engine.logout()
        runCurrent()
        assertEquals(listOf("PUT device/user", "DELETE device/user"), server.calls)
        assertNull(server.device.user)
        assertNull(engine.userId)
    }

    @Test fun `a device that logs in shows what it inherits from the user`() = runTest {
        server.validProofs += "proof-1"
        server.inherited["user-1"] = mapOf("plan" to "pro", "own" to "theirs")
        val engine = started()
        engine.setTags(mapOf("own" to text("mine")))
        engine.login("user-1", "proof-1")
        runCurrent()
        assertEquals(mapOf("own" to text("mine"), "plan" to text("pro")), engine.tags)
    }

    @Test fun `a login made without connection goes up when it comes back`() = runTest {
        server.validProofs += "proof-1"
        val engine = started()
        server.offline = true
        engine.login("user-1", "proof-1")
        engine.setTags(mapOf("a" to text("1")))
        runCurrent()
        assertEquals("user-1", engine.userId)

        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("PUT device/user", "PATCH device/tags"), server.calls)
        assertEquals("user-1", server.device.user)
    }

    @Test fun `only the last of several logins made without connection goes up`() = runTest {
        server.validProofs += listOf("proof-1", "proof-2")
        val engine = started()
        server.offline = true
        engine.login("user-1", "proof-1")
        engine.logout()
        engine.login("user-2", "proof-2")
        runCurrent()
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("PUT device/user"), server.calls)
        assertEquals("user-2", server.device.user)
    }

    @Test fun `a proof that expired while offline is asked for again, once`() = runTest {
        server.validProofs += "proof-fresh"
        val asked = ArrayList<String>()
        val engine = started()
        engine.proofProvider = LoginProofProvider { user -> asked += user; "proof-fresh" }
        engine.login("user-1", "proof-expired")
        runCurrent()
        assertEquals(listOf("user-1"), asked)
        assertEquals(listOf("PUT device/user", "PUT device/user"), server.calls)
        assertEquals("user-1", server.device.user)
    }

    @Test fun `a refused proof with nobody to ask leaves the device logged out, and the rest goes on`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        engine.login("user-1", "proof-bad")
        engine.joinGroup("g")
        runCurrent()
        assertEquals(listOf("PUT device/user", "PUT device/groups/g"), server.calls)
        assertNull(engine.userId)
        // The identity is the same: it was the proof, not the device.
        assertEquals(1, server.devices.size)
        assertEquals(setOf("g"), server.device.groups)

        // A provider that fails, or whose proof is refused too, is asked once and no more.
        engine.proofProvider = LoginProofProvider { error("the backend is down") }
        engine.login("user-1", "proof-bad")
        runCurrent()
        engine.proofProvider = LoginProofProvider { "proof-bad-too" }
        engine.login("user-1", "proof-bad")
        runCurrent()
        assertNull(engine.userId)
        assertEquals(5, server.requests.size)
        PushLog.level = LogLevel.WARN
    }

    @Test fun `a login without a user or a proof is ignored`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        engine.login("", "proof")
        engine.login("user", "")
        engine.login("u".repeat(129), "proof")
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
        PushLog.level = LogLevel.WARN
    }

    // A server that does not know the device

    @Test fun `a device the server lost is introduced again, with everything`() = runTest {
        server.validProofs += "proof-1"
        val engine = started()
        engine.setTags(mapOf("a" to text("1"), "n" to TagValue.Number(2.0)))
        engine.joinGroup("g1")
        engine.joinGroup("g2")
        engine.login("user-1", "proof-1")
        runCurrent()
        val id = engine.deviceId
        val installation = engine.installation

        server.forget()
        server.requests.clear()
        engine.setTags(mapOf("b" to text("2")))
        runCurrent()
        assertTrue(engine.installation != installation, "what other parts told the server is gone too")
        assertEquals(engine.installation, engine().installation, "also in the next run")

        assertEquals(
            listOf("PATCH device/tags", "PUT device", "PATCH device/tags", "PUT device/groups/g1", "PUT device/groups/g2", "PUT device/user"),
            server.calls,
        )
        assertEquals(id, engine.deviceId)
        assertEquals(mapOf("a" to "1", "b" to "2", "n" to 2L), server.device.tags)
        assertEquals(setOf("g1", "g2"), server.device.groups)
        assertEquals("user-1", server.device.user)
        assertEquals("token-1", server.device.token)
    }

    @Test fun `a device lost for the calls of the other parts is introduced again, and once in an hour`() = runTest {
        val register = "PUT device"
        for (call in listOf("device/widgets", "device/calls", "device/activity-types/Order")) {
            pass(3_600)
            val engine = started()
            engine.setTags(mapOf("a" to text("1")))
            runCurrent()
            val id = engine.deviceId
            val installation = engine.installation
            server.forget()
            server.requests.clear()
            assertEquals(null, engine.live("PUT", call, "{}"))
            runCurrent()
            assertEquals(listOf("PUT $call", register, "PATCH device/tags"), server.calls)
            assertEquals(id, engine.deviceId)
            assertTrue(engine.installation != installation)
            assertEquals(mapOf("a" to "1"), server.device.tags)

            // One that never knows it: each part tells again, and there it stops.
            repeat(5) {
                server.forget()
                assertEquals(null, engine.live("PUT", call, "{}"))
                runCurrent()
            }
            assertEquals(1, server.calls.count { it == register })
            pass(3_600)
            assertEquals(null, engine.live("PUT", call, "{}"))
            runCurrent()
            assertEquals(2, server.calls.count { it == register })
        }
    }

    @Test fun `two calls that hear at once that the device is lost introduce it once`() = runTest {
        val engine = started()
        server.forget()
        // While the answer to the first is on its way, the second hears it too.
        server.during = { backgroundScope.launch { engine.live("PUT", "device/calls", "{}") } }
        engine.live("PUT", "device/widgets", "{}")
        runCurrent()
        assertEquals(1, server.calls.count { it == "PUT device" })
        assertTrue(engine.statusNow.isRegistered)
    }

    @Test fun `a lost device whose proof expired asks the app for a new one`() = runTest {
        server.validProofs += "proof-1"
        val engine = started()
        engine.login("user-1", "proof-1")
        runCurrent()

        server.forget()
        server.validProofs.clear()
        server.validProofs += "proof-2"
        engine.proofProvider = LoginProofProvider { "proof-2" }
        engine.joinGroup("g")
        runCurrent()
        assertEquals("user-1", server.device.user)
        assertEquals(setOf("g"), server.device.groups)
    }

    @Test fun `the proof of a login that was taken stays in memory, and the next start asks for another`() = runTest {
        server.validProofs += "proof-1"
        val first = started()
        first.login("user-1", "proof-1")
        first.joinGroup("g")
        runCurrent()
        assertEquals("user-1", server.device.user)
        assertFalse("proof-1" in file.readText())

        server.forget()
        server.requests.clear()
        PushLog.level = LogLevel.NONE
        val next = engine()
        next.refresh()
        assertEquals("user-1", next.userId)
        next.joinGroup("h")
        runCurrent()
        // Nobody gives another: the device is there with the rest, as nobody's, and the server is not asked again and again.
        assertEquals(0, server.calls.count { it == "PUT device/user" })
        assertNull(server.device.user)
        assertEquals(setOf("g", "h"), server.device.groups)
        assertEquals(LoginStatus.REFUSED, next.statusNow.login)
        val calls = server.requests.size
        next.refresh()
        runCurrent()
        assertEquals(calls, server.requests.size)

        val asked = ArrayList<String>()
        server.validProofs += "proof-2"
        next.proofProvider = LoginProofProvider { user -> asked += user; "proof-2" }
        runCurrent()
        assertEquals(listOf("user-1"), asked)
        assertEquals("user-1", server.device.user)
        assertFalse("proof-2" in file.readText())
        PushLog.level = LogLevel.WARN
    }

    @Test fun `a proof that an earlier version kept is not used`() = runTest {
        server.validProofs += "proof-1"
        val first = started()
        first.login("user-1", "proof-1")
        runCurrent()
        file.writeText(file.readText().replace(""""proof":null""", """"proof":"proof-1""""))
        assertTrue("proof-1" in file.readText())
        server.forget()
        PushLog.level = LogLevel.NONE
        val next = engine()
        next.joinGroup("g")
        runCurrent()
        assertNull(server.device.user)
        assertFalse("proof-1" in file.readText())
        PushLog.level = LogLevel.WARN
    }

    @Test fun `a login made without connection is sent by the next start with its own proof`() = runTest {
        server.validProofs += "proof-1"
        val first = started()
        server.offline = true
        first.login("user-1", "proof-1")
        runCurrent()

        val second = engine()
        second.refresh()
        runCurrent()
        assertEquals("user-1", second.userId)
        assertEquals(LoginStatus.LOGGING_IN, second.statusNow.login)

        server.offline = false
        val third = engine()
        third.refresh()
        runCurrent()
        assertEquals("user-1", server.device.user)
        assertEquals(LoginStatus.LOGGED_IN, third.statusNow.login)
        assertFalse("proof-1" in file.readText())
    }

    @Test fun `a login that waits without a proof takes the one the app gives, whatever came after it`() = runTest {
        server.validProofs += "proof-1"
        val first = started()
        first.login("user-1", "proof-1")
        runCurrent()
        server.forget()

        val next = engine()
        // The server says that it lost the device while the opening of a message waits behind the login.
        next.opened("m1")
        server.during = { server.during = { next.login("user-1", "proof-1") } }
        runCurrent()
        assertEquals("user-1", server.device.user)
        assertEquals(LoginStatus.LOGGED_IN, next.statusNow.login)
        assertEquals(listOf("m1"), server.opened)
        assertEquals(emptyList<RefusedChange>(), refusals)
    }

    @Test fun `a server that keeps losing the device is not asked for ever`() = runTest {
        val engine = started()
        // Every change is answered 404, whatever was registered.
        server.failures += List(50) { 404 }
        engine.joinGroup("g")
        runCurrent()
        assertTrue(server.requests.size < 10, "${server.requests.size} calls")
    }

    @Test fun `an app the server does not know ends the run`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = PushEngine(
            backgroundScope, server, FakeServer.HOST, "another", "pk_test", file, secrets, platform, "1",
            io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, retryDelays = emptyList(),
        )
        engine.refresh()
        runCurrent()
        engine.joinGroup("g")
        runCurrent()
        assertEquals(1, server.requests.size)
        PushLog.level = LogLevel.WARN
    }

    // 401

    @Test fun `an id the server has with another secret becomes a new device, with everything`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        engine.setTags(mapOf("a" to text("1")))
        engine.joinGroup("g")
        runCurrent()
        val old = engine.deviceId

        // The secret is lost between two runs, as after a restore to another phone.
        secrets.secret = null
        server.requests.clear()
        val again = engine()
        again.refresh()
        runCurrent()
        assertNotEquals(old, again.deviceId)
        assertEquals(listOf("PUT device", "PATCH device/tags", "PUT device/groups/g"), server.calls)
        assertEquals(mapOf("a" to "1"), server.devices[again.deviceId]!!.tags)

        // And a secret that only the server no longer agrees with.
        secrets.secret = "0".repeat(64)
        server.requests.clear()
        val third = engine()
        third.joinGroup("h")
        runCurrent()
        assertNotEquals(again.deviceId, third.deviceId)
        // Refused, then registered as a new device, then everything again.
        assertEquals(listOf("PUT device/groups/h", "PUT device", "PATCH device/tags", "PUT device/groups/g", "PUT device/groups/h"), server.calls)
        assertEquals(setOf("g", "h"), server.devices[third.deviceId]!!.groups)
        assertEquals(mapOf("a" to "1"), server.devices[third.deviceId]!!.tags)
        PushLog.level = LogLevel.WARN
    }

    @Test fun `a refused app key ends the run, and the device stays who it was`() = runTest {
        PushLog.level = LogLevel.NONE
        val known = started()
        known.joinGroup("g")
        runCurrent()
        server.requests.clear()

        appKey = "pk_wrong"
        val engine = engine()
        engine.joinGroup("h")
        val waiting = async { engine.confirmed(engine.mark()) }
        runCurrent()
        engine.refresh()
        runCurrent()
        assertEquals(1, server.requests.size)
        assertEquals(known.deviceId, engine.deviceId)
        assertEquals(setOf("g", "h"), engine.groups)
        assertEquals(listOf(Triple(ChangeKind.REGISTRATION, 401, "bad_app_key")), refusals.map { Triple(it.kind, it.status, it.code) })
        // Nobody waits for what will not happen.
        assertFalse(waiting.await())
        assertEquals(1, engine.status.first().pendingChanges)

        // An erase waits for the right key too.
        engine().erase()
        runCurrent()
        assertEquals(1, server.devices.size)
        appKey = "pk_test"
        engine().refresh()
        runCurrent()
        assertEquals(0, server.devices.size)
        PushLog.level = LogLevel.WARN
    }

    @Test fun `a wrong key in a server that gives no code ends the run after one new identity`() = runTest {
        server.codes = false
        PushLog.level = LogLevel.NONE
        appKey = "pk_wrong"
        val engine = engine()
        engine.joinGroup("g")
        runCurrent()
        assertEquals(listOf("PUT device", "PUT device"), server.calls)
        engine.refresh()
        engine.joinGroup("h")
        runCurrent()
        assertEquals(2, server.requests.size)
        // What was chosen is still here for the run with the right key.
        assertEquals(setOf("g", "h"), engine.groups)

        appKey = "pk_test"
        engine().refresh()
        runCurrent()
        assertEquals(setOf("g", "h"), server.device.groups)
        PushLog.level = LogLevel.WARN
    }

    // The person's switch

    @Test fun `opting out tells the server, keeps the token there, and opting in undoes it`() = runTest {
        val engine = started()
        engine.optOut()
        runCurrent()
        assertEquals("""{"platform":"android","token":"token-1","language":"en-US","appVersion":"1.2.3","allowed":false}""", server.requests.single().body)
        assertFalse(server.device.allowed)
        assertEquals("token-1", server.device.token)
        assertFalse(engine.optedIn)

        // It survives a restart, and nothing is sent for it again.
        val again = engine()
        again.refresh()
        runCurrent()
        assertFalse(again.optedIn)
        assertEquals(1, server.requests.size)

        again.optIn()
        runCurrent()
        assertTrue(server.device.allowed)
        assertEquals("""{"platform":"android","token":"token-1","language":"en-US","appVersion":"1.2.3","allowed":true}""", server.requests.last().body)
    }

    // Erasing

    @Test fun `erasing deletes the device on the server and everything here, and stays silent`() = runTest {
        server.validProofs += "proof-1"
        val engine = started()
        engine.setTags(mapOf("a" to text("1")))
        engine.joinGroup("g")
        engine.login("user-1", "proof-1")
        engine.setLanguage("fr")
        runCurrent()
        val old = engine.deviceId
        val oldSecret = secrets.secret
        server.requests.clear()

        engine.erase()
        assertEquals(emptyMap<String, TagValue>(), engine.tags)
        assertEquals(emptySet<String>(), engine.groups)
        assertNull(engine.userId)
        runCurrent()
        assertEquals(listOf("DELETE device"), server.calls)
        assertEquals(0, server.devices.size)
        assertNotEquals(old, engine.deviceId)
        assertNotEquals(oldSecret, secrets.secret)
        assertFalse("user-1" in file.readText() || "proof-1" in file.readText())

        // Opening the app, or a new run, says nothing to the server.
        engine.refresh()
        engine.opened("m1")
        time += 90_000
        val again = engine()
        again.refresh()
        runCurrent()
        assertEquals(1, server.requests.size)

        // Until the person chooses something: then it is a new device.
        again.joinGroup("g2")
        runCurrent()
        assertEquals(listOf("DELETE device", "PUT device", "PUT device/groups/g2"), server.calls)
        assertEquals(again.deviceId, server.devices.keys.single())
        assertEquals("en-US", server.device.language)
        assertEquals(emptyMap<String, Any?>(), server.device.tags)
    }

    @Test fun `an erase asked for without connection is done when it comes back, before anything else`() = runTest {
        val engine = started()
        engine.joinGroup("g")
        runCurrent()
        val old = engine.deviceId
        server.requests.clear()

        server.offline = true
        engine.setTags(mapOf("never" to text("sent")))
        engine.erase()
        runCurrent()
        val again = engine()
        again.optIn()
        again.setTags(mapOf("a" to text("1")))
        runCurrent()
        assertEquals(old, again.deviceId)

        server.offline = false
        again.refresh()
        runCurrent()
        assertEquals(listOf("DELETE device", "PUT device", "PATCH device/tags"), server.calls)
        assertEquals(old, server.requests[0].headers["X-Device-Id"])
        assertNotEquals(old, again.deviceId)
        assertEquals(mapOf("a" to "1"), server.device.tags)
        assertEquals(emptySet<String>(), server.device.groups)
    }

    @Test fun `erasing a device the server never saw calls nobody`() = runTest {
        server.offline = true
        val engine = engine()
        engine.joinGroup("g")
        runCurrent()
        server.offline = false
        engine.erase()
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
        assertEquals(emptySet<String>(), engine.groups)
    }

    @Test fun `an erase reaches the server when the answer to the registration was lost`() = runTest {
        val engine = engine()
        server.losesAnswers = true
        engine.refresh()
        runCurrent()
        assertEquals(1, server.devices.size)
        server.losesAnswers = false
        // Also when the app is closed in between.
        engine().erase()
        runCurrent()
        assertEquals(listOf("PUT device", "DELETE device"), server.calls)
        assertEquals(0, server.devices.size)
    }

    @Test fun `an erase while the server forgets the device still leaves a new identity`() = runTest {
        val engine = started()
        val old = engine.deviceId
        server.during = { server.forget(); engine.erase() }
        engine.setTags(mapOf("a" to text("1")))
        runCurrent()
        assertNotEquals(old, engine.deviceId)
        assertEquals(0, engine.statusNow.pendingChanges)
        assertEquals(0, server.devices.size)
    }

    // Arrivals and openings

    @Test fun `an arrival is counted once, and an arrival and an opening are kept until they are heard`() = runTest {
        val engine = started()
        engine.received("m1")
        runCurrent()
        assertEquals(listOf("m1"), server.received)

        server.offline = true
        engine.received("m2")
        engine.opened("m2")
        runCurrent()
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("m1", "m2"), server.received)
        assertEquals(listOf("m2"), server.opened)
    }

    @Test fun `an opening says which button, and an odd id of one is left out`() = runTest {
        val engine = started()
        engine.opened("m1")
        engine.opened("m1", "yes")
        engine.opened("m1", "not an id")
        runCurrent()
        assertEquals(listOf("m1", "m1 yes", "m1"), server.opened)
        assertEquals(listOf(null, """{"button":"yes"}""", null), server.requests.map { it.body })
    }

    // Outcomes

    @Test fun `an outcome goes up with the last message opened in the last day`() = runTest {
        val engine = started()
        engine.outcome("signup")
        engine.opened("m1")
        engine.opened("m2", "buy")
        time += 86_399
        engine.outcome("purchase", 12.5, "order-1")
        time += 1
        engine.outcome("purchase", 3.0, "order-2")
        runCurrent()
        assertEquals(3, server.outcomes.size)
        assertEquals(setOf("name", "id"), server.outcomes[0].keys)
        assertEquals("signup", server.outcomes[0]["name"])
        assertTrue(Regex("[0-9a-f]{32}").matches(server.outcomes[0]["id"] as String))
        assertEquals(mapOf("name" to "purchase", "value" to 12.5, "message" to "m2", "id" to "order-1"), server.outcomes[1])
        assertEquals(mapOf("name" to "purchase", "value" to 3L, "id" to "order-2"), server.outcomes[2])
    }

    @Test fun `outcomes wait for a connection, in order, over a restart, with the message of then`() = runTest {
        val engine = started()
        server.offline = true
        engine.opened("m1")
        engine.outcome("a")
        engine.opened("m2", "yes")
        engine.outcome("b", 1.0)
        runCurrent()
        // It is no change of the person: nobody waits for it.
        assertEquals(0, engine.now().pendingChanges)

        server.offline = false
        val next = engine()
        next.outcome("c")
        runCurrent()
        assertEquals(
            listOf("POST messages/m1/opened", "POST device/outcomes", "POST messages/m2/opened", "POST device/outcomes", "POST device/outcomes"),
            server.calls.filter { it.startsWith("POST") },
        )
        assertEquals(listOf("a" to "m1", "b" to "m2", "c" to "m2"), server.outcomes.map { it["name"] to it["message"] })
    }

    @Test fun `a try after a lost answer carries the same id`() = runTest {
        val engine = started()
        server.failures += 500
        engine.outcome("a")
        runCurrent()
        engine.refresh()
        runCurrent()
        val sent = server.requests.map { it.json["id"] }
        assertEquals(2, sent.size)
        assertEquals(sent[0], sent[1])
        assertEquals(1, server.outcomes.size)
        // Two calls of the app are two.
        engine.outcome("a")
        runCurrent()
        assertNotEquals(sent[0], server.outcomes.last()["id"])
    }

    @Test fun `whoever comes next did not open the message`() = runTest {
        server.validProofs += listOf("p1", "p2")
        val engine = started()
        engine.opened("m1")
        // The one who opened it signs up: still the same person.
        engine.login("ana", "p1")
        engine.outcome("signup")
        engine.login("ana", "p1")
        engine.outcome("again")
        engine.login("bea", "p2")
        engine.outcome("other")
        engine.opened("m2")
        engine.logout()
        engine.outcome("out")
        runCurrent()
        assertEquals(listOf("signup" to "m1", "again" to "m1", "other" to null, "out" to null), server.outcomes.map { it["name"] to it["message"] })
    }

    @Test fun `an erase forgets the message opened and what waited, and stays silent`() = runTest {
        val engine = started()
        server.offline = true
        engine.opened("m1")
        engine.outcome("before")
        engine.erase()
        engine.outcome("after")
        runCurrent()
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("DELETE device"), server.calls)
        assertFalse("m1" in file.readText())

        // The app goes on: a new device, which opened nothing.
        engine.optIn()
        engine.outcome("new")
        runCurrent()
        assertEquals(listOf("new" to null), server.outcomes.map { it["name"] to it["message"] })
    }

    @Test fun `an outcome that cannot be one is ignored`() = runTest {
        val engine = started()
        for (name in listOf("", "a b", "compra\u00f1", "x".repeat(65))) engine.outcome(name)
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, -1.1e9)) engine.outcome("a", value)
        engine.outcome("a", id = "")
        engine.outcome("a", id = "x".repeat(65))
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
    }

    @Test fun `a server without outcomes loses them, and nothing else`() = runTest {
        server.hasOutcomes = false
        val engine = started()
        val id = engine.deviceId
        engine.outcome("a")
        engine.joinGroup("g")
        runCurrent()
        assertEquals(setOf("g"), server.device.groups)
        assertEquals(id, engine.deviceId)
        assertEquals(emptyList<RefusedChange>(), refusals)
        assertTrue(engine.confirmed(engine.mark().also { runCurrent() }))
    }

    @Test fun `a device the server lost keeps its outcomes`() = runTest {
        val engine = started()
        server.forget()
        engine.opened("m1")
        engine.outcome("a")
        runCurrent()
        assertEquals(listOf("m1"), server.opened)
        assertEquals(listOf("a" to "m1"), server.outcomes.map { it["name"] to it["message"] })
    }

    @Test fun `weeks without connection do not fill the disk`() = runTest {
        val engine = started()
        PushLog.level = LogLevel.NONE
        server.offline = true
        engine.joinGroup("g")
        repeat(510) { engine.outcome("n$it") }
        runCurrent()
        PushLog.level = LogLevel.WARN
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(List(500) { "n${it + 10}" }, server.outcomes.map { it["name"] })
        assertEquals(setOf("g"), server.device.groups)
    }

    // Events

    @Test fun `an event goes up with its properties and an id of its own`() = runTest {
        val engine = started()
        engine.event("signup")
        engine.event("cart_updated", mapOf("items" to 2, "gift" to true, "plan" to "pro/a\u00f1o", "total" to 9.5, "none" to null, "typed" to TagValue.Text("x")))
        runCurrent()
        assertEquals(setOf("name", "id"), server.events[0].keys)
        assertEquals("cart_updated", server.events[1]["name"])
        assertEquals(mapOf("items" to 2L, "gift" to true, "plan" to "pro/a\u00f1o", "total" to 9.5, "typed" to "x"), server.events[1]["properties"])
        assertTrue(Regex("[0-9a-f]{32}").matches(server.events[0]["id"] as String))
        assertNotEquals(server.events[0]["id"], server.events[1]["id"])
        assertTrue(server.requests.none { "X-Ago" in it.headers })
    }

    @Test fun `events wait for a connection, in order, over a restart, and say how long ago they happened`() = runTest {
        val engine = started()
        server.offline = true
        engine.event("first", mapOf("n" to 1, "ok" to true))
        engine.joinGroup("g")
        engine.event("second")
        runCurrent()
        // It is no change of the person: nobody waits for it.
        assertEquals(1, engine.now().pendingChanges)
        pass(2 * 86_400)
        server.offline = false
        engine().refresh()
        runCurrent()
        assertEquals(listOf("POST device/events", "PUT device/groups/g", "POST device/events"), server.calls.filter { it != "PUT device" })
        assertEquals(listOf("first", "second"), server.events.map { it["name"] })
        assertEquals(mapOf("n" to 1L, "ok" to true), server.events[0]["properties"])
        assertEquals(listOf("172800", "172800"), server.requests.filter { it.call == "POST device/events" }.map { it.headers["X-Ago"] })
    }

    @Test fun `an event whose answer was lost carries the same id`() = runTest {
        val engine = started()
        server.failures += 500
        engine.event("a", mapOf("n" to 1))
        runCurrent()
        engine.refresh()
        runCurrent()
        assertEquals(2, server.requests.size)
        assertEquals(server.requests[0].body, server.requests[1].body)
        assertEquals(1, server.events.size)
    }

    /** The device said all the events of its day, and is refused until it ends. */
    @Test fun `one event too many is left out, and the next outcome still leaves`() = runTest {
        val engine = started()
        server.answers += HttpAnswer(429, "{\"code\":\"slow_down\"}", "300")
        engine.event("one_too_many")
        engine.outcome("purchase", 3.0)
        engine.setTags(mapOf("plan" to TagValue.Text("pro")))
        runCurrent()
        assertEquals(listOf("POST device/events", "POST device/outcomes", "PATCH device/tags"), server.calls)
        assertEquals(0, engine.now().pendingChanges)
        assertEquals(emptyList<RefusedChange>(), refusals)

        // The same number from a machine in between is to wait, as always.
        server.requests.clear()
        server.answers += HttpAnswer(429, "<html>", "60")
        engine.event("kept")
        engine.outcome("purchase", 3.0)
        runCurrent()
        assertEquals(listOf("POST device/events"), server.calls)
    }

    @Test fun `an event that was not declared is dropped, and the rest goes on`() = runTest {
        val engine = started()
        server.answers += HttpAnswer(400, "{\"code\":\"unknown_event\"}")
        engine.event("invented")
        engine.joinGroup("g")
        runCurrent()
        assertEquals(listOf("POST device/events", "PUT device/groups/g"), server.calls)
        assertEquals(emptyList<RefusedChange>(), refusals)
    }

    /** From before the events, or with them off: `404 not_found`, or 404 alone from one with no codes. */
    @Test fun `a server without events loses them, and nothing else`() = runTest {
        server.hasEvents = false
        val engine = started()
        val id = engine.deviceId
        for (codes in listOf(true, false)) {
            server.codes = codes
            server.requests.clear()
            engine.event("a")
            engine.joinGroup("g$codes")
            runCurrent()
            assertEquals(listOf("POST device/events", "PUT device/groups/g$codes"), server.calls)
        }
        assertEquals(id, engine.deviceId)
        assertTrue(engine.confirmed(engine.mark().also { runCurrent() }))
    }

    @Test fun `a device the server lost keeps its events`() = runTest {
        val engine = started()
        server.forget()
        engine.event("a")
        runCurrent()
        assertEquals(listOf("a"), server.events.map { it["name"] })
    }

    @Test fun `an event that cannot be one is ignored`() = runTest {
        val engine = started()
        for (name in listOf("", "a b", "compra\u00f1", "push.opened", "x".repeat(65))) engine.event(name)
        val many = (0..20).associate { "p$it" to it }
        val heavy = (0 until 9).associate { "p$it" to "x".repeat(256) }
        for (properties in listOf(many, heavy, mapOf("a b" to 1), mapOf("a" to listOf("x")), mapOf("a" to Double.NaN), mapOf("a" to TagValue.Number(Double.NaN)), mapOf("a" to "x".repeat(257)), mapOf("a" to mapOf("deep" to 1)))) {
            engine.event("a", properties)
        }
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
    }

    /** An app may say events all day long with no connection: openings and outcomes keep their place. */
    @Test fun `many events do not fill the disk, nor take the place of an outcome`() = runTest {
        val engine = started()
        PushLog.level = LogLevel.NONE
        server.offline = true
        engine.outcome("purchase")
        repeat(510) { engine.event("n$it") }
        runCurrent()
        PushLog.level = LogLevel.WARN
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(listOf("purchase"), server.outcomes.map { it["name"] })
        assertEquals(List(500) { "n${it + 10}" }, server.events.map { it["name"] })
    }

    @Test fun `an event after an erase stays here`() = runTest {
        val engine = started()
        engine.erase()
        engine.event("after")
        runCurrent()
        assertEquals(listOf("DELETE device"), server.calls)
    }

    @Test fun `an arrival waits like the rest, and is said once`() = runTest {
        val engine = started()
        // A server that asks to wait.
        server.answers += HttpAnswer(429, "", "300")
        engine.received("m1")
        runCurrent()
        engine.received("m1")
        engine.received("m2")
        runCurrent()
        assertEquals(emptyList<String>(), server.received)
        time += 450
        engine.refresh()
        runCurrent()
        assertEquals(listOf("m1", "m2"), server.received)

        // Without connection, and the app started again.
        server.offline = true
        engine.received("m3")
        runCurrent()
        server.offline = false
        val next = engine()
        next.refresh()
        runCurrent()
        assertEquals(listOf("m1", "m2", "m3"), server.received)
    }

    @Test fun `an arrival too old to matter is not said`() = runTest {
        val engine = started()
        server.offline = true
        engine.received("m1")
        runCurrent()
        server.offline = false
        time += 7 * 86_400
        engine.refresh()
        runCurrent()
        assertEquals(emptyList<String>(), server.received)
        assertEquals(0, Kept.of(file.readText())!!.queue.size)
    }

    @Test fun `a message id that is not one never reaches a path`() = runTest {
        val engine = started()
        engine.received("../device")
        engine.opened("a/b")
        engine.opened("")
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
    }

    @Test fun `an arrival the server answers 404 introduces the device again`() = runTest {
        val engine = started()
        engine.joinGroup("g")
        runCurrent()
        server.forget()
        engine.received("m1")
        runCurrent()
        assertEquals(setOf("g"), server.device.groups)
    }

    @Test fun `a device that never registered confirms nothing before it registers`() = runTest {
        server.offline = true
        val engine = engine()
        engine.refresh()
        runCurrent()
        server.offline = false
        engine.received("m1")
        runCurrent()
        // Not before the server knows the device.
        assertEquals("PUT device", server.calls.first())
    }

    // What is written

    @Test fun `no secret, token, proof or user in the log, at any level`() = runTest {
        val lines = ArrayList<String>()
        val sink = PushLog.sink
        PushLog.sink = { _, message -> lines += message }
        PushLog.level = LogLevel.VERBOSE
        try {
            server.validProofs += "proof-1"
            val engine = engine()
            engine.login("user-1", "proof-1")
            engine.login("user-2", "proof-refused")
            server.answers += HttpAnswer(400, """{"error":"a","code":"invalid"}""")
            engine.setTags(mapOf("a" to text("x")))
            runCurrent()
            server.forget()
            engine.joinGroup("g")
            runCurrent()
            secrets.secret = "0".repeat(64)
            engine().refresh()
            runCurrent()
            assertTrue(lines.isNotEmpty())
            val all = lines.joinToString("\n")
            for (hidden in listOf(secrets.secret!!, "token-1", "proof-1", "proof-refused", "user-1", "user-2", "0".repeat(64))) assertFalse(hidden in all, all)
        } finally {
            PushLog.sink = sink
            PushLog.level = LogLevel.WARN
        }
    }

    @Test fun `a file that is not the state starts a new device instead of failing`() = runTest {
        file.writeText("{\"deviceId\": 5, ")
        secrets.secret = "s".repeat(64)
        val engine = engine()
        engine.refresh()
        runCurrent()
        assertEquals(engine.deviceId, server.devices.keys.single())
        assertNotEquals("s".repeat(64), secrets.secret)
    }

    @Test fun `without codes the proof, the device and the secret are told apart as before`() = runTest {
        server.codes = false
        PushLog.level = LogLevel.NONE
        val engine = started()
        engine.login("user-1", "proof-bad")
        engine.joinGroup("g")
        runCurrent()
        assertNull(engine.userId)
        assertEquals(setOf("g"), server.device.groups)
        assertEquals(listOf(ChangeKind.LOGIN to null), refusals.map { it.kind to it.code })

        server.forget()
        engine.joinGroup("h")
        runCurrent()
        assertEquals(setOf("g", "h"), server.device.groups)

        val old = engine.deviceId
        secrets.secret = "0".repeat(64)
        val again = engine()
        again.joinGroup("i")
        runCurrent()
        assertNotEquals(old, again.deviceId)
        assertEquals(setOf("g", "h", "i"), server.devices[again.deviceId]!!.groups)
        PushLog.level = LogLevel.WARN
    }

    // What the server has confirmed

    private suspend fun PushEngine.now(): PushState = status.first()

    @Test fun `says what the server has and what it has not`() = runTest {
        server.offline = true
        server.validProofs += "proof-1"
        val engine = engine()
        assertEquals(false, engine.now().isRegistered)
        engine.setTags(mapOf("a" to text("1")))
        engine.joinGroup("g")
        engine.login("user-1", "proof-1")
        runCurrent()
        // The three, and the registration.
        assertEquals(4, engine.now().pendingChanges)
        assertEquals(LoginStatus.LOGGING_IN, engine.now().login)
        val waiting = async { engine.confirmed(engine.mark()) }
        runCurrent()
        assertFalse(waiting.isCompleted)

        server.offline = false
        engine.refresh()
        runCurrent()
        assertTrue(waiting.await())
        val done = engine.now()
        assertTrue(done.isRegistered && done.isTokenRegistered)
        assertEquals(0, done.pendingChanges)
        assertEquals(LoginStatus.LOGGED_IN, done.login)

        server.offline = true
        engine.logout()
        engine.setLanguage("fr")
        engine.optOut()
        engine.opened("m1")
        runCurrent()
        assertEquals(LoginStatus.LOGGING_OUT, engine.now().login)
        // The logout and the registration, once. The opening is no change.
        assertEquals(2, engine.now().pendingChanges)

        // It is worked out again after a restart.
        val again = engine()
        again.refresh()
        runCurrent()
        assertEquals(2, again.now().pendingChanges)
        server.offline = false
        assertTrue(async { again.confirmed(again.mark()) }.await())
        assertEquals(LoginStatus.LOGGED_OUT, again.now().login)
        assertEquals(0, again.now().pendingChanges)
        assertEquals("fr", server.device.language)
    }

    @Test fun `without a token it is registered, and cannot be reached`() = runTest {
        platform.token = null
        val engine = started()
        assertTrue(engine.now().isRegistered)
        assertFalse(engine.now().isTokenRegistered)
    }

    @Test fun `a switch that changes while the registration is on its way is not taken as said`() = runTest {
        val engine = engine()
        server.during = { engine.optOut() }
        assertTrue(async { engine.confirmed(engine.mark()) }.await())
        runCurrent()
        assertFalse(server.device.allowed)
        assertEquals(0, engine.now().pendingChanges)
    }

    @Test fun `a refused change is told with its code, and is not confirmed until made again or undone`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        server.failures += 400
        server.codes = false
        engine.setTags(mapOf("note" to text("x")))
        engine.joinGroup("g")
        assertFalse(async { engine.confirmed(engine.mark()) }.await())
        val refused = refusals.single()
        assertEquals(ChangeKind.TAGS, refused.kind)
        assertEquals(listOf("note"), refused.names)
        assertEquals(400, refused.status)
        assertNull(refused.code)

        engine.joinGroup("h")
        assertFalse(async { engine.confirmed(engine.mark()) }.await())
        engine.setTags(mapOf("note" to text("x")))
        assertTrue(async { engine.confirmed(engine.mark()) }.await())
        PushLog.level = LogLevel.WARN
    }

    @Test fun `an erase is confirmed, and leaves nothing pending`() = runTest {
        val engine = started()
        engine.erase()
        engine.setLanguage("fr")
        assertTrue(async { engine.confirmed(engine.mark()) }.await())
        assertEquals(PushState.UNKNOWN, engine.now())
    }

    @Test fun `a refused login says so, and nobody else stays logged in`() = runTest {
        PushLog.level = LogLevel.NONE
        server.validProofs += "proof-1"
        val engine = started()
        engine.login("user-1", "proof-1")
        runCurrent()
        engine.login("user-2", "proof-bad")
        runCurrent()
        assertNull(engine.userId)
        assertNull(server.device.user)
        assertEquals(LoginStatus.REFUSED, engine.now().login)
        assertEquals(listOf(ChangeKind.LOGIN to "bad_proof"), refusals.map { it.kind to it.code })

        engine.logout()
        assertEquals(LoginStatus.LOGGED_OUT, engine.now().login)
        PushLog.level = LogLevel.WARN
    }

    // What cannot pass

    @Test fun `a request that cannot be made is dropped and told, and the rest goes on`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        server.unsendable = "PATCH"
        engine.setTags(mapOf("a" to text("1")))
        engine.joinGroup("g")
        runCurrent()
        assertEquals(setOf("g"), server.device.groups)
        assertEquals(listOf(Triple(ChangeKind.TAGS, 0, null)), refusals.map { Triple(it.kind, it.status, it.code) })
        assertEquals(0, engine.now().pendingChanges)
        PushLog.level = LogLevel.WARN
    }

    @Test fun `a network that blocks the tags does not keep the rest from passing, and the tags are kept`() = runTest {
        server.validProofs += "proof-1"
        val engine = started()
        server.blocked = "PATCH"
        engine.setTags(mapOf("a" to text("1")))
        engine.joinGroup("g")
        engine.setTags(mapOf("b" to text("2")))
        engine.login("user-1", "proof-1")
        engine.opened("m1")
        val waiting = async { engine.confirmed(engine.mark()) }
        runCurrent()
        assertEquals(setOf("g"), server.device.groups)
        assertEquals("user-1", server.device.user)
        assertEquals(listOf("m1"), server.opened)
        assertEquals(setOf("a", "b"), engine.tags.keys)
        assertEquals(2, engine.now().pendingChanges)
        assertFalse(waiting.isCompleted)

        server.blocked = null
        engine.refresh()
        runCurrent()
        assertEquals(mapOf("a" to "1", "b" to "2"), server.device.tags)
        assertTrue(waiting.await())
    }

    @Test fun `a call the server does not have is dropped instead of registering again`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        server.answers += HttpAnswer(404, """{"error":"no such call","code":"not_found"}""")
        engine.joinGroup("a")
        engine.joinGroup("b")
        runCurrent()
        assertEquals(listOf("PUT device/groups/a", "PUT device/groups/b"), server.calls)
        assertEquals(setOf("b"), engine.groups)
        assertEquals("not_found", refusals.single().code)
        PushLog.level = LogLevel.WARN
    }

    @Test fun `names are measured in characters, as the server does`() = runTest {
        PushLog.level = LogLevel.NONE
        val engine = started()
        engine.joinGroup("\uD83D\uDE00".repeat(64))
        engine.joinGroup("\uD83D\uDE00".repeat(65))
        // The HTTP client of Android would take these out of the path.
        engine.joinGroup(".")
        engine.joinGroup("..")
        runCurrent()
        assertEquals(1, server.device.groups.size)
        PushLog.level = LogLevel.WARN
    }

    // The token, once allowed

    @Test fun `asked to, it gives no token until notifications are allowed`() = runTest {
        platform.allowed = false
        val engine = engine(tokenOnceAllowed = true)
        engine.refresh()
        runCurrent()
        assertTrue(engine.now().isRegistered)
        assertNull(server.device.token)

        platform.allowed = true
        engine.refresh()
        runCurrent()
        assertEquals("token-1", server.device.token)
        assertTrue(server.device.allowed)

        // A later no takes nothing back: the server knows it may not send.
        platform.allowed = false
        engine.refresh()
        runCurrent()
        assertEquals("token-1", server.device.token)
        assertFalse(server.device.allowed)
        assertTrue(engine.now().isTokenRegistered)
    }

    @Test fun `reads the file of the first version`() = runTest {
        secrets.secret = "s".repeat(64)
        file.writeText(
            """{"deviceId":"0123456789abcdef","optedIn":true,"language":null,"tags":{"a":"1"},"groups":["g"],"user":null,"proof":null,""" +
                """"queue":[{"op":"opened","seq":4,"message":"m1"},{"op":"join","seq":5,"group":"h"}],"nextSeq":6,"report":null,"reportedAt":0,"blank":false}""",
        )
        val engine = engine()
        engine.refresh()
        engine.outcome("a")
        runCurrent()
        assertEquals("0123456789abcdef", engine.deviceId)
        assertEquals(setOf("g", "h"), engine.groups + "g")
        assertEquals(listOf("m1"), server.opened)
        assertEquals(null, server.outcomes.single()["message"])
    }

    @Test fun `the file has what the first version reads, and more that it ignores`() = runTest {
        val engine = started()
        engine.setTags(mapOf("note" to text("x")))
        runCurrent()
        assertEquals(
            setOf("deviceId", "optedIn", "language", "tags", "groups", "user", "proof", "queue", "nextSeq", "report", "reportedAt", "blank", "lastOpened", "lastOpenedAt", "timezoneRefusedAt", "waitUntil", "removedAt", "waitingUser", "appId", "baseUrl", "appKey", "asked", "registration"),
            Json.parseObject(file.readText())!!.keys,
        )
    }

    // A code for a test device (#321)

    private suspend fun refusal(engine: PushEngine): pushroute.TestDeviceCodeException =
        try { engine.testDeviceCode(); throw AssertionError("no refusal") } catch (refused: pushroute.TestDeviceCodeException) { refused }

    @Test fun `a registered device gets the code of the server, asked with no body`() = runTest {
        val engine = started()
        val code = engine.testDeviceCode()
        assertEquals(pushroute.TestDeviceCode("ABCDEFGHJK", 1_800_000_600), code)
        assertEquals("ABCDE-FGHJK", code.formatted)
        val request = server.requests.single()
        assertEquals("POST device/test-code", request.call)
        assertNull(request.body)
        assertEquals(engine.deviceId, request.headers["X-Device-Id"])
    }

    @Test fun `before the server knows the device nothing is sent`() = runTest {
        server.offline = true
        val engine = engine()
        engine.refresh()
        runCurrent()
        server.offline = false
        server.requests.clear()
        assertEquals(pushroute.TestDeviceCodeException.Reason.NOT_REGISTERED, refusal(engine).reason)
        assertTrue(server.requests.isEmpty())
    }

    @Test fun `too many waits as the server says, and a refusal says its status`() = runTest {
        val engine = started()
        server.answers += HttpAnswer(429, """{"code":"rate_limited"}""", "60")
        val slow = refusal(engine)
        assertEquals(pushroute.TestDeviceCodeException.Reason.TOO_MANY_REQUESTS, slow.reason)
        assertEquals(60L, slow.retryAfter)
        server.requests.clear()
        assertEquals(pushroute.TestDeviceCodeException.Reason.TOO_MANY_REQUESTS, refusal(engine).reason)
        assertTrue(server.requests.isEmpty())
        pass(100)
        server.answers += HttpAnswer(404, """{"code":"not_found"}""")
        val refused = refusal(engine)
        assertEquals(pushroute.TestDeviceCodeException.Reason.REFUSED, refused.reason)
        assertEquals(404, refused.status)
        assertEquals("not_found", refused.code)
    }
}
