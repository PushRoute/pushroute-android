package pushroute

import android.app.Application
import android.os.Bundle
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import pushroute.core.HttpAnswer
import pushroute.core.HttpRequest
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
        assertEquals(false, Push.runtime!!.setup.options.tokenOnlyWhenAllowed)
        assertEquals(false, Push.runtime!!.opensLinks)
    }

    /** Another server or app of the platform, which answers under its own address. */
    private fun other(calls: MutableList<String>, headers: MutableList<Map<String, String>> = ArrayList()) = HttpTransport { request ->
        synchronized(calls) {
            calls += request.method + " " + request.url
            headers += request.headers
        }
        if (isQuestion(request)) HttpAnswer(404, """{"code":"unknown_device"}""") else HttpAnswer(200, "null")
    }

    /** Whether the server has the app, as a device that it never saw. */
    private fun isQuestion(request: HttpRequest) = request.method == "GET" && request.url.endsWith("/device")

    private fun registered(transport: RecordingTransport) = eventually("the first registers") { "PUT device" in transport.calls && Push.state.value.isRegistered }

    @Test fun `another app id goes on with that app from nothing, and leaves the first`() {
        fromNothing()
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

        assertEquals(listOf("GET", "PUT").map { "$it https://push.test/v1/apps/app_2/device" }, calls.take(2))
        assertNotEquals(device, Push.deviceId)
        eventually("nothing is left of it") { Push.User.tags.isEmpty() }
        val farewell = headers[calls.indexOf("DELETE https://push.test/v1/apps/app_1/device")]
        assertEquals(listOf(device, "pk_test"), listOf(farewell["X-Device-Id"], farewell["X-App-Key"]))
        assertEquals("pk_2", headers.first()["X-App-Key"])
    }

    @Test fun `a server that is gone does not hold what this app says to its own`() {
        fromNothing()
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
        fromNothing()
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
        eventually("it is of that one") { Push.runtime!!.config == given && ManifestConfig.lastOf(app) == given }
        // The manifest does not take the app away from what its code said.
        assertTrue(Push.initialize(app))
        assertEquals(given, Push.runtime!!.config)

        manifest(*entries("app_new"))
        assertEquals("app_new", ManifestConfig.lastOf(app)!!.appId)
        manifest(*entries("app_m"))
        ManifestConfig.choose(app, Config("app_m", "pk", "https://push.test"))
        assertEquals("app_m", ManifestConfig.lastOf(app)!!.appId)
    }

    // What 0.6.0 leaves: it ignored a second app id, key or address, with a warning.

    /** The platform, with some apps and their keys. */
    private class Platform(vararg val apps: Pair<String, String>) : HttpTransport {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val bodies = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var offline = false
        override fun send(request: HttpRequest): HttpAnswer {
            if (offline) throw java.io.IOException("no connection")
            val (app, path) = request.url.substringAfter("/v1/apps/").split("/", limit = 2)
            calls += "${request.method} $app/$path"
            bodies += request.body.orEmpty()
            val key = apps.toMap()[app] ?: return HttpAnswer(404, """{"code":"unknown_app"}""")
            if (request.headers["X-App-Key"] != key) return HttpAnswer(401, """{"code":"bad_app_key"}""")
            return if (request.method == "GET" && path == "device") HttpAnswer(404, """{"code":"unknown_device"}""") else HttpAnswer(200, "null")
        }
        fun of(app: String) = calls.filter { " $app/" in it }
    }

    private val real = Config("app_1", "pk_test", "https://push.test")
    private lateinit var device: String

    /** The app of the manifest, which has worked for months with a tag, a group and a person. */
    /** The process ends, with all that it was writing written. */
    private fun ends() {
        val last = Push.runtime ?: return
        Push.shutdown()
        kotlinx.coroutines.runBlocking { last.scope.coroutineContext[kotlinx.coroutines.Job]!!.join() }
        last.engine?.close()
    }

    /** As on a phone that never had the app: what `start` registered may be written by now, and a phone does not say the same twice in a day. */
    private fun fromNothing() {
        ends()
        File(app.noBackupFilesDir, "pushroute").deleteRecursively()
    }

    private fun worked() {
        fromNothing()
        manifest("pushroute.app_id" to real.appId, "pushroute.app_key" to real.appKey, "pushroute.base_url" to real.baseUrl)
        val platform = Platform("app_1" to "pk_test")
        Push.start(app, real, platform, FakePlatform(), opensLinks = null)
        Push.User.addTag("plan", "pro")
        Push.User.joinGroup("offers")
        Push.login("user-1", "proof")
        eventually("it is all there") { Push.state.value.let { it.isRegistered && it.pendingChanges == 0 && it.login == LoginStatus.LOGGED_IN } }
        device = Push.deviceId!!
        ends()
        val state = File(app.noBackupFilesDir, "pushroute/state.json")
        state.writeText(state.readText().replace(""","appKey":"pk_test"""", "").replace(""","known":true""", ""))
        assertFalse("appKey" in state.readText() || "known" in state.readText())
    }

    private fun asItWas() {
        eventually("it is the one of before") { Push.runtime!!.config == real && Push.state.value.isRegistered }
        assertEquals(device, Push.deviceId)
        assertEquals(mapOf("plan" to TagValue.Text("pro")), Push.User.tags)
        assertEquals(setOf("offers"), Push.User.groups)
        assertEquals("user-1", Push.User.id)
    }

    /** As React Native and Flutter do it: the SDK starts from the manifest, and the code of the app comes later. Or it comes first. */
    private fun starts(platform: Platform, given: Config, manifestFirst: Boolean) {
        ends()
        if (manifestFirst) {
            Push.start(app, real, platform, FakePlatform(), opensLinks = null)
            eventually("it has read its files") { Push.deviceId != null }
        }
        Push.start(app, given, platform, FakePlatform())
    }

    private val both = listOf(true, false)

    @Test fun `after 0_6_0, a second app that exists takes the phone`() = both.forEach { manifestFirst ->
        worked()
        val platform = Platform("app_1" to "pk_test", "app_2" to "pk_2")
        starts(platform, Config("app_2", "pk_2", "https://push.test"), manifestFirst)
        Push.login("user-2", "proof-2")
        eventually("the first is told") { "DELETE app_1/device" in platform.calls }
        assertTrue(platform.calls.indexOf("PUT app_2/device") in 0 until platform.calls.indexOf("DELETE app_1/device"))
        assertNotEquals(device, Push.deviceId)
        eventually("the person is of the second") { Push.User.id == "user-2" }
        assertFalse("PUT app_1/device/user" in platform.calls)
        assertEquals("app_2", ManifestConfig.lastOf(app)!!.appId)
        ManifestConfig.forget(app)
    }

    @Test fun `after 0_6_0, a second app that nobody has leaves the phone as it was`() = both.forEach { manifestFirst ->
        worked()
        val platform = Platform("app_1" to "pk_test")
        starts(platform, Config("app_2", "pk_2", "https://push.test"), manifestFirst)
        // What the app asks for while the server is asked, as at each start.
        Push.User.addTag("level", 7)
        eventually("the tag goes to the one of before") { "PATCH app_1/device/tags" in platform.calls }
        assertEquals(device, Push.deviceId)
        assertEquals("user-1", Push.User.id)
        assertEquals(setOf("plan", "level"), Push.User.tags.keys)
        assertFalse("DELETE app_1/device" in platform.calls)
        assertEquals(listOf("GET app_2/device"), platform.of("app_2"))
        eventually("the log says it") { synchronized(lines) { lines.any { "knows no app with this id" in it && "app_2" in it } } }
        // A message starts the app with the one that is good.
        assertEquals(real, ManifestConfig.lastOf(app))
        // The same again asks nobody.
        Push.start(app, Config("app_2", "pk_2", "https://push.test/"), platform, FakePlatform())
        Thread.sleep(100)
        assertEquals(1, platform.of("app_2").size)
    }

    @Test fun `after 0_6_0, a wrong key leaves the one that works`() = both.forEach { manifestFirst ->
        worked()
        val platform = Platform("app_1" to "pk_test")
        starts(platform, real.copy(appKey = "pk_wrong"), manifestFirst)
        eventually("the log says it") { synchronized(lines) { lines.any { "refused the app key" in it } } }
        asItWas()
        Push.User.addTag("plan", "max")
        eventually("it still talks to its server") { "PATCH app_1/device/tags" in platform.calls }
        assertEquals(real, ManifestConfig.lastOf(app))
        synchronized(lines) { lines.clear() }
    }

    @Test fun `after 0_6_0, with no connection the phone stays where it is, and moves when there is one`() = both.forEach { manifestFirst ->
        worked()
        val platform = Platform("app_1" to "pk_test", "app_2" to "pk_2").apply { offline = true }
        val given = Config("app_2", "pk_2", "https://push.test")
        starts(platform, given, manifestFirst)
        Push.User.joinGroup("news")
        eventually("it goes on") { "news" in Push.User.groups }
        assertEquals(device, Push.deviceId)
        assertEquals("user-1", Push.User.id)
        assertEquals(real, ManifestConfig.lastOf(app))

        platform.offline = false
        Push.start(app, given, platform, FakePlatform())
        eventually("it is of the second") { Push.runtime!!.config == given && Push.state.value.isRegistered }
        assertNotEquals(device, Push.deviceId)
        eventually("the first is told") { "DELETE app_1/device" in platform.calls }
        ManifestConfig.forget(app)
    }

    @Test fun `an erase just before, or while the other server is asked, is not lost`() {
        // Another key that is good: the same device, so nothing else would erase it.
        for (isBefore in both) {
            worked()
            val platform = Platform("app_1" to "pk_new")
            Push.start(app, real, Platform("app_1" to "pk_test").apply { offline = true }, FakePlatform(), opensLinks = null)
            eventually("it has read its files") { Push.deviceId != null }
            if (isBefore) Push.eraseData()
            Push.start(app, real.copy(appKey = "pk_new"), platform, FakePlatform())
            if (!isBefore) Push.eraseData()
            eventually("it is erased") { "DELETE app_1/device" in platform.calls }
            eventually("nothing is left") { Push.User.id == null && Push.User.tags.isEmpty() && Push.state.value.pendingChanges == 0 }
            ManifestConfig.forget(app)
        }
    }

    @Test fun `an app that no server ever took the phone for is not kept`() {
        fromNothing()
        manifest("pushroute.app_id" to "app_1", "pushroute.app_key" to "pk_test", "pushroute.base_url" to "https://push.test")
        val platform = Platform("app_1" to "pk_test")
        Push.start(app, Config("app_2", "pk_2", "https://push.test"), platform, FakePlatform())
        eventually("it is refused") { "PUT app_2/device" in platform.calls && ManifestConfig.lastOf(app) == real }
    }

    /** The listener of the log is code of the app, which may wait for another thread that calls the SDK. */
    @Test fun `no line of the log is written while the SDK is held`() {
        worked()
        val platform = Platform("app_1" to "pk_test", "app_3" to "pk_3")
        Push.start(app, real, platform, FakePlatform(), opensLinks = null)
        asItWas()
        val said = java.util.concurrent.CopyOnWriteArrayList<String>()
        val held = java.util.concurrent.CopyOnWriteArrayList<String>()
        Push.setLogLevel(LogLevel.INFO)
        PushLog.sink = { _, line ->
            if (line.startsWith("initialize")) {
                val other = kotlin.concurrent.thread { Push.User.addTag("seen", "yes") }
                other.join(3_000)
                if (other.isAlive) held += line
                said += line
            }
        }
        fun says(what: String) = eventually(what) { said.any { what in it } }
        Push.start(app, real, platform, FakePlatform(), PushOptions(tokenOnlyWhenAllowed = true), opensLinks = null)
        says("with other options")
        Push.start(app, Config("app_2", "pk_2", "https://push.test"), platform, FakePlatform())
        says("knows no app with this id")
        platform.offline = true
        val third = Config("app_3", "pk_3", "https://push.test")
        Push.start(app, third, platform, FakePlatform())
        says("did not answer")
        platform.offline = false
        Push.start(app, third, platform, FakePlatform())
        says("going on with those")
        assertEquals(emptyList<String>(), held)
        ManifestConfig.forget(app)
    }

    @Test fun `a slash at the end is not another address`() {
        Push.start(app, testConfig.copy(baseUrl = testConfig.baseUrl + "/"), RecordingTransport(), FakePlatform(), PushOptions(opensLinks = true))
        val now = Push.runtime
        Push.start(app, testConfig, RecordingTransport(), FakePlatform(), PushOptions(opensLinks = true))
        assertTrue(now === Push.runtime)
    }
}
