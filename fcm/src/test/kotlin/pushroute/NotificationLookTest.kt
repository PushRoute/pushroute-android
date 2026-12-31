package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationLookTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun of(push: String, id: String = "m1") = PushNotification.parse(message("""{"id":"$id"$push}"""))!!
    private fun drawn(push: String, media: Media = Media.NONE) = NotificationDrawer.build(app, of(push), media).build()
    private fun Notification.has(flag: Int) = flags and flag != 0
    private fun Notification.template() = extras.getString(Notification.EXTRA_TEMPLATE).orEmpty()
    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    @Test fun `what a locked phone shows`() {
        assertEquals(Notification.VISIBILITY_PRIVATE, drawn("").visibility)
        assertNull(drawn("").publicVersion)
        assertEquals(Notification.VISIBILITY_PUBLIC, drawn(""","visibility":"public"""").visibility)
        assertEquals(Notification.VISIBILITY_SECRET, drawn(""","visibility":"secret"""").visibility)

        val instead = drawn(""","publicText":"A new message"""").publicVersion
        assertEquals("A new message", instead.title())
        assertNull(instead.extras.getCharSequence(Notification.EXTRA_TEXT))
        // Nothing to hide, or nothing to show: no other text.
        for (visibility in listOf("public", "secret")) assertNull(drawn(""","visibility":"$visibility","publicText":"x"""").publicVersion)
    }

    @Test fun `the summary of a group hides what its message hides`() {
        fun summary() = shadowOf(manager).getNotification(NotificationDrawer.summaryTag("news"), NotificationDrawer.ID)!!
        val first = of(""","group":"news","visibility":"secret","localOnly":true""", "m1")
        val second = of(""","group":"news","publicText":"One"""", "m2")
        NotificationDrawer.show(app, first)
        assertEquals(Notification.VISIBILITY_SECRET, summary().visibility)
        assertTrue(summary().has(Notification.FLAG_LOCAL_ONLY))
        NotificationDrawer.show(app, second)
        assertEquals(Notification.VISIBILITY_PRIVATE, summary().visibility)
        assertEquals("One", summary().publicVersion.title())
        // Drawn again from the one that is left on the screen.
        NotificationDrawer.dismiss(app, second)
        assertEquals(Notification.VISIBILITY_SECRET, summary().visibility)
        assertTrue(summary().has(Notification.FLAG_LOCAL_ONLY))
    }

    @Test fun `one that stays, for a swipe and for a tap, until a button`() {
        assertTrue(drawn("").has(Notification.FLAG_AUTO_CANCEL))
        val push = ""","ongoing":true,"buttons":[{"id":"end","text":"End","url":"shop://end"}]"""
        NotificationDrawer.show(app, of(push))
        val shown = manager.activeNotifications.single().notification
        assertTrue(shown.has(Notification.FLAG_ONGOING_EVENT))
        assertTrue(!shown.has(Notification.FLAG_AUTO_CANCEL))
        Robolectric.buildActivity(NotificationOpenActivity::class.java, shadowOf(shown.contentIntent).savedIntent).create()
        assertEquals(1, manager.activeNotifications.size)
        Robolectric.buildActivity(NotificationOpenActivity::class.java, shadowOf(shown.actions[0].actionIntent).savedIntent).create()
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test fun `it leaves by itself, stays off the watch and says when it happened`() {
        val usual = drawn("")
        assertEquals(0, usual.timeoutAfter)
        assertTrue(!usual.has(Notification.FLAG_LOCAL_ONLY))
        val one = drawn(""","timeout":90,"localOnly":true,"eventAt":1800000000""")
        assertEquals(90_000, one.timeoutAfter)
        assertTrue(one.has(Notification.FLAG_LOCAL_ONLY))
        assertEquals(1_800_000_000_000, one.`when`)
        assertTrue(one.extras.getBoolean(Notification.EXTRA_SHOW_WHEN))
    }

    @Test fun `the lines are a list, and a picture wins`() {
        val list = drawn(""","lines":["One","Two"]""")
        assertTrue(list.template().endsWith("InboxStyle"))
        assertEquals(listOf("One", "Two"), list.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)!!.map { it.toString() })
        // Closed, it is the text of always.
        assertEquals("there", list.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val picture = Media(Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888))
        assertTrue(drawn(""","lines":["One"]""", picture).template().endsWith("BigPictureStyle"))
    }

    @Test fun `the small icon is a drawable of the app, or the one of always`() {
        val another = app.resources.getIdentifier("notification_bg", "drawable", app.packageName)
        assertTrue(another != 0)
        assertEquals(another, drawn(""","smallIcon":"notification_bg"""").smallIcon.resId)
        assertEquals(R.drawable.pushroute_ic_notification, drawn(""","smallIcon":"not_there"""").smallIcon.resId)
    }

    @Test fun `what a screen reader says`() {
        assertNull(drawn("").tickerText)
        assertEquals("New order", drawn(""","ticker":"New order"""").tickerText.toString())
    }

    @Config(sdk = [25])
    @Test fun `before Android 8, the vibration and the light`() {
        val usual = drawn("")
        assertEquals(Notification.DEFAULT_ALL, usual.defaults)
        val one = drawn(""","vibration":[0,200,100,200],"light":"#112233"""")
        assertArrayEquals(longArrayOf(0, 200, 100, 200), one.vibrate)
        assertEquals(0xFF112233.toInt(), one.ledARGB)
        assertTrue(one.has(Notification.FLAG_SHOW_LIGHTS))
        assertEquals(Notification.DEFAULT_SOUND, one.defaults)
    }

    @Test fun `from Android 8 on they are the channel's`() {
        val one = drawn(""","vibration":[0,200],"light":"#112233"""")
        assertNull(one.vibrate)
        assertEquals(0, one.ledARGB)
        assertNotNull(one.channelId)
    }
}
