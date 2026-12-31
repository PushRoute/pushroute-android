package pushroute

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle

/**
 * Draws a live activity in the place of the SDK. [draw] is called on a background thread for each change. [builder] has
 * what the SDK would show, with its tap and its button to stop: change it and give what it builds, with styles or views
 * of your own. Null shows the one of the SDK.
 *
 * The place on the screen, the order of the changes and the end are of the SDK. The system raises as a Live Update only
 * one without views of your own.
 */
public fun interface LiveActivityDrawer {
    public fun draw(context: Context, activity: LiveActivity, builder: Notification.Builder): Notification?
}

/** With the classes of the system and not of androidx, whose version with these styles would make every app compile against Android 16. */
internal object LiveDrawer {
    const val CHANNEL = "pushroute_live"
    const val ID = 1
    const val EXTRA_LINK = "pushroute.link"
    const val ACTION_STOP = "pushroute.LIVE_STOP"
    const val ACTION_TIME = "pushroute.LIVE_TIME"
    /** `Notification.EXTRA_REQUEST_PROMOTED_ONGOING`, which the class has only from Android 16.1. */
    const val EXTRA_PROMOTED = "android.requestPromotedOngoing"
    private const val SILENT = "pushroute.live"

    fun tag(id: String) = "pushroute.live.$id"

    fun arePromoted(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 36 && context.getSystemService(NotificationManager::class.java)?.canPostPromotedNotifications() == true

    /** [sounds]: the backend asked for it to be noticed. [leavesIn]: milliseconds until it goes by itself. */
    fun build(context: Context, activity: LiveActivity, icon: Bitmap?, sounds: Boolean, leavesIn: Long): Notification.Builder {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(context, channel(context, activity.channel)) else before8(context, sounds)
        builder.setSmallIcon(NotificationDrawer.icon(context))
            .setContentTitle(activity.title).setContentText(activity.text)
            .setContentIntent(open(context, activity.id, "tap", activity.url))
            .setDeleteIntent(stop(context, activity.id))
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setShowWhen(false)
            .setOngoing(!activity.isEnded)
            .setAutoCancel(activity.isEnded)
            .setOnlyAlertOnce(!sounds)
        (activity.color?.let(Color::parseColor) ?: NotificationDrawer.color(context))?.let(builder::setColor)
        icon?.let(builder::setLargeIcon)
        if (activity.isStale) builder.setSubText(context.getString(R.string.pushroute_live_stale))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // It goes also if the alarm does not come.
            builder.setTimeoutAfter(leavesIn)
            // One that was no longer on the screen, as after the phone started again, comes back in silence.
            if (!sounds) builder.setGroup(SILENT).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        }
        activity.buttons.forEachIndexed { at, button -> builder.addAction(action(button.text, open(context, activity.id, "$at", button.url))) }
        if (!activity.isEnded) builder.addAction(action(context.getString(R.string.pushroute_live_stop), stop(context, activity.id)))
        style(builder, activity)
        if (Build.VERSION.SDK_INT >= 36 && !activity.isEnded) {
            activity.shortText?.let(builder::setShortCriticalText)
            // Without the permission in the manifest of the app the system does not look at it.
            builder.addExtras(Bundle().apply { putBoolean(EXTRA_PROMOTED, true) })
        }
        return builder
    }

    private fun style(builder: Notification.Builder, activity: LiveActivity) {
        val progress = activity.progress
        if (progress != null && Build.VERSION.SDK_INT >= 36) {
            builder.setStyle(
                Notification.ProgressStyle().addProgressSegment(Notification.ProgressStyle.Segment(progress.max))
                    .setProgress(progress.value).setProgressIndeterminate(progress.isIndeterminate),
            )
            return
        }
        if (progress != null) builder.setProgress(progress.max, progress.value, progress.isIndeterminate)
        if (activity.text != null) builder.setStyle(Notification.BigTextStyle().bigText(activity.text))
    }

    @Suppress("DEPRECATION")
    private fun before8(context: Context, sounds: Boolean): Notification.Builder =
        Notification.Builder(context).setPriority(if (sounds) Notification.PRIORITY_HIGH else Notification.PRIORITY_DEFAULT).setDefaults(if (sounds) Notification.DEFAULT_ALL else 0)

    @SuppressLint("NewApi")
    private fun channel(context: Context, wanted: String?): String {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (wanted != null && manager.getNotificationChannel(wanted) != null) return wanted
        // Again each time, for its name in the language of now. What the person chose for it stays.
        manager.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.pushroute_live_channel_name), NotificationManager.IMPORTANCE_DEFAULT))
        return CHANNEL
    }

    private fun action(text: String, tap: PendingIntent): Notification.Action = Notification.Action.Builder(null, text, tap).build()

    private fun open(context: Context, id: String, part: String, link: String?): PendingIntent = PendingIntent.getActivity(
        context, 0,
        Intent(context, NotificationOpenActivity::class.java).setData(address("live", id, part)).putExtra(EXTRA_LINK, link)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun stop(context: Context, id: String): PendingIntent = tell(context, id, ACTION_STOP)

    fun time(context: Context, id: String): PendingIntent = tell(context, id, ACTION_TIME)

    private fun tell(context: Context, id: String, action: String): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, LiveActivityReceiver::class.java).setAction(action).setData(address("live", id, "own")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}
