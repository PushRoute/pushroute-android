package pushroute

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

class BalanceWidget : AppWidgetProvider()
class NewsWidget : AppWidgetProvider()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WidgetsTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val widgets = shadowOf(AppWidgetManager.getInstance(app))
    private val transport = RecordingTransport()
    private val call = "PUT device/widgets"
    @Volatile private var now = 1_000_000L

    @Before fun start() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        LiveDesk.now = { now }
        for (one in listOf(BalanceWidget::class.java, NewsWidget::class.java)) {
            // Null is the person of the app, as the SDK asks. The stand-in keeps those apart.
            widgets.addInstalledProvidersForProfile(null, AppWidgetProviderInfo().apply { provider = ComponentName(app, one) })
        }
    }

    @After fun stop() {
        Push.shutdown()
        LiveDesk.now = { System.currentTimeMillis() / 1_000 }
    }

    private fun place(id: Int = 7, of: Class<*> = BalanceWidget::class.java) {
        AppWidgetManager.getInstance(app).bindAppWidgetIdIfAllowed(id, ComponentName(app, of))
    }

    /** Starts the app as a new process, and waits until it has told what it had to. */
    private fun launch() {
        Push.shutdown()
        Push.start(app, testConfig, transport, FakePlatform())
        eventually("the device registers") { Push.state.value.isRegistered }
        Thread.sleep(150)
    }

    private fun told() = transport.calls.indices.filter { transport.calls[it] == call }.map { transport.bodies[it] }
    private fun updated() = shadowOf(app).broadcastIntents.filter { it.action == AppWidgetManager.ACTION_APPWIDGET_UPDATE }

    @Test fun `an app whose widgets nobody placed makes no call`() {
        launch()
        assertEquals(emptyList<String>(), told())
        assertFalse(File(Runtime.folder(app), "widgets").exists())
    }

    @Test fun `it is told once, when it changes and once a week`() {
        widgets.setAllowedToBindAppWidgets(true)
        place()
        launch()
        assertEquals(listOf("""{"widgets":true}"""), told())
        launch()
        assertEquals(1, told().size)
        now += 7 * 86_400
        launch()
        assertEquals(2, told().size)
    }

    @Test fun `a server that lost the device hears it again with the new registration`() {
        widgets.setAllowedToBindAppWidgets(true)
        place()
        launch()
        Push.Activities.follow("Order")
        val types = { transport.calls.count { it == "PUT device/activity-types/Order" } }
        eventually("the type is told") { types() == 1 }
        assertEquals(1, told().size)
        val id = Push.deviceId
        transport.unknown["PATCH device/tags"] = 1
        Push.User.addTag("plan", "gold")
        eventually("both are told again") { told().size == 2 && types() == 2 }
        assertEquals(id, Push.deviceId)
        launch()
        assertEquals(2, told().size)
        Push.Activities.unfollow("Order")
        eventually("it is not followed") { "DELETE device/activity-types/Order" in transport.calls }
    }

    private val order = "PUT device/activity-types/Order"
    private fun times(what: String) = transport.calls.count { it == what }

    private fun lostFor(one: String, begin: () -> Unit) {
        transport.unknown[one] = 1
        begin()
        eventually("it is told again") { times(one) == 2 }
        Thread.sleep(200)
        assertEquals("at the start, and again", 2, times("PUT device"))
        assertEquals(2, times(one))
        assertTrue(Push.state.value.isRegistered)
    }

    @Test fun `the device registers again when the server does not know it for the call about widgets`() = lostFor(call) {
        widgets.setAllowedToBindAppWidgets(true)
        place()
        launch()
    }

    @Test fun `the device registers again when the server does not know it for the type of an activity`() = lostFor(order) {
        launch()
        Push.Activities.follow("Order")
    }

    @Test fun `with a server that never knows the device it stops`() {
        LiveDesk.retries = listOf(20, 20, 20)
        try {
            widgets.setAllowedToBindAppWidgets(true)
            place()
            transport.unknown[call] = 1_000
            transport.unknown[order] = 1_000
            launch()
            Push.Activities.follow("Order")
            Thread.sleep(1_000)
            val before = transport.calls.toList()
            assertTrue("no more than twice: ${times("PUT device")}", times("PUT device") == 2)
            assertTrue("the widgets: ${times(call)}", times(call) in 2..4)
            assertTrue("the types: ${times(order)}", times(order) in 2..12)
            Thread.sleep(500)
            assertEquals("and nothing more", before, transport.calls.toList())
        } finally {
            LiveDesk.retries = listOf(2_000, 5_000, 15_000, 30_000, 60_000, 300_000)
        }
    }

    @Test fun `a server from before is asked once a day`() {
        widgets.setAllowedToBindAppWidgets(true)
        place()
        transport.refused[call] = 404
        launch()
        launch()
        assertEquals(1, told().size)
        now += 86_400
        transport.refused.clear()
        launch()
        eventually("it is told again") { told().size == 2 }
        launch()
        assertEquals(2, told().size)
    }

    @Test fun `one that is taken away is told too, and erasing forgets it`() {
        launch()
        val file = File(Runtime.folder(app), "widgets")
        file.writeText("${Push.runtime!!.engine!!.installation} true ${now + 86_400}")
        launch()
        assertEquals(listOf("""{"widgets":false}"""), told())
        launch()
        assertEquals(1, told().size)
        val calls = File(file.parentFile, "calls").apply { writeText("of pushroute-calls") }
        Push.eraseData()
        eventually("nothing of it stays") { !file.exists() && !calls.exists() }
    }

    @Test fun `a message has each widget on the screen drawn again, and does not go to the app`() {
        widgets.setAllowedToBindAppWidgets(true)
        place(7)
        place(8)
        launch()
        val got = java.util.concurrent.CopyOnWriteArrayList<String>()
        Push.Notifications.addSilentListener { got += it.messageId }
        assertTrue(Receiver.handle(app, message("""{"id":"m1","refresh":true}""", "silent" to "true"), 0, 0))
        val update = updated().single()
        assertEquals(ComponentName(app, BalanceWidget::class.java), update.component)
        assertEquals(listOf(7, 8), update.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)!!.sorted())
        // Only the JSON `true`, and only in one that shows nothing.
        Receiver.handle(app, message("""{"id":"m2","refresh":"true"}""", "silent" to "true"), 0, 0)
        Receiver.handle(app, message("""{"id":"m3","refresh":true}"""), 0, 0)
        assertEquals(1, updated().size)
        eventually("the app gets the other") { got.isNotEmpty() }
        assertEquals(listOf("m2"), got)
    }
}
