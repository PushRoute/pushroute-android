package pushroute

import android.app.Application
import android.graphics.Bitmap
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The pictures of the messages inside the app: what is kept of them, and for how long. `InAppPicturesTests` of iOS has the same. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class InAppPictureTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val server = MediaServer()
    private val kept get() = File(app.cacheDir, "pushroute-inapp").listFiles().orEmpty().toList()

    @Before fun start() {
        Push.setLogLevel(LogLevel.NONE)
        MediaLoader.open = server.open
        // The first picture loads Android's decoder, which takes longer here than some of the waits below.
        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
    }

    @After fun stop() {
        MediaLoader.open = { it.openConnection() as java.net.HttpURLConnection }
        server.close()
    }

    private fun picture(address: String) = MediaLoader.inApp(app, address, 10_000)

    @Test fun `it is fetched once, for a month`() {
        val address = server.file("/a.png", "image/png", Pictures.png(40, 20))
        assertEquals(40 to 20, picture(address)!!.let { it.width to it.height })
        assertNotNull(picture(address))
        assertEquals(1, server.asked.size)
        val day = 86_400_000L
        kept.single().setLastModified(System.currentTimeMillis() - 29 * day)
        assertNotNull(picture(address))
        assertEquals(1, server.asked.size)
        kept.single().setLastModified(System.currentTimeMillis() - 31 * day)
        assertNotNull(picture(address))
        assertEquals(2, server.asked.size)
        assertEquals(1, kept.size)
    }

    /** As from a server that had a bad moment: the message would go without its picture for a month. */
    @Test fun `what is no picture is not kept`() {
        val good = Pictures.png(40, 40)
        for (bad in listOf("<html></html>".toByteArray(), good.copyOf(8), ByteArray(0))) {
            assertNull(picture(server.file("/a.png", "image/png", bad)))
            assertEquals(emptyList<File>(), kept)
        }
        assertNotNull(picture(server.file("/a.png", "image/png", good)))
    }

    @Test fun `one kept that broke is fetched again`() {
        val address = server.file("/a.png", "image/png", Pictures.png(40, 40))
        picture(address)
        kept.single().writeText("not what was written")
        assertNotNull(picture(address))
        assertEquals(2, server.asked.size)
    }

    @Test fun `a message shows without the picture that cannot be had`() {
        assertNull(picture("https://media.test/none.png"))
        assertNull(picture(server.file("/page", "text/html", Pictures.png(4, 4))))
        assertNull(picture(server.redirect("/r", "http://media.test/a.png")))
        server.asked.clear()
        assertNull(picture("http://media.test/a.png"))
        assertEquals("only over https", emptyList<String>(), server.asked)
        assertEquals(emptyList<File>(), kept)
    }

    @Test fun `it is no larger than the screen needs`() {
        val drawn = picture(server.file("/large.png", "image/png", Pictures.png(3_200, 1_600)))!!
        val screen = app.resources.displayMetrics.let { maxOf(it.widthPixels, it.heightPixels) }.coerceIn(320, 1_440)
        assertEquals(screen to screen / 2, drawn.width to drawn.height)
        // One that no screen could need is not even opened. It says how large it is, and has little else.
        assertNull(picture(server.file("/huge.png", "image/png", Pictures.png(30_000, 30_000, rows = 1))))
    }
}
