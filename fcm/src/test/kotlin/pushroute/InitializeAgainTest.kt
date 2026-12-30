package pushroute

import android.app.Application
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A second initialize changes only who opens the links, and the log says so when it asked for something else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InitializeAgainTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val lines = ArrayList<String>()
    // Saved once Push is loaded: before that it is not yet the sink Push puts there, the one setLogListener needs.
    private lateinit var sink: (LogLevel, String) -> Unit

    @Before fun start() {
        Push.shutdown()
        sink = PushLog.sink
        PushLog.sink = { _, line -> synchronized(lines) { lines += line } }
        // Other tests may have left it quieter.
        Push.setLogLevel(LogLevel.WARN)
        Push.start(app, testConfig, RecordingTransport(), FakePlatform(), PushOptions(opensLinks = true))
    }

    @After fun stop() {
        Push.shutdown()
        PushLog.sink = sink
        Push.setLogLevel(LogLevel.WARN)
    }

    private fun warnings() = synchronized(lines) { lines.filter { "initialize was called again" in it } }

    @Test fun `the same app and options again say nothing`() {
        Push.start(app, testConfig, RecordingTransport(), FakePlatform(), PushOptions(opensLinks = true))
        assertEquals(emptyList<String>(), warnings())
    }

    @Test fun `another opensLinks is taken, and says nothing`() {
        Push.start(app, testConfig, RecordingTransport(), FakePlatform(), PushOptions(opensLinks = false))
        assertEquals(emptyList<String>(), warnings())
        assertEquals(false, Push.runtime!!.opensLinks)
    }

    @Test fun `another tokenOnlyWhenAllowed says that it is ignored in this run`() {
        Push.start(app, testConfig, RecordingTransport(), FakePlatform(), PushOptions(tokenOnlyWhenAllowed = true, opensLinks = false))
        assertEquals(listOf("initialize was called again with other options: ignored in this run"), warnings())
        assertEquals(false, Push.runtime!!.options.tokenOnlyWhenAllowed)
        assertEquals(false, Push.runtime!!.opensLinks)
    }

    @Test fun `another address says that it is ignored in this run`() {
        Push.start(app, Config("app_1", "pk_test", "https://other.test"), RecordingTransport(), FakePlatform(), PushOptions(opensLinks = false))
        assertEquals(listOf("initialize was called again with another app id, key or address: ignored in this run"), warnings())
        assertEquals(true, Push.runtime!!.opensLinks)
    }
}
