package pushroute

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat

/** Android shows nothing for a data message: the notification is drawn here. */
internal object NotificationDrawer {
    /** The channel for a message that names none, or one the app has not made. */
    const val DEFAULT_CHANNEL = "pushroute_default"
    const val EXTRA_NOTIFICATION = "pushroute.notification"
    const val EXTRA_BUTTON = "pushroute.button"
    /** A notification of a group was taken away. */
    const val ACTION_REMOVED = "pushroute.REMOVED"
    const val EXTRA_GROUP = "pushroute.group"
    /** The notification groups of the messages that name none. */
    const val LOOSE = "pushroute.loose"
    const val QUIET = "pushroute.loose.quiet"
    /** In the manifest of the app, as meta-data: a drawable and a colour of its own. */
    const val META_ICON = "pushroute.notification_icon"
    const val META_COLOR = "pushroute.notification_color"
    /** The id of a channel the app made, for the messages that name none. */
    const val META_CHANNEL = "pushroute.notification_channel"

    /** The tag tells one notification from another; the number is the same for all. */
    const val ID = 0
    /** The text of a reply, inside what the system hands back. */
    const val REPLY = "pushroute.reply"
    /** The last ones written that stay on the notification, as many as Android shows. */
    private const val MAX_REPLIES = 3

    /** Fetches the pictures, so never on the main thread. */
    fun show(context: Context, notification: PushNotification) {
        MediaLoader.sweep(context)
        val media = MediaLoader.load(context, notification)
        if (!media.isEmpty) {
            try {
                return post(context, notification, media)
            } catch (error: RuntimeException) {
                // Whatever the system has against the pictures, the texts still have to show.
                warn("a notification could not be shown with its pictures", error)
            }
        }
        try {
            post(context, notification, Media.NONE)
        } catch (_: SecurityException) {
            // No permission: Android shows nothing, and that is the person's choice.
        }
    }

    // Without the permission Android throws, and the one who calls knows what to do.
    @SuppressLint("MissingPermission")
    private fun post(context: Context, notification: PushNotification, media: Media) {
        val manager = NotificationManagerCompat.from(context)
        // The same tag again takes the place of the one on the screen.
        manager.notify(notification.tag, ID, build(context, notification, media).build())
        // Android groups only under a summary; without one, older versions show the children loose.
        val group = groupOf(context, notification) ?: return
        if (notification.group == null && !areMany(context, group, notification.tag)) return
        manager.notify(summaryTag(group), ID, summary(context, group, notification).build())
    }

    private fun summary(context: Context, group: String, newest: PushNotification): NotificationCompat.Builder {
        val icon = newest.look.smallIcon
        val cover = NotificationLook.cover(newest.look) { base(context, newest.channel, icon) }
        return summary(context, group, newest.channel, newest.title, newest.body, open(context, newest, null), icon).also(cover::put)
    }

    /**
     * The notification group it goes in. What names none goes in one of the SDK: Android would put several under a group of its
     * own, whose tap only opens the app, with no message opened. One for those that interrupt and another for the quiet ones,
     * as Android does, so that a quiet one does not take the others to the bottom with it.
     */
    private fun groupOf(context: Context, notification: PushNotification): String? = when {
        !groups -> null
        notification.group != null -> notification.group
        isQuiet(context, notification) -> QUIET
        else -> LOOSE
    }

    private fun isQuiet(context: Context, notification: PushNotification): Boolean {
        val channel = NotificationManagerCompat.from(context).getNotificationChannelCompat(channel(context, notification.channel)) ?: return false
        return channel.importance < NotificationManagerCompat.IMPORTANCE_DEFAULT
    }

    /** Whether there are as many as Android itself would group, with the one of [tag], which may not be listed yet. */
    private fun areMany(context: Context, group: String, tag: String): Boolean {
        val system = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        val listed = try {
            system.activeNotifications.filter { it.id == ID && it.notification.group == group }.mapNotNull { it.tag }
        } catch (_: RuntimeException) {
            // The system does not say what is on the screen.
            return false
        }
        // Once there is a summary it follows the newest, however many are left.
        return summaryTag(group) in listed || (listed + tag).toSet().size >= many
    }

