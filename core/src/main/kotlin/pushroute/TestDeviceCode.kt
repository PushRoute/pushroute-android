package pushroute

/**
 * A code that adds this device to the test devices of the app. A member of the team who may add test devices types it in
 * the console, with a name, before [expiresAt]; it works once. The SDK shows it nowhere: the app decides, as in a debug menu.
 */
public class TestDeviceCode(
    /** Ten letters and digits, without those that look alike. */
    public val code: String,
    /** When it stops working, in seconds since 1970: ten minutes after it was asked for. */
    public val expiresAt: Long,
) {
    /** For a person, in two halves: `ABCDE-FGHJK`. The console takes it with or without the hyphen. */
    public val formatted: String get() = if (code.length == 10) code.take(5) + "-" + code.drop(5) else code

    override fun equals(other: Any?): Boolean = other is TestDeviceCode && other.code == code && other.expiresAt == expiresAt
    override fun hashCode(): Int = code.hashCode() * 31 + expiresAt.hashCode()
    override fun toString(): String = "TestDeviceCode($formatted, expiresAt=$expiresAt)"
}

/** Why there is no code. */
public class TestDeviceCodeException(
    public val reason: Reason,
    /** With [Reason.TOO_MANY_REQUESTS]: the seconds to wait, if the server said. With [Reason.REFUSED]: null. */
    public val retryAfter: Long? = null,
    /** With [Reason.REFUSED]: the status and the code of the refusal. */
    public val status: Int? = null,
    public val code: String? = null,
) : Exception("no code for a test device: $reason" + (status?.let { " ($it ${code.orEmpty()})" } ?: "")) {
    public enum class Reason {
        /** Only a debuggable build asks for one. Nothing was sent. */
        NOT_A_DEVELOPMENT_BUILD,
        /** The device is not registered with the platform yet, or its data was erased. Nothing was sent; try again later. */
        NOT_REGISTERED,
        /** This device asked for too many codes. */
        TOO_MANY_REQUESTS,
        /** No answer from the platform. */
        OFFLINE,
        /** The platform refused it, as a server from before this call does. */
        REFUSED,
    }
}
