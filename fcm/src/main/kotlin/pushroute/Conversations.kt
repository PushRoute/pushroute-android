package pushroute

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.LocusIdCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

/** A message of a chat shows who writes, under the ones before it. */
internal object Conversations {
    private const val PREFIX = "pushroute.conversation."
    /** With the new one, as many as Android shows. */
    private const val MOST = 8

    fun put(context: Context, builder: NotificationCompat.Builder, notification: PushNotification, face: Bitmap?) {
        val conversation = notification.conversation ?: return
        val icon = face?.let(IconCompat::createWithBitmap)
        val writer = Person.Builder().setKey(conversation.sender.id).setName(conversation.sender.name).setIcon(icon).build()
        val style = NotificationCompat.MessagingStyle(Person.Builder().setName(context.getString(R.string.pushroute_you)).build())
        before(context, notification).takeLast(MOST - 1).forEach(style::addMessage)
        style.addMessage(notification.body ?: notification.title, (notification.look.eventAt?.times(1_000)) ?: System.currentTimeMillis(), writer)
        // Before Android 9 a title alone makes it a group.
        if (conversation.isGroup) style.setConversationTitle(conversation.title)
        style.setGroupConversation(conversation.isGroup)
        builder.setStyle(style)
        // Since Android 9 the photo is next to each message.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P && face != null) builder.setLargeIcon(face)
        shortcut(context, notification, conversation, writer, icon)?.let(builder::setShortcutInfo)
    }

    /** What the notification of this conversation has already. */
    private fun before(context: Context, notification: PushNotification): List<NotificationCompat.MessagingStyle.Message> = try {
        NotificationDrawer.shown(context, notification)?.let { NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification) }?.messages.orEmpty()
    } catch (_: RuntimeException) {
        // The system does not say what is on the screen.
        emptyList()
    }

    /** Android 11 keeps a place apart for conversations, and only those with a shortcut of the app go there. */
    private fun shortcut(context: Context, notification: PushNotification, conversation: PushConversation, writer: Person, icon: IconCompat?): ShortcutInfoCompat? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            val id = PREFIX + conversation.id
            if (!hasRoom(context, id)) {
                PushLog.debug("no shortcut for a conversation: the ones of the app take all the room")
                return null
            }
            ShortcutInfoCompat.Builder(context, id)
                .setShortLabel(conversation.title.takeIf { conversation.isGroup } ?: conversation.sender.name)
                .setLongLived(true).setIsConversation().setPerson(writer).setIcon(icon).setLocusId(LocusIdCompat(id))
                .setIntent(Intent(context, NotificationOpenActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(LiveDrawer.EXTRA_LINK, notification.url))
                .build().takeIf { ShortcutManagerCompat.pushDynamicShortcut(context, it) }
        } catch (error: RuntimeException) {
            // Before the first unlock, or too many: the message shows among the others.
            PushLog.debug("no shortcut for a conversation: ${error.javaClass.simpleName}")
            null
        }
    }

    /**
     * Where there is no room, the system takes the last shortcut away, which may be one of the app, and the app that adds one gets an
     * exception: a third of the places stay free for it, and the oldest of ours go first.
     */
    private fun hasRoom(context: Context, id: String): Boolean {
        val shown = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_MANIFEST).distinctBy { it.id }
        val most = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
        val others = shown.filter { it.id != id }
        val tooMany = others.size + 1 - (most - most / 3)
        if (tooMany <= 0) return true
        val oldest = others.filter { it.id.startsWith(PREFIX) }.sortedBy { it.lastChangedTimestamp }.take(tooMany).map { it.id }
        // The notification of each, if it is still there, keeps it among the conversations.
        if (oldest.isNotEmpty()) ShortcutManagerCompat.removeDynamicShortcuts(context, oldest)
        return oldest.size == tooMany || others.size < shown.size
    }

    /** What the person wrote goes under the rest. False where the system cannot say what is there. */
    fun replied(builder: Notification.Builder, text: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        val style = builder.style as? Notification.MessagingStyle ?: return false
        builder.setStyle(style.addMessage(text, System.currentTimeMillis(), null as android.app.Person?))
        return true
    }

    /** Who wrote to a person is theirs: the shortcuts go when they leave. Only the ones of the SDK. */
    fun forget() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val runtime = Push.runtime ?: return
        runtime.scope.away { forget(runtime.app) }
    }

    fun forget(context: Context) {
        try {
            val kinds = ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_CACHED
            val ours = ShortcutManagerCompat.getShortcuts(context, kinds).map { it.id }.filter { it.startsWith(PREFIX) }
            if (ours.isNotEmpty()) ShortcutManagerCompat.removeLongLivedShortcuts(context, ours)
        } catch (error: RuntimeException) {
            warn("the shortcuts of the conversations could not be taken away", error)
        }
    }
}
