package pushroute.core

import java.io.File
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.ChangeKind
import pushroute.LogLevel
import pushroute.LoginProofProvider
import pushroute.LoginStatus
import pushroute.PushLog
import pushroute.RefusedChange
import pushroute.TagValue

/** The time zone, a server that asks for less, and what both SDKs do alike. */
@OptIn(ExperimentalCoroutinesApi::class)
class HardeningTest {
    @TempDir lateinit var folder: Path
    private val server = FakeServer()
    private val secrets = MemorySecrets()
    private val platform = FakePlatform()
    private var time = 1_445_412_420L
    private val refusals = ArrayList<RefusedChange>()
    private val file: File get() = folder.resolve("state.json").toFile()

    @BeforeEach fun quiet() { PushLog.level = LogLevel.NONE }
    @AfterEach fun loud() { PushLog.level = LogLevel.WARN }

    private fun TestScope.engine(retry: List<Long> = emptyList()) = PushEngine(
        backgroundScope, server, FakeServer.HOST, "app_1", "pk_test", file, secrets, platform, "1.2.3",
        io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { time }, retryDelays = retry, jitter = { 0.5 },
    ).also { it.onRefused = refusals::add }

    private fun TestScope.started() = engine().also { it.refresh(); runCurrent(); server.requests.clear() }

    /** With the jitter of the tests at its middle, each wait is a quarter longer. */
    @Test fun `a phone that could not reach the server comes back after a wait of its own`() = runTest {
        val engine = engine(retry = listOf(1_000))
        server.offline = true
        engine.joinGroup("g")
        runCurrent()
        server.offline = false
        advanceTimeBy(1_100)
        assertEquals(emptyList<String>(), server.calls)
        advanceTimeBy(200)
        assertEquals(listOf("PUT device", "PUT device/groups/g"), server.calls)
    }
    private fun TestScope.look(engine: PushEngine) { engine.refresh(); runCurrent() }
    private fun TestScope.confirmed(engine: PushEngine): Boolean? {
        var answer: Boolean? = null
        val mark = engine.mark()
        backgroundScope.launch { answer = engine.confirmed(mark) }
        runCurrent()
        return answer
    }

    private val zones get() = server.requests.filter { it.call == "PUT device" }.map { it.json["timezone"] }

    // The time zone

    @Test fun `the time zone goes with the registration, and again when it changes`() = runTest {
        platform.timezone = "America/Sao_Paulo"
        val engine = engine()
        repeat(2) { look(engine) }
        assertEquals(listOf("America/Sao_Paulo"), zones)
        platform.timezone = "Europe/Madrid"
        look(engine)
        assertEquals("Europe/Madrid", server.device.timezone)
        assertEquals(0, engine.statusNow.pendingChanges)
        platform.timezone = "Asia/Tokyo"
        look(engine())
        assertEquals(listOf("America/Sao_Paulo", "Europe/Madrid", "Asia/Tokyo"), zones)
    }

    @Test fun `a server that refuses it still gets the device, and is not asked for a day`() = runTest {
        for (codes in listOf(true, false)) {
            file.delete(); secrets.secret = null; server.forget(); server.requests.clear()
            server.codes = codes
            server.hasTimezones = false
            platform.timezone = "America/Sao_Paulo"
            platform.language = "en-US"
            val engine = engine()
            look(engine)
            assertEquals(listOf("America/Sao_Paulo", null), zones)
            assertTrue(engine.statusNow.isRegistered)
            assertEquals(0, engine.statusNow.pendingChanges)
            assertEquals(emptyList<RefusedChange>(), refusals)

            time += 3_600
            engine.setLanguage("fr")
            runCurrent()
            platform.timezone = "Europe/Madrid"
            val next = engine()
            assertEquals(true, confirmed(next))
            assertEquals(listOf("America/Sao_Paulo", null, null), zones)

            server.hasTimezones = true
            time += 86_400
            look(next)
            assertEquals(listOf("America/Sao_Paulo", null, null, "Europe/Madrid"), zones)
        }
    }

