package pushroute

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.provider.Settings
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The calls that a framework's bridge needs, as React Native or Flutter: callbacks instead of
 * coroutines, the configuration in the manifest, and the SDK starting by itself before the code of
 * the framework runs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BridgeTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val transport = RecordingTransport()

    @Before fun clean() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        manifest(null)
    }

    @After fun stop() {
        Push.shutdown()
        manifest(null)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun manifest(entries: Map<String, Any>?) {
        val info = shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo!!
        info.metaData = entries?.let { all ->
            Bundle().apply {
                for ((key, value) in all) when (value) {
                    is Int -> putInt(key, value)
                    is Boolean -> putBoolean(key, value)
                    else -> putString(key, value.toString())
                }
            }
        }
    }

    // An address nothing answers at: these tests look at what starts, not at what is sent.
    private val entries = mapOf("pushroute.app_id" to 12345, "pushroute.app_key" to "pk_test", "pushroute.base_url" to "https://push.invalid")

    // The manifest

    @Test fun `initialize reads the manifest, also an id written as a number`() {
        manifest(entries + ("pushroute.token_only_when_allowed" to true))
        assertFalse(Push.isInitialized)
        assertTrue(Push.initialize(app))
        assertTrue(Push.isInitialized)
        assertEquals(Config("12345", "pk_test", "https://push.invalid"), Push.runtime!!.config)
        assertTrue(Push.runtime!!.setup.options.tokenOnlyWhenAllowed)
    }

    @Test fun `without the entries nothing starts, and the log says which is missing`() {
        val lines = CopyOnWriteArrayList<String>()
        Push.setLogLevel(LogLevel.ERROR)
        Push.setLogListener { _, line -> lines += line }
        manifest(mapOf("pushroute.app_id" to "my-app", "pushroute.base_url" to " "))
        assertFalse(Push.initialize(app))
        assertFalse(Push.isInitialized)
        assertEquals(listOf("initialize: the manifest has no pushroute.app_key, pushroute.base_url: nothing was started"), lines)
    }

    @Test fun `a message of the platform starts the SDK from the manifest, and the app's own does not`() {
        manifest(entries)
        assertFalse(Receiver.handle(app, mapOf("their" to "own"), System.currentTimeMillis(), 60))
        assertFalse(Push.isInitialized)
        assertTrue(Receiver.handle(app, message("""{"id":"m1"}"""), System.currentTimeMillis(), 60))
        assertTrue(Push.isInitialized)
    }

    @Test fun `a tap starts the SDK from the manifest`() {
        manifest(entries)
        Robolectric.buildActivity(NotificationOpenActivity::class.java, Intent(app, NotificationOpenActivity::class.java)).create()
        assertTrue(Push.isInitialized)
    }

    @Test fun `without the entries the parts of the SDK start nothing, as before`() {
        assertTrue(Receiver.handle(app, message("""{"id":"m1"}"""), System.currentTimeMillis(), 60))
        Robolectric.buildActivity(NotificationOpenActivity::class.java, Intent(app, NotificationOpenActivity::class.java)).create()
        assertFalse(Push.isInitialized)
    }

    @Test fun `the app's own initialize goes first and wins`() {
        manifest(entries)
        Push.start(app, testConfig, transport, FakePlatform())
        Receiver.handle(app, message("""{"id":"m1"}"""), System.currentTimeMillis(), 60)
        assertEquals(testConfig, Push.runtime!!.config)
    }

    // Who opens the links, with the configuration in the manifest: the SDK is running before the code of the app says it.

    /** Whether a tap on a message with a link opens it by itself. */
    private fun opensTheLink(): Boolean {
        val intent = Intent(app, NotificationOpenActivity::class.java)
            .putExtra(NotificationDrawer.EXTRA_NOTIFICATION, """{"id":"m1","url":"https://example.com/page"}""")
        Robolectric.buildActivity(NotificationOpenActivity::class.java, intent).create()
        return shadowOf(app).nextStartedActivity?.dataString == "https://example.com/page"
    }

    /** What the code of the app says once it runs, with the same app as the manifest. */
    private fun choose(opensLinks: Boolean) =
        Push.initialize(app, "12345", "pk_test", "https://push.invalid", PushOptions(opensLinks = opensLinks))

    private fun kept(opensLinks: Boolean) = eventually("the choice is kept") { Runtime.keptOpensLinks(app) == opensLinks }

    @Test fun `opensLinks given in code counts when the SDK had started from the manifest`() {
        manifest(entries)
        assertTrue(Push.initialize(app))
        assertTrue(opensTheLink())
        choose(opensLinks = false)
        assertFalse(opensTheLink())
        // The manifest says nothing about links, so reading it again changes nothing.
        assertTrue(Push.initialize(app))
        assertFalse(opensTheLink())
        choose(opensLinks = true)
        assertTrue(opensTheLink())
    }

    @Test fun `a tap that starts the app does what the code said the last time`() {
        manifest(entries)
        Push.initialize(app)
        choose(opensLinks = false)
        kept(false)

        // Another process, which the tap starts: from the manifest, and before any code of the app.
        Push.shutdown()
        assertFalse(opensTheLink())
        assertTrue(Push.isInitialized)

        choose(opensLinks = true)
        kept(true)
        Push.shutdown()
        assertTrue(opensTheLink())
    }

    @Test fun `no link opens by itself when the manifest says so, whatever the code says`() {
        manifest(entries + ("pushroute.open_urls" to false))
        Push.initialize(app)
        choose(opensLinks = true)
        assertFalse(opensTheLink())
        Push.shutdown()
        assertFalse(opensTheLink())
    }

    // Callbacks instead of coroutines

    @Test fun `synced answers on the main thread, false before initialize`() {
        val answers = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        Push.synced(1_000) { answers += it to (Looper.myLooper() == Looper.getMainLooper()) }
        eventually("it answers") { idle(); answers.isNotEmpty() }
        assertEquals(listOf(false to true), answers)

        Push.start(app, testConfig, transport, FakePlatform())
        Push.User.joinGroup("g")
        Push.synced { answers += it to (Looper.myLooper() == Looper.getMainLooper()) }
        eventually("it answers") { idle(); answers.size == 2 }
        assertEquals(true to true, answers[1])
        assertTrue("PUT device/groups/g" in transport.calls)
    }

    @Test fun `the device id comes once it is read, also when asked before initialize`() {
        val ids = CopyOnWriteArrayList<String>()
        Push.deviceId { ids += it }
        idle()
        assertEquals(emptyList<String>(), ids)
        Push.start(app, testConfig, transport, FakePlatform())
        eventually("it comes") { idle(); ids.isNotEmpty() }
        assertEquals(Push.deviceId, ids.single())
        assertTrue(Regex("[0-9a-f]{32}").matches(ids.single()))
    }

    @Test fun `the log goes to the listener at the level set, and stops when it is taken away`() {
        val lines = CopyOnWriteArrayList<Pair<LogLevel, String>>()
        Push.setLogListener { level, line -> lines += level to line }
        Push.setLogLevel(LogLevel.WARN)
        PushLog.warn("one")
        PushLog.debug("not at this level")
        Push.setLogListener { _, _ -> error("the app's own bug") }
        PushLog.warn("a listener that throws takes nothing with it")
        Push.setLogListener(null)
        PushLog.warn("two")
        assertEquals(listOf(LogLevel.WARN to "one"), lines)
    }

    // The settings

    @Test fun `opens the settings of the notifications of the app`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertTrue(Push.Notifications.openSettings(activity))
        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, opened.action)
        assertEquals(app.packageName, opened.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertEquals(0, opened.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Config(sdk = [25])
    @Test fun `before Android 8, the settings of the app, from any context`() {
        assertTrue(Push.Notifications.openSettings(app))
        val opened = shadowOf(app).nextStartedActivity
        assertNotNull(opened)
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened.action)
        assertEquals("package:" + app.packageName, opened.dataString)
        assertTrue(opened.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test fun `a new token given with the token is the same as without`() {
        val platform = FakePlatform()
        Push.start(app, testConfig, transport, platform)
        assertTrue(kotlinx.coroutines.runBlocking { Push.synced() })
        // The SDK asks Firebase: what it is given here does not count.
        platform.token = "token-2"
        PushFcm.onNewToken("another")
        eventually("the new one goes up") { transport.bodies.any { "token-2" in it } }
        platform.token = "token-3"
        PushFcm.onNewToken()
        eventually("and the next") { transport.bodies.any { "token-3" in it } }
        assertFalse(transport.bodies.any { "another" in it })
    }
}
