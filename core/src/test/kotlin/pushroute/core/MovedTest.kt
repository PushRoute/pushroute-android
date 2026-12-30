package pushroute.core

import java.io.File
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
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

    /** Another server, at another address, which has never seen the device. */
    private val other = FakeServer()
    private val otherHost = "https://other.test"
    private val toOther = HttpTransport { request ->
        hosts += request.url.substringBefore("/v1/")
        other.send(HttpRequest(request.method, request.url.replace(otherHost, FakeServer.HOST), request.headers, request.body))
    }

    private fun TestScope.engine(transport: HttpTransport = server, base: String = FakeServer.HOST, app: String = "app_1") = PushEngine(
        backgroundScope, transport, "$base/", app, "pk_test", file, secrets, platform, "1.2.3",
        io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { 1_000_000L }, retryDelays = emptyList(), jitter = { 0.0 },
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
        assertEquals(listOf("PUT device"), app2.calls)
        assertEquals(emptyMap<String, Any?>(), app2.device.tags.toMap())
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
