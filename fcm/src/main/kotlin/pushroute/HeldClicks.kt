package pushroute

import java.io.File
import java.io.IOException
import pushroute.core.Json

/** A tap nobody has listened to yet, and when it was, in milliseconds. */
internal class HeldClick(val event: ClickEvent, val at: Long)

/**
 * Where those taps wait if the system ends the process: a reply written with the app closed
 * must reach a listener that is added the next day. What a person wrote is never on the disk
 * as it is: with no keystore to encrypt it, it waits in memory only.
 */
internal class HeldClicks(private val file: File, private val sealer: Sealer, private val now: () -> Long = System::currentTimeMillis) {
    fun read(): List<HeldClick> {
        val sealed = try { file.readText() } catch (_: IOException) { return emptyList() }
        val text = sealer.open(sealed) ?: return emptyList()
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
        try {
            file.parentFile?.mkdirs()
            val new = File(file.path + ".new")
            new.writeText(sealed)
            new.renameTo(file)
        } catch (_: IOException) {
            // A full disk: they last as long as the process.
        }
    }

    private fun json(click: HeldClick) = mapOf(
        "at" to click.at, "notification" to click.event.notification.toJson(),
        "button" to click.event.buttonId, "reply" to click.event.replyText,
    )

    private fun one(fields: Map<String, Any?>): HeldClick? {
        val notification = (fields["notification"] as? String)?.let(PushNotification::fromJson) ?: return null
        val button = fields["button"]?.let { id -> notification.buttons.firstOrNull { it.id == id } ?: return null }
        return HeldClick(ClickEvent(notification, button, fields["reply"] as? String), fields["at"] as? Long ?: return null)
    }

    private companion object { const val LIFE = 7 * 86_400_000L }
}
