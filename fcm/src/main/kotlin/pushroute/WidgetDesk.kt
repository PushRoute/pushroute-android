package pushroute

import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pushroute.core.HttpAnswer
import pushroute.core.Json
import pushroute.core.PushEngine
import pushroute.core.replaceText
import pushroute.core.textOrNull

/** The widgets of the app on the home screen: whether there is one, and having them drawn again. See `docs/widgets.md`. */
internal object WidgetDesk {
    private const val DAY = 86_400L
    private const val WEEK = 7 * DAY

    private val turn = Mutex()

    private fun file(app: Context) = File(Runtime.folder(app), "widgets")

    /** Whether a provider of the app, those of Glance too, has one on the screen. With [again] each is drawn again, as the system does when its time comes. */
    private fun look(app: Context, again: Boolean): Boolean {
        // Null in a device with no home screen, as a watch.
        val manager: AppWidgetManager = AppWidgetManager.getInstance(app) ?: return false
        val providers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) manager.getInstalledProvidersForPackage(app.packageName, null) else manager.installedProviders
        var there = false
        for (one in providers) {
            val provider = one.provider
            // Before Android 8 they are those of every app.
            if (provider.packageName != app.packageName) continue
            val ids = manager.getAppWidgetIds(provider)
            if (ids.isEmpty()) continue
            there = true
            if (again) app.sendBroadcast(Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE).setComponent(provider).putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids))
        }
        return there
    }

    /** The provider then gets what it shows from where it always does. */
    fun redraw(app: Context) { look(app, true) }

    /** The message is for the widgets, and there is nothing in it for the app. */
    fun isFor(data: Map<String, String>): Boolean = Json.parseObject(data["push"].orEmpty())?.get("refresh") == true

    /** What was told is of a device that is no more, also by the module `calls`. */
    fun forget(app: Context) { for (name in listOf("widgets", "calls")) File(Runtime.folder(app), name).delete() }

    /** The platform hears whether there is a widget, when it does not know. What could not be told waits for the next time: the app is opened often. */
    suspend fun settle(app: Context, engine: PushEngine) = turn.withLock {
        val there = news(app, engine.installation)
        // The registration goes before.
        if (there != null && engine.answers(30_000)) {
            val asked = engine.installation
            val answer = engine.live("PUT", "device/widgets", """{"widgets":$there}""")
            if (engine.installation == asked) keep(app, "$asked $there ", answer)
        }
    }

    /** Null when there is nothing to tell. */
    private fun news(app: Context, device: String): Boolean? {
        val there = try { look(app, false) } catch (error: RuntimeException) {
            // The service of the widgets is of the phone, and some fail.
            warn("the widgets could not be looked at", error)
            return null
        }
        // Which device and which registration of it, whether it had one, and until when that is good.
        val told = file(app).textOrNull().orEmpty()
        // An app with no widget never makes a call for it.
        if (!there && !told.startsWith("$device true ")) return null
        val left = if (told.startsWith("$device $there ")) (told.substringAfterLast(' ').toLongOrNull() ?: 0) - LiveDesk.now() else 0
        return there.takeIf { left !in 1..WEEK }
    }

    private fun keep(app: Context, told: String, answer: HttpAnswer?) {
        if (answer == null) return
        val taken = answer.status in 200..299
        // Also a platform from before the widgets, which has no such call: it is asked again tomorrow, and not all the time.
        if (!taken) PushLog.warn("the server did not take that there are widgets: status ${answer.status}")
        file(app).replaceText("$told${LiveDesk.now() + if (taken) WEEK else DAY}")
    }
}
