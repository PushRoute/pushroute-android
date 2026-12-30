package pushroute

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** An app may start the SDK late, for example once the person agreed, with a screen already showing. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScreensTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val transport = RecordingTransport()

    @Before fun begin() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        // What the system does when the process starts, before any code of the app.
        Robolectric.setupContentProvider(ScreensProvider::class.java)
    }

    @After fun end() = Push.shutdown()

    private fun start() {
        Push.start(app, testConfig, transport, FakePlatform())
        eventually("the device registers") { "PUT device" in transport.calls }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun `started with a screen showing, the app is on the screen until it goes away`() {
        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        start()
        assertTrue(Push.runtime!!.isForeground)
        assertEquals("1", transport.open[transport.calls.indexOf("PUT device")])

        val events = ArrayList<ForegroundEvent>()
        Push.Notifications.addForegroundListener { events += it; it.preventDefault() }
        Receiver.handle(app, message("""{"id":"m1"}"""), System.currentTimeMillis(), 3_600)
        assertEquals("m1", events.single().notification.messageId)
        assertEquals(0, shadowOf(manager).size())

        screen.pause().stop()
        assertFalse(Push.runtime!!.isForeground)
        assertEquals(0, Push.runtime!!.started)
        // Back on the screen, and away again.
        screen.restart().resume()
        assertTrue(Push.runtime!!.isForeground)
        screen.pause().stop()
        assertEquals(0, Push.runtime!!.started)
    }

    @Test fun `a second screen over the first keeps the app on the screen until both are gone`() {
        val first = Robolectric.buildActivity(Activity::class.java).setup()
        start()
        val second = Robolectric.buildActivity(Activity::class.java).setup()
        first.pause().stop()
        assertTrue(Push.runtime!!.isForeground)
        second.pause().stop()
        assertFalse(Push.runtime!!.isForeground)
    }

    @Test fun `started with no screen, the app is away`() {
        start()
        assertFalse(Push.runtime!!.isForeground)
        assertEquals("0", transport.open[transport.calls.indexOf("PUT device")])
        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        assertTrue(Push.runtime!!.isForeground)
        screen.pause().stop()
        assertFalse(Push.runtime!!.isForeground)
    }

    @Test fun `a screen that went away before the start does not count`() {
        Robolectric.buildActivity(Activity::class.java).setup().pause().stop().destroy()
        start()
        assertFalse(Push.runtime!!.isForeground)
    }
}