    /** From how many on Android groups by itself: 4 in most versions, and 2 in the newest. */
    internal val many: Int by lazy {
        @SuppressLint("DiscouragedApi")
        val own = Resources.getSystem().getIdentifier("config_autoGroupAtCount", "integer", "android")
        val count = if (own == 0) 0 else try { Resources.getSystem().getInteger(own) } catch (_: Resources.NotFoundException) { 0 }
        count.takeIf { it >= 2 } ?: if (Build.VERSION.SDK_INT >= 35) 2 else 4
    }

    /**
     * Before Android 7 a phone shows a group as its summary alone, so only the newest message of it could be seen: there
     * each message is a notification of its own.
     */
    private val groups: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N

    fun build(context: Context, notification: PushNotification, media: Media): NotificationCompat.Builder {
        val builder = base(context, notification.channel, notification.look.smallIcon)
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            // Android has no subtitle; this line next to the name of the app is the nearest thing.
            .setSubText(notification.subtitle)
            .setContentIntent(open(context, notification, null))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            // Before Android 8 there are no channels, and this decides whether it peeks.
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // By which its moving picture is known to be still in use.
            .addExtras(Bundle().apply { putString(MediaLoader.EXTRA_MESSAGE, notification.messageId) })
        // Before the one of the app, which is the same for every message.
        notification.color?.let { builder.setColor(Color.parseColor(it)) }

        NotificationLook.put(builder, notification.look) {
            base(context, notification.channel, notification.look.smallIcon).also { plain -> notification.color?.let { plain.setColor(Color.parseColor(it)) } }
        }

        media.largeIcon?.let(builder::setLargeIcon)
        val picture = media.picture
        if (notification.conversation != null) {
            Conversations.put(context, builder, notification, media.face)
        } else if (media.carousel && Carousel.put(context, builder, notification)) {
            if (media.largeIcon == null) picture?.let(builder::setLargeIcon)
        } else if (picture != null) {
            val style = NotificationCompat.BigPictureStyle().setSummaryText(notification.body)
            if (media.moving != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) style.bigPicture(Icon.createWithContentUri(media.moving)) else style.bigPicture(picture)
            // With no small picture of its own: the large one, small while closed and only large once opened.
            if (media.largeIcon == null) {
                builder.setLargeIcon(picture)
                style.bigLargeIcon(null as Bitmap?)
            }
            builder.setStyle(style)
        } else {
            builder.setStyle(NotificationLook.list(notification.look) ?: notification.body?.let { NotificationCompat.BigTextStyle().bigText(it) })
        }
        for (button in notification.buttons) builder.addAction(action(context, notification, button))
        groupOf(context, notification)?.let { builder.setGroup(it).setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN).setDeleteIntent(removed(context, notification.tag, it)) }
        // 0 would show as "no number", which is also what Android does with none.
        notification.badge?.takeIf { it > 0 }?.let(builder::setNumber)

