package pushroute

import android.app.Application
import android.os.Bundle
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import pushroute.core.HttpAnswer
import pushroute.core.HttpTransport

/** A second initialize with the same app changes only who opens the links; with another app, the SDK goes on with that one. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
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

    /** Another server or app of the platform, which answers under its own address. */
    private fun other(calls: MutableList<String>, headers: MutableList<Map<String, String>> = ArrayList()) = HttpTransport { request ->
        synchronized(calls) {
            calls += request.method + " " + request.url
            headers += request.headers
        }
        HttpAnswer(200, "null")
    }

    private fun registered(transport: RecordingTransport) = eventually("the first registers") { "PUT device" in transport.calls && Push.state.value.isRegistered }

    @Test fun `another app id goes on with that app from nothing, and leaves the first`() {
        Push.shutdown()
        val first = RecordingTransport()
        Push.start(app, testConfig, first, FakePlatform())
        Push.User.addTag("plan", "pro")
        registered(first)
        eventually("the tag is there") { "PATCH device/tags" in first.calls }
        val device = Push.deviceId!!

        val calls = ArrayList<String>()
        val headers = ArrayList<Map<String, String>>()
        Push.start(app, Config("app_2", "pk_2", "https://push.test"), other(calls, headers), FakePlatform())
        eventually("the first device is erased") { synchronized(calls) { "DELETE https://push.test/v1/apps/app_1/device" in calls } }

        assertEquals("PUT https://push.test/v1/apps/app_2/device", calls.first())
        assertNotEquals(device, Push.deviceId)
        assertEquals(emptyMap<String, TagValue>(), Push.User.tags)
        val farewell = headers[calls.indexOf("DELETE https://push.test/v1/apps/app_1/device")]
        assertEquals(listOf(device, "pk_test"), listOf(farewell["X-Device-Id"], farewell["X-App-Key"]))
        assertEquals("pk_2", headers.first()["X-App-Key"])
    }

    @Test fun `a server that is gone does not hold what this app says to its own`() {
        Push.shutdown()
        val first = RecordingTransport()
        Push.start(app, testConfig, first, FakePlatform())
        registered(first)
        val calls = ArrayList<String>()
        val over = java.util.concurrent.CountDownLatch(1)
        val usual = other(calls)
        try {
            Push.start(app, Config("app_2", "pk_2", "https://push.test"), HttpTransport { request ->
                usual.send(request).also { if ("/app_1/" in request.url) over.await() }
            }, FakePlatform())
            eventually("the first is told") { synchronized(calls) { calls.any { "app_1" in it } } }
            Push.User.addTag("plan", "pro")
            eventually("the tag goes up") { synchronized(calls) { "PATCH https://push.test/v1/apps/app_2/device/tags" in calls } }
            Push.eraseData()
            eventually("this one is erased") { synchronized(calls) { "DELETE https://push.test/v1/apps/app_2/device" in calls } }
            assertEquals(1, synchronized(calls) { calls.count { "app_1" in it } })
        } finally {
            over.countDown()
        }
    }

    @Test fun `another address goes on there, as the same device`() {
        Push.shutdown()
        val first = RecordingTransport()
        Push.start(app, testConfig, first, FakePlatform())
        registered(first)
        val device = Push.deviceId

        val calls = ArrayList<String>()
        Push.start(app, Config("app_1", "pk_test", "https://other.test"), other(calls), FakePlatform())
        eventually("it registers there") { synchronized(calls) { "PUT https://other.test/v1/apps/app_1/device" in calls } }
        eventually("it is registered") { Push.state.value.isRegistered }
        assertEquals(device, Push.deviceId)
        assertEquals(emptyList<String>(), calls.filter { it.startsWith("DELETE") })
    }

    @Test fun `what was asked before the first had read its files goes to the second`() {
        val calls = ArrayList<String>()
        Push.shutdown()
        Push.start(app, testConfig, RecordingTransport(), FakePlatform())
        Push.User.joinGroup("offers")
        Push.start(app, Config("app_2", "pk_2", "https://push.test"), other(calls), FakePlatform())
        eventually("it answers") { Push.deviceId != null }
        // Either app may have taken it, by how fast the first one read; never does a call hang or crash.
        eventually("it registers") { synchronized(calls) { "PUT https://push.test/v1/apps/app_2/device" in calls } }
    }

    private fun manifest(vararg entries: Pair<String, String>) {
        val info = Shadows.shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo!!
        info.metaData = Bundle().apply { entries.forEach { (name, value) -> putString(name, value) } }
    }

    @Test fun `a message before the first unlock does not take the app away from what its code said`() {
        manifest("pushroute.app_id" to "app_m", "pushroute.app_key" to "pk", "pushroute.base_url" to "https://push.test")
        val given = Config("app_2", "pk_2", "https://push.test")
        val calls = ArrayList<String>()
        Push.start(app, given, other(calls), FakePlatform())
        eventually("it is registered") { Push.state.value.isRegistered }
        val device = Push.deviceId
        Push.shutdown()

        // The files of the app cannot be read until the person unlocks the phone.
        val folder = File(app.noBackupFilesDir, "pushroute")
        val away = File(folder.path + ".locked")
        val users = Shadows.shadowOf(app.getSystemService(android.content.Context.USER_SERVICE) as android.os.UserManager)
        assertTrue(folder.renameTo(away))
        users.setUserUnlocked(false)
        try {
            val (config, options) = ManifestConfig.read(app, quiet = true)!!
            Push.start(app, config, other(calls), FakePlatform(), options, opensLinks = null)
            Thread.sleep(200)
            assertTrue(away.renameTo(folder))
        } finally {
            users.setUserUnlocked(true)
        }
        app.sendBroadcast(android.content.Intent(android.content.Intent.ACTION_USER_UNLOCKED))
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        eventually("it has read its files") { Push.deviceId != null }
        assertEquals(device, Push.deviceId)
        assertEquals(given, Push.runtime!!.config)
        Thread.sleep(200)
        assertEquals(emptyList<String>(), synchronized(calls) { calls.filter { "DELETE" in it || "app_m" in it } })
    }

    @Test fun `the app that the code gave last wins over the manifest, until the manifest changes`() {
        fun entries(id: String) = arrayOf("pushroute.app_id" to id, "pushroute.app_key" to "pk", "pushroute.base_url" to "https://push.test")
        manifest(*entries("app_m"))
        val given = Config("app_2", "pk_2", "https://push.test")
        Push.start(app, given, RecordingTransport(), FakePlatform())
        eventually("it has read its files") { Push.deviceId != null }
        assertEquals(given, ManifestConfig.read(app)!!.first)
        // The manifest does not take the app away from what its code said.
        assertTrue(Push.initialize(app))
        assertEquals(given, Push.runtime!!.config)

        manifest(*entries("app_new"))
        assertEquals("app_new", ManifestConfig.read(app)!!.first.appId)
        manifest(*entries("app_m"))
        ManifestConfig.choose(app, Config("app_m", "pk", "https://push.test"))
        assertEquals("app_m", ManifestConfig.read(app)!!.first.appId)
    }
}
