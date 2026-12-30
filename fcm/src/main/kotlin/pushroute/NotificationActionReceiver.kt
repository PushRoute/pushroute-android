package pushroute

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What a button that only answers calls: one with no link, or a text written in the
 * notification. The app is told and stays closed. It never opens a screen: since
 * Android 12 a notification may not do that through a receiver. It is also told when the
 * person takes away a notification of a group, so that its summary shows another.
 */
public class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == NotificationDrawer.ACTION_REMOVED) {
            intent.getStringExtra(NotificationDrawer.EXTRA_GROUP)?.let { NotificationDrawer.refreshSummary(context, it) }
            return
        }
        val notification = Clicks.notification(intent) ?: return
        // A button may start the app before its own code called `initialize`.
        Push.startFromManifest(context)
        val id = intent.getStringExtra(NotificationDrawer.EXTRA_BUTTON)
        val button = notification.buttons.firstOrNull { it.id == id } ?: return
        val text = if (button.reply) RemoteInput.getResultsFromIntent(intent)?.getCharSequence(NotificationDrawer.REPLY)?.toString() else null

        // First of all: until then the system shows the reply as still being sent.
        if (text != null) NotificationDrawer.replied(context, notification, text) else NotificationDrawer.dismiss(context, notification)
        Clicks.tell(ClickEvent(notification, button, text))

        // The process may have been started only for this, and be stopped as soon as it ends.
        val pending: PendingResult? = goAsync()
        // Not the scope of the SDK: an app may not have called `initialize`.
        scope.launch {
            try {
                // First what only this phone has, for a listener that is not there yet.
                withContext(Dispatchers.IO) { Push.Notifications.saveEarly(context.applicationContext) }
                Push.synced(WAIT)
            } finally {
                pending?.finish()
            }
        }
    }

    /** The system gives 10 seconds. What was not sent by then is kept, and goes later. */
    private companion object {
        const val WAIT = 5_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
