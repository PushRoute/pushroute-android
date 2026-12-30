package pushroute

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

internal object Permissions {
    private val waiting = ArrayList<(Boolean) -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    /** The question is on the screen. */
    @Volatile private var isShowing = false
    private var startedAt = 0L
    /** The system starts no screen for an app that is away, and says nothing: after this, it is not coming. */
    private const val COMES_WITHIN = 3_000L

    fun granted(context: Context): Boolean = NotificationManagerCompat.from(context).areNotificationsEnabled()

    /** [answer] is called on the main thread, once. */
    fun request(activity: Activity, answer: (Boolean) -> Unit) {
        val known = when {
            granted(activity) -> true
            // Before Android 13 there is no question to show: only the settings change it. An app
            // that targets less than 13 is asked by the system itself, when its first channel is made.
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || activity.applicationInfo.targetSdkVersion < Build.VERSION_CODES.TIRAMISU -> false
            else -> null
        }
        if (known != null) {
            main.post { answer(known) }
            return
        }
        val now = SystemClock.elapsedRealtime()
        val ask = synchronized(waiting) {
            waiting += answer
            (waiting.size == 1 || !isShowing && now - startedAt > COMES_WITHIN).also { if (it) startedAt = now }
        }
        // One question on the screen, however many asked.
        if (ask) activity.startActivity(Intent(activity, PermissionActivity::class.java))
    }

    fun openSettings(context: Context): Boolean {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            // Android 7 and earlier have no screen for notifications alone: the one of the app has the switch.
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
        }
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    fun showing() { isShowing = true }

    fun answered(granted: Boolean) {
        isShowing = false
        val all = synchronized(waiting) { ArrayList(waiting).also { waiting.clear() } }
        if (all.isEmpty()) return
        Push.refresh()
        main.post { all.forEach { it(granted) } }
    }
}

/**
 * Shows the system's question about notifications and nothing of its own. The
 * question needs an activity to take the answer, and the one of the app would
 * have to be changed for it.
 */
public class PermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Permissions.showing()
        // Turned around with the question open: it is still there.
        if (savedInstanceState != null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST)
        } else {
            finish()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Permissions.answered(Permissions.granted(this))
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Closed some other way: whoever asked must not wait for ever.
        if (isFinishing) Permissions.answered(Permissions.granted(this))
    }

    private companion object { const val REQUEST = 1 }
}
