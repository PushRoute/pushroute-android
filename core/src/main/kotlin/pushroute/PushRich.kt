package pushroute

import pushroute.core.Json
import pushroute.core.fieldsOf
import pushroute.core.list
import pushroute.core.shown

/** One of the pictures that a person goes through inside a notification, without opening the app. */
public class PushPicture internal constructor(
    /** Its address. Always `https`. */
    public val image: String,
    /** What goes under it. */
    public val title: String?,
    /** What a tap on it opens. Null: what the message opens. */
    public val url: String?,
) {
    internal fun fields(): Map<String, Any?> = fieldsOf("image" to image, "title" to title, "url" to url)
}

/** Who wrote a message of a chat. */
public class PushPerson internal constructor(
    /** The id that your backend gives them. */
    public val id: String,
    public val name: String,
    /** Their photo. Always `https`. */
    public val image: String?,
)

/** The conversation that a message is a part of, and who wrote it. */
public class PushConversation internal constructor(
    /** The id that your backend gives it. */
    public val id: String,
    /** The name of a group. */
    public val title: String?,
    /** More than two people are in it. */
    public val isGroup: Boolean,
    public val sender: PushPerson,
) {
    internal fun fields(): Map<String, Any?> =
        mapOf("id" to id, "title" to title, "isGroup" to isGroup, "sender" to mapOf("id" to sender.id, "name" to sender.name, "image" to sender.image))
}

private const val MAX_PICTURES = 5
private const val MAX_SHORT = 256

/** Fewer than two are no carousel. */
internal fun readCarousel(push: Map<String, Any?>): List<PushPicture> = push.list("carousel").take(MAX_PICTURES).mapNotNull { one ->
    val fields = Json.asObject(one).orEmpty()
    PushNotification.secure(fields["image"])?.let { PushPicture(it, fields.shown("title", MAX_SHORT), PushNotification.link(fields["url"])) }
}.takeIf { it.size > 1 }.orEmpty()

/** Null when it does not say which one it is, or who writes. */
internal fun readConversation(value: Any?): PushConversation? {
    val fields = Json.asObject(value) ?: return null
    val person = Json.asObject(fields["sender"]) ?: return null
    return PushConversation(
        fields.shown("id", MAX_SHORT) ?: return null, fields.shown("title", MAX_SHORT), fields["isGroup"] == true,
        PushPerson(person.shown("id", MAX_SHORT) ?: return null, person.shown("name", MAX_SHORT) ?: return null, PushNotification.secure(person["image"])),
    )
}
