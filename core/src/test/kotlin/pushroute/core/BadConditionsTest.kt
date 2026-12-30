package pushroute.core

import java.io.File
import java.io.IOException
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.TagValue

/** A bad network and an app killed halfway: nothing is lost, nothing is done twice. */
@OptIn(ExperimentalCoroutinesApi::class)
class BadConditionsTest {
    @TempDir lateinit var folder: Path
    private val server = FakeServer()
    private val secrets = MemorySecrets()
    private val platform = FakePlatform()
    private var file: File = File("unset")

    /** Calls whose answer is lost on the way back, after the server did what they asked. */
    private val lose = HashSet<String>()
    private val transport = HttpTransport { request ->
        val answer = server.send(request)
        val call = server.requests.last().call
        if (lose.remove(call)) throw IOException("the answer was lost")
        answer
    }

    private fun TestScope.engine() = PushEngine(
        backgroundScope, transport, FakeServer.HOST, "app_1", "pk_test", file, secrets, platform, "1.2.3",
        io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { 1_000_000L }, retryDelays = emptyList(), jitter = { 0.0 },
    )

    private fun TestScope.started(): PushEngine {
        if (file.path == "unset") file = folder.resolve("state.json").toFile()
        return engine().also {
            it.refresh()
            runCurrent()
        }
    }

    @Test fun `an answer lost after the server took the change sends it again, and the server has it once`() = runTest {
        val engine = started()
        lose += "PATCH device/tags"
        lose += "PUT device/groups/offers"
        engine.setTags(mapOf("plan" to TagValue.Text("pro")))
        engine.joinGroup("offers")
        runCurrent()
        // Sent again, at once or at the next turn: the answer never came, so it was not taken as done.
        engine.refresh()
        runCurrent()
        assertEquals(0, engine.statusNow.pendingChanges)
        assertEquals(mapOf("plan" to "pro"), server.device.tags.toMap())
        assertEquals(setOf("offers"), server.device.groups.toSet())
        assertEquals(2, server.calls.count { it == "PATCH device/tags" })
        assertEquals(2, server.calls.count { it == "PUT device/groups/offers" })
    }

    @Test fun `an app killed with a change on its way sends it at the next start, once`() = runTest {
        started()
        server.offline = true
        val before = engine()
        before.setTags(mapOf("plan" to TagValue.Text("pro")))
        runCurrent()
        assertEquals(1, before.statusNow.pendingChanges)

        // Killed: a new process over the same files.
        server.offline = false
        server.requests.clear()
        val after = engine()
        after.refresh()
        runCurrent()
        assertEquals(0, after.statusNow.pendingChanges)
        assertEquals(mapOf("plan" to "pro"), server.device.tags.toMap())
        assertEquals(1, server.calls.count { it == "PATCH device/tags" })
        // And a third start sends nothing more.
        server.requests.clear()
        engine().refresh()
        runCurrent()
        assertTrue("PATCH device/tags" !in server.calls)
    }

    @Test fun `a disk that cannot be written loses nothing in this run`() = runTest {
        // A file where the folder of the state should be: every write fails, as on a full disk.
        folder.resolve("blocked").toFile().writeText("")
        file = folder.resolve("blocked").resolve("state.json").toFile()
        val engine = started()
        engine.setTags(mapOf("plan" to TagValue.Text("pro")))
        engine.joinGroup("offers")
        runCurrent()
        assertTrue(engine.statusNow.isRegistered)
        assertEquals(0, engine.statusNow.pendingChanges)
        assertEquals(mapOf("plan" to "pro"), server.device.tags.toMap())
        assertEquals(setOf("offers"), server.device.groups.toSet())
        assertTrue(!file.exists())
    }

    @Test fun `a network that comes and goes loses nothing and keeps the order`() = runTest {
        val engine = started()
        server.requests.clear()
        for (round in 1..4) {
            server.offline = round % 2 == 1
            engine.setTags(mapOf("round" to TagValue.Text("$round")))
            if (round == 2) engine.joinGroup("two")
            if (round == 3) engine.leaveGroup("two")
            runCurrent()
            engine.refresh()
            runCurrent()
        }
        server.offline = false
        engine.refresh()
        runCurrent()
        assertEquals(0, engine.statusNow.pendingChanges)
        assertEquals(mapOf("round" to "4"), server.device.tags.toMap())
        assertEquals(emptySet<String>(), server.device.groups.toSet())
    }
}
