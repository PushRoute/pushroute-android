package pushroute.core

import java.io.File
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.TagValue

/** A new build of an app with another app id, or the same app at another address, with the same version. */
@OptIn(ExperimentalCoroutinesApi::class)
class MovedTest {
    @TempDir lateinit var folder: Path
    private val server = FakeServer()
    private val secrets = MemorySecrets()
    private val platform = FakePlatform()
    private val file: File get() = folder.resolve("state.json").toFile()
    private val hosts = ArrayList<String>()
    private var now = 1_000_000L

    /** Another server, at another address, which has never seen the device. */
    private val other = FakeServer()
    private val otherHost = "https://other.test"
    private val toOther = HttpTransport { request ->
        hosts += request.url.substringBefore("/v1/")
        other.send(HttpRequest(request.method, request.url.replace(otherHost, FakeServer.HOST), request.headers, request.body))
    }

    private fun TestScope.engine(transport: HttpTransport = server, base: String = FakeServer.HOST, app: String = "app_1", farewells: SecretStore? = null, delays: List<Long> = emptyList()) = PushEngine(
        backgroundScope, transport, "$base/", app, "pk_test", file, secrets, platform, "1.2.3",
        io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { now }, retryDelays = delays, jitter = { 0.0 }, farewells = farewells,
    )

    private fun TestScope.settled(): PushEngine = engine().also {
        server.validProofs += "proof-1"
        it.refresh()
        it.setTags(mapOf("plan" to TagValue.Text("pro")))
        it.joinGroup("offers")
        it.login("user-1", "proof-1")
        runCurrent()
        assertEquals("user-1", server.device.user)
    }

    @Test fun `the same app at another address registers there at once, with what was confirmed`() = runTest {
        val first = settled()
        val device = first.deviceId
        other.validProofs += "proof-1"

        val moved = engine(toOther, otherHost)
        moved.refresh()
        runCurrent()

        assertTrue("PUT device" in other.calls)
        assertEquals(setOf(otherHost), hosts.toSet())
        assertEquals(device, moved.deviceId)
        assertEquals(device, other.devices.keys.single())
        assertEquals(mapOf("plan" to "pro"), other.device.tags.toMap())
        assertEquals(setOf("offers"), other.device.groups.toSet())
        assertEquals("user-1", other.device.user)
        assertTrue(moved.statusNow.isRegistered)
    }

    @Test fun `the same address does not register again`() = runTest {
        settled()
        server.requests.clear()
        engine().refresh()
        runCurrent()
        assertFalse("PUT device" in server.calls)
    }

    @Test fun `another app id starts from nothing`() = runTest {
        val first = settled()
        val app2 = FakeServer(app = "app_2")
        val next = engine(app2, app = "app_2")
        next.refresh()
        runCurrent()

        assertNotEquals(first.deviceId, next.deviceId)
        assertEquals(emptyMap<String, TagValue>(), next.tags)
        assertEquals(emptySet<String>(), next.groups)
        assertEquals(null, next.userId)
        assertEquals("PUT device", app2.calls.first())
        assertEquals(emptyMap<String, Any?>(), app2.device.tags.toMap())
    }

    /** Both apps, on the same server. */
    private fun both(app2: FakeServer) = HttpTransport { if ("/apps/app_2/" in it.url) app2.send(it) else server.send(it) }

    @Test fun `the device of the app before is erased there, also in a later start`() = runTest {
        val first = settled()
        val app2 = FakeServer(app = "app_2")
        val farewells = MemorySecrets()
        server.offline = true
        val next = engine(both(app2), app = "app_2", farewells = farewells)
        next.refresh()
        runCurrent()
        assertTrue(next.isAnotherApp)
        assertTrue(next.statusNow.isRegistered)
        assertEquals(setOf(first.deviceId), server.devices.keys)

        server.offline = false
        val later = engine(both(app2), app = "app_2", farewells = farewells)
        assertFalse(later.isAnotherApp)
        later.refresh()
        runCurrent()
        assertEquals(emptySet<String>(), server.devices.keys)
        assertEquals(setOf(next.deviceId), app2.devices.keys)
        assertEquals("", farewells.secret)

        // Once.
        server.requests.clear()
        later.refresh()
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
    }

