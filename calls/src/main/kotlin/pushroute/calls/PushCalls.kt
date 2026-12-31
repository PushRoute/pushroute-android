package pushroute.calls

import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/** What the app does with its calls. All of it is called on the main thread. */
public interface PushCallsListener {
    /**
     * The person answered: open the screen of the call from [activity], and connect it. What comes from here on is the app's, with its
     * own foreground service. For a phone that is locked, that screen needs `showWhenLocked`.
     */
    public fun onAnswered(activity: Activity, call: PushCall)

    /** It rings no more, and nobody answered here. Tell your backend when it does not know, as with [PushCallEnd.DECLINED]. */
    public fun onEnded(call: PushCall, reason: PushCallEnd)
}

/**
 * Incoming calls that the app's backend makes: the phone rings with the call notification of the system, also with the app closed.
 *
 * Only for an app with calls: this library brings the permission `USE_FULL_SCREEN_INTENT`, which the store gives only to those.
 */
public object PushCalls {
    /**
     * Call it in `Application.onCreate`, after `Push.initialize`: a call may start the process.
     *
     * [screen] is an activity of the app to show in the place of the one of the SDK, over a locked phone too. It asks [callOf] which call
     * it is, uses [answer] and [decline], and closes when [isRinging] is false, which [PushCallsListener.onEnded] tells.
     */
    @JvmStatic
    @JvmOverloads
    public fun start(context: Context, listener: PushCallsListener, screen: Class<out Activity>? = null) {
        CallDesk.start(context.applicationContext, listener, screen)
    }

    /** The app knows by its own connection that it is over. The listener is not told. */
    @JvmStatic
    public fun ended(id: String) { CallDesk.finish(id, null) }

    /** From a screen of the app. */
    @JvmStatic
    public fun answer(activity: Activity, call: PushCall) { CallDesk.answer(activity, call) }

    /** From a screen of the app. */
    @JvmStatic
    public fun decline(call: PushCall) { CallDesk.finish(call.id, PushCallEnd.DECLINED, call) }

    @JvmStatic
    public fun isRinging(call: PushCall): Boolean = CallDesk.isRinging(call.id)

    /** The call that opened a screen of the app. */
    @JvmStatic
    public fun callOf(intent: Intent?): PushCall? = CallDrawer.callOf(intent)

    /** Whether a call takes the whole screen of a locked phone. Without it, it shows at the top of the screen with its buttons. */
    @JvmStatic
    public fun canUseFullScreen(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE || context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true

    /** The page of the settings where the person allows it, from Android 14. False when there is none. */
    @JvmStatic
    public fun openFullScreenSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val page = Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.fromParts("package", context.packageName, null))
        return try {
            context.startActivity(page.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) {
            false
        }
    }
}