        when (val sound = notification.sound) {
            null, "default" -> NotificationLook.alert(builder, notification.look, NotificationCompat.DEFAULT_ALL)
            "none" -> builder.setSilent(true)
            else -> {
                // From Android 8 on the sound is the channel's, and this is ignored.
                val resource = resource(context, sound.substringBeforeLast('.'), "raw")
                if (resource != 0) builder.setSound(Uri.parse("android.resource://${context.packageName}/$resource"))
                NotificationLook.alert(builder, notification.look, if (resource == 0) NotificationCompat.DEFAULT_ALL else NotificationCompat.DEFAULT_LIGHTS or NotificationCompat.DEFAULT_VIBRATE)
            }
        }
        return builder
    }

    private fun action(context: Context, notification: PushNotification, button: PushButton): NotificationCompat.Action {
        // Android 6 has no place to write in a notification: there the button opens the app.
        val asks = button.reply && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
        val tap = if (asks || !button.reply && button.url == null) answer(context, notification, button) else open(context, notification, button)
        val builder = NotificationCompat.Action.Builder(resource(context, button.icon, "drawable"), button.text, tap)
        if (asks) {
            builder.addRemoteInput(RemoteInput.Builder(REPLY).setLabel(button.placeholder ?: button.text).build())
                .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
                // What the app gets as written by the person is written by the person.
                .setAllowGeneratedReplies(false)
        }
        return builder.build()
    }

    /** By name because the name is all a message can carry. 0 when the app has none. */
    @SuppressLint("DiscouragedApi")
    fun resource(context: Context, name: String?, type: String): Int =
        // A name that is a number would be taken for the number of any resource of the app.
        if (name == null || name.isEmpty() || name[0] in '0'..'9') 0 else context.resources.getIdentifier(name, type, context.packageName)

    /**
     * What stands for the whole group while it is closed: the texts and the tap of its
     * newest notification. It does not go away with the tap, as Android would take the
     * others with it: [dismiss] looks at what is left.
     */
    private fun summary(context: Context, group: String, channel: String?, title: CharSequence?, text: CharSequence?, tap: PendingIntent?, icon: String? = null): NotificationCompat.Builder =
        base(context, channel, icon).setGroup(group).setGroupSummary(true)
            .setContentTitle(title).setContentText(text).setContentIntent(tap)
            // The children already made their sound.
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN).setOnlyAlertOnce(true)

    private fun base(context: Context, channel: String?, icon: String? = null): NotificationCompat.Builder {
        val builder = NotificationCompat.Builder(context, channel(context, channel)).setSmallIcon(resource(context, icon, "drawable").takeIf { it != 0 } ?: icon(context))
        color(context)?.let(builder::setColor)
        return builder
    }

    /** The notification of this message, or of another in its place, if it is on the screen. */
    fun shown(context: Context, notification: PushNotification): StatusBarNotification? =
        context.notifications?.activeNotifications?.firstOrNull { it.tag == notification.tag && it.id == ID }

    fun summaryTag(group: String) = "pushroute.group.$group"

    /** Takes off the screen what the SDK put there: messages and the summaries of their groups, never the app's own. How many went. */
    fun clearAll(context: Context): Int {
        val system = context.notifications ?: return 0
        val ours = try {
            system.activeNotifications.filter {
                it.id == ID && (it.notification.extras.containsKey(MediaLoader.EXTRA_MESSAGE) || it.tag?.startsWith(summaryTag("")) == true)
            }
        } catch (_: RuntimeException) {
            // The system does not say what is on the screen.
            return 0
        }
        // The children first: a summary that goes first takes them with it, and that is the same.
        for (one in ours) system.cancel(one.tag, ID)
        return ours.size
    }

    /** The one the message names if the app has made it; or else the app's own of the manifest, if made; or else the SDK's, made here. */
    private fun channel(context: Context, wanted: String?): String {
        val manager = NotificationManagerCompat.from(context)
        if (wanted != null && manager.getNotificationChannelCompat(wanted) != null) return wanted
        val apps = context.metaData.text(META_CHANNEL)
        if (apps != null && manager.getNotificationChannelCompat(apps) != null) return apps
        if (manager.getNotificationChannelCompat(DEFAULT_CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannelCompat.Builder(DEFAULT_CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
                    .setName(context.getString(R.string.pushroute_default_channel_name)).build(),
            )
        }
        return DEFAULT_CHANNEL
    }

    fun icon(context: Context): Int = resourceOf(context, META_ICON) ?: R.drawable.pushroute_ic_notification

    fun color(context: Context): Int? = resourceOf(context, META_COLOR)?.let {
        try { ContextCompat.getColor(context, it) } catch (_: RuntimeException) { null }
    }

    private fun resourceOf(context: Context, name: String): Int? = context.metaData?.getInt(name, 0)?.takeIf { it != 0 }

    /**
     * Straight to an activity: since Android 12 a notification may not start one
     * through a service or a receiver. Each has its own address, or the last one
     * drawn would change where the others lead.
     */
    fun open(context: Context, notification: PushNotification, button: PushButton?, picture: Int? = null): PendingIntent {
        val intent = intent(context, NotificationOpenActivity::class.java, notification, button, picture)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        // Immutable: nobody else can fill in or change what it opens.
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    /** Only for this phone: nobody is told that a notification was taken away. */
    private fun removed(context: Context, tag: String, group: String): PendingIntent = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, NotificationActionReceiver::class.java).setAction(ACTION_REMOVED)
            .setData(address("removed", tag)).putExtra(EXTRA_GROUP, group),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** For a button that opens nothing: a receiver tells the app, which stays closed. */
    private fun answer(context: Context, notification: PushNotification, button: PushButton): PendingIntent {
        val intent = intent(context, NotificationActionReceiver::class.java, notification, button).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        val change = when {
            !button.reply -> PendingIntent.FLAG_IMMUTABLE
            // The system writes the reply into it. It names its receiver, so nobody can send it elsewhere.
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> PendingIntent.FLAG_MUTABLE
            else -> 0
        }
        return PendingIntent.getBroadcast(context, 0, intent, change or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun intent(context: Context, target: Class<*>, notification: PushNotification, button: PushButton?, picture: Int? = null): Intent =
        Intent(context, target)
            .setData(address("open", notification.tag, button?.id, picture?.let { "picture" }, picture?.toString()))
            .putExtra(EXTRA_NOTIFICATION, notification.toJson())
            .putExtra(EXTRA_BUTTON, button?.id)
            .putExtra(Carousel.EXTRA_PICTURE, picture ?: -1)

    /**
     * The notification stays, with what was written under it, which is how the system knows
     * that the reply was taken. Taking it away instead leaves it turning on some versions. Of
     * the buttons only the ones that ask stay: Android shows what was written only next to one.
     */
    fun replied(context: Context, notification: PushNotification, text: String) {
        try {
            val there = shown(context, notification)
            if (there != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Before and not on the builder: one made from a notification keeps its buttons when told to have none.
                there.notification.actions = there.notification.actions?.filter { !it.remoteInputs.isNullOrEmpty() }?.toTypedArray()
                // Made from the one on the screen, so its pictures are not fetched again.
                val again = Notification.Builder.recoverBuilder(context, there.notification).setOnlyAlertOnce(true)
                if (notification.conversation == null || !Conversations.replied(again, text)) {
                    val before = there.notification.extras.getCharSequenceArray(Notification.EXTRA_REMOTE_INPUT_HISTORY).orEmpty()
                    again.setRemoteInputHistory((listOf<CharSequence>(text) + before).take(MAX_REPLIES).toTypedArray())
                }
                context.notifications?.notify(notification.tag, ID, again.build())
                return
            }
        } catch (_: SecurityException) {
            // The permission was taken back meanwhile.
        } catch (error: RuntimeException) {
            warn("a notification could not be updated after its reply", error)
        }
        dismiss(context, notification)
    }

    /** A button does not take its notification away, as a tap on the notification does. */
    fun dismiss(context: Context, notification: PushNotification) {
        NotificationManagerCompat.from(context).cancel(notification.tag, ID)
        if (!groups) return
        // Without a name, which of the two it was in may have changed with its channel since it was shown.
        for (group in notification.group?.let(::listOf) ?: listOf(LOOSE, QUIET)) refreshSummary(context, group, gone = notification.tag)
    }

    /** The summary of a group shows the newest of what is left, and goes with the last one. [gone]: one that may still be listed. */
    @SuppressLint("MissingPermission")
    fun refreshSummary(context: Context, group: String, gone: String? = null) {
        val manager = NotificationManagerCompat.from(context)
        val system = context.notifications ?: return
        try {
            val shown = system.activeNotifications
            // The person took the whole group away: it must not come back.
            if (shown.none { it.tag == summaryTag(group) }) return
            val newest = shown
                .filter { it.notification.group == group && it.tag != summaryTag(group) && it.tag != gone }
                .maxByOrNull { it.postTime }
            if (newest == null) {
                // The summary of a group with nothing left in it would stay alone on the screen.
                manager.cancel(summaryTag(group), ID)
                return
            }
            val left = newest.notification
            manager.notify(
                summaryTag(group), ID,
                summary(
                    context, group, NotificationCompat.getChannelId(left),
                    left.extras.getCharSequence(NotificationCompat.EXTRA_TITLE), left.extras.getCharSequence(NotificationCompat.EXTRA_TEXT), left.contentIntent,
                ).also(NotificationLook.cover(context, left)::put).build(),
            )
        } catch (_: RuntimeException) {
            // The system does not say what is on the screen, or notifications are no longer allowed: the summary stays as it is.
        }
    }
}