    @Test fun `a wrong app id or key leaves the device of the app before`() = runTest {
        val first = settled()
        val farewells = MemorySecrets()
        val nobody = engine(farewells = farewells, app = "app_2")
        nobody.refresh()
        runCurrent()
        assertFalse(nobody.isKnown)
        assertEquals(setOf(first.deviceId), server.devices.keys)
        // Nor in the next start, until the server of the new one takes the phone.
        val app2 = FakeServer(app = "app_2", key = "pk_other")
        engine(both(app2), app = "app_2", farewells = farewells).refresh()
        runCurrent()
        assertEquals(setOf(first.deviceId), server.devices.keys)
        app2.key = "pk_test"
        val right = engine(both(app2), app = "app_2", farewells = farewells)
        right.refresh()
        runCurrent()
        assertTrue(right.isKnown)
        assertEquals(emptySet<String>(), server.devices.keys)
        assertEquals(setOf(right.deviceId), app2.devices.keys)
    }

    @Test fun `an erase that did not leave goes to the address that had the device, and nothing follows it to the next`() = runTest {
        val first = settled()
        val device = first.deviceId
        server.offline = true
        first.erase()
        // Not even written: the app says another address at once.
        first.close()
        server.offline = false
        val farewells = MemorySecrets()
        val moved = engine({ if (it.url.startsWith(otherHost)) toOther.send(it) else server.send(it) }, otherHost, farewells = farewells)
        moved.refresh()
        runCurrent()
        assertNotEquals(device, moved.deviceId)
        assertEquals(emptySet<String>(), server.devices.keys)
        assertEquals(emptySet<String>(), other.devices.keys)
        assertEquals("", farewells.secret)
    }

    @Test fun `a server says whether it has an app, and nothing stays there`() {
        assertEquals("", KnownApp.refusal(server, FakeServer.HOST + "/", "app_1", "pk_test"))
        assertTrue("key" in KnownApp.refusal(server, FakeServer.HOST, "app_1", "pk_other")!!)
        assertTrue("id" in KnownApp.refusal(server, FakeServer.HOST, "app_2", "pk_test")!!)
        assertEquals(emptySet<String>(), server.devices.keys)
        // Any other answer is not the platform's word.
        for (answer in listOf(HttpAnswer(200, "<html>"), HttpAnswer(404, "<html>"), HttpAnswer(401, ""), HttpAnswer(503, ""))) {
            assertEquals(null, KnownApp.refusal({ answer }, FakeServer.HOST, "app_1", "pk_test"))
        }
        server.offline = true
        assertEquals(null, KnownApp.refusal(server, FakeServer.HOST, "app_1", "pk_test"))
    }

    @Test fun `a server that does not answer is asked less and less, and not for ever`() = runTest {
        settled()
        val farewells = MemorySecrets()
        var asked = 0
        val app2 = FakeServer(app = "app_2")
        val gone = HttpTransport { if ("/apps/app_2/" in it.url) app2.send(it) else { asked++; throw java.io.IOException("gone") } }
        val next = engine(gone, app = "app_2", farewells = farewells, delays = listOf(1_000L))
        next.refresh()
        runCurrent()
        assertEquals(1, asked)
        // Neither another look nor a change asks it before its time, nor waits for it.
        next.setTags(mapOf("plan" to TagValue.Text("pro")))
        next.refresh()
        runCurrent()
        assertEquals(1, asked)
        assertEquals("pro", app2.device.tags["plan"])
        advanceTimeBy(30_001)
        assertEquals(2, asked)
        advanceTimeBy(86_400_000)
        assertTrue(asked in 12..16, "$asked")
        val before = asked
        now += 29 * 86_400
        advanceTimeBy(6 * 3_600_000 + 1)
        assertEquals(before + 1, asked)
        assertNotEquals("", farewells.secret)
        // The last one.
        now += 86_400
        advanceTimeBy(48 * 3_600_000L)
        assertEquals(before + 2, asked)
        assertEquals("", farewells.secret)
    }

    @Test fun `a device its server never heard of has nothing to erase`() = runTest {
        server.offline = true
        engine().refresh()
        runCurrent()
        server.offline = false
        val farewells = MemorySecrets()
        engine(both(FakeServer(app = "app_2")), app = "app_2", farewells = farewells).refresh()
        runCurrent()
        assertEquals(emptyList<String>(), server.calls)
        assertEquals(null, farewells.secret)
    }

    @Test fun `notes of a version that did not keep the app id are taken as this app's`() = runTest {
        val first = settled()
        val notes = file.readText()
        file.writeText(notes.replace(Regex(""","appId":"[^"]*""""), "").replace(Regex(""","baseUrl":"[^"]*""""), ""))
        server.requests.clear()
        val next = engine()
        next.refresh()
        runCurrent()
        assertEquals(first.deviceId, next.deviceId)
        assertEquals("user-1", next.userId)
        assertFalse("PUT device" in server.calls)
    }
}
