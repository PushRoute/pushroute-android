package pushroute

import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class NotificationDrawerTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun parse(push: String, vararg more: Pair<String, String>) = PushNotification.parse(message(push, *more))!!
    private fun shown(tag: String): Notification? = shadowOf(manager).getNotification(tag, NotificationDrawer.ID)

    private val full = """{"id":"m1","url":"https://example.com/page","data":{"k":"v"},
        "buttons":[{"id":"yes","text":"Yes","url":"https://example.com/yes"},{"id":"no","text":"No","url":"shop://no"},{"id":"later","text":"Later","url":"shop://later"}],"group":"news"}"""

    @Test fun `draws the texts, the buttons, the group and the number`() {
        NotificationDrawer.show(app, parse(full, "subtitle" to "For you", "badge" to "7"))
        val notification = shown("m1")!!
        assertEquals("Hi", notification.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("there", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("there", notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString())
        assertEquals("For you", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        assertEquals(listOf("Yes", "No", "Later"), notification.actions.map { it.title.toString() })
        assertEquals("news", notification.group)
        assertEquals(7, notification.number)
        assertTrue(notification.flags and Notification.FLAG_AUTO_CANCEL != 0)
        assertEquals(NotificationDrawer.DEFAULT_CHANNEL, notification.channelId)
        assertEquals(R.drawable.pushroute_ic_notification, notification.smallIcon.resId)
    }

    @Test fun `the least a notification has`() {
        NotificationDrawer.show(app, PushNotification.parse(mapOf("title" to "Only a title", "push" to """{"id":"m1"}"""))!!)
        val notification = shown("m1")!!
        assertEquals("Only a title", notification.extras.getString(Notification.EXTRA_TITLE))
        assertNull(notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertNull(notification.actions)
        // Of the SDK, and with no summary while it is alone: it shows as one with no group.
        assertEquals(NotificationDrawer.LOOSE, notification.group)
        assertEquals(0, notification.number)
        assertEquals(1, shadowOf(manager).size())
    }

    @Test fun `makes its own channel, and uses the one of the message only if the app made it`() {
        NotificationDrawer.show(app, parse("""{"id":"m1","channel":"offers"}"""))
        assertEquals(NotificationDrawer.DEFAULT_CHANNEL, shown("m1")!!.channelId)
        val made = manager.getNotificationChannel(NotificationDrawer.DEFAULT_CHANNEL)
        assertEquals("Notifications", made.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, made.importance)

        manager.createNotificationChannel(NotificationChannel("offers", "Offers", NotificationManager.IMPORTANCE_LOW))
        NotificationDrawer.show(app, parse("""{"id":"m2","channel":"offers"}"""))
        assertEquals("offers", shown("m2")!!.channelId)
        NotificationDrawer.show(app, parse("""{"id":"m3"}"""))
        assertEquals(NotificationDrawer.DEFAULT_CHANNEL, shown("m3")!!.channelId)
    }

    @Test fun `a message that names no channel goes to the one of the manifest, once the app made it`() {
        shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo!!.metaData =
            android.os.Bundle().apply { putString(NotificationDrawer.META_CHANNEL, "loud") }
        try {
            // Not made yet: the SDK's own.
            NotificationDrawer.show(app, parse("""{"id":"m1"}"""))
            assertEquals(NotificationDrawer.DEFAULT_CHANNEL, shown("m1")!!.channelId)

            manager.createNotificationChannel(NotificationChannel("loud", "Loud", NotificationManager.IMPORTANCE_HIGH))
            NotificationDrawer.show(app, parse("""{"id":"m2"}"""))
            assertEquals("loud", shown("m2")!!.channelId)
            // One the message names, and the app made, still wins; one it did not make goes to the manifest's.
            manager.createNotificationChannel(NotificationChannel("offers", "Offers", NotificationManager.IMPORTANCE_LOW))
            NotificationDrawer.show(app, parse("""{"id":"m3","channel":"offers"}"""))
            assertEquals("offers", shown("m3")!!.channelId)
            NotificationDrawer.show(app, parse("""{"id":"m4","channel":"unknown"}"""))
            assertEquals("loud", shown("m4")!!.channelId)
        } finally {
            shadowOf(app.packageManager).getInternalMutablePackageInfo(app.packageName).applicationInfo!!.metaData = null
        }
    }

    @Test fun `a message with the same collapse id takes the place of the one before`() {
        NotificationDrawer.show(app, PushNotification.parse(mapOf("title" to "1 new", "collapseId" to "inbox", "push" to """{"id":"m1"}"""))!!)
        NotificationDrawer.show(app, PushNotification.parse(mapOf("title" to "2 new", "collapseId" to "inbox", "push" to """{"id":"m2"}"""))!!)
        assertEquals(1, shadowOf(manager).size())
        assertEquals("2 new", shown("inbox")!!.extras.getString(Notification.EXTRA_TITLE))

        // Without one, each message is its own.
        NotificationDrawer.show(app, parse("""{"id":"m3"}"""))
        NotificationDrawer.show(app, parse("""{"id":"m4"}"""))
        assertEquals(setOf("inbox", "m3", "m4"), manager.activeNotifications.map { it.tag }.toSet() - NotificationDrawer.summaryTag(NotificationDrawer.LOOSE))
    }

    @Test fun `a group has a summary, which goes away with its last notification`() {
        val first = parse("""{"id":"m1","group":"news"}""")
        val second = parse("""{"id":"m2","group":"news"}""")
        NotificationDrawer.show(app, first)
        NotificationDrawer.show(app, second)
        val summary = shown(NotificationDrawer.summaryTag("news"))!!
        assertTrue(summary.flags and Notification.FLAG_GROUP_SUMMARY != 0)
        assertEquals("news", summary.group)
        assertEquals(3, shadowOf(manager).size())

        NotificationDrawer.dismiss(app, first)
        assertNotNull(shown(NotificationDrawer.summaryTag("news")))
        NotificationDrawer.dismiss(app, second)
        assertEquals(0, shadowOf(manager).size())
    }

    @Config(sdk = [24])
    @Test fun `from Android 7 the messages of a group go under its summary`() {
        NotificationDrawer.show(app, parse("""{"id":"m1","group":"news"}"""))
        NotificationDrawer.show(app, parse("""{"id":"m2","group":"news"}"""))
        assertEquals(3, shadowOf(manager).size())
        assertNotNull(shown(NotificationDrawer.summaryTag("news")))
        assertEquals("news", shadowOf(manager).allNotifications.first { it.flags and Notification.FLAG_GROUP_SUMMARY == 0 }.group)
    }

    @Config(sdk = [23])
    @Test fun `before Android 7 each message of a group is a notification of its own, without a summary`() {
        val first = parse("""{"id":"m1","group":"news"}""")
        NotificationDrawer.show(app, first)
        NotificationDrawer.show(app, parse("""{"id":"m2","group":"news"}"""))
        // A phone there would show only the summary: both messages are on the screen instead.
        assertEquals(2, shadowOf(manager).size())
        assertNull(shown(NotificationDrawer.summaryTag("news")))
        assertTrue(shadowOf(manager).allNotifications.all { it.group == null })
        NotificationDrawer.dismiss(app, first)
        assertEquals(1, shadowOf(manager).size())
        assertEquals(1, NotificationDrawer.clearAll(app))
    }

    @Test fun `the summary of a group is its newest notification, in text and in tap`() {
        fun titled(id: String, title: String) = PushNotification.parse(mapOf("title" to title, "body" to "about $title", "push" to """{"id":"$id","group":"news"}"""))!!
        fun summary() = shown(NotificationDrawer.summaryTag("news"))!!
        fun opens() = PushNotification.fromJson(shadowOf(summary().contentIntent).savedIntent.getStringExtra(NotificationDrawer.EXTRA_NOTIFICATION)!!)!!.messageId
        val first = titled("m1", "First")
        val second = titled("m2", "Second")
        NotificationDrawer.show(app, first)
        NotificationDrawer.show(app, second)
        assertEquals("Second", summary().extras.getString(Notification.EXTRA_TITLE))
        assertEquals("about Second", summary().extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals("m2", opens())
        // Android would take the whole group away with it.
        assertEquals(0, summary().flags and Notification.FLAG_AUTO_CANCEL)

        // The newest is gone: the next one stands for the group.
        NotificationDrawer.dismiss(app, second)
        assertEquals("First", summary().extras.getString(Notification.EXTRA_TITLE))
        assertEquals("m1", opens())
        NotificationDrawer.dismiss(app, first)
        assertEquals(0, shadowOf(manager).size())
    }

    @Test fun `a picture makes it a big picture`() {
        val picture = Bitmap.createBitmap(4, 2, Bitmap.Config.ARGB_8888)
        val notification = NotificationDrawer.build(app, parse("""{"id":"m1","image":"https://example.com/a.png"}"""), Media(picture)).build()
        assertTrue(notification.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().endsWith("BigPictureStyle"))
        assertEquals("there", notification.extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT).toString())
        // The picture could not be fetched: the same message, as text.
        val plain = NotificationDrawer.build(app, parse("""{"id":"m1","image":"https://example.com/a.png"}"""), Media.NONE).build()
        assertTrue(plain.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().endsWith("BigTextStyle"))
    }

    @Config(sdk = [23])
    @Test fun `the sound, where the notification still decides it`() {
        val usual = NotificationDrawer.build(app, parse("""{"id":"m1"}"""), Media.NONE).build()
        assertTrue(usual.defaults and Notification.DEFAULT_SOUND != 0)
        assertEquals(Notification.PRIORITY_HIGH, usual.priority)
        val named = NotificationDrawer.build(app, parse("""{"id":"m1"}""", "sound" to "default"), Media.NONE).build()
        assertTrue(named.defaults and Notification.DEFAULT_SOUND != 0)
        val none = NotificationDrawer.build(app, parse("""{"id":"m1"}""", "sound" to "none"), Media.NONE).build()
        assertEquals(0, none.defaults and Notification.DEFAULT_SOUND)
        assertNull(none.sound)
        // A sound the app does not have: better the usual one than none.
        val unknown = NotificationDrawer.build(app, parse("""{"id":"m1"}""", "sound" to "chime.wav"), Media.NONE).build()
        assertTrue(unknown.defaults and Notification.DEFAULT_SOUND != 0)
    }

    @Test fun `no sound, where the channel decides it`() {
        val none = NotificationDrawer.build(app, parse("""{"id":"m1"}""", "sound" to "none"), Media.NONE).build()
        // How Android is told that this one must not alert.
        assertEquals(Notification.GROUP_ALERT_SUMMARY, none.groupAlertBehavior)
    }

    // Buttons that open nothing

    private fun button(json: String, icon: String = "") = parse("""{"id":"m1","url":"https://example.com","buttons":[{"id":"a","text":"A"$json$icon}]}""")
        .let { NotificationDrawer.build(app, it, Media.NONE).build().actions.single() }

    @Test fun `a button that only answers calls a receiver, and one with a link an activity`() {
        val answer = shadowOf(button("").actionIntent)
        assertTrue(answer.isBroadcastIntent)
        assertEquals(NotificationActionReceiver::class.java.name, answer.savedIntent.component!!.className)
        assertTrue(answer.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertTrue(shadowOf(button(""","url":"shop://x"""").actionIntent).isActivityIntent)
    }

    @Test fun `a reply asks for a text, and only its intent can be written to`() {
        val notification = NotificationDrawer.build(
            app, parse("""{"id":"m1","buttons":[{"id":"say","text":"Reply","reply":true,"placeholder":"Your answer"},{"id":"no","text":"No"},{"id":"go","text":"Go","url":"shop://x"}]}"""), Media.NONE,
        ).build()
        val (say, no, go) = notification.actions
        assertEquals("Your answer", say.remoteInputs.single().label.toString())
        assertTrue(say.remoteInputs.single().allowFreeFormInput)
        assertEquals(Notification.Action.SEMANTIC_ACTION_REPLY, say.semanticAction)
        val intents = listOf(say, no, go).map { shadowOf(it.actionIntent) } + shadowOf(notification.contentIntent)
        assertEquals(listOf(true, false, false, false), intents.map { it.flags and PendingIntent.FLAG_MUTABLE != 0 })
        assertEquals(listOf(false, true, true, true), intents.map { it.flags and PendingIntent.FLAG_IMMUTABLE != 0 })
        // Explicit: whatever is written into it goes to this app.
        assertEquals(app.packageName, intents[0].savedIntent.component!!.packageName)
        // With nothing to say in the field, the text of the button.
        assertEquals("A", button(""","reply":true""").remoteInputs.single().label.toString())
    }

    @Config(sdk = [23])
    @Test fun `on Android 6 a reply is a button that opens the app`() {
        assertTrue(shadowOf(button(""","reply":true""").actionIntent).isActivityIntent)
    }

    @Test fun `a button has the drawable it names, if the app has it`() {
        @Suppress("DEPRECATION") fun icon(name: String) = button("", ""","icon":"$name"""").icon
        assertEquals(R.drawable.pushroute_ic_notification, icon("pushroute_ic_notification"))
        for (name in listOf("arrowshape.turn.up.left", "none", "0", "-", R.drawable.pushroute_ic_notification.toString())) assertEquals(name, 0, icon(name))
    }

    @Test fun `the colour is the one of the message`() {
        assertEquals(0xFF1B7A43.toInt(), NotificationDrawer.build(app, parse("""{"id":"m1","color":"#1B7A43"}"""), Media.NONE).build().color)
        assertEquals(0, NotificationDrawer.build(app, parse("""{"id":"m1","color":"green"}"""), Media.NONE).build().color)
    }

    private fun loose(id: String, more: String = "") = PushNotification.parse(mapOf("title" to id, "body" to "b", "push" to """{"id":"$id"$more}"""))!!
    private fun tapped(notification: Notification) = PushNotification.fromJson(shadowOf(notification.contentIntent).savedIntent.getStringExtra(NotificationDrawer.EXTRA_NOTIFICATION)!!)!!.messageId

    @Test fun `several with no group get one of the SDK, whose tap is the one of the newest`() {
        val summary = NotificationDrawer.summaryTag(NotificationDrawer.LOOSE)
        // What the app, or another library of it, shows by itself.
        manager.createNotificationChannel(NotificationChannel("app", "App", NotificationManager.IMPORTANCE_DEFAULT))
        repeat(3) { manager.notify("own$it", 7, Notification.Builder(app, "app").setSmallIcon(R.drawable.pushroute_ic_notification).build()) }
        NotificationDrawer.show(app, parse("{\"id\":\"g1\",\"group\":\"news\"}"))
        val many = NotificationDrawer.many
        for (at in 1 until many) NotificationDrawer.show(app, loose("m$at"))
        assertNull("fewer than Android groups by itself", shown(summary))
        NotificationDrawer.show(app, loose("m$many"))
        assertEquals("m$many", tapped(shown(summary)!!))
        assertTrue(shown(summary)!!.flags and Notification.FLAG_GROUP_SUMMARY != 0)
        assertEquals(List(3) { null }, List(3) { shadowOf(manager).getNotification("own$it", 7)!!.group })
        assertEquals("news", shown("g1")!!.group)

        // The tap: that one goes, and the summary is of the newest left, down to the last.
        for (at in many downTo 2) {
            NotificationDrawer.dismiss(app, loose("m$at"))
            assertNull(shown("m$at"))
            assertEquals("m${at - 1}", tapped(shown(summary)!!))
        }
        NotificationDrawer.show(app, loose("again"))
        assertEquals("there is a summary already", "again", tapped(shown(summary)!!))
        for (id in listOf("again", "m1")) NotificationDrawer.dismiss(app, loose(id))
        assertNull(shown(summary))
        assertNotNull(shadowOf(manager).getNotification("own0", 7))
    }

    @Test fun `the quiet ones are apart from those that interrupt`() {
        manager.createNotificationChannel(NotificationChannel("quiet", "Quiet", NotificationManager.IMPORTANCE_LOW))
        for (at in 1..NotificationDrawer.many) NotificationDrawer.show(app, loose("q$at", ",\"channel\":\"quiet\""))
        NotificationDrawer.show(app, loose("m1"))
        assertEquals(NotificationDrawer.QUIET, shown("q1")!!.group)
        assertEquals(NotificationDrawer.LOOSE, shown("m1")!!.group)
        assertNotNull(shown(NotificationDrawer.summaryTag(NotificationDrawer.QUIET)))
        assertNull(shown(NotificationDrawer.summaryTag(NotificationDrawer.LOOSE)))
    }

    @Test fun `taking it away only concerns the summary of its group`() {
        val loose = shadowOf(NotificationDrawer.build(app, parse("""{"id":"m1"}"""), Media.NONE).build().deleteIntent)
        assertEquals(NotificationDrawer.LOOSE, loose.savedIntent.getStringExtra(NotificationDrawer.EXTRA_GROUP))
        val intent = shadowOf(NotificationDrawer.build(app, parse(full), Media.NONE).build().deleteIntent)
        assertTrue(intent.isBroadcast)
        assertTrue(intent.flags and PendingIntent.FLAG_IMMUTABLE != 0)
        // It carries no message.
        assertEquals(setOf(NotificationDrawer.EXTRA_GROUP), intent.savedIntent.extras!!.keySet())
    }

    /** What the system does when a person swipes one away. */
    private fun swipe(tag: String) {
        val notification = shown(tag)!!
        manager.cancel(tag, NotificationDrawer.ID)
        NotificationActionReceiver().onReceive(app, shadowOf(notification.deleteIntent).savedIntent)
    }

    @Test fun `the summary never keeps showing one that was swiped away`() {
        fun titled(id: String) = PushNotification.parse(mapOf("title" to id, "push" to """{"id":"$id","group":"news"}"""))!!
        fun title() = shown(NotificationDrawer.summaryTag("news"))?.extras?.getString(Notification.EXTRA_TITLE)
        for (id in listOf("m1", "m2", "m3")) NotificationDrawer.show(app, titled(id))
        assertEquals("m3", title())
        swipe("m3")
        // These tests give every notification the same moment: either of the two that are left.
        assertTrue(title() in listOf("m1", "m2"))
        assertEquals(3, shadowOf(manager).size())
        swipe("m1")
        assertEquals("m2", title())
        swipe("m2")
        assertEquals(0, shadowOf(manager).size())

        // The whole group at once: it does not come back.
        for (id in listOf("m1", "m2")) NotificationDrawer.show(app, titled(id))
        val intents = listOf("m1", "m2").map { shadowOf(shown(it)!!.deleteIntent).savedIntent }
        manager.cancel(NotificationDrawer.summaryTag("news"), NotificationDrawer.ID)
        manager.cancel("m1", NotificationDrawer.ID)
        intents.forEach { NotificationActionReceiver().onReceive(app, it) }
        assertNull(title())
    }

    @Test fun `a tap goes straight to an activity, and each button has its own`() {
        NotificationDrawer.show(app, parse(full))
        val notification = shown("m1")!!
        val intents = listOf(notification.contentIntent) + notification.actions.map { it.actionIntent }
        for (intent in intents) {
            val shadow = shadowOf(intent)
            // Not a service nor a receiver: Android 12 would refuse to open anything from one.
            assertTrue(shadow.isActivityIntent)
            assertEquals(NotificationOpenActivity::class.java.name, shadow.savedIntent.component!!.className)
            assertTrue(shadow.flags and PendingIntent.FLAG_IMMUTABLE != 0)
            assertEquals("m1", PushNotification.fromJson(shadow.savedIntent.getStringExtra(NotificationDrawer.EXTRA_NOTIFICATION)!!)!!.messageId)
        }
        assertEquals(listOf(null, "yes", "no", "later"), intents.map { shadowOf(it).savedIntent.getStringExtra(NotificationDrawer.EXTRA_BUTTON) })
        assertEquals(4, intents.toSet().size)

        // And the ones of another message are not these.
        NotificationDrawer.show(app, parse("""{"id":"m2"}"""))
        assertNotEquals(notification.contentIntent, shown("m2")!!.contentIntent)
        assertFalse(shadowOf(shown("m2")!!.contentIntent).savedIntent.filterEquals(shadowOf(notification.contentIntent).savedIntent))
    }

    @Test fun `a button called - does not take the tap of its notification`() {
        NotificationDrawer.show(app, parse("""{"id":"m1","url":"shop://page","buttons":[{"id":"-","text":"No","url":"shop://no"}]}"""))
        val notification = shown("m1")!!
        assertNull(shadowOf(notification.contentIntent).savedIntent.getStringExtra(NotificationDrawer.EXTRA_BUTTON))
        assertEquals("-", shadowOf(notification.actions[0].actionIntent).savedIntent.getStringExtra(NotificationDrawer.EXTRA_BUTTON))
    }

    @Test fun `clearAll takes off the screen what came through the platform, and only that`() {
        NotificationDrawer.show(app, parse("""{"id":"m1","group":"news"}"""))
        NotificationDrawer.show(app, parse("""{"id":"m2","group":"news"}"""))
        NotificationDrawer.show(app, parse("""{"id":"m3"}"""))
        // The app's own, with the same id the SDK uses and with another.
        val own = androidx.core.app.NotificationCompat.Builder(app, NotificationDrawer.DEFAULT_CHANNEL).setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("own").build()
        manager.notify("own", NotificationDrawer.ID, own)
        manager.notify(7, own)
        assertEquals(6, manager.activeNotifications.size)

        Push.Notifications.clearAll(app)

        assertEquals(setOf("own" to NotificationDrawer.ID, null to 7), manager.activeNotifications.map { it.tag to it.id }.toSet())
        // A second time finds nothing of the platform.
        Push.Notifications.clearAll(app)
        assertEquals(2, manager.activeNotifications.size)
    }

    @Test fun `setBadge answers that Android has no number of its own`() {
        assertFalse(Push.Notifications.setBadge(3))
    }
}
