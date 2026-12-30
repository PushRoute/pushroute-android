package pushroute.example

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import pushroute.LogLevel
import pushroute.Push

class ExampleApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Push.setLogLevel(LogLevel.DEBUG)
        // Here, so that it has run when a message starts the app with no screen open.
        Push.initialize(this, BuildConfig.PUSH_APP_ID, BuildConfig.PUSH_APP_KEY, BuildConfig.PUSH_BASE_URL)

        // A channel of the app's own: a message that names "offers" lands here, any other in the SDK's.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("offers", "Offers", NotificationManager.IMPORTANCE_HIGH))
        }

        // What the server will not take, as a login with no proof, and why.
        Push.addRefusalListener { Log.w("example", "refused: $it") }

        // Here and not in the activity: a reply, or a button that only answers, comes with no screen open.
        Push.Notifications.addClickListener { event ->
            lastTap = "tapped ${event.messageId}" + (event.buttonId?.let { ", button $it" } ?: "") +
                (event.replyText?.let { ", reply \"$it\"" } ?: "") + (event.url?.let { ", link $it" } ?: "")
            Log.i("example", lastTap)
        }

        // The buttons of the messages inside the app. Without this the SDK does what they say all the same.
        Push.InApp.addButtonListener { event -> Log.i("example", "in-app ${event.message.id}, button ${event.button.id}") }

        // Also here: a silent message may arrive with no screen to register a listener.
        Push.Notifications.addSilentListener { message -> Log.i("example", "silent message ${message.messageId}: ${message.data}") }
    }

    companion object {
        /** What the screen shows when it opens. */
        var lastTap = ""
    }
}
