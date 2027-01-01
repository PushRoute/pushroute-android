package pushroute

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import java.io.File
import java.util.concurrent.TimeUnit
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
import org.robolectric.shadows.ShadowDialog

/** What an app and a person do with a message on the screen, through the calls of `Push.InApp`. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InAppBehaviourTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val transport = RecordingTransport()
    private lateinit var screen: Activity

    @Before fun clean() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        ShadowDialog.reset()
    }

    @After fun stop() {
        Push.shutdown()
        MediaLoader.open = { it.openConnection() as java.net.HttpURLConnection }
    }

    private val link = """{"id":"see","text":"See it","action":"link","url":"https://example.com/offer"}"""

    private fun start(more: String = "", form: String = "card", button: String = link) {
        fun colors(back: String) = """{"background":"$back","text":"#101010","button":"#0B57D0","buttonText":"#FFFFFF"}"""
        transport.answers["PUT device"] = """{"id":"d","tags":{},"groups":[],"user":null,"inApp":{"refreshAfter":3600}}"""
        transport.answers["GET in-app"] = """{"refreshAfter":3600,"campaigns":[{"id":"i_1","ticket":"t1","form":"$form","title":"A title","body":"A text",
            "buttons":[$button,{"id":"no","text":"Later","action":"close"}],
            "light":${colors("#FFFFFF")},"dark":${colors("#202020")},"after":0,"priority":5,"times":9,"hoursApart":0$more}]}"""
        Push.start(app, testConfig, transport, FakePlatform())
        screen = Robolectric.buildActivity(Activity::class.java).setup().get()
        soon("the messages come") { "GET in-app" in transport.calls }
    }

    private fun idle(millis: Long = 20) = shadowOf(Looper.getMainLooper()).idleFor(millis, TimeUnit.MILLISECONDS)
    private fun soon(what: String, check: () -> Boolean) = eventually(what) { idle(); check() }
    private val dialog: Dialog? get() = ShadowDialog.getLatestDialog()?.takeIf { it.isShowing }
    private fun shows() = soon("it shows") { dialog != null }

    private fun views(view: View = dialog!!.window!!.decorView): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()
    private fun press(text: String) = views().filterIsInstance<TextView>().single { it.text.toString() == text }.performClick()
    private fun events() = transport.bodies.filterIndexed { at, _ -> transport.calls[at] == "POST in-app/i_1/events" }
    private fun opened() = shadowOf(screen).nextStartedActivity

    @Test fun `listeners of the app that throw take nothing with them`() {
        Push.InApp.setDisplayListener { throw IllegalStateException("a bug of the app") }
        val heard = ArrayList<String>()
        Push.InApp.addButtonListener { throw IllegalStateException("another") }
        Push.InApp.addButtonListener { heard += it.button.id }
        start()
        shows()
        press("See it")
        soon("it is told") { events().size == 2 }
        assertEquals(listOf("see"), heard)
        assertEquals("https://example.com/offer", opened().dataString)
    }

    @Test fun `held back it does not show, and shows once it is let go`() {
        Push.InApp.pause()
        start(""","event":"cart"""")
        Push.InApp.trigger("cart")
        idle(2_000)
        assertNull(dialog)
        Push.InApp.resume()
        shows()
        // The one on the screen stays.
        Push.InApp.pause()
        idle(500)
        assertNotNull(dialog)
        assertTrue(events().none { "closed" in it })
    }

    @Test fun `a button listener that was taken away hears nothing, nor stops the link`() {
        val heard = ArrayList<String>()
        val listener = InAppButtonListener { heard += it.button.id; it.preventDefault() }
        Push.InApp.addButtonListener(listener)
        start(""","event":"cart"""")
        Push.InApp.trigger("cart")
        shows()
        press("See it")
        soon("it goes") { dialog == null }
        assertNull(opened())
        Push.InApp.removeButtonListener(listener)
        Push.InApp.trigger("cart")
        shows()
        press("See it")
        soon("it opens") { opened() != null }
        assertEquals(listOf("see"), heard)
    }

    @Test fun `an app that takes its listener back shows them again`() {
        Push.InApp.setDisplayListener { false }
        start(""","event":"cart"""")
        Push.InApp.trigger("cart")
        idle(500)
        assertNull(dialog)
        Push.InApp.setDisplayListener(null)
        Push.InApp.trigger("cart")
        shows()
    }

    @Test fun `a link that nothing opens does not take the app down`() {
        start(button = link.replace("https://example.com/offer", "shop://offer"))
        shadowOf(app).checkActivities(true)
        shows()
        press("See it")
        soon("it is told") { events().size == 2 }
        assertTrue("pressed" in events().last())
        assertNull(dialog)
    }

    @Test fun `the button for notifications asks the system`() {
        shadowOf(manager).setNotificationsEnabled(false)
        start(button = """{"id":"yes","text":"Yes","action":"permission"}""")
        shows()
        press("Yes")
        soon("it is told") { events().size == 2 }
        assertEquals(PermissionActivity::class.java.name, opened().component!!.className)
    }

    @Test fun `the question for notifications does not show to who allowed them`() {
        shadowOf(manager).setNotificationsEnabled(true)
        start(button = """{"id":"yes","text":"Yes","action":"permission"}""")
        idle(2_000)
        assertNull(dialog)
        assertEquals(emptyList<String>(), events())
    }

    @Config(sdk = [31])
    @Test fun `nor before Android 13, where the system has no question`() {
        shadowOf(manager).setNotificationsEnabled(false)
        start(button = """{"id":"yes","text":"Yes","action":"permission"}""")
        idle(2_000)
        assertNull(dialog)
    }

    @Test fun `it follows the person to another screen of the app, and is told once`() {
        start()
        shows()
        val before = dialog
        val next = Robolectric.buildActivity(Activity::class.java).setup().get()
        idle(300)
        assertFalse(before!!.isShowing)
        assertEquals(next, dialog!!.let { android.view.ContextThemeWrapper::class.java.cast(it.context)!!.baseContext })
        soon("it is told") { events().size == 1 }
        press("Later")
        soon("it is told") { events().size == 2 }
        assertTrue("pressed" in events().last())
    }

    @Test fun `without a picture that cannot be had it shows all the same`() {
        MediaLoader.open = { throw java.io.IOException("no connection") }
        start(""","image":"https://media.test/a.png","imageAlt":"A dress"""")
        shows()
        assertEquals(0, views().count { it is ImageView })
        assertTrue(views().filterIsInstance<TextView>().any { it.text.toString() == "A title" })
    }

    @Test fun `a picture says what it is to who does not see it, and one with no text is passed over`() {
        MediaServer().use { server ->
            MediaLoader.open = server.open
            val address = server.file("/a.png", "image/png", Pictures.png(40, 40))
            start(""","image":"$address","imageAlt":"A dress","event":"cart"""")
            Push.InApp.trigger("cart")
            shows()
            val picture = views().filterIsInstance<ImageView>().single()
            assertEquals("A dress", picture.contentDescription)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, picture.importantForAccessibility)

            transport.answers["GET in-app"] = transport.answers["GET in-app"]!!.replace(""","imageAlt":"A dress"""", "")
            press("Later")
            soon("it goes") { dialog == null }
            Push.InApp.refresh()
            // Once the answer is taken, and not only asked for.
            val kept = java.io.File(Runtime.folder(app), "inapp.json")
            soon("the new one is kept") { kept.exists() && "A dress" !in kept.readText() }
            Push.InApp.trigger("cart")
            shows()
            val silent = views().filterIsInstance<ImageView>().single()
            assertNull(silent.contentDescription)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, silent.importantForAccessibility)
            assertEquals("kept from the first time", 1, server.asked.size)
        }
    }

    private fun back() = views().firstNotNullOf { ((it.background as? GradientDrawable)?.color?.defaultColor ?: (it.background as? ColorDrawable)?.color)?.takeIf { color -> color ushr 24 == 0xFF } }

    @Test fun `the colours are those of the day`() {
        start("", "full")
        shows()
        assertEquals(0xFFFFFFFF.toInt(), back())
    }

    @Config(qualifiers = "night")
    @Test fun `and those of the night`() {
        start("", "full")
        shows()
        assertEquals(0xFF202020.toInt(), back())
    }

    /** As a finger that goes down and lets go after so many pixels. */
    private fun drag(by: Float) {
        val root = dialog!!.window!!.decorView
        val at = SystemClock.uptimeMillis()
        val title = views().filterIsInstance<TextView>().first()
        val place = IntArray(2).also(title::getLocationInWindow)
        val x = place[0] + title.width / 2f
        val y = place[1] + title.height / 2f
        for ((action, moved) in listOf(MotionEvent.ACTION_DOWN to 0f, MotionEvent.ACTION_MOVE to by / 2, MotionEvent.ACTION_MOVE to by, MotionEvent.ACTION_UP to by)) {
            val event = MotionEvent.obtain(at, at + 50, action, x, y + moved, 0)
            root.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    @Test fun `a banner is pushed away to where it came from, and only there`() {
        start("", "banner")
        shows()
        idle(500)
        drag(300f)
        idle(500)
        assertNotNull("down is not where it came from", dialog)
        drag(-10f)
        idle(500)
        assertNotNull("nor is a finger that hardly moves", dialog)
        drag(-300f)
        soon("it goes") { dialog == null }
        soon("it is told") { events().size == 2 }
        assertTrue("closed" in events().last())
    }

    @Test fun `a touch beside a card closes it, and one on it does not`() {
        start()
        shows()
        val title = views().filterIsInstance<TextView>().first()
        generateSequence(title.parent as View) { it.parent as? View }.first { it.isClickable }.performClick()
        idle(500)
        assertNotNull(dialog)
        views().first { it.hasOnClickListeners() }.performClick()
        soon("it is told") { events().size == 2 }
        assertTrue("closed" in events().last())
    }

    @Test fun `erasing takes what is on the disk, and nothing more of it shows`() {
        start(""","event":"cart"""")
        val file = File(app.noBackupFilesDir, "pushroute")
        eventually("they are kept") { file.walk().any { it.isFile && "A title" in it.readText() } }
        Push.eraseData()
        eventually("they are gone") { file.walk().none { it.isFile && "A title" in it.readText() } }
        Push.InApp.trigger("cart")
        idle(1_000)
        assertNull(dialog)
    }

    @Test fun `a review is asked of Google Play over the screen of the app, and told`() {
        val play = StoreReview.store
        try {
            var over: Activity? = null
            StoreReview.store = { activity, begins, ended -> if (begins()) over = activity; ended() }
            start(form = "review")
            soon("it is told") { events().size == 1 }
            assertEquals(screen, over)
            assertNull(dialog)
            assertTrue(events().single(), "shown" in events().single())
        } finally {
            StoreReview.store = play
        }
    }

    @Test fun `without Google Play, or without its library, nothing happens`() {
        val play = StoreReview.store
        try {
            var ended = 0
            for (error in listOf<Throwable>(NoClassDefFoundError("review"), IllegalStateException("no Play"))) {
                StoreReview.store = { _, _, _ -> throw error }
                StoreReview.ask(Robolectric.buildActivity(Activity::class.java).get(), { true }) { ended++ }
            }
            assertEquals(2, ended)
        } finally {
            StoreReview.store = play
        }
        // The real one, in a phone that has no Google Play.
        start(form = "review")
        idle(1_000)
        assertNull(dialog)
        assertEquals(0, events().size)
    }
}