    @Test fun `a registration refused for another reason is still refused`() = runTest {
        platform.timezone = "America/Sao_Paulo"
        server.failures += listOf(400, 400)
        look(engine())
        assertEquals(listOf(ChangeKind.REGISTRATION), refusals.map { it.kind })
        // It was not the zone: the next run says it.
        look(engine())
        assertEquals(listOf("America/Sao_Paulo", null, "America/Sao_Paulo"), zones)
    }

    @Test fun `a zone the platform would not take is not sent`() = runTest {
        val bad = listOf("", "GMT+3", "GMT+03:00", "GMT-03:00", "UTC+3", "-03", "/", "America/", "/x", "a b/c", "Am\u00e9rica/X", "UTC\n", "A/" + "x".repeat(63))
        for (name in bad) assertFalse(PushEngine.isTimezone(name), name)
        for (name in listOf("America/Argentina/Buenos_Aires", "Etc/GMT+3", "America/Port-au-Prince", "UTC", "GMT", "EST5EDT", "NZ-CHAT")) assertTrue(PushEngine.isTimezone(name), name)
        // All that the list of this JVM has.
        for (name in java.time.ZoneId.getAvailableZoneIds()) assertTrue(PushEngine.isTimezone(name), name)
        platform.timezone = "GMT+03:00"
        look(engine())
        assertEquals(listOf<Any?>(null), zones)
        assertEquals(1, server.devices.size)
    }

    // The file, and the version before this one

    @Test fun `a file of 0_2_0 is read, and the zone is news`() = runTest {
        platform.timezone = "America/Sao_Paulo"
        secrets.secret = "s".repeat(64)
        file.writeText(
            """{"deviceId":"0123456789abcdef","optedIn":true,"language":"fr","tags":{"a":"1"},"groups":["g"],"user":null,"proof":null,"queue":[],"nextSeq":6,""" +
                """"report":{"token":"token-1","language":"fr","appVersion":"1.2.3","allowed":true},"reportedAt":$time,"blank":false,"lastOpened":"m1","lastOpenedAt":$time}""",
        )
        val engine = engine()
        look(engine)
        assertEquals("0123456789abcdef", engine.deviceId)
        assertEquals(listOf("America/Sao_Paulo"), zones)
    }

    @Test fun `what 0_2_0 reads is where it was, of the same kind`() = runTest {
        platform.timezone = "America/Sao_Paulo"
        val engine = started()
        engine.setTags(mapOf("a" to TagValue.Text("1")))
        engine.leaveGroup("g")
        engine.login("user-1", "bad")
        runCurrent()
        server.answers += HttpAnswer(429, "", "60")
        engine.joinGroup("h")
        runCurrent()
        val all = Json.parseObject(file.readText())!!
        // As its reader asks for each.
        assertTrue(all["deviceId"] is String && all["optedIn"] is Boolean && all["nextSeq"] is Long && all["reportedAt"] is Long && all["blank"] is Boolean)
        assertTrue(all["lastOpenedAt"] is Long && all["tags"] is Map<*, *> && all["groups"] is List<*> && all["queue"] is List<*>)
        val report = Json.asObject(all["report"])!!
        assertTrue(report["language"] is String && report["appVersion"] is String && report["allowed"] is Boolean && report["token"] is String)
        for (op in all["queue"] as List<*>) assertTrue(Json.asObject(op)!!["op"] in setOf("tags", "join", "leave", "login", "logout", "opened", "outcome", "erase"))
        assertTrue((all["waitUntil"] as Long) > time)
    }

    // A server, or a firewall, that asks for less

    private val bodies = listOf("""{"error":"too many requests: try later","code":"slow_down"}""", "<html><body>429 Too Many Requests</body></html>", "")

