package pushroute.calls

import pushroute.core.Json

/** An incoming call that the app's backend made. */
public class PushCall internal constructor(
    /** The one that the backend gave it. */
    public val id: String,
    public val callerName: String,
    /** The number, the address or the name of who calls, as the backend wrote it. */
    public val callerHandle: String?,
    /** An `https` address. */
    public val callerImage: String?,
    public val isVideo: Boolean,
    /** What the backend put for the app, such as the room to enter. */
    public val data: Map<String, String>,
    /** How long it rings from when it arrives. */
    internal val ringSeconds: Long,
    /** As it came, to pass it on in an intent. */
    internal val json: String,
) {
    override fun equals(other: Any?): Boolean = other is PushCall && other.json == json
    override fun hashCode(): Int = json.hashCode()
    /** Without who calls: it may end in a log. */
    override fun toString(): String = "PushCall($id)"

    /** For a wrapper: what crosses to another language. */
    public fun toMap(): Map<String, Any?> = mapOf(
        "id" to id, "callerName" to callerName, "callerHandle" to callerHandle, "callerImage" to callerImage, "isVideo" to isVideo, "data" to data,
    )

    internal companion object {
        private const val MAX = 16 * 1024
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")

        fun fields(json: String): Map<String, Any?>? = json.takeIf { it.length <= MAX }?.let(Json::parseObject)?.takeIf { (it["id"] as? String)?.matches(ID) == true }

        fun of(json: String): PushCall? {
            val fields = fields(json) ?: return null
            val caller = fields["caller"] as? Map<*, *> ?: return null
            // The system takes no call without a name.
            val name = (caller["name"] as? String)?.takeIf { it.isNotBlank() } ?: return null
            val data = (fields["data"] as? Map<*, *>).orEmpty().entries.mapNotNull { (key, value) -> if (key is String && value is String) key to value else null }
            return PushCall(
                fields["id"] as String, name, caller["handle"] as? String, (caller["image"] as? String)?.takeIf { it.startsWith("https://", ignoreCase = true) },
                fields["video"] == true, data.toMap(), ((fields["ringSeconds"] as? Number)?.toLong() ?: 45).coerceIn(5, 60), json,
            )
        }
    }
}

/** Why a call stopped ringing here without being answered. */
public enum class PushCallEnd {
    /** Who called hung up. */
    ENDED,
    /** Somebody answered on another phone of the person. */
    ANSWERED,
    /** The person said no, here or on another phone. */
    DECLINED,
    /** Nobody answered in time. */
    UNANSWERED,
    /** It could not ring. */
    FAILED;

    internal companion object {
        fun of(text: Any?): PushCallEnd = entries.firstOrNull { it.name.equals(text as? String, ignoreCase = true) } ?: ENDED
    }
}
