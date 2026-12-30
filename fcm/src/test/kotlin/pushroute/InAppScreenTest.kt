package pushroute

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import java.net.HttpURLConnection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/** What is drawn, and what happens to it when the screen changes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 34])
class InAppScreenTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val transport = RecordingTransport()
    private lateinit var screen: ActivityController<Activity>

    @Before fun clean() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        ShadowDialog.reset()
    }

    @After fun stop() = Push.shutdown()

    private fun start(form: String = "card", more: String = "", user: String? = null, screenFirst: Boolean = false) {
        val colors = { back: String -> """{"background":"$back","text":"#101010","button":"#0B57D0","buttonText":"#FFFFFF"}""" }
        for (call in listOf("PUT device", "PUT device/user")) transport.answers[call] = """{"id":"d","tags":{},"groups":[],"user":${user?.let { "\"$it\"" }},"inApp":{"refreshAfter":3600}}"""
        transport.answers["GET in-app"] = """{"refreshAfter":3600,"campaigns":[{"id":"i_1","ticket":"t1","form":"$form","title":"A title","body":"A text",
            "buttons":[{"id":"see","text":"See it","action":"link","url":"https://example.com/offer"},{"id":"no","text":"Later","action":"close"}],
            "light":${colors("#FFFFFF")},"dark":${colors("#EEEEEE")},"after":0,"priority":5,"times":1,"hoursApart":0$more}]}"""
        if (screenFirst) {
            // As the system: the screens are counted from the start of the process.
            Robolectric.setupContentProvider(ScreensProvider::class.java)
            screen = Robolectric.buildActivity(Activity::class.java).setup()
            Push.start(app, testConfig, transport, FakePlatform())
        } else {
            Push.start(app, testConfig, transport, FakePlatform())
            screen = Robolectric.buildActivity(Activity::class.java).setup()
        }
    }

    /** As `eventually`, with a main thread and animations that go on meanwhile. */
    private fun soon(what: String, check: () -> Boolean) = eventually(what) {
        shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
        check()
    }

    private val dialog: Dialog? get() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }

    private fun texts(view: View = dialog!!.window!!.decorView): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }

    private fun said() = texts().map { it.text.toString() }
    private fun events() = transport.bodies.filterIndexed { at, _ -> transport.calls[at] == "POST in-app/i_1/events" }
    private fun press(text: String) = texts().single { it.text.toString() == text }.performClick()

    @Test fun `a card shows, a button does what it says, and the server hears of both`() {
        start()
        soon("it shows") { dialog != null }
        assertEquals(listOf("A title", "A text", "See it", "Later"), said())
        press("See it")
        press("See it")
        soon("it is told") { events().size == 2 }
        assertEquals(listOf("""{"event":"shown","ticket":"t1"}""", """{"event":"pressed","ticket":"t1","button":"see"}"""), events())
        assertFalse(dialog != null)
        val opened = shadowOf(app).nextStartedActivity ?: shadowOf(screen.get()).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, opened.action)
        assertEquals("https://example.com/offer", opened.dataString)
    }

    @Test fun `it goes on in the screen that is made again when the phone turns`() {
        start()
        soon("it shows") { dialog != null }
        val before = dialog
        screen.recreate()
        shadowOf(Looper.getMainLooper()).idle()
        assertNotSame(before, dialog)
        assertFalse(before!!.isShowing)
        assertEquals("A title", said().first())
        press("Later")
        soon("it is told") { events().size == 2 }
        assertTrue("shown once, and not closed by the turn", "closed" !in events().joinToString())
    }

    @Test fun `pressed as the phone turns, it does not come back in the new screen`() {
        start()
        soon("it shows") { dialog != null }
        press("Later")
        screen.recreate()
        shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS)
        assertEquals(null, dialog)
        soon("it is told") { events().size == 2 }
        assertTrue("pressed" in events().last())
    }

    @Test fun `a picture that comes late for one message does not go into another`() {
        val asked = CountDownLatch(1)
        val comes = CountDownLatch(1)
        val done = CountDownLatch(1)
        val before = MediaLoader.open
        MediaLoader.open = { url ->
            object : HttpURLConnection(url) {
                override fun connect() {}
                override fun usingProxy() = false
                override fun disconnect() = done.countDown()
                override fun getContentType() = "image/png"
                override fun getHeaderField(name: String): String? = null
                override fun getInputStream() = Pictures.png(40, 40).inputStream()
                override fun getResponseCode(): Int { asked.countDown(); comes.await(1_500, TimeUnit.MILLISECONDS); return 200 }
            }
        }
        try {
            Push.login("ana", "proof")
            start(user = "ana", more = ""","image":"https://pictures.test/a.png"""")
            soon("the picture is asked for") { asked.count == 0L }
            // Another person, and a message for them with no picture.
            transport.answers["GET in-app"] = transport.answers["GET in-app"]!!.replace(""","image":"https://pictures.test/a.png"""", ""","event":"cart"""")
            val calls = transport.calls.count { it == "GET in-app" }
            Push.logout()
            soon("the messages come") { transport.calls.count { it == "GET in-app" } > calls }
            Push.InApp.trigger("cart")
            soon("the other shows") { dialog != null }
            comes.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            repeat(20) { Thread.sleep(10); shadowOf(Looper.getMainLooper()).idle() }
            screen.recreate()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("A title", said().first())
            assertEquals(0, images(dialog!!.window!!.decorView))
        } finally {
            comes.countDown()
            MediaLoader.open = before
        }
    }

    private fun images(view: View): Int = when (view) {
        is ImageView -> 1
        is ViewGroup -> (0 until view.childCount).sumOf { images(view.getChildAt(it)) }
        else -> 0
    }

    @Test fun `the button of the phone to go back closes a card`() {
        start()
        soon("it shows") { dialog != null }
        dialog!!.cancel()
        soon("it is told") { events().size == 2 }
        assertTrue("closed" in events().last())
    }

    @Test fun `a banner leaves the app in the hands of the person`() {
        start("banner", ""","position":"bottom"""")
        soon("it shows") { dialog != null }
        val flags = dialog!!.window!!.attributes.flags
        assertTrue(flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0 && flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
        Push.InApp.dismiss()
        soon("it goes") { dialog == null }
    }

    @Test fun `a full screen, and an event of the app that a listener takes for itself`() {
        val seen = ArrayList<String>()
        Push.InApp.setDisplayListener { seen += it.title; true }
        Push.InApp.addButtonListener { event -> seen += event.button.id; event.preventDefault() }
        start("full", ""","event":"cart"""")
        soon("the messages come") { "GET in-app" in transport.calls }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(dialog == null)
        Push.InApp.trigger("cart")
        soon("it shows") { dialog != null }
        press("See it")
        soon("it is told") { events().size == 2 }
        assertEquals(listOf("A title", "see"), seen)
        assertEquals(null, shadowOf(app).nextStartedActivity)
    }

    @Test fun `a message shows on the screen that was in front before the start, once`() {
        start(screenFirst = true)
        soon("it shows") { dialog != null }
        press("Later")
        soon("it is told") { events().size == 2 }
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(null, dialog)
        assertEquals(1, events().count { "shown" in it })
    }

    @Test fun `who logs in as the app starts keeps the message that is for them`() {
        // The screen is there first, and the login comes before the main thread has run what the start left for it.
        start(user = "ana", screenFirst = true)
        kotlinx.coroutines.runBlocking { Push.runtime!!.ready.await() }
        Push.login("ana", "proof")
        // The messages for her came, also before the main thread ran.
        assertTrue(kotlinx.coroutines.runBlocking { Push.synced(5_000) })
        assertTrue("GET in-app" in transport.calls)
        soon("it shows") { dialog != null }
        // The change of person was already in what was shown: the message is hers, and stays.
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertTrue("it stays", dialog != null)
        assertTrue("nobody closed it", "closed" !in events().joinToString())
    }

    @Test fun `who logs out takes the message on the screen with them`() {
        Push.login("ana", "proof")
        start(user = "ana")
        soon("it shows") { dialog != null }
        transport.offline = true
        Push.logout()
        soon("it goes") { dialog == null }
        assertTrue("nobody closed it", "closed" !in events().joinToString())
        // And it does not come back.
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(null, dialog)
    }
}
