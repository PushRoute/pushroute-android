package pushroute

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationManager
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.service.notification.StatusBarNotification
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Each kind of notification on a real Android, left on the screen for a moment. With
 * `-Pandroid.testInstrumentationRunnerArguments.shots=true` it opens the shade and keeps a picture
 * of the screen in the files of the test app (`files/shots`), to be looked at.
 */
@RunWith(AndroidJUnit4::class)
class LookTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app: Context = instrumentation.targetContext.applicationContext
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val shots = InstrumentationRegistry.getArguments().getString("shots") == "true"
    private val media = MediaServer()
    private val clicks = CopyOnWriteArrayList<ClickEvent>()

    @Before fun start() {
        Push.shutdown()
        File(app.noBackupFilesDir, "pushroute").deleteRecursively()
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.grantRuntimePermission(app.packageName, "android.permission.POST_NOTIFICATIONS")
        manager.cancelAll()
        eventually("the screen is clean") { manager.activeNotifications.isEmpty() }
        MediaLoader.open = media.open
        Push.start(app, Config("a", "k", "https://none.invalid"), { throw java.io.IOException("no server") }, LivePlatform())
        Push.Notifications.addClickListener { clicks += it }
    }

    @After fun stop() {
        Push.shutdown()
        manager.cancelAll()
        media.close()
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    private fun look(name: String) {
        if (!shots) return
        shell("cmd statusbar expand-notifications")
        // The shade comes down, and a moving picture starts.
        Thread.sleep(2_500)
        val folder = File(app.filesDir, "shots").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { instrumentation.uiAutomation.takeScreenshot().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun shown(tag: String): StatusBarNotification? = manager.activeNotifications.firstOrNull { it.tag == tag }

    private fun arrive(id: String, push: String, title: String, body: String = "The text of the notification, as long as it needs to be."): Notification {
        assertTrue(Receiver.handle(app, mapOf("title" to title, "body" to body, "push" to """{"id":"$id"$push}"""), System.currentTimeMillis(), 600))
        eventually("$id shows") { shown(id) != null }
        return shown(id)!!.notification
    }

    private fun draw(width: Int, height: Int, what: (Canvas, Paint) -> Unit): ByteArray = ByteArrayOutputStream().also {
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { what(Canvas(this), Paint(Paint.ANTI_ALIAS_FLAG)) }.compress(Bitmap.CompressFormat.PNG, 100, it)
    }.toByteArray()

    private val picture by lazy {
        media.file("/p.png", "image/png", draw(1_200, 600) { canvas, paint ->
            paint.shader = LinearGradient(0f, 0f, 1_200f, 600f, Color.rgb(20, 80, 160), Color.rgb(240, 140, 40), Shader.TileMode.CLAMP)
            canvas.drawPaint(paint)
        })
    }
    private val face by lazy {
        media.file("/f.png", "image/png", draw(600, 400) { canvas, paint ->
            canvas.drawColor(Color.rgb(250, 200, 60))
            paint.color = Color.rgb(90, 40, 120)
            canvas.drawCircle(300f, 200f, 110f, paint)
        })
    }

    @Test fun a_picture_a_round_icon_and_a_colour() {
        arrive("m1", ""","image":"$picture","largeIcon":"$face","color":"#C2185B","buttons":[{"id":"go","text":"Open","url":"shop://x"},{"id":"no","text":"Not now"}]""", "Picture, icon, colour")
        look("1-picture")
    }

    @Test fun a_video_has_a_play_mark() {
        arrive("m1", ""","image":"$picture","video":"https://media.test/v.mp4"""", "A video")
        look("2-video")
    }

    @Test fun a_moving_picture() {
        val drawn = arrive("m1", ""","image":"${media.file("/a.gif", "image/gif", Pictures.gif(400, 200))}"""", "A moving picture")
        if (Build.VERSION.SDK_INT >= 31) {
            @Suppress("DEPRECATION") val icon = drawn.extras.getParcelable<Icon>(Notification.EXTRA_PICTURE_ICON)!!
            assertEquals("content", icon.uri.scheme)
            assertTrue(app.contentResolver.openInputStream(icon.uri)!!.use { it.read() } == 'G'.code)
        }
        look("3-gif-a")
        look("3-gif-b")
    }

    @Test fun an_icon_with_its_own_shape() {
        val crest = media.file("/c.png", "image/png", draw(300, 300) { canvas, paint ->
            paint.color = Color.rgb(200, 30, 30)
            canvas.drawPath(android.graphics.Path().apply { moveTo(10f, 10f); lineTo(290f, 10f); lineTo(290f, 170f); lineTo(150f, 290f); lineTo(10f, 170f); close() }, paint)
        })
        arrive("m1", ""","largeIcon":"$crest"""", "A crest")
        look("4-crest")
    }

    /** As the system does it: what was written goes into the mutable intent of the button. */
    @Test fun a_reply_reaches_the_app_and_stays_on_the_notification() {
        // Before Android 7 a notification has no field to write in, and the SDK makes the button a plain one.
        assumeTrue("written replies are from Android 7", Build.VERSION.SDK_INT >= 24)
        val before = arrive(
            "m1", ""","image":"$picture","buttons":[{"id":"say","text":"Reply","reply":true,"placeholder":"Your answer"},{"id":"no","text":"No"}]""", "A question",
        )
        look("5-reply-before")
        val action = before.actions[0]
        val filled = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(action.remoteInputs, filled, Bundle().apply { putCharSequence(action.remoteInputs[0].resultKey, "On my way") })
        action.actionIntent.send(app, 0, filled)
        eventually("the app gets the text") { clicks.singleOrNull()?.replyText == "On my way" }
        eventually("the notification is updated") { shown("m1")?.notification?.actions?.size == 1 }
        val after = shown("m1")!!.notification
        assertTrue(after.extras.getString(Notification.EXTRA_TEMPLATE).orEmpty().endsWith("BigPictureStyle"))
        assertEquals("A question", after.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        look("6-reply-after")
    }

    /** Through the screen: the button, the field and the arrow of the system. Only Google's own screens are known here. */
    @Test fun a_reply_written_on_the_screen() {
        assumeTrue("only with shots=true", shots)
        arrive("m1", ""","buttons":[{"id":"say","text":"Reply","reply":true,"placeholder":"Your answer"},{"id":"no","text":"No"}]""", "Where are you?")
        val ui = instrumentation.uiAutomation
        // The shade is not the active window.
        ui.serviceInfo = ui.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
fun walk(node: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> =
            if (node == null) emptySequence() else sequenceOf(node) + (0 until node.childCount).asSequence().flatMap { walk(node.getChild(it)) }
        fun all(fits: (AccessibilityNodeInfo) -> Boolean) = ui.windows.asSequence().flatMap { walk(it.root) }.filter { it.isVisibleToUser && fits(it) }
        fun id(name: String) = { node: AccessibilityNodeInfo -> node.viewIdResourceName == "com.android.systemui:id/$name" }
        shell("cmd statusbar expand-notifications")
        fun node(what: String, fits: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo {
            var found: AccessibilityNodeInfo? = null
            eventually("$what is on the screen") { found = all(fits).firstOrNull(); found != null }
            return found!!
        }
        node("the button") { it.isClickable && it.text?.toString() == "Reply" }.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        node("the field", id("remote_input_text"))
            .performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Almost there") })
        look("8-writing")
        node("the arrow", id("remote_input_send")).performAction(AccessibilityNodeInfo.ACTION_CLICK)
        eventually("the app gets the text") { clicks.singleOrNull()?.replyText == "Almost there" }
        eventually("nothing turns any more, and the text shows") {
            all { it.text?.toString() == "Almost there" }.any() && all(id("remote_input_progress")).none() && all(id("remote_input_text")).none()
        }
        look("9-written")
    }

    /** Through the screen: the system takes one of a group away, as a person does. */
    @Test fun a_notification_swiped_away_leaves_the_summary() {
        assumeTrue("only with shots=true", shots)
        for (id in listOf("First", "Second", "Third")) arrive(id, ""","group":"news"""", "Title $id")
        val ui = instrumentation.uiAutomation
        ui.serviceInfo = ui.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS }
        fun walk(node: AccessibilityNodeInfo?): Sequence<AccessibilityNodeInfo> =
            if (node == null) emptySequence() else sequenceOf(node) + (0 until node.childCount).asSequence().flatMap { walk(node.getChild(it)) }
        fun all() = ui.windows.asSequence().flatMap { walk(it.root) }.filter { it.isVisibleToUser }
        fun title() = shown(NotificationDrawer.summaryTag("news"))?.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        eventually("the summary is of the newest") { title() == "Title Third" }
        shell("cmd statusbar expand-notifications")
        fun ancestors(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }
        fun dismissable() = all().filter { it.text?.toString() == "Title Third" }.firstNotNullOfOrNull { text -> ancestors(text).firstOrNull { row -> row.actionList.any { it.id == AccessibilityNodeInfo.ACTION_DISMISS } } }
        // Open the group, so that each has a row of its own.
        eventually("the group opens") {
            if (all().count { it.text?.toString()?.startsWith("Title ") == true } >= 3) return@eventually true
            all().flatMap { node -> node.actionList.filter { it.id == AccessibilityNodeInfo.ACTION_EXPAND }.map { node } }.firstOrNull { row -> walk(row).any { it.text?.toString()?.contains("Third") == true } }
                ?.performAction(AccessibilityNodeInfo.ACTION_EXPAND)
            Thread.sleep(500)
            false
        }
        eventually("the newest is swiped away") { dismissable()?.performAction(AccessibilityNodeInfo.ACTION_DISMISS) == true }
        eventually("only that one goes") { shown("Third") == null && shown("First") != null && shown("Second") != null }
        eventually("the summary is of another") { title() == "Title Second" }
        look("10-swiped")
    }

    @Test fun a_button_that_answers_opens_nothing() {
        val drawn = arrive("m1", ""","url":"https://example.com","buttons":[{"id":"yes","text":"Yes"},{"id":"no","text":"No"}]""", "Will you come?")
        look("7-answer")
        drawn.actions[1].actionIntent.send()
        eventually("the app knows") { clicks.singleOrNull()?.buttonId == "no" }
        assertNull(clicks.single().url)
        eventually("it goes away") { shown("m1") == null }
    }
}
