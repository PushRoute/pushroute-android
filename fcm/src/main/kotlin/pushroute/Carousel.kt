package pushroute

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat

/**
 * Several pictures in one notification, one at a time. The system has no style for it: this is a layout of the SDK
 * with two arrows, and each one draws the notification again, with no sound and the app closed.
 */
internal object Carousel {
    const val ACTION = "pushroute.PICTURE"
    const val EXTRA_PICTURE = "pushroute.picture"

    /** Android 6 cannot draw again a notification that is on the screen: there the message shows its `image`. */
    val works: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

    /** False when the pictures are not there. */
    fun put(context: Context, builder: NotificationCompat.Builder, notification: PushNotification): Boolean {
        val views = views(context, notification, null) ?: return false
        builder.setStyle(NotificationCompat.DecoratedCustomViewStyle()).setCustomBigContentView(views)
        return true
    }

    /** An arrow was pressed. Reads the disk. */
    @RequiresApi(Build.VERSION_CODES.N)
    fun turn(context: Context, notification: PushNotification, index: Int) {
        try {
            // Taken away meanwhile, or another one is in its place: it must not come back.
            val there = NotificationDrawer.shown(context, notification) ?: return
            if (there.notification.extras.getString(MediaLoader.EXTRA_MESSAGE) != notification.messageId) return
            val again = Notification.Builder.recoverBuilder(context, there.notification)
                .setCustomBigContentView(views(context, notification, index) ?: return).setOnlyAlertOnce(true)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && there.notification.timeoutAfter > 0) {
                // It counts from the last time that it was drawn.
                again.setTimeoutAfter((there.postTime + there.notification.timeoutAfter - System.currentTimeMillis()).coerceAtLeast(1))
            }
            context.notifications?.notify(notification.tag, NotificationDrawer.ID, again.build())
        } catch (error: RuntimeException) {
            warn("the next picture could not be shown", error)
        }
    }

    /** [wanted]: null for the first one. One that did not come is not there, and is passed over. */
    private fun views(context: Context, notification: PushNotification, wanted: Int?): RemoteViews? {
        val there = notification.carousel.indices.filter { MediaLoader.page(context, notification, it).exists() }
        val place = if (wanted == null) 0 else there.indexOf(wanted)
        val index = there.getOrNull(place)?.takeIf { there.size > 1 } ?: return null
        val picture = notification.carousel[index]
        val bitmap = BitmapFactory.decodeFile(MediaLoader.page(context, notification, index).path) ?: return null
        return RemoteViews(context.packageName, R.layout.pushroute_carousel).apply {
            text(R.id.pushroute_title, notification.title)
            text(R.id.pushroute_body, notification.body)
            text(R.id.pushroute_caption, picture.title)
            setTextViewText(R.id.pushroute_place, "%d/%d".format(place + 1, there.size))
            setImageViewBitmap(R.id.pushroute_picture, bitmap)
            setContentDescription(R.id.pushroute_picture, picture.title ?: notification.title)
            setOnClickPendingIntent(R.id.pushroute_picture, NotificationDrawer.open(context, notification, null, index))
            arrow(R.id.pushroute_previous, context, notification, there.getOrNull(place - 1))
            arrow(R.id.pushroute_next, context, notification, there.getOrNull(place + 1))
        }
    }

    private fun RemoteViews.text(view: Int, text: String?) {
        setTextViewText(view, text)
        setViewVisibility(view, if (text == null) View.GONE else View.VISIBLE)
    }

    private fun RemoteViews.arrow(view: Int, context: Context, notification: PushNotification, to: Int?) {
        setViewVisibility(view, if (to == null) View.GONE else View.VISIBLE)
        if (to == null) return
        val intent = Intent(context, NotificationActionReceiver::class.java).setAction(ACTION).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            .setData(address("picture", notification.tag, "$to"))
            .putExtra(NotificationDrawer.EXTRA_NOTIFICATION, notification.toJson()).putExtra(EXTRA_PICTURE, to)
        setOnClickPendingIntent(view, PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }
}
