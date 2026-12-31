package pushroute

import android.app.Notification
import android.content.Context
import android.graphics.Color
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.graphics.drawable.IconCompat

/** Puts a [PushLook] on a notification. */
internal object NotificationLook {
    /** How long the light is on and off, in milliseconds. */
    private const val LIGHT_ON = 1_000
    private const val LIGHT_OFF = 3_000

    /** [plain] makes an empty notification, with the channel and the icon of this one. */
    fun put(builder: NotificationCompat.Builder, look: PushLook, plain: () -> NotificationCompat.Builder) {
        builder.setTicker(look.ticker)
        if (look.ongoing) builder.setOngoing(true).setAutoCancel(false)
        look.timeoutSeconds?.let { builder.setTimeoutAfter(it * 1_000) }
        look.eventAt?.let { builder.setWhen(it * 1_000).setShowWhen(true) }
        cover(look, plain).put(builder)
    }

    /** The lines, as a list. Null when the message has none. */
    fun list(look: PushLook): NotificationCompat.Style? {
        if (look.lines.isEmpty()) return null
        return NotificationCompat.InboxStyle().also { style -> look.lines.forEach(style::addLine) }
    }

    /** From Android 8 on both are the channel's. [defaults]: what the system would do by itself. */
    fun alert(builder: NotificationCompat.Builder, look: PushLook, defaults: Int) {
        // `DEFAULT_ALL` is every bit, also those that mean nothing.
        var left = defaults and (NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE or NotificationCompat.DEFAULT_LIGHTS)
        val older = Build.VERSION.SDK_INT < Build.VERSION_CODES.O
        val vibration = look.vibration.takeIf { older && it.isNotEmpty() }
        val light = look.light.takeIf { older }
        if (vibration != null) left = left and NotificationCompat.DEFAULT_VIBRATE.inv()
        if (light != null) left = left and NotificationCompat.DEFAULT_LIGHTS.inv()
        builder.setDefaults(if (vibration == null && light == null) defaults else left)
        vibration?.let { builder.setVibrate(it.toLongArray()) }
        light?.let { builder.setLights(Color.parseColor(it), LIGHT_ON, LIGHT_OFF) }
    }

    fun cover(look: PushLook, plain: () -> NotificationCompat.Builder): Cover {
        val text = look.publicText.takeIf { look.visibility == PushVisibility.PRIVATE }
        return Cover(
            visibility(look.visibility), text?.let { plain().setContentTitle(it).build() }, look.localOnly, null,
        )
    }

    /** The number that Android gives it, in a notification and in a channel. */
    fun visibility(of: PushVisibility): Int = when (of) {
        PushVisibility.PUBLIC -> NotificationCompat.VISIBILITY_PUBLIC
        PushVisibility.PRIVATE -> NotificationCompat.VISIBILITY_PRIVATE
        PushVisibility.SECRET -> NotificationCompat.VISIBILITY_SECRET
    }

    /** The one that a notification on the screen has. */
    fun cover(context: Context, shown: Notification): Cover =
        Cover(shown.visibility, shown.publicVersion, NotificationCompat.getLocalOnly(shown), shown.smallIcon?.let { IconCompat.createFromIcon(context, it) })
}

/**
 * Who may see a notification, and where. The summary of a group says the texts of its newest one, so it
 * has the same: or a locked phone would show there what the message hides.
 */
internal class Cover(private val visibility: Int, private val instead: Notification?, private val localOnly: Boolean, private val icon: IconCompat?) {
    fun put(builder: NotificationCompat.Builder) {
        builder.setVisibility(visibility).setPublicVersion(instead).setLocalOnly(localOnly)
        icon?.let(builder::setSmallIcon)
    }
}
