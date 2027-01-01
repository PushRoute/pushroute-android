package pushroute.core

import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.ChangeKind
import pushroute.RefusedChange

/** A person asked to be erased: a bad answer of the server must neither lose that nor hide it. */
@OptIn(ExperimentalCoroutinesApi::class)
class EraseTest {
    @TempDir lateinit var folder: Path
    private val server = FakeServer()
    private val refusals = ArrayList<RefusedChange>()

    private fun TestScope.started(name: String = "state"): PushEngine {
        val engine = PushEngine(
            backgroundScope, server, FakeServer.HOST + "/", "app_1", "pk_test", folder.resolve("$name.json").toFile(), MemorySecrets(), FakePlatform(), "1.2.3",
            io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { 1_000_000L + testScheduler.currentTime / 1_000 }, retryDelays = listOf(5L), jitter = { 0.0 }, visible = { true },
        )
        engine.onRefused = refusals::add
        engine.refresh()
        runCurrent()
        server.requests.clear()
        return engine
    }

    @Test fun `a server in trouble is asked again until the device is gone`() = runTest {
        for (status in listOf(503, 429)) {
            val engine = started("$status")
            val old = engine.deviceId
            server.failures += status
            engine.erase()
            runCurrent()
            assertEquals(setOf(old), server.devices.keys, "$status")
            assertEquals(1, engine.statusNow.pendingChanges)

            advanceTimeBy(120_000)
            runCurrent()
            assertEquals(listOf("DELETE device", "DELETE device"), server.calls, "$status")
            assertTrue(server.devices.isEmpty())
            assertNotEquals(old, engine.deviceId)
        }
        assertTrue(refusals.isEmpty())
    }

    @Test fun `one the server refuses is told to the app, and the phone still starts from nothing`() = runTest {
        val engine = started()
        engine.joinGroup("g")
        runCurrent()
        val old = engine.deviceId
        server.instead["DELETE device"] = HttpAnswer(400, """{"error":"no","code":"invalid"}""")
        engine.erase()
        runCurrent()
        val refused = refusals.single()
        assertEquals(listOf(ChangeKind.ERASE, 400, "invalid"), listOf(refused.kind, refused.status, refused.code))
        assertNotEquals(old, engine.deviceId)
        assertEquals(emptySet<String>(), engine.groups)
        assertEquals(0, engine.statusNow.pendingChanges)
    }
}
