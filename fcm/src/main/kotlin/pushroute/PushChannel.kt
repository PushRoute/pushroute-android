package pushroute

import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi

/** How much a channel may interrupt. */
public enum class PushImportance {
    /** Nothing shows. */
    NONE,

    /** Only in the list, folded. */
    MIN,

    /** In the list and the status bar, with no sound. */
    LOW,

    /** With a sound. */
    DEFAULT,

    /** With a sound, and a banner over the screen. */
    HIGH,
}

/**
 * A notification channel, for [Push.Notifications.createChannel]. A message goes to it by its [id], in `androidChannel`.
 *
 * Android lets an app choose everything but [name], [description] and [group] only once: after the channel is made it
 * belongs to the person, who may change it in the settings.
 */
public class PushChannel(
    /** Up to 64 characters. Not seen by anybody. */
    public val id: String,
    /** What the person reads in the settings. */
    public val name: String,
) {
    /** Under the name, in the settings. */
    public var description: String? = null
    public var importance: PushImportance = PushImportance.DEFAULT

    /** The id of a group made with [Push.Notifications.createChannelGroup]. */
    public var group: String? = null

    /** `default`, `none`, or the name of a sound in `res/raw`, as in a message. */
    public var sound: String = "default"
    public var vibrates: Boolean = true

    /** Milliseconds: wait, vibrate, wait... Null for the one of the phone. */
    public var vibration: List<Long>? = null

    /** The colour of the light, as in "#3366CC", on a phone that has one. */
    public var light: String? = null

    /** Whether it puts a dot on the icon of the app. */
    public var badge: Boolean = true

    /** What a locked phone shows. Null for what the person chose in the phone. */
    public var visibility: PushVisibility? = null

    /**
     * It sounds in Do Not Disturb, for an alarm or an emergency. Android does it only if the person gave the app access to
     * Do Not Disturb, and the app declares `ACCESS_NOTIFICATION_POLICY`.
     */
    public var bypassDnd: Boolean = false
}

/** Before Android 8 there are no channels, and nothing here does anything. */
internal object Channels {
    private const val MAX_ID = 64

    private fun manager(context: Context): NotificationManager? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) null else context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun valid(what: String, id: String, name: String): Boolean {
        val good = id.isNotBlank() && id.length <= MAX_ID && name.isNotBlank()
        if (!good) PushLog.warn("a $what needs an id of 1 to $MAX_ID characters and a name")
        return good
    }

    fun create(context: Context, wanted: PushChannel): Boolean {
        val manager = manager(context) ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !valid("channel", wanted.id, wanted.name)) return false
        return try {
            val before = manager.getNotificationChannel(wanted.id)
            manager.createNotificationChannel(make(context, wanted))
            if (before != null && importance(wanted.importance) > before.importance) {
                PushLog.warn("the channel ${wanted.id} is there already, and Android does not let an app raise its importance")
            }
            true
        } catch (error: RuntimeException) {
            // A group that was not made, or too many channels.
            PushLog.warn("the channel ${wanted.id} could not be made: ${error.message}")
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun importance(wanted: PushImportance): Int = when (wanted) {
        PushImportance.NONE -> NotificationManager.IMPORTANCE_NONE
        PushImportance.MIN -> NotificationManager.IMPORTANCE_MIN
        PushImportance.LOW -> NotificationManager.IMPORTANCE_LOW
        PushImportance.DEFAULT -> NotificationManager.IMPORTANCE_DEFAULT
        PushImportance.HIGH -> NotificationManager.IMPORTANCE_HIGH
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun make(context: Context, wanted: PushChannel): NotificationChannel {
        val channel = NotificationChannel(wanted.id, wanted.name, importance(wanted.importance))
        channel.description = wanted.description
        channel.group = wanted.group
        channel.setShowBadge(wanted.badge)
        channel.setBypassDnd(wanted.bypassDnd)
        wanted.visibility?.let { channel.lockscreenVisibility = NotificationLook.visibility(it) }
        when (wanted.sound) {
            "default" -> {}
            "none" -> channel.setSound(null, null)
            else -> {
                val sound = NotificationDrawer.resource(context, wanted.sound.substringBeforeLast('.'), "raw")
                if (sound == 0) PushLog.warn("the app has no sound ${wanted.sound} in res/raw: the channel ${wanted.id} has the default one")
                else channel.setSound(
                    Uri.parse("android.resource://${context.packageName}/$sound"),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                )
            }
        }
        // A pattern also turns it on.
        val pattern = wanted.vibration?.takeIf { wanted.vibrates && it.isNotEmpty() }
        if (pattern != null) channel.vibrationPattern = pattern.toLongArray() else channel.enableVibration(wanted.vibrates)
        val light = wanted.light?.let { color(it) ?: null.also { _ -> PushLog.warn("the light of the channel ${wanted.id} is not a colour as #RRGGBB") } }
        if (light != null) {
            channel.enableLights(true)
            channel.lightColor = light
        }
        return channel
    }

    private fun color(text: String): Int? = try { Color.parseColor(text) } catch (_: IllegalArgumentException) { null }

    fun delete(context: Context, id: String) {
        val manager = manager(context) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            manager.deleteNotificationChannel(id)
        } catch (error: RuntimeException) {
            // The one that a service of the app is using.
            PushLog.warn("the channel $id could not be deleted: ${error.message}")
        }
    }

    fun createGroup(context: Context, id: String, name: String, description: String?): Boolean {
        val manager = manager(context) ?: return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !valid("group of channels", id, name)) return false
        val group = NotificationChannelGroup(id, name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) group.description = description
        return try {
            manager.createNotificationChannelGroup(group)
            true
        } catch (error: RuntimeException) {
            PushLog.warn("the group of channels $id could not be made: ${error.message}")
            false
        }
    }

    fun deleteGroup(context: Context, id: String) {
        val manager = manager(context) ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            manager.deleteNotificationChannelGroup(id)
        } catch (error: RuntimeException) {
            PushLog.warn("the group of channels $id could not be deleted: ${error.message}")
        }
    }
}
