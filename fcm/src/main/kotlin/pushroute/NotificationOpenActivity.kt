package pushroute

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle

/**
 * What a tap on a notification opens. It shows nothing: it tells the server and
 * the app about the tap, opens the link or the app, and closes.
 */
public class NotificationOpenActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A tap may start the app before its own code called `initialize`.
        Push.startFromManifest(this)
        // Made again by the system: the tap was already passed on.
        if (savedInstanceState == null) Clicks.handle(this, intent)
        finish()
    }
}

internal object Clicks {
    /** In the manifest of the app, as meta-data: false when the app opens the links itself, from its click listener. */
    const val META_OPEN_URLS = "pushroute.open_urls"

    fun handle(activity: Activity, intent: Intent?) {
        val notification = intent?.let(::notification)
        if (notification == null) {
            launch(activity)
            return
        }
        val id = intent.getStringExtra(NotificationDrawer.EXTRA_BUTTON)
        val event = ClickEvent(notification, notification.buttons.firstOrNull { it.id == id })
        NotificationDrawer.dismiss(activity, notification)
        tell(event)
        // A video is for the notification itself: a button does what it says.
        val video = notification.video.takeIf { event.button == null && event.url == null }
        val opened = opensLinks(activity) && (view(activity, event.url) || video != null && play(activity, video))
        if (!opened) launch(activity)
    }

    /** The message an intent of ours carries. */
    fun notification(intent: Intent): PushNotification? = try {
        intent.getStringExtra(NotificationDrawer.EXTRA_NOTIFICATION)?.let(PushNotification::fromJson)
    } catch (_: RuntimeException) {
        // Extras that cannot be read.
        null
    }

    /** The server, and then the app. What a person wrote goes only to the app. */
    fun tell(event: ClickEvent) {
        Push.tell { it.opened(event.messageId, event.buttonId) }
        Push.Notifications.clicked(event)
    }

    /** In an app that can play it, or else wherever the address opens. */
    private fun play(activity: Activity, video: String): Boolean {
        val address = Uri.parse(video)
        return start(activity, Intent(Intent.ACTION_VIEW).setDataAndType(address, "video/mp4")) || start(activity, Intent(Intent.ACTION_VIEW, address))
    }

    /** True when something took the link. */
    fun view(activity: Activity, url: String?): Boolean {
        // A dangerous scheme never gets here: the message was read without it.
        if (url == null) return false
        val address = Uri.parse(url)
        val view = Intent(Intent.ACTION_VIEW, address)
        when (address.scheme?.lowercase()) {
            "http", "https" -> {}
            null -> return false
            // A link of the app's own. Anything else is kept inside it, so that a message can never start another app's screen.
            else -> view.setPackage(activity.packageName)
        }
        return start(activity, view)
    }

    private fun start(activity: Activity, view: Intent): Boolean =
        try {
            activity.startActivity(view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }

    private fun launch(activity: Activity) {
        val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName) ?: return
        try {
            activity.startActivity(launch)
        } catch (_: ActivityNotFoundException) {
            // An app with no screen to open.
        }
    }

    /** What the app said in code, now or in an earlier start, unless the manifest says no. */
    private fun opensLinks(context: Context): Boolean = (Push.runtime?.opensLinks ?: Runtime.keptOpensLinks(context)) && try {
        context.packageManager.getApplicationInfo(context.packageName, PackageManager.GET_META_DATA).metaData?.getBoolean(META_OPEN_URLS, true) ?: true
    } catch (_: PackageManager.NameNotFoundException) {
        true
    }
}
