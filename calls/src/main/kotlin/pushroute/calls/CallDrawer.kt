package pushroute.calls

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.graphics.drawable.IconCompat
import pushroute.PushDoor

/**
 * The notification of a call. The system takes one of this kind only from a foreground service or with a full screen intent: this always
 * has the second, which is enough also when the person or the store did not allow it.
 */
internal object CallDrawer {
    const val CHANNEL = "pushroute_calls"
    const val ID = 2
    const val EXTRA_CALL = "pushroute.call"
    const val ACTION_DECLINE = "pushroute.CALL_DECLINE"
    const val ACTION_GONE = "pushroute.CALL_GONE"

    fun tag(id: String) = "pushroute.call.$id"

    fun callOf(intent: Intent?): PushCall? = try {
        intent?.getStringExtra(EXTRA_CALL)?.let(PushCall::of)
    } catch (_: RuntimeException) {
        // Extras that cannot be read.
        null
    }

    /** False when the system shows none. */
    // Without the permission the first line says so, and what is thrown is caught.
    @SuppressLint("MissingPermission")
    fun show(context: Context, call: PushCall, picture: Bitmap?, screen: Class<out Activity>): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        return try {
            manager.notify(tag(call.id), ID, build(context, call, picture, screen))
            // Before Android 8 the system does not end it by itself, and the process may not live to do it. Exact ones need no permission there.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                val end = SystemClock.elapsedRealtime() + call.ringSeconds * 1_000
                alarms(context)?.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, end, tell(context, call, ACTION_GONE))
            }
            true
        } catch (error: RuntimeException) {
            // Also a SecurityException, without the permission.
            PushDoor.warn("a call could not be shown: ${error.javaClass.simpleName}")
            false
        }
    }

    fun clear(context: Context, id: String) {
        NotificationManagerCompat.from(context).cancel(tag(id), ID)
        // As the one that was made: what an intent carries does not count.
        val end = PendingIntent.getBroadcast(context, 0, broadcast(context, id, ACTION_GONE), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE)
        if (end != null) alarms(context)?.cancel(end)
    }

    private fun alarms(context: Context) = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    private fun build(context: Context, call: PushCall, picture: Bitmap?, screen: Class<out Activity>): Notification {
        val person = Person.Builder().setName(call.callerName).setImportant(true).apply { picture?.let { setIcon(IconCompat.createWithBitmap(it)) } }.build()
        val open = activity(context, call, screen)
        val style = NotificationCompat.CallStyle.forIncomingCall(person, tell(context, call, ACTION_DECLINE), activity(context, call, CallAnswerActivity::class.java)).setIsVideo(call.isVideo)
        val built = NotificationCompat.Builder(context, channel(context))
            .setSmallIcon(PushDoor.icon(context))
            .setContentTitle(call.callerName)
            .setContentText(call.callerHandle ?: context.getString(if (call.isVideo) R.string.pushroute_calls_incoming_video else R.string.pushroute_calls_incoming))
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSound(ringtone(), android.media.AudioManager.STREAM_RING)
            .setVibrate(VIBRATION)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setDeleteIntent(tell(context, call, ACTION_GONE))
            .setOngoing(true)
            // Also if the process does not live to do it, from Android 8.
            .setTimeoutAfter(call.ringSeconds * 1_000)
            .build()
        // The sound goes on until somebody does something.
        built.flags = built.flags or Notification.FLAG_INSISTENT
        return built
    }

    private val VIBRATION = longArrayOf(0, 1_000, 1_000)

    private fun ringtone(): Uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)

    private fun channel(context: Context): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return CHANNEL
        // Again each time, for its name in the language of now. What the person chose for it stays.
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.pushroute_calls_channel_name), NotificationManager.IMPORTANCE_HIGH)
        channel.setSound(ringtone(), AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        channel.vibrationPattern = VIBRATION
        channel.enableVibration(true)
        channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        return CHANNEL
    }

    /** Each call has its own address, or the last one would take the place of the others. */
    private fun address(id: String): Uri = Uri.Builder().scheme("pushroute").authority("call").appendPath(id).build()

    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    fun activity(context: Context, call: PushCall, screen: Class<out Activity>): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, screen).setData(address(call.id)).putExtra(EXTRA_CALL, call.json).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION), FLAGS,
    )

    private fun tell(context: Context, call: PushCall, action: String): PendingIntent = PendingIntent.getBroadcast(
        context, 0, broadcast(context, call.id, action).putExtra(EXTRA_CALL, call.json), FLAGS,
    )

    private fun broadcast(context: Context, id: String, action: String) = Intent(context, CallReceiver::class.java).setAction(action).setData(address(id))
}

/** Somebody declined a call from its notification, the notification went by itself, or its time passed. Only the system calls it. */
public class CallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val call = CallDrawer.callOf(intent) ?: return
        if (intent.action == CallDrawer.ACTION_DECLINE) CallDesk.finish(call.id, PushCallEnd.DECLINED, call) else CallDesk.gone(call)
        // Also in a process where the app has not called `PushCalls.start`.
        CallDrawer.clear(context, call.id)
    }
}
