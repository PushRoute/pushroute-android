package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushChannelTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun make(id: String = "offers", name: String = "Offers", with: PushChannel.() -> Unit = {}) = Push.Notifications.createChannel(app, PushChannel(id, name).apply(with))

    @Test fun `a channel has what it says`() {
        assertTrue(Push.Notifications.createChannelGroup(app, "shop", "Shop", "Of the shop"))
        assertTrue(
            make {
                description = "What is on sale"
                importance = PushImportance.HIGH
                group = "shop"
                sound = "none"
                vibration = listOf(0, 200, 100)
                light = "#112233"
                badge = false
                visibility = PushVisibility.SECRET
                bypassDnd = true
            },
        )
        val made = manager.getNotificationChannel("offers")
        assertEquals(listOf("Offers", "What is on sale", "shop"), listOf(made.name.toString(), made.description, made.group))
        assertEquals(NotificationManager.IMPORTANCE_HIGH, made.importance)
        assertNull(made.sound)
        assertArrayEquals(longArrayOf(0, 200, 100), made.vibrationPattern)
        assertTrue(made.shouldVibrate() && made.shouldShowLights())
        assertEquals(0xFF112233.toInt(), made.lightColor)
        assertFalse(made.canShowBadge())
        assertEquals(Notification.VISIBILITY_SECRET, made.lockscreenVisibility)
        assertTrue(made.canBypassDnd())
        assertEquals("Of the shop", manager.getNotificationChannelGroup("shop").description)
    }

    @Test fun `one that says nothing sounds and vibrates`() {
        assertTrue(make())
        val made = manager.getNotificationChannel("offers")
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, made.importance)
        assertNotNull(made.sound)
        assertTrue(made.shouldVibrate() && made.canShowBadge())
        assertFalse(made.shouldShowLights())
        // A sound that the app does not have is the default one, and a colour that is none is no light.
        assertTrue(make("other") { sound = "not_there.wav"; light = "red-ish"; vibrates = false })
        val other = manager.getNotificationChannel("other")
        assertNotNull(other.sound)
        assertFalse(other.shouldVibrate() || other.shouldShowLights())
    }

    @Test fun `each importance is the one of Android`() {
        val numbers = listOf(NotificationManager.IMPORTANCE_NONE, NotificationManager.IMPORTANCE_MIN, NotificationManager.IMPORTANCE_LOW, NotificationManager.IMPORTANCE_DEFAULT, NotificationManager.IMPORTANCE_HIGH)
        assertEquals(numbers.size, PushImportance.entries.size)
        for ((one, number) in PushImportance.entries.zip(numbers)) {
            assertTrue(make(one.name) { importance = one })
            assertEquals(number, manager.getNotificationChannel(one.name).importance)
        }
    }

    @Test fun `the messages go to it, and to the default one once it is gone`() {
        make()
        fun drawn() = NotificationDrawer.build(app, PushNotification.parse(message("""{"id":"m","channel":"offers"}"""))!!, Media.NONE).build().channelId
        assertEquals("offers", drawn())
        Push.Notifications.deleteChannel(app, "offers")
        assertNull(manager.getNotificationChannel("offers"))
        assertEquals(NotificationDrawer.DEFAULT_CHANNEL, drawn())
        Push.Notifications.createChannelGroup(app, "shop", "Shop")
        Push.Notifications.deleteChannelGroup(app, "shop")
        assertTrue(manager.notificationChannelGroups.isEmpty())
    }

    @Test fun `one without an id or a name is not made`() {
        for ((id, name) in listOf("" to "Offers", " " to "Offers", "x".repeat(65) to "Offers", "offers" to "")) {
            assertFalse(make(id, name))
            assertFalse(Push.Notifications.createChannelGroup(app, id, name))
        }
        assertTrue(shadowOf(manager).notificationChannels.isEmpty())
    }

    @Config(sdk = [25])
    @Test fun `before Android 8 there are none, and nothing fails`() {
        assertFalse(make())
        assertFalse(Push.Notifications.createChannelGroup(app, "shop", "Shop"))
        Push.Notifications.deleteChannel(app, "offers")
        Push.Notifications.deleteChannelGroup(app, "shop")
    }
}
