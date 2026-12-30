package pushroute

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Looper
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val transport = RecordingTransport()
    private val folder get() = File(app.noBackupFilesDir, "pushroute")

    @Before fun clean() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
    }

    @After fun stop() = Push.shutdown()

    private fun start() = Push.start(app, testConfig, transport, FakePlatform())

    @Test fun `what is asked for before initialize is done after it, in order`() {
        assertNull(Push.deviceId)
        assertEquals(emptyMap<String, TagValue>(), Push.User.tags)
        Push.User.addTag("plan", "pro")
        Push.User.addTag("level", 3)
        Push.User.addTag("paid", true)
        Push.User.addTag("likes", listOf("a", "b"))
        Push.User.joinGroup("offers")
        Push.User.setLanguage("pt-BR")
        Push.login("user-1", "proof-1")
        start()

        eventually("everything goes up") { "PUT device/user" in transport.calls }
        assertEquals(listOf("PUT device", "PATCH device/tags", "PUT device/groups/offers", "PUT device/user"), transport.calls.distinct())
        assertTrue(""""language":"pt-BR"""" in transport.bodies.last { it.contains("platform") })
        // In one call or in several, depending on how fast the first one left.
        val sent = transport.bodies.filterIndexed { at, _ -> transport.calls[at] == "PATCH device/tags" }.joinToString()
        for (tag in listOf(""""plan":"pro"""", """"level":3""", """"paid":true""", """"likes":["a","b"]""")) assertTrue(tag, tag in sent)
        assertEquals(TagValue.TextList(listOf("a", "b")), Push.User.tags["likes"])
        assertEquals("""{"user":"user-1","proof":"proof-1"}""", transport.bodies[transport.calls.indexOf("PUT device/user")])
        assertEquals(TagValue.Number(3.0), Push.User.tags["level"])
        assertEquals(setOf("offers"), Push.User.groups)
        assertEquals("user-1", Push.User.id)
        assertTrue(Regex("[0-9a-f]{32}").matches(Push.deviceId!!))
    }

    @Test fun `a second initialize changes nothing`() {
        start()
        eventually("the device registers") { Push.deviceId != null }
        val first = Push.runtime
        start()
        Push.initialize(app, "another", "pk_other", "https://other.test")
        assertTrue(first === Push.runtime)
    }

    @Test fun `a tag that cannot be one is left out, and the rest go`() {
        start()
        Push.User.addTags(mapOf("ok" to "yes", "bad" to listOf(1, 2), "worse" to Double.NaN, "typed" to TagValue.Bool(false)))
        eventually("the tags go up") { "PATCH device/tags" in transport.calls }
        assertEquals("""{"set":{"ok":"yes","typed":false}}""", transport.bodies[transport.calls.indexOf("PATCH device/tags")])
    }

    @Test fun `tags and groups can be taken back, and the person's switch reaches the server`() {
        start()
        Push.User.addTag("a", "1")
        Push.User.joinGroup("g")
        eventually("they go up") { "PUT device/groups/g" in transport.calls }
        Push.User.removeTags(listOf("a"))
        Push.User.leaveGroup("g")
        Push.optOut()
        eventually("the opt-out goes up") { transport.bodies.any { """"allowed":false""" in it } }
        eventually("the group goes too") { "DELETE device/groups/g" in transport.calls }
        assertEquals(emptyMap<String, TagValue>(), Push.User.tags)
        Push.optIn()
        eventually("the opt-in goes up") { """"allowed":true""" in transport.bodies.last { it.contains("platform") } }
        Push.logout()
    }

    @Test fun `erasing asks the server and leaves a new identity`() {
        start()
        eventually("the device registers") { Push.deviceId != null && "PUT device" in transport.calls }
        val old = Push.deviceId
        Push.User.addTag("a", "1")
        Push.eraseData()
        eventually("the device is erased") { "DELETE device" in transport.calls && Push.deviceId != old }
        assertEquals(emptyMap<String, TagValue>(), Push.User.tags)
    }

    @Test fun `the identity is kept outside the backups, and the secret apart from the rest`() {
        start()
        eventually("the device registers") { "PUT device" in transport.calls }
        eventually("the state is written") { File(folder, "state.json").exists() }
        assertTrue(folder.path.startsWith(app.noBackupFilesDir.path))
        val secret = KeystoreSecretStore(File(folder, "secret")).read()!!
        assertEquals(64, secret.length)
        assertFalse(secret in File(folder, "state.json").readText())
    }

    @Test fun `the secret store reads what it wrote, and nothing else`() {
        val file = File(app.noBackupFilesDir, "test/secret")
        val store = KeystoreSecretStore(file)
        assertNull(store.read())
        store.write("s".repeat(64))
        assertEquals("s".repeat(64), KeystoreSecretStore(file).read())
        // These tests have no keystore, which is the fallback: the file says which of the two it is.
        assertTrue(file.readText().startsWith("p1:"))
        for (broken in listOf("", "p1:", "k1:", "k1:AAAA", "k1:AAAA:BBBB", "k1:!!:??", "something else")) {
            file.writeText(broken)
            assertNull(broken, store.read())
        }
    }

    @Test fun `a keystore that fails for a moment does not cost the identity`() {
        val file = File(app.noBackupFilesDir, "test/secret")
        KeystoreSecretStore(file, FakeSealer).write("s".repeat(64))
        var failures = 1
        val busy = object : Sealer {
            override fun seal(text: String): String? = FakeSealer.seal(text)
            override fun open(sealed: String): String? = if (failures-- > 0) null else FakeSealer.open(sealed)
        }
        assertEquals("s".repeat(64), KeystoreSecretStore(file, busy).read())
        failures = Int.MAX_VALUE
        assertNull(KeystoreSecretStore(file, busy).read())
    }

    // What the server has confirmed

    private fun synced(wait: Long = 5_000) = runBlocking { Push.synced(wait) }

    @Test fun `waits for what was asked for before, and tells the state as it changes`() {
        assertFalse(synced())
        assertEquals(PushState.UNKNOWN, Push.state.value)
        val states = ArrayList<PushState>()
        val listener = StateListener { states += it }
        Push.addStateListener(listener)
        idle()
        Push.addStateListener { error("the app's own bug") }
        start()
        Push.User.joinGroup("g")
        assertTrue(synced())
        assertTrue("PUT device/groups/g" in transport.calls)
        eventually("the state shows") { Push.state.value.let { it.isRegistered && it.isTokenRegistered && it.pendingChanges == 0 } }
        eventually("the listener hears it") { idle(); states.lastOrNull() == Push.state.value }
        assertEquals(PushState.UNKNOWN, states.first())

        Push.removeStateListener(listener)
        val heard = states.size
        transport.offline = true
        Push.User.joinGroup("h")
        assertFalse(synced(200))
        eventually("it waits") { Push.state.value.pendingChanges == 1 }
        idle()
        assertEquals(heard, states.size)
        transport.offline = false
        assertTrue(synced())
    }

    @Test fun `of changes made at once on several threads, a listener ends with the newest state`() {
        start()
        assertTrue(synced())
        val states = ArrayList<PushState>()
        Push.addStateListener { states += it }
        transport.offline = true
        repeat(30) { round ->
            val threads = List(4) { n -> Thread { Push.User.addTag("t$n", "$round") } }
            threads.forEach(Thread::start)
            threads.forEach(Thread::join)
            // Whatever the engine still says comes after; then nothing changes.
            Thread.sleep(20)
            idle()
            assertEquals("round $round", Push.state.value, states.last())
        }
    }

    @Test fun `a refused change is told, also to a listener that came later`() {
        start()
        transport.refusesTags = true
        Push.User.addTag("a", "1")
        assertFalse(synced())
        idle()
        val refused = ArrayList<RefusedChange>()
        Push.addRefusalListener { refused += it }
        idle()
        assertEquals(listOf("TAGS 400 invalid [a]"), refused.map { "${it.kind} ${it.status} ${it.code} ${it.names}" })
        Push.User.addTag("b", "1")
        assertFalse(synced())
        idle()
        assertEquals(2, refused.size)
        // Undone, there is nothing left to confirm.
        transport.refusesTags = false
        Push.User.removeTags(listOf("a", "b"))
        assertTrue(synced())
    }

    @Test fun `gives back the switch and the language it was told`() {
        assertTrue(Push.isOptedIn)
        start()
        assertNull(Push.User.language)
        Push.User.setLanguage("es-MX")
        Push.optOut()
        assertTrue(synced())
        assertFalse(Push.isOptedIn)
        assertEquals("es-MX", Push.User.language)
    }

    @Test fun `refresh tells the server the answer to the app's own question, and then the token`() {
        val platform = FakePlatform().apply { allowed = false }
        Push.start(app, testConfig, transport, platform, PushOptions(tokenOnlyWhenAllowed = true))
        assertTrue(synced())
        assertFalse(transport.bodies.any { "token-1" in it })
        assertFalse(Push.state.value.isTokenRegistered)
        platform.allowed = true
        Push.refresh()
        eventually("the token goes up") { transport.bodies.any { "token-1" in it && """"allowed":true""" in it } }
    }

    @Test fun `an app that draws by itself counts by itself`() {
        start()
        // A device the server does not know yet has received nothing.
        assertTrue(synced())
        Push.Notifications.countArrival(PushNotification.parse(message("""{"id":"m1","receipt":true}"""))!!)
        Push.Notifications.countArrival(PushNotification.parse(message("""{"id":"m2"}"""))!!)
        Push.Notifications.countOpening("m1")
        assertTrue(synced())
        eventually("both are counted") { transport.calls.containsAll(listOf("POST messages/m1/received", "POST messages/m1/opened")) }
        assertFalse("POST messages/m2/received" in transport.calls)
    }

    // The permission

    private fun activity(): Activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun `allowed already, nothing is asked`() {
        start()
        assertTrue(Push.Notifications.permission)
        val answers = ArrayList<Boolean>()
        val activity = activity()
        Push.Notifications.requestPermission(activity) { answers += it }
        idle()
        assertEquals(listOf(true), answers)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun `asks the system once, and answers everybody who asked`() {
        val platform = FakePlatform().apply { allowed = false }
        Push.start(app, testConfig, transport, platform)
        assertTrue(synced())
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(Push.Notifications.permission)
        val answers = ArrayList<Boolean>()
        val activity = activity()
        Push.Notifications.requestPermission(activity) { answers += it }
        Push.Notifications.requestPermission(activity) { answers += it }
        assertEquals(PermissionActivity::class.java.name, shadowOf(activity).nextStartedActivity.component!!.className)
        assertNull(shadowOf(activity).nextStartedActivity)

        val question = Robolectric.buildActivity(PermissionActivity::class.java).create()
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), shadowOf(question.get()).lastRequestedPermission.requestedPermissions.toList())
        idle()
        assertEquals(emptyList<Boolean>(), answers)

        shadowOf(manager).setNotificationsEnabled(true)
        platform.allowed = true
        question.get().onRequestPermissionsResult(1, arrayOf(Manifest.permission.POST_NOTIFICATIONS), intArrayOf(PackageManager.PERMISSION_GRANTED))
        idle()
        assertEquals(listOf(true, true), answers)
        assertTrue(question.get().isFinishing)
        // The answer changes what the server is told.
        eventually("the device registers again") { transport.bodies.any { """"allowed":true""" in it } }
    }

    @Test fun `a question the system never showed does not stop the next one`() {
        start()
        shadowOf(manager).setNotificationsEnabled(false)
        val answers = ArrayList<Boolean>()
        val activity = activity()
        // The app was away: the system starts no screen, and says nothing.
        Push.Notifications.requestPermission(activity) { answers += it }
        assertNotNull(shadowOf(activity).nextStartedActivity)
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        Push.Notifications.requestPermission(activity) { answers += it }
        assertNotNull("it is asked again", shadowOf(activity).nextStartedActivity)

        val question = Robolectric.buildActivity(PermissionActivity::class.java).create()
        // The system's own screen, which this one opens.
        shadowOf(activity).nextStartedActivity
        shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
        Push.Notifications.requestPermission(activity) { answers += it }
        assertNull("one question on the screen", shadowOf(activity).nextStartedActivity)
        question.get().finish()
        question.destroy()
        idle()
        assertEquals(listOf(false, false, false), answers)
    }

    @Test fun `a no is a no, also when the question is closed some other way`() {
        start()
        shadowOf(manager).setNotificationsEnabled(false)
        val answers = ArrayList<Boolean>()
        Push.Notifications.requestPermission(activity()) { answers += it }
        val question = Robolectric.buildActivity(PermissionActivity::class.java).create()
        question.get().finish()
        question.destroy()
        idle()
        assertEquals(listOf(false), answers)
    }

    @Config(sdk = [31])
    @Test fun `before Android 13 there is no question to show`() {
        start()
        shadowOf(manager).setNotificationsEnabled(false)
        val answers = ArrayList<Boolean>()
        val activity = activity()
        Push.Notifications.requestPermission(activity) { answers += it }
        idle()
        assertEquals(listOf(false), answers)
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