    @Test fun `a 429 keeps everything, and nobody is called before the time it asks for`() = runTest {
        for (body in bodies) {
            file.delete(); secrets.secret = null; server.forget(); server.outcomes.clear()
            val engine = started()
            server.answers += HttpAnswer(429, body, "300")
            engine.setTags(mapOf("a" to TagValue.Text("1")))
            runCurrent()
            engine.joinGroup("g")
            engine.outcome("signup")
            // Each return to the app, an arrival, and the app started again.
            repeat(5) { look(engine) }
            engine.received("m1")
            runCurrent()
            time += 300
            val next = engine()
            look(next)
            assertEquals(listOf("PATCH device/tags"), server.calls, "300 seconds are the least")
            assertEquals(setOf("a"), next.tags.keys)
            assertTrue(next.statusNow.pendingChanges > 0)
            time += 75
            look(next)
            // The arrival waited too, and goes after them.
            assertEquals(listOf("PATCH device/tags", "PATCH device/tags", "PUT device/groups/g", "POST device/outcomes", "POST messages/m1/received"), server.calls)
            assertEquals(0, next.statusNow.pendingChanges)
        }
        assertEquals(emptyList<RefusedChange>(), refusals)
    }

    @Test fun `it comes back by itself when the time is over, and not before`() = runTest {
        val start = testScheduler.currentTime
        val real = PushEngine(
            backgroundScope, server, FakeServer.HOST, "app_1", "pk_test", file, secrets, platform, "1",
            io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { time + (testScheduler.currentTime - start) / 1_000 }, retryDelays = listOf(1_000), jitter = { 0.0 },
        )
        server.answers += HttpAnswer(429, "", "300")
        look(real)
        advanceTimeBy(299_000)
        assertEquals(1, server.requests.size)
        advanceTimeBy(2_000)
        assertEquals(listOf("PUT device", "PUT device"), server.calls)
    }

    @Test fun `an odd header neither loops nor silences for ever`() = runTest {
        // Each: the header, a moment when it is still quiet, and what is left then.
        val cases = listOf(
            Triple(null, 74L, 1L), Triple("0", 1L, 1L), Triple("soon", 74L, 1L), Triple("-5", 74L, 1L), Triple("9".repeat(5_000), 74L, 1L),
            Triple("99999999999999999999", 86_399L, 1L), Triple("Wed, 21 Oct 2015 07:28:00 GMT", 74L, 1L), Triple("Wed, 21 Oct 2015 07:00:00 GMT", 1L, 1L),
        )
        for ((header, quiet, left) in cases) {
            time = 1_445_412_420L
            file.delete(); secrets.secret = null; server.forget()
            val engine = started()
            server.answers += HttpAnswer(429, "", header)
            engine.joinGroup("g")
            runCurrent()
            time += quiet
            look(engine)
            assertEquals(1, server.requests.size, "$header")
            time += left
            look(engine)
            assertEquals(setOf("g"), server.device.groups, "$header")
        }
    }

    @Test fun `a clock set back does not make it longer`() = runTest {
        val engine = started()
        server.answers += HttpAnswer(429, "", "300")
        engine.joinGroup("g")
        runCurrent()
        time -= 10 * 86_400
        look(engine)
        assertEquals(setOf("g"), server.device.groups)
    }

    @Test fun `what stands in between is later, and not a refusal`() = runTest {
        val html = "<html>no</html>"
        for ((status, body) in listOf(403 to html, 403 to "", 403 to """{"code":"blocked"}""", 302 to html, 307 to "", 405 to html, 451 to html, 502 to html, 503 to html)) {
            for (call in listOf("PUT device", "PUT device/groups/g", "PATCH device/tags")) {
                file.delete(); secrets.secret = null; server.forget(); server.requests.clear()
                val engine = engine()
                engine.joinGroup("g")
                engine.setTags(mapOf("a" to TagValue.Text("1")))
                server.instead[call] = HttpAnswer(status, body)
                runCurrent()
                look(engine)
                assertEquals(0, engine.statusNow.pendingChanges, "$status to $call")
                assertTrue(server.instead.isEmpty())
                assertEquals(setOf("g"), server.device.groups)
                assertEquals(1, server.devices.size)
            }
        }
        assertEquals(emptyList<RefusedChange>(), refusals)
    }

