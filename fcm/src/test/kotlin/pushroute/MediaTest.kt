package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ProviderInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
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

/** The pictures of a notification, from real sockets to the notification drawn, with Android's own decoder. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MediaTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val server = MediaServer()
    private val folder get() = MediaLoader.folder(app)

    @Before fun start() {
        Push.shutdown()
        Push.setLogLevel(LogLevel.NONE)
        MediaLoader.open = server.open
        // As the system does when the app starts. It remembers its folder, which here is another one in each test.
        Robolectric.buildContentProvider(PushMediaProvider::class.java)
            .create(ProviderInfo().apply { authority = app.packageName + ".pushroute.media"; grantUriPermissions = true })
        // The first picture loads Android's decoder, which takes longer here than some of the waits below.
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    @After fun stop() {
        MediaLoader.open = { it.openConnection() as java.net.HttpURLConnection }
        MediaLoader.wait = MediaLoader.WAIT
        server.close()
    }

    private fun show(push: String): Notification {
        assertTrue(Receiver.handle(app, message(push), System.currentTimeMillis(), 600))
        return shadowOf(manager).getNotification("m1", NotificationDrawer.ID)!!
    }

    private fun image(url: String, more: String = "") = show("""{"id":"m1","image":"$url"$more}""")
    private val Notification.template get() = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().substringAfterLast('$')
    @Suppress("DEPRECATION") private val Notification.picture get() = extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE)
    @Suppress("DEPRECATION") private val Notification.moving get() = extras.getParcelable<Icon>(Notification.EXTRA_PICTURE_ICON)
    private val Notification.small get() = (getLargeIcon().loadDrawable(app) as BitmapDrawable).bitmap
    private fun leftovers() = folder.listFiles().orEmpty().map { it.name }

    /** Drawn all the same, with its texts and nothing else. */
    private fun assertPlain(notification: Notification) {
        assertEquals("Hi", notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("BigTextStyle", notification.template)
        assertNull(notification.getLargeIcon())
        assertEquals(emptyList<String>(), leftovers())
    }

    private fun png(width: Int, height: Int, color: Int): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    @Test fun `a picture is drawn large, and small while closed`() {
        val drawn = image(server.file("/a.png", "image/png", Pictures.png(400, 200)))
        assertEquals("BigPictureStyle", drawn.template)
        assertEquals(320 to 160, drawn.picture!!.let { it.width to it.height })
        assertEquals("there", drawn.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT).toString())
        assertNotNull(drawn.getLargeIcon())
        assertEquals(emptyList<String>(), leftovers())
        // A store that does not know the type.
        assertEquals("BigPictureStyle", image(server.file("/b", "application/octet-stream", Pictures.png(10, 10)).also { again() }).template)
        assertEquals("BigPictureStyle", image(server.file("/c", null, Pictures.png(10, 10), length = null).also { again() }).template)
    }

    /** The next message is another one with the same id. */
    private fun again() {
        File(app.noBackupFilesDir, "pushroute/seen").delete()
        manager.cancelAll()
    }

    @Test fun `a server that never answers, or sends a byte now and then, does not hold the notification`() {
        MediaLoader.wait = 600
        val silent = server.at("/silent") { Thread.sleep(5_000) }
        val slow = server.at("/slow") { out ->
            out.write(server.head("image/png", null))
            while (true) { out.write(0x89); out.flush(); Thread.sleep(50) }
        }
        for (address in listOf(silent, slow)) {
            again()
            val start = System.nanoTime()
            val drawn = image(address)
            val took = (System.nanoTime() - start) / 1_000_000
            assertTrue("$took ms", took in 500..2_500)
            assertEquals("BigTextStyle", drawn.template)
            eventually("nothing is left of $address") { leftovers().isEmpty() }
        }
    }

    @Test fun `one picture that is slow does not take the other with it`() {
        // It never comes, however long it is waited for: with the other one behind it, neither would.
        val over = CountDownLatch(1)
        val slow = server.at("/slow") { over.await() }
        val icon = server.file("/i.png", "image/png", Pictures.png(100, 100))
        try {
            // A machine with much to do may need longer for the good one: it gets more time, and nothing else changes.
            val shown = listOf(1_000L, 5_000L, 25_000L).any { wait ->
                MediaLoader.wait = wait
                val start = System.nanoTime()
                val drawn = image(slow, ""","largeIcon":"$icon"""")
                assertTrue("the slow one was waited for", (System.nanoTime() - start) / 1_000_000 >= wait)
                assertEquals("BigTextStyle", drawn.template)
                (drawn.getLargeIcon() != null).also { if (!it) again() }
            }
            assertTrue("the one that is ready shows", shown)
        } finally {
            over.countDown()
        }
    }

    @Test fun `pictures are opened one after another`() {
        val icon = server.file("/i.png", "image/png", Pictures.png(100, 100))
        MediaLoader.wait = 600
        // Another one is being opened.
        MediaLoader.opening.acquire()
        try {
            assertNull(show("""{"id":"m1","largeIcon":"$icon"}""").getLargeIcon())
            // The one that waited gives up as the notification does, a moment before or after.
            eventually("nothing is left of it") { leftovers().isEmpty() }
        } finally {
            MediaLoader.opening.release()
        }
        again()
        MediaLoader.wait = 25_000
        assertNotNull(show("""{"id":"m1","largeIcon":"$icon"}""").getLargeIcon())
        assertEquals("one that fails leaves its place too", 1, MediaLoader.opening.availablePermits())
    }

    @Test fun `a page of a carousel that is out of all measure is not opened whole`() {
        val long = server.file("/long.png", "image/png", Pictures.png(800, 20_000))
        val usual = server.file("/usual.png", "image/png", Pictures.png(1_600, 800))
        val push = """{"id":"m1","carousel":[{"image":"$usual"},{"image":"$long"}]}"""
        MediaLoader.wait = 25_000
        show(push)
        val pages = List(2) { index -> android.graphics.BitmapFactory.decodeFile(MediaLoader.page(app, PushNotification.parse(message(push))!!, index).path) }
        assertEquals(listOf(800 to 400, 163 to 400), pages.map { it.width to it.height })
    }

    @Test fun `a picture inside the app that is slow is not waited for, and is there the next time`() {
        val bytes = Pictures.png(100, 100)
        val slow = server.at("/slow") { out ->
            Thread.sleep(800)
            out.write(server.head("image/png", bytes.size.toLong()))
            out.write(bytes)
        }
        val start = System.nanoTime()
        assertNull(MediaLoader.inApp(app, slow, 200))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 700)
        eventually("it came all the same") { File(app.cacheDir, "pushroute-inapp").listFiles().orEmpty().isNotEmpty() }
        server.close()
        assertNotNull(MediaLoader.inApp(app, slow, 200))
    }

    @Test fun `the time is one for both`() {
        MediaLoader.wait = 600
        val slow = server.at("/slow") { Thread.sleep(5_000) }
        val start = System.nanoTime()
        image(slow, ""","largeIcon":"$slow"""")
        assertTrue((System.nanoTime() - start) / 1_000_000 < 1_100)
    }

    @Test fun `what is not a picture is left out`() {
        assertPlain(image(server.file("/page", "text/html", "<html></html>".toByteArray())))
        again()
        // One that says it is.
        assertPlain(image(server.file("/liar", "image/png", "<html></html>".toByteArray())))
        again()
        assertPlain(image(server.file("/svg", "image/svg+xml", "<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray())))
        again()
        assertPlain(image(server.file("/empty", "image/png", ByteArray(0))))
        again()
        assertPlain(image("https://media.test/none"))
    }

    @Test fun `a file that is too large is refused by what it says, and by what it sends`() {
        var sent = 0L
        val says = server.at("/says") { it.write(server.head("image/png", 11L * 1024 * 1024)); Thread.sleep(200) }
        val start = System.nanoTime()
        assertPlain(image(says))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
        again()
        val sends = server.at("/sends") { out ->
            out.write(server.head("image/png", null))
            val block = ByteArray(64 * 1024)
            while (sent < 100L * 1024 * 1024) { out.write(block); sent += block.size }
        }
        assertPlain(image(sends))
        eventually("the server stops") { val before = sent; Thread.sleep(100); before == sent }
        assertTrue("$sent", sent in 10L * 1024 * 1024..30L * 1024 * 1024)
    }

    @Test fun `a redirect is followed to https and to nothing else`() {
        val good = server.file("/a.png", "image/png", Pictures.png(10, 10))
        assertEquals("BigPictureStyle", image(server.redirect("/r", "/a.png")).template)
        again()
        assertEquals("BigPictureStyle", image(server.redirect("/r2", good)).template)
        server.asked.clear()
        for (to in listOf("http://media.test/a.png", "file:///etc/hosts", "ftp://media.test/a.png")) {
            again()
            assertPlain(image(server.redirect("/bad", to)))
        }
        // The other address was not even opened.
        assertEquals(List(3) { "https://media.test/bad" }, server.asked.toList())
        again()
        assertPlain(image(server.redirect("/loop", "/loop")))
        assertTrue(server.asked.size < 12)
    }

    @Test fun `a huge picture is opened small, and one out of all measure not at all`() {
        // 24 million pixels: 96 MB if it were opened whole.
        val drawn = image(server.file("/huge.png", "image/png", Pictures.png(6_000, 4_000)))
        assertEquals(320 to 213, drawn.picture!!.let { it.width to it.height })
        again()
        // A few bytes that say they are 900 million pixels.
        assertPlain(image(server.file("/bomb.png", "image/png", Pictures.png(30_000, 30_000, rows = 10))))
        again()
        assertPlain(image(server.file("/gif", "image/gif", "GIF89a".toByteArray() + byteArrayOf(-1, -1, -1, -1, 0, 0, 0, 0x3B))))
    }

    @Test fun `a moving picture goes as an address where the system moves it`() {
        val drawn = image(server.file("/a.gif", "image/gif", Pictures.gif(60, 30)))
        assertEquals("BigPictureStyle", drawn.template)
        assertEquals("content://${app.packageName}.pushroute.media/media/m1.gif", drawn.moving!!.uri.toString())
        assertNull(drawn.picture)
        assertNotNull(drawn.getLargeIcon())
        assertEquals(listOf("m1.gif"), leftovers())
    }

    @Config(sdk = [30])
    @Test fun `before Android 12 a moving picture is a still`() {
        val drawn = image(server.file("/a.gif", "image/gif", Pictures.gif(60, 30)))
        assertEquals(60, drawn.picture!!.width)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun `the file of a moving picture goes once its notification is gone`() {
        image(server.file("/a.gif", "image/gif", Pictures.gif(60, 30)))
        // What the end of a process leaves.
        File(folder, "fetch1.part").writeText("x")
        folder.listFiles()!!.forEach { it.setLastModified(System.currentTimeMillis() - 120_000) }
        MediaLoader.sweep(app)
        assertEquals(listOf("m1.gif"), leftovers())
        manager.cancelAll()
        MediaLoader.sweep(app)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun `a video is its picture with a play mark`() {
        val drawn = image(server.file("/a.gif", "image/gif", Pictures.gif(200, 100)), ""","video":"https://media.test/v.mp4"""")
        // A GIF does not move under the mark.
        assertNull(drawn.moving)
        val picture = drawn.picture!!
        assertEquals(Color.WHITE, picture.getPixel(100, 50))
        assertEquals(Color.rgb(0x1B, 0x7A, 0x43), picture.getPixel(198, 2))
        // The video itself is never fetched.
        assertEquals(listOf("https://media.test/a.gif"), server.asked.toList())
        again()
        assertEquals("BigTextStyle", show("""{"id":"m1","video":"https://media.test/v.mp4"}""").template)
    }

    private fun largeIcon(bytes: ByteArray): Bitmap {
        again()
        val drawn = show("""{"id":"m1","largeIcon":"${server.file("/i.png", "image/png", bytes)}"}""")
        return drawn.small
    }

    @Test fun `the large icon is round, unless it has a shape of its own`() {
        val face = largeIcon(png(300, 200, Color.RED))
        assertEquals(face.width, face.height)
        assertTrue(face.width <= 64)
        assertEquals(0, Color.alpha(face.getPixel(0, 0)))
        assertEquals(Color.RED, face.getPixel(face.width / 2, face.height / 2))

        val logo = largeIcon(png(400, 100, Color.RED))
        assertEquals(4, logo.width / logo.height)
        assertEquals(Color.RED, logo.getPixel(0, 0))

        val crest = ByteArrayOutputStream().also { out ->
            Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply { for (x in 0 until 100) for (y in 5 until 100) setPixel(x, y, Color.BLUE) }
                .compress(Bitmap.CompressFormat.PNG, 100, out)
        }.toByteArray()
        assertEquals(Color.BLUE, largeIcon(crest).let { it.getPixel(0, it.height - 1) })
    }

    @Test fun `the large icon stays when the picture opens`() {
        val icon = server.file("/i.png", "image/png", png(50, 50, Color.RED))
        val drawn = image(server.file("/a.png", "image/png", Pictures.png(40, 20)), ""","largeIcon":"$icon"""")
        val small = drawn.small
        assertEquals(Color.RED, small.getPixel(small.width / 2, small.height / 2))
        assertFalse(drawn.extras.containsKey(Notification.EXTRA_LARGE_ICON_BIG))
    }
}
