package pushroute

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.net.HttpURLConnection
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import pushroute.core.UrlConnectionTransport

/**
 * What a person does with an app, from the first launch until they are erased, against a real server, and what the server
 * has of them after each step. See [LiveServerTest] for how to run it. `RealServerJourneyTests` of iOS takes the same steps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JourneyTest {
    private val server = System.getenv("PUSH_SERVER").orEmpty().trimEnd('/')
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val platform = LivePlatform()
    private lateinit var backend: Backend

    @Before fun begin() {
        assumeTrue("no server is named", server.isNotEmpty())
        allowPatch()
        Push.shutdown()
        ShadowDialog.reset()
        Push.Notifications.sealer = FakeSealer
        backend = Backend(server)
    }

    @After fun stop() {
        if (server.isEmpty()) return
        Push.eraseData()
        runBlocking { Push.synced(10_000) }
        Push.shutdown()
        Push.Notifications.sealer = KeystoreSealer
    }

    /** The client of the desktop does not know PATCH, and Android's does: one it has no use for gives its place. */
    private fun allowPatch() {
        @Suppress("UNCHECKED_CAST")
        val methods = HttpURLConnection::class.java.getDeclaredField("methods").apply { isAccessible = true }.get(null) as Array<String>
        methods[methods.indexOf("TRACE").takeIf { it >= 0 } ?: return] = "PATCH"
    }

    /** As the app's backend makes it: ES256, with the login key the server gave once. */
    private fun proof(user: String, seconds: Long = 600): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        fun part(value: JSONObject) = encoder.encodeToString(value.toString().toByteArray())
        val claims = JSONObject().put("sub", user).put("aud", backend.appId).put("exp", System.currentTimeMillis() / 1_000 + seconds)
        val text = part(JSONObject().put("alg", "ES256").put("typ", "JWT")) + "." + part(claims)
        val der = Base64.getMimeDecoder().decode(backend.loginKey.lines().filterNot { it.startsWith("-----") }.joinToString(""))
        val signature = Signature.getInstance("SHA256withECDSAinP1363Format", "SunEC").apply {
            initSign(KeyFactory.getInstance("EC", "SunEC").generatePrivate(PKCS8EncodedKeySpec(der)))
            update(text.toByteArray())
        }
        return text + "." + encoder.encodeToString(signature.sign())
    }

    private fun launch() {
        Push.shutdown()
        Push.start(app, backend.config, UrlConnectionTransport(), platform)
    }

    private fun synced() = runBlocking { Push.synced(15_000) }
    private fun assertSynced() = assertTrue("synced", synced())
    private fun device() = backend.device(Push.deviceId!!)
    private fun JSONObject.orNull(name: String): String? = if (isNull(name)) null else getString(name)
    private fun devices(user: String): List<String> =
        backend.kept("/users/$user")?.getJSONArray("devices")?.let { all -> (0 until all.length()).map { all.getJSONObject(it).getString("id") } }.orEmpty()
    private fun to(user: String) = JSONObject().put("users", JSONArray().put(user))

    @Test fun `from the first launch until the person is erased`() {
        val user = "ana-" + UUID.randomUUID()

        // 1. The first launch: nobody was asked anything.
        platform.allowed = false
        launch()
        assertSynced()
        assertFalse(device().getBoolean("allowed"))
        assertNull(device().orNull("user"))

        // 2. They log in, choose, and allow notifications.
        Push.login(user, proof(user))
        Push.User.addTags(mapOf("plan" to "pro", "name" to "Ana", "age" to 31))
        Push.User.joinGroup("offers")
        platform.allowed = true
        Push.refresh()
        assertSynced()
        val known = device()
        assertTrue(known.getBoolean("allowed") && known.getBoolean("hasToken"))
        assertEquals(user, known.getString("user"))
        val tags = known.getJSONObject("tags")
        assertEquals(mapOf("plan" to "pro", "name" to "Ana", "age" to 31), tags.keys().asSequence().associateWith { name -> tags.get(name).let { if (it is Number) it.toInt() else it } })
        assertEquals("""["offers"]""", known.getJSONArray("groups").toString())
        assertEquals(listOf(Push.deviceId), devices(user))

        // 3. A message for the person arrives, is drawn, and is opened.
        val (message, pushes) = backend.sendTo(to(user), Backend.content("Hi", "there").put("data", JSONObject().put("order", "7")))
        assertTrue(Receiver.handle(app, pushes.single(), System.currentTimeMillis(), 600))
        val drawn = shadowOf(manager).getNotification(message, NotificationDrawer.ID)!!
        val clicks = ArrayList<ClickEvent>()
        Push.Notifications.addClickListener { clicks += it }
        Robolectric.buildActivity(NotificationOpenActivity::class.java, shadowOf(drawn.contentIntent).savedIntent).create()
        Push.trackOutcome("purchase", 9.5, "order-7")
        assertSynced()
        assertEquals(listOf(mapOf("order" to "7")), clicks.map { it.data })
        eventually("it is counted") { backend.message(message).let { it.getInt("received") == 1 && it.getInt("opened") == 1 } }

        // 4. They take the permission back in the settings: the next one does not leave.
        platform.allowed = false
        Push.refresh()
        assertSynced()
        assertFalse(device().getBoolean("allowed"))
        assertEquals(0, backend.sendTo(to(user), Backend.content("Hi", "again")).second.size)
        platform.allowed = true
        Push.refresh()
        assertSynced()
        assertTrue(device().getBoolean("allowed"))

        // 5. The app is deleted and installed again. Nothing stays: it is another device, which takes the token, and nobody is logged in.
        val old = Push.deviceId!!
        Push.shutdown()
        File(app.noBackupFilesDir, "pushroute").deleteRecursively()
        launch()
        assertSynced()
        assertNotEquals(old, Push.deviceId)
        assertNull(Push.User.id)
        assertFalse("the token is of the new one", backend.device(old).getBoolean("hasToken"))
        Push.login(user, proof(user))
        assertSynced()
        assertEquals(setOf(old, Push.deviceId), devices(user).toSet())
        assertEquals("one push, not two", 1, backend.sendTo(to(user), Backend.content("Hi", "back")).second.size)

        // 6. They log out: what is sent to them does not come here, and the phone goes on.
        Push.logout()
        assertSynced()
        assertEquals(listOf(old), devices(user))
        assertEquals(0, backend.sendTo(to(user), Backend.content("Hi", "gone")).second.size)
        assertNull(device().orNull("user"))
        assertTrue(device().getBoolean("hasToken"))

        // 7. Back in, they ask to be erased, and the app's backend does it.
        Push.login(user, proof(user))
        assertSynced()
        val last = Push.deviceId!!
        val export = backend.kept("/users/$user/export")!!
        assertEquals(2, export.getJSONArray("devices").length())
        assertTrue("what they did is told too", message in export.getJSONArray("messages").toString())
        backend.api("DELETE", "/users/$user")
        for (path in listOf("/users/$user/export", "/devices/$old", "/devices/$last")) assertNull(path, backend.kept(path))

        // 8. And the app, here: from then on it says nothing, in this launch and in the next.
        Push.eraseData()
        assertSynced()
        Push.refresh()
        launch()
        synced()
        assertNull(Push.User.id)
        assertEquals(emptyList<String>(), devices(user))
        for (id in listOf(last, Push.deviceId)) assertNull(backend.kept("/devices/$id"))
    }

    /** The person was erased by the backend, and the app was not told: it is open, and goes on. */
    @Test fun `a phone whose device is gone from the server starts again as nobody without a proof`() {
        val user = "eva-" + UUID.randomUUID()
        launch()
        // The proof of a login that was taken is not kept for the next launch, and the app gives no other.
        Push.login(user, proof(user))
        assertSynced()
        backend.api("DELETE", "/users/$user")
        launch()
        Push.User.joinGroup("offers")
        synced()
        assertEquals(LoginStatus.REFUSED, Push.state.value.login)
        assertNull(device().orNull("user"))
        assertEquals("""["offers"]""", device().getJSONArray("groups").toString())
        assertEquals(emptyList<String>(), devices(user))
    }

    private val dialog: Dialog? get() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
    private fun soon(what: String, check: () -> Boolean) = eventually(what) {
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        check()
    }
    private fun texts(view: View = dialog!!.window!!.decorView): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun `a message inside the app is shown, pressed and counted`() {
        val user = "bea-" + UUID.randomUUID()
        // It is for who did not allow notifications too.
        platform.allowed = false
        launch()
        Push.login(user, proof(user))
        Push.User.addTags(mapOf("name" to "Bea", "journey" to user))
        Push.User.setLanguage("es-MX")
        assertSynced()
        val segment = "j-" + UUID.randomUUID().toString().take(8)
        backend.api("PUT", "/segments/$segment", JSONObject("""{"filter":{"tag":{"key":"journey","op":"eq","value":"$user"}}}"""))
        val made = try {
            backend.api("POST", "/in-app-messages", JSONObject("""{"name":"Journey","form":"card","defaultLanguage":"en","event":"cart","image":"https://media.test/not-there.png",
                "content":{"en":{"title":"Hi {{name|there}}","body":"New","buttons":["See","Later"]},"es":{"title":"Hola {{name|vos}}","body":"Nuevo","buttons":["Ver","Luego"]}},
                "buttons":[{"id":"see","action":"link","url":"shop://new"},{"id":"later","action":"close"}],"audience":{"segment":"$segment"}}"""))
        } catch (error: IllegalStateException) {
            assumeTrue("the server has no messages inside the app yet", ": 404 " !in error.message.orEmpty())
            throw error
        }
        val id = made.getString("id")
        fun state(active: Boolean) = backend.api("POST", "/in-app-messages/$id/" + if (active) "activate" else "deactivate")
        state(true)
        // Its picture is not to be had, and it shows all the same.
        MediaLoader.open = { throw java.io.IOException("not from a test") }
        try {
            Robolectric.buildActivity(Activity::class.java).setup()
            val pressed = ArrayList<String>()
            val listener = InAppButtonListener { pressed += "${it.message.id} ${it.button.id}"; it.preventDefault() }
            Push.InApp.addButtonListener(listener)
            soon("it shows") {
                if (dialog == null) { Push.InApp.refresh(); synced(); Push.InApp.trigger("cart") }
                dialog != null
            }
            // In their language, with their name.
            assertEquals(listOf("Hola Bea", "Nuevo", "Ver", "Luego"), texts().map { it.text.toString() })
            texts().single { it.text.toString() == "Ver" }.performClick()
            soon("it goes") { dialog == null }
            assertEquals(listOf("$id see"), pressed)
            Push.InApp.removeButtonListener(listener)
            Push.InApp.trigger("cart")
            shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
            assertNull("once, as the console says", dialog)
            assertSynced()
            val counted = backend.api("GET", "/in-app-messages/$id/stats").toString()
            JSONObject(counted).run {
                assertEquals(listOf(1, 1, 0, 0), listOf("shown", "android", "ios", "closed").map(::getInt))
                assertEquals(1, getJSONObject("buttons").getInt("see"))
            }

            // Tried on this phone: it shows whatever the audience, and nothing is counted.
            state(false)
            Push.logout()
            assertSynced()
            backend.api("POST", "/in-app-messages/$id/test", JSONObject().put("device", Push.deviceId))
            soon("the test shows") {
                if (dialog == null) { Push.InApp.refresh(); synced() }
                dialog != null
            }
            assertNotNull(dialog)
            Push.InApp.dismiss()
            soon("it goes") { dialog == null }
            assertSynced()
            assertEquals(counted, backend.api("GET", "/in-app-messages/$id/stats").toString())
        } finally {
            MediaLoader.open = { it.openConnection() as HttpURLConnection }
        }
    }
}
