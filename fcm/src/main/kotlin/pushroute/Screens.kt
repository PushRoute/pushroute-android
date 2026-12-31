package pushroute

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import java.lang.ref.WeakReference

/**
 * The screens of the app that are showing, counted from the start of the process: [Push.initialize] may
 * come later, once a screen already shows, and the system does not tell again of one that started before.
 */
internal object Screens : Application.ActivityLifecycleCallbacks {
    private var watched: Application? = null

    /** Started screens of the app, but for the two of the SDK, which show nothing. */
    @Volatile var started = 0

    /** The screen in front, for the messages inside the app. */
    @Volatile private var front = WeakReference<Activity>(null)
    val inFront: Activity? get() = front.get()

    /** Told when the app comes to the screen and when it leaves it. */
    @Volatile var runtime: Runtime? = null

    /** Once per application; again for another, as in tests, from nothing. */
    fun watch(app: Application) {
        synchronized(this) {
            if (watched === app) return
            watched?.unregisterActivityLifecycleCallbacks(this)
            watched = app
            started = 0
            front.clear()
            app.registerActivityLifecycleCallbacks(this)
        }
    }

    /** The two activities of the SDK show nothing: with only them, the app is not on the screen. */
    private fun Activity.isOwn() = this is NotificationOpenActivity || this is PermissionActivity

    override fun onActivityStarted(activity: Activity) {
        if (activity.isOwn()) return
        if (started++ == 0) runtime?.cameToScreen()
    }

    override fun onActivityStopped(activity: Activity) {
        if (activity.isOwn() || started == 0) return
        if (--started == 0) runtime?.leftScreen()
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity.isOwn()) return
        front = WeakReference(activity)
        runtime?.resumed(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (front.get() === activity) front.clear()
        runtime?.let { InAppScreen.paused(activity) }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
    override fun onActivityDestroyed(activity: Activity) { runtime?.let { InAppScreen.destroyed(activity) } }
}

/**
 * Created by the system when the process starts, before the app's own code: it only starts counting the
 * screens. It holds no data, and nothing outside the app can reach it.
 */
internal class ScreensProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        (context?.applicationContext as? Application)?.let(Screens::watch)
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
