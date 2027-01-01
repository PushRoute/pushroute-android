package pushroute

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import pushroute.core.InAppCampaign
import pushroute.core.InAppCenter
import pushroute.core.InAppReport
import pushroute.core.InAppStage
import pushroute.core.InAppStore

/**
 * Puts the messages inside the app on the screen that is at the front, and moves them with it:
 * a phone that turns makes its screen again, and the message goes on in the new one. All but
 * [run] on the main thread.
 */
// The application's context, never a screen's; and the dialog goes with its screen (`destroyed`).
@SuppressLint("StaticFieldLeak")
internal object InAppScreen : InAppStage {
    /** The key of `data` of a silent message that says there is one to try. */
    const val REFRESH = "pushroute.inApp"

    /** In milliseconds. */
    private const val REVIEW_PATIENCE = 10 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    @Volatile var display: InAppDisplayListener? = null
    val buttons = CopyOnWriteArrayList<InAppButtonListener>()

    private var center = InAppCenter(this)
    @Volatile private var runtime: Runtime? = null
    private var store: InAppStore? = null
    private var front = WeakReference<Activity>(null)
    private var picture: Bitmap? = null
    /** The last picture that came, and which message it is of: it may come when another one is on the screen. */
    private var prepared: Pair<InAppCampaign, Bitmap?>? = null
    /** What is on the screen, and the dialog that shows it, which changes with the screen. */
    private var shown: InAppCampaign? = null
    private var dialog: InAppDialog? = null
    /** The changes of person of the store the center has caught up with. */
    private var personSeen = 0

    fun run(work: (InAppCenter) -> Unit) {
        if (Looper.myLooper() == main.looper) work(center) else main.post { work(center) }
    }

    /** The files are read. */
    fun use(from: Runtime, store: InAppStore) {
        store.onChange = { main.post { if (this.store === store) center.changed() } }
        store.onAnotherPerson = {
            val change = store.personChanges
            main.post {
                // The center may have the store already as it is after this change: then it is old news.
                if (this.store === store && change > personSeen) {
                    personSeen = change
                    center.anotherPerson()
                }
            }
        }
        main.post {
            if (Push.runtime !== from) return@post
            runtime = from
            // What it is given is the store as it is now, after every change of person so far.
            personSeen = store.personChanges
            val isAnotherApp = this.store != null
            this.store = store
            center.store = store
            // What is on the screen is of the app before.
            if (isAnotherApp) center.anotherPerson()
        }
    }

    // The screens of the app

    fun resumed(activity: Activity) {
        front = WeakReference(activity)
        val campaign = shown
        // Unless it was on its way out: its end is still to come.
        if (campaign != null && dialog?.host !== activity && dialog?.isEnding != true) {
            dialog?.leave()
            // The same message in another screen: it is not shown again.
            dialog = InAppDialog.show(activity, campaign, picture, isNew = false, ::gone)
        }
        center.appIsActive()
        // Also after the question about notifications.
        center.changed()
    }

    fun paused(activity: Activity) {
        if (front.get() === activity) front.clear()
    }

    fun away(): Unit = center.appIsAway()

    fun destroyed(activity: Activity) {
        if (dialog?.host === activity) {
            dialog?.leave()
            if (dialog?.isEnding != true) dialog = null
        }
    }

    private fun gone(button: InAppButton?) {
        dialog = null
        shown = null
        picture = null
        center.ended(button)
        save()
    }

    /** For tests: as a process that has just started. */
    fun reset() {
        main.removeCallbacksAndMessages(null)
        dialog?.leave()
        dialog = null
        shown = null
        picture = null
        prepared = null
        front.clear()
        buttons.clear()
        display = null
        runtime = null
        store = null
        personSeen = 0
        center = InAppCenter(this)
    }

    // What the center asks for

    override fun clock(): Long = SystemClock.elapsedRealtime()

    private var waiting: Runnable? = null

    override fun wait(millis: Long, work: () -> Unit) {
        waiting?.let(main::removeCallbacks)
        waiting = Runnable(work).also { main.postDelayed(it, millis) }
    }

    override fun prepare(campaign: InAppCampaign, ready: () -> Unit) {
        val current = runtime
        val address = campaign.image
        if (current == null || address == null) return ready()
        current.scope.away {
            val found = MediaLoader.inApp(current.app, address)
            main.post {
                prepared = campaign to found
                ready()
            }
        }
    }

    override fun show(campaign: InAppCampaign): Boolean {
        // The one before may still be on its way out.
        if (dialog != null) return false
        val activity = front.get()?.takeUnless { it.isFinishing } ?: return false
        val its = prepared?.takeIf { it.first == campaign }?.second
        dialog = InAppDialog.show(activity, campaign, its, isNew = true, ::gone) ?: return false
        shown = campaign
        picture = its
        prepared = null
        // Once the center has written down that it was shown.
        main.post(::save)
        return true
    }

    private fun save() {
        val store = store ?: return
        runtime?.scope?.away { store.save() }
    }

    override fun dismiss() { dialog?.end(null) }

    /** Before Android 13 there is no question; and in this app the system may not ask by itself. */
    override fun canAsk(): Boolean {
        val app = runtime?.app ?: return false
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && app.applicationInfo.targetSdkVersion >= Build.VERSION_CODES.TIRAMISU && !Permissions.granted(app)
    }

    override fun ask() {
        val activity = front.get() ?: return
        Push.Notifications.requestPermission(activity) { center.changed() }
    }

    override fun askForReview(begins: () -> Boolean, ended: () -> Unit) {
        val activity = front.get()?.takeUnless { it.isFinishing } ?: return ended()
        var isOver = false
        val over = {
            if (!isOver) {
                isOver = true
                ended()
                save()
            }
        }
        // Google may say nothing if its screen was taken away: the messages do not stay behind it for ever.
        main.postDelayed(over, REVIEW_PATIENCE)
        StoreReview.ask(activity, { begins().also { if (it) main.post(::save) } }, over)
    }

    override fun open(url: String) {
        val activity = front.get()
        if (activity == null || !Clicks.view(activity, url)) PushLog.warn("nothing opens the link of a message inside the app")
    }

    override fun report(report: InAppReport): Unit = Push.tell { it.inApp(report) }

    override fun pressed(event: InAppButtonEvent) {
        for (listener in buttons) guarded { listener.onButton(event) }
    }

    override fun allows(message: InAppMessage): Boolean {
        var allowed = true
        display?.let { guarded { allowed = it.shouldShow(message) } }
        return allowed
    }
}