    @Test fun `an erase waits too, and is done`() = runTest {
        val engine = started()
        server.answers += HttpAnswer(429, "", "300")
        engine.erase()
        runCurrent()
        repeat(3) { look(engine) }
        assertEquals(listOf("DELETE device"), server.calls)
        time += 400
        look(engine)
        assertEquals(0, server.devices.size)
    }

    // As the SDK for iOS

    @Test fun `leaving a group the backend added reaches the server, once a day`() = runTest {
        val engine = started()
        server.device.groups += "vip"
        server.device.tags["tier"] = "gold"
        engine.leaveGroup("vip")
        engine.removeTags(listOf("tier"))
        runCurrent()
        assertEquals(listOf("DELETE device/groups/vip", "PATCH device/tags"), server.calls)
        assertEquals(emptySet<String>(), server.device.groups)
        assertTrue(server.device.tags.isEmpty())

        val next = engine()
        repeat(3) { next.leaveGroup("vip"); next.removeTags(listOf("tier")) }
        runCurrent()
        assertEquals(2, server.requests.size)
        time += 86_400
        look(next)
        server.requests.clear()
        next.leaveGroup("vip")
        runCurrent()
        assertEquals(listOf("DELETE device/groups/vip"), server.calls)
        next.joinGroup("vip")
        runCurrent()
        next.leaveGroup("vip")
        runCurrent()
        assertEquals(emptySet<String>(), server.device.groups)
    }

    @Test fun `leaving does not wake an erased installation, and asking for the permission does`() = runTest {
        val engine = started()
        engine.setLanguage("fr")
        engine.optOut()
        engine.erase()
        runCurrent()
        server.requests.clear()
        engine.leaveGroup("g")
        engine.removeTags(listOf("t"))
        engine.logout()
        engine.optOut()
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
        assertNull(engine.language)
        engine.setLanguage("pt-BR")
        engine.startAgain()
        runCurrent()
        assertEquals(listOf("PUT device"), server.calls)
        assertEquals("pt-BR", server.device.language)
        assertFalse(engine.optedIn, "what was chosen after the erase stays")
    }

    @Test fun `erasing turns the switch back on`() = runTest {
        val engine = started()
        engine.optOut()
        engine.erase()
        runCurrent()
        assertTrue(engine.optedIn)
    }

    @Test fun `a tag the server would refuse takes no other with it`() = runTest {
        val engine = started()
        engine.setTags(
            mapOf(
                "long" to TagValue.Text("x".repeat(257)), "list" to TagValue.TextList(List(51) { "x" }), "item" to TagValue.TextList(listOf("x".repeat(257))),
                "nan" to TagValue.Number(Double.NaN), "" to TagValue.Text("x"), "ok" to TagValue.Text("\uD83D\uDE00".repeat(256)),
            ),
        )
        runCurrent()
        assertEquals(setOf("ok"), server.device.tags.keys.toSet())
        engine.setTags((0..99).associate { "k$it" to TagValue.Bool(true) })
        runCurrent()
        assertEquals(1, server.requests.size, "a hundred and one do not fit, so none goes")
        assertEquals(emptyList<RefusedChange>(), refusals)
    }

    @Test fun `logging out with nobody logged in ends nothing`() = runTest {
        val engine = started()
        engine.opened("m1")
        engine.logout()
        engine.outcome("a")
        runCurrent()
        assertEquals("m1", server.outcomes.single()["message"])
    }

    @Test fun `a login refused while the backend was down is tried again in the next run`() = runTest {
        val engine = started()
        engine.proofProvider = LoginProofProvider { null }
        engine.login("user-1", "proof-old")
        runCurrent()
        assertEquals(LoginStatus.REFUSED, engine.statusNow.login)
        val calls = server.requests.size
        repeat(3) { look(engine) }
        assertEquals(calls, server.requests.size)

        server.validProofs += "proof-new"
        val next = engine()
        look(next)
        assertNull(next.userId)
        next.proofProvider = LoginProofProvider { "proof-new" }
        runCurrent()
        assertEquals("user-1", server.device.user)
        assertEquals(LoginStatus.LOGGED_IN, next.statusNow.login)

        // Unless the person left, or somebody else came.
        next.login("user-2", "bad")
        next.proofProvider = null
        runCurrent()
        next.logout()
        next.proofProvider = LoginProofProvider { "proof-new" }
        runCurrent()
        assertNull(server.device.user)
    }

