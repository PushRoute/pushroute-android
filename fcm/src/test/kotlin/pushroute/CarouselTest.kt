package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.CountDownLatch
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowShortcutManager

/** The one of Robolectric takes no long-lived shortcut away. */
@Implements(ShortcutManager::class)
class RemovedShortcuts : ShadowShortcutManager() {
    @Implementation override fun removeLongLivedShortcuts(shortcutIds: List<String>) {
        ids = shortcutIds
        pause()
    }

    companion object {
        @Volatile var ids: List<String> = emptyList()
        /** Runs before the call returns: a system that takes its time. */
        @Volatile var pause: () -> Unit = {}
    }
}

/** A carousel and a conversation, from the message to the notification on the screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class CarouselTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val shortcuts = app.getSystemService(ShortcutManager::class.java)
    private val server = MediaServer()

    @Before fun start() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        MediaLoader.open = server.open
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    @After fun stop() {
        MediaLoader.open = { it.openConnection() as java.net.HttpURLConnection }
        server.close()
    }

    private fun read(push: String) = PushNotification.parse(message(push))!!
    private fun arrives(push: String, vararg more: Pair<String, String>): Notification {
        assertTrue(Receiver.handle(app, message(push, *more), System.currentTimeMillis(), 600))
        return shown()
    }
    private fun shown() = manager.activeNotifications.single().notification
    private fun Notification.template() = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().substringAfterLast('$')
    private fun views(): View = shown().bigContentView.apply(app, FrameLayout(app))
    private fun <T : View> View.at(id: Int): T = findViewById(id)
    private fun View.says(id: Int) = at<TextView>(id).text.toString()
    private fun View.has(id: Int) = at<View>(id).visibility == View.VISIBLE

    private fun file(name: String) = server.file("/$name", "image/png", Pictures.png(100, 50))
    private fun carousel(vararg addresses: String, more: String = "") = """{"id":"m1","url":"shop://all","image":"${file("a.png")}","carousel":[""" +
        addresses.mapIndexed { index, one -> """{"image":"$one","title":"Shoe $index","url":"shop://$index"}""" }.joinToString(",") + "]$more}"

    /** What the system does when one of the views is pressed. */
    private fun press(id: Int) {
        views().at<View>(id).performClick()
        shadowOf(app).broadcastIntents.lastOrNull { it.action == Carousel.ACTION }?.let { Carousel.turn(app, Clicks.notification(it)!!, it.getIntExtra(Carousel.EXTRA_PICTURE, -1)) }
    }

    @Test fun `one picture at a time, with its arrows`() {
        val drawn = arrives(carousel(file("0.png"), file("1.png"), file("2.png")))
        assertEquals("DecoratedCustomViewStyle", drawn.template())
        assertNotNull("the small one, while it is closed", drawn.getLargeIcon())
        views().let {
            assertEquals(listOf("Hi", "there", "Shoe 0", "1/3"), listOf(R.id.pushroute_title, R.id.pushroute_body, R.id.pushroute_caption, R.id.pushroute_place).map { id -> it.says(id) })
            assertNotNull(it.at<ImageView>(R.id.pushroute_picture).drawable)
            assertEquals("Shoe 0", it.at<View>(R.id.pushroute_picture).contentDescription)
            assertFalse(it.has(R.id.pushroute_previous))
            assertTrue(it.has(R.id.pushroute_next))
        }
        press(R.id.pushroute_next)
        press(R.id.pushroute_next)
        views().let {
            assertEquals("Shoe 2", it.says(R.id.pushroute_caption))
            assertEquals("3/3", it.says(R.id.pushroute_place))
            assertTrue(it.has(R.id.pushroute_previous))
            assertFalse(it.has(R.id.pushroute_next))
        }
        assertTrue("no sound for an arrow", shown().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        press(R.id.pushroute_previous)
        assertEquals("Shoe 1", views().says(R.id.pushroute_caption))
    }

    @Test fun `a tap on a picture opens its link and tells the app which it was`() {
        val clicks = mutableListOf<ClickEvent>()
        val listener = ClickListener { clicks += it }
        Push.Notifications.addClickListener(listener)
        arrives(carousel(file("0.png"), file("1.png")))
        press(R.id.pushroute_next)
        views().at<View>(R.id.pushroute_picture).performClick()
        val opened = shadowOf(app).nextStartedActivity
        Robolectric.buildActivity(NotificationOpenActivity::class.java, opened).create()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Push.Notifications.removeClickListener(listener)
        assertEquals("Shoe 1", clicks.single().picture!!.title)
        assertEquals("shop://1", clicks.single().url)
        assertNull(clicks.single().button)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun `a tap that waits for a listener keeps its picture`() {
        val file = File.createTempFile("clicks", null)
        val seen = read("""{"id":"m1","url":"shop://all","carousel":[{"image":"https://a.test/1"},{"image":"https://a.test/2","title":"Two"}]}""")
        HeldClicks(file, FakeSealer).write(listOf(HeldClick(ClickEvent(seen, null, picture = seen.carousel[1]), System.currentTimeMillis())))
        val back = HeldClicks(file, FakeSealer).read().single().event
        assertEquals("Two", back.picture!!.title)
        assertEquals("shop://all", back.url)
    }

    @Test fun `one that does not come is passed over, and one alone is no carousel`() {
        arrives(carousel(server.file("/x", "text/html", ByteArray(3)), file("1.png"), file("2.png")))
        assertEquals("Shoe 1", views().says(R.id.pushroute_caption))
        assertEquals("1/2", views().says(R.id.pushroute_place))
        manager.cancelAll()
        File(app.noBackupFilesDir, "pushroute/seen").delete()
        MediaLoader.folder(app).deleteRecursively()
        assertEquals("BigPictureStyle", arrives(carousel(file("0.png"), "https://media.test/none.png")).template())
    }

    @Config(sdk = [23])
    @Test fun `on Android 6 it is its image`() {
        assertEquals("BigPictureStyle", arrives(carousel(file("0.png"), file("1.png"))).template())
        assertEquals(listOf("https://media.test/a.png"), server.asked.toList())
    }

    @Test fun `an arrow does not bring back what the person took away, nor changes another message`() {
        val message = read(carousel(file("0.png"), file("1.png")))
        NotificationDrawer.show(app, message)
        manager.cancelAll()
        Carousel.turn(app, message, 1)
        assertEquals(0, manager.activeNotifications.size)

        val other = PushNotification.parse(message("""{"id":"m2"}""", "collapseId" to "m1"))!!
        NotificationDrawer.show(app, other)
        Carousel.turn(app, message, 1)
        assertNull(shown().bigContentView)
        // One that is not there, or whose files the system deleted.
        NotificationDrawer.show(app, message)
        Carousel.turn(app, message, 7)
        Carousel.turn(app, message, -1)
        MediaLoader.folder(app).deleteRecursively()
        Carousel.turn(app, message, 1)
        assertEquals("Shoe 0", views().says(R.id.pushroute_caption))
    }

    @Test fun `what is left of its time does not start again`() {
        NotificationDrawer.show(app, read(carousel(file("0.png"), file("1.png"), more = ""","timeout":3600""")))
        assertEquals(3_600_000, shown().timeoutAfter)
        Thread.sleep(20)
        press(R.id.pushroute_next)
        assertTrue("${shown().timeoutAfter}", shown().timeoutAfter in 1..3_599_999)
    }

    @Test fun `its files go with its notification`() {
        arrives(carousel(file("0.png"), file("1.png")))
        val files = { MediaLoader.folder(app).listFiles().orEmpty().map { it.name }.sorted() }
        MediaLoader.folder(app).listFiles()!!.forEach { it.setLastModified(System.currentTimeMillis() - 120_000) }
        MediaLoader.sweep(app)
        assertEquals(listOf("m1.0", "m1.1"), files())
        manager.cancelAll()
        MediaLoader.sweep(app)
        assertEquals(emptyList<String>(), files())
    }

    @Test fun `what is wrong in a carousel or in a conversation is left out`() {
        val good = """{"image":"https://a.test/1"}"""
        for (bad in listOf("7", "\"x\"", "{}", "[]", "[$good]", """[$good,{"image":"http://a.test/2"}]""", """[$good,{"title":"x"},7]""")) {
            assertEquals(bad, 0, read("""{"id":"m1","carousel":$bad}""").carousel.size)
        }
        assertEquals(5, read("""{"id":"m1","carousel":[${List(50) { good }.joinToString(",")}]}""").carousel.size)
        val odd = read("""{"id":"m1","carousel":[$good,{"image":"https://a.test/1","title":"${"x".repeat(9_000)}","url":"javascript:x"}]}""").carousel[1]
        assertEquals(256, odd.title!!.length)
        assertNull(odd.url)

        val ana = """{"id":"u7","name":"Ana"}"""
        for (bad in listOf("7", "{}", """{"id":"c1"}""", """{"sender":$ana}""", """{"id":" ","sender":$ana}""", """{"id":"c1","sender":{"id":"u7"}}""", """{"id":"c1","sender":{"id":7,"name":"Ana"}}""")) {
            assertNull(bad, read("""{"id":"m1","conversation":$bad}""").conversation)
        }
        val chat = read("""{"id":"m1","conversation":{"id":"c1","isGroup":1,"sender":{"id":"u7","name":"${"x".repeat(9_000)}","image":"http://a.test/1"}}}""").conversation!!
        assertFalse(chat.isGroup)
        assertEquals(256, chat.sender.name.length)
        assertNull(chat.sender.image)
    }

    // Conversations

    private fun chat(id: String, name: String = "Ana", more: String = "") =
        """{"id":"$id","url":"shop://chat","image":"${file("a.png")}","conversation":{"id":"c1","sender":{"id":"$name","name":"$name","image":"${file("$name.png")}"}$more},"buttons":[{"id":"r","text":"Reply","reply":true}]}"""
    private fun style() = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(shown())!!
    private fun written() = style().messages.map { "${it.person?.name}: ${it.text}" }

    @Test fun `the messages of a conversation go together, with who writes`() {
        arrives(chat("m1"), "collapseId" to "m1", "body" to "One")
        arrives(chat("m2", "Leo"), "collapseId" to "m2", "body" to "Two")
        assertEquals("MessagingStyle", shown().template())
        assertEquals(listOf("Ana: One", "Leo: Two"), written())
        assertNotNull(style().messages[1].person!!.icon)
        assertFalse(style().isGroupConversation)
        assertNull(style().conversationTitle)
        assertFalse("a conversation shows no picture", "https://media.test/a.png" in server.asked)
        for (n in 3..12) arrives(chat("m$n"), "body" to "$n")
        assertEquals((5..12).map { "Ana: $it" }, written())
    }

    @Test fun `a group has its name, and one with a collapse id of its own goes apart`() {
        arrives(chat("m1", more = ""","title":"Trip","isGroup":true"""))
        assertTrue(style().isGroupConversation)
        assertEquals("Trip", style().conversationTitle)
        Receiver.handle(app, message(chat("m2"), "collapseId" to "mine"), System.currentTimeMillis(), 600)
        // And the summary of those with no group, which comes at as many as Android itself would group.
        val summary = setOf(NotificationDrawer.summaryTag(NotificationDrawer.LOOSE))
        assertEquals(setOf("pushroute.conversation.c1", "mine"), manager.activeNotifications.map { it.tag }.toSet() - summary)
    }

    @Test fun `a reply stays under the messages, and the next one after it`() {
        val first = arrives(chat("m1"), "body" to "One")
        val action = first.actions.single()
        val intent = Intent(shadowOf(action.actionIntent).savedIntent)
        RemoteInput.addResultsToIntent(action.remoteInputs, intent, android.os.Bundle().apply { putCharSequence(NotificationDrawer.REPLY, "Yes") })
        NotificationActionReceiver().onReceive(app, intent)
        assertEquals(listOf("Ana: One", "null: Yes"), written())
        arrives(chat("m2"), "body" to "Two")
        assertEquals(listOf("Ana: One", "null: Yes", "Ana: Two"), written())
    }

    @Config(shadows = [RemovedShortcuts::class])
    @Test fun `its shortcut opens the link and goes when the person leaves`() {
        shortcuts.addDynamicShortcuts(listOf(android.content.pm.ShortcutInfo.Builder(app, "mine").setShortLabel("Mine").setIntent(Intent(Intent.ACTION_VIEW)).build()))
        val drawn = arrives(chat("m1"))
        assertEquals("pushroute.conversation.c1", drawn.shortcutId)
        val made = shortcuts.dynamicShortcuts.single { it.id == drawn.shortcutId }
        assertEquals("Ana", made.shortLabel)
        assertEquals("shop://chat", made.intent!!.getStringExtra(LiveDrawer.EXTRA_LINK))
        Conversations.forget(app)
        assertEquals(listOf("pushroute.conversation.c1"), RemovedShortcuts.ids)
    }

    private fun own(id: String) = android.content.pm.ShortcutInfo.Builder(app, id).setShortLabel(id).setIntent(Intent(Intent.ACTION_VIEW)).build()

    @Test fun `a conversation takes no room from the shortcuts of the app`() {
        shadowOf(shortcuts).setMaxShortcutCountPerActivity(2)
        shortcuts.addDynamicShortcuts(listOf(own("mine")))
        assertEquals("pushroute.conversation.c1", arrives(chat("m1")).shortcutId)
        // The last place is of the conversations: the newest has it.
        assertTrue(Receiver.handle(app, message(chat("m2").replace("\"c1\"", "\"c2\"")), System.currentTimeMillis(), 600))
        assertEquals(setOf("mine", "pushroute.conversation.c2"), shortcuts.dynamicShortcuts.map { it.id }.toSet())
        // With none left for them, the message shows all the same.
        shortcuts.removeDynamicShortcuts(listOf("pushroute.conversation.c2"))
        shortcuts.addDynamicShortcuts(listOf(own("mine-too")))
        assertTrue(Receiver.handle(app, message(chat("m3").replace("\"c1\"", "\"c3\"")), System.currentTimeMillis(), 600))
        val last = manager.activeNotifications.single { it.tag == "pushroute.conversation.c3" }.notification
        assertNull(last.shortcutId)
        assertEquals("MessagingStyle", last.template())
        assertEquals(setOf("mine", "mine-too"), shortcuts.dynamicShortcuts.map { it.id }.toSet())
    }

    @Config(shadows = [RemovedShortcuts::class])
    @Test fun `its shortcut goes when another person comes, and when the server ends the login`() {
        val server = RecordingTransport()
        Push.start(app, testConfig, server, FakePlatform())
        fun chatComes() {
            RemovedShortcuts.ids = emptyList()
            arrives(chat("m" + System.nanoTime()))
        }
        val gone = { RemovedShortcuts.ids == listOf("pushroute.conversation.c1") }
        chatComes()
        Push.login("user-1", "proof")
        eventually("it is settled") { Push.state.value.let { it.login == LoginStatus.LOGGED_IN && it.pendingChanges == 0 } }
        assertEquals("nobody left", emptyList<String>(), RemovedShortcuts.ids)
        Push.login("user-2", "proof")
        eventually("another person came", gone)
        eventually("it is settled") { Push.state.value.let { it.login == LoginStatus.LOGGED_IN && it.pendingChanges == 0 } }
        chatComes()
        // What the server says of the device has no user any more.
        server.answers["PUT device"] = """{"id":"d","tags":{},"groups":[]}"""
        (Push.runtime!!.setup.platform as FakePlatform).token = "token-2"
        Push.refresh()
        eventually("the login ended", gone)
        Push.shutdown()
    }

    @Test fun `conversations leave places free for the shortcuts that the app adds later`() {
        shadowOf(shortcuts).setMaxShortcutCountPerActivity(15)
        fun comes(name: String) = assertTrue(Receiver.handle(app, message(chat(name).replace("\"c1\"", "\"$name\"")), System.currentTimeMillis(), 600))
        fun ids() = shortcuts.dynamicShortcuts.map { it.id }.toSet()
        for (n in 1..16) comes("a$n")
        assertEquals(10, ids().size)
        assertTrue("pushroute.conversation.a16" in ids())
        val mine = (1..5).map { "mine$it" }
        shortcuts.addDynamicShortcuts(mine.map(::own))
        // And there is place for more of them after the next one.
        comes("b")
        assertEquals(10, ids().size)
        assertTrue(ids().containsAll(mine + "pushroute.conversation.b"))
    }

    /** The server may answer before the SDK looks at the state again, which is then the one that it saw last. */
    @Config(shadows = [RemovedShortcuts::class])
    @Test fun `a change that the server takes while the shortcuts go does not stay pending`() {
        val server = RecordingTransport()
        val answers = java.util.concurrent.Semaphore(0)
        var isHeld = false
        val slow = pushroute.core.HttpTransport { request ->
            if (isHeld && request.method == "PUT" && request.url.endsWith("/device")) answers.acquire()
            server.send(request)
        }
        Push.start(app, testConfig, slow, FakePlatform())
        Push.login("user-1", "proof")
        eventually("it is settled") { Push.state.value.let { it.login == LoginStatus.LOGGED_IN && it.pendingChanges == 0 } }
        arrives(chat("m1"))
        val going = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        RemovedShortcuts.pause = { going.countDown(); goOn.await(30, TimeUnit.SECONDS) }
        try {
            server.answers["PUT device"] = """{"id":"d","tags":{},"groups":[]}"""
            (Push.runtime!!.setup.platform as FakePlatform).token = "token-2"
            isHeld = true
            Push.refresh()
            eventually("the new token is on its way") { Push.state.value.pendingChanges == 1 }
            // For the SDK to be done with that one too: the next that it sees is to be the last.
            Thread.sleep(200)
            isHeld = false
            answers.release()
            assertTrue("the login ended", going.await(30, TimeUnit.SECONDS))
            val engine = Push.runtime!!.engine!!
            eventually("it is settled") { engine.statusNow.pendingChanges == 0 }
            Push.User.addTag("plan", "pro")
            eventually("the server has the tag") { "PATCH device/tags" in server.calls && engine.statusNow.pendingChanges == 0 }
        } finally {
            answers.release()
            RemovedShortcuts.pause = {}
            goOn.countDown()
        }
        eventually("the app hears it") { Push.state.value.pendingChanges == 0 }
        Push.shutdown()
    }

    @Config(sdk = [24])
    @Test fun `on Android 7 it shows who writes, and needs no shortcut`() {
        val drawn = arrives(chat("m1"), "body" to "One")
        assertEquals("MessagingStyle", drawn.template())
        assertEquals(listOf("Ana: One"), written())
        assertNotNull(drawn.getLargeIcon())
    }
}
