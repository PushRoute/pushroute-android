package pushroute

import java.io.File
import pushroute.core.Json
import pushroute.core.replaceText
import pushroute.core.textOrNull

/** A tap nobody has listened to yet, and when it was, in milliseconds. */
internal class HeldClick(val event: ClickEvent, val at: Long)

/**
 * Where those taps wait if the system ends the process: a reply written with the app closed
 * must reach a listener that is added the next day. What a person wrote is never on the disk
 * as it is: with no keystore to encrypt it, it waits in memory only.
 */
internal class HeldClicks(private val file: File, private val sealer: Sealer, private val now: () -> Long = System::currentTimeMillis) {
    fun read(): List<HeldClick> {
        val text = file.textOrNull()?.let(sealer::open) ?: return emptyList()
        return try {
            // Ours, and not the one of the system, which overflows the stack with what is nested too deep.
            (Json.parse(text) as? List<*>).orEmpty().mapNotNull { one(Json.asObject(it as? Map<*, *>) ?: return@mapNotNull null) }
                .filter { now() - it.at <= LIFE }
        } catch (_: Json.Malformed) {
            emptyList()
        }
    }

    fun write(clicks: List<HeldClick>) {
        val sealed = if (clicks.isEmpty()) null else sealer.seal(Json.write(clicks.map(::json)))
        if (sealed == null) {
            file.delete()
            return
        }
        // With a full disk they last as long as the process.
        file.replaceText(sealed)
    }

    private fun json(click: HeldClick) = mapOf(
        "at" to click.at, "notification" to click.event.notification.toJson(),
        "button" to click.event.buttonId, "reply" to click.event.replyText,
        "picture" to click.event.picture?.let(click.event.notification.carousel::indexOf),
    )

    private fun one(fields: Map<String, Any?>): HeldClick? {
        val notification = (fields["notification"] as? String)?.let(PushNotification::fromJson) ?: return null
        val button = fields["button"]?.let { id -> notification.buttons.firstOrNull { it.id == id } ?: return null }
        val picture = (fields["picture"] as? Long)?.let { notification.carousel.getOrNull(it.toInt()) }
        return HeldClick(ClickEvent(notification, button, fields["reply"] as? String, picture), fields["at"] as? Long ?: return null)
    }

    private companion object { const val LIFE = 7 * 86_400_000L }
}