    @Test fun `a logout while a refused login is on its way is the last word`() = runTest {
        val engine = started()
        server.during = { engine.logout() }
        engine.login("user-1", "bad")
        assertEquals(true, confirmed(engine))
        assertEquals(LoginStatus.LOGGED_OUT, engine.statusNow.login)
        assertNull(engine.userId)
    }

    @Test fun `a token the server would not take does not stop the registration`() = runTest {
        for (token in listOf("x".repeat(513), "tok\u00e9n", "a b", "")) {
            platform.token = token
            look(engine())
        }
        assertNull(server.device.token)
        assertEquals(emptyList<RefusedChange>(), refusals)
        platform.token = "x".repeat(512)
        look(engine())
        assertEquals(512, server.device.token!!.length)
    }

    @Test fun `a language that is too long is ignored, and a blank one is the one of the device`() = runTest {
        val engine = started()
        engine.setLanguage("fr")
        engine.setLanguage("x".repeat(36))
        assertEquals("fr", engine.language)
        engine.setLanguage(" ")
        assertNull(engine.language)
    }

    // What the server answers, and what is in the file

    @Test fun `an odd answer or an odd file breaks nothing`() = runTest {
        val odd = listOf("", "null", "[]", """{"tags":5}""", """{"tags":{"a":{"b":1}},"groups":[1]}""", """{"groups":"x","user":7,"token":[]}""")
        for (text in odd) {
            file.delete(); secrets.secret = null; server.forget()
            server.answers += HttpAnswer(200, text)
            val engine = engine()
            engine.joinGroup("g")
            runCurrent()
            look(engine)
            assertEquals(setOf("g"), engine.groups, text.take(40))
            file.writeText(text)
            look(engine())
        }
        for (text in listOf("<html>", "[".repeat(100_000), "{\"a\":".repeat(100_000))) {
            file.writeText(text)
            look(engine())
        }
        for (field in listOf("waitUntil", "removedAt", "timezoneRefusedAt", "waitingUser", "queue", "tags", "groups", "lastOpenedAt")) {
            for (value in listOf("null", "\"x\"", "-1", "1e300", "[[1]]", "{\"a\":[]}")) {
                secrets.secret = "s".repeat(64)
                file.writeText("""{"deviceId":"0123456789abcdef","$field":$value}""")
                val engine = engine()
                look(engine)
                assertEquals("0123456789abcdef", engine.deviceId, "$field $value")
            }
        }
        assertNotEquals(0, server.devices.size)
    }

    @Test fun `a page that is not the platform's answer is not taken as done`() = runTest {
        for (text in listOf("<html><body>Sign in</body></html>", "[".repeat(100_000))) {
            file.delete(); secrets.secret = null; server.forget(); server.requests.clear()
            server.answers += HttpAnswer(200, text)
            val engine = engine()
            engine.refresh()
            runCurrent()
            assertFalse(engine.statusNow.isRegistered, text.take(40))
            engine.refresh()
            runCurrent()
            assertTrue(engine.statusNow.isRegistered, text.take(40))
            assertEquals(2, server.calls.count { it == "PUT device" })
        }
    }

    @Test fun `a tag answered with a page is sent again`() = runTest {
        val engine = engine()
        engine.refresh()
        runCurrent()
        server.instead["PATCH device/tags"] = HttpAnswer(200, "<html><body>Sign in</body></html>")
        engine.setTags(mapOf("plan" to TagValue.Text("pro")))
        runCurrent()
        assertEquals(1, engine.statusNow.pendingChanges)
        assertEquals(null, server.device.tags["plan"])
        engine.refresh()
        runCurrent()
        assertEquals(0, engine.statusNow.pendingChanges)
        assertEquals("pro", server.device.tags["plan"])
        assertEquals(2, server.calls.count { it == "PATCH device/tags" })
    }
}
