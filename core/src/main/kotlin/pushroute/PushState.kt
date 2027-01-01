package pushroute

import pushroute.core.InternalPushApi

/** Where the login is. The user itself is in `Push.User.id`. */
public enum class LoginStatus {
    LOGGED_OUT,
    /** Asked for, and not confirmed by the server yet. */
    LOGGING_IN,
    LOGGED_IN,
    /** The person is out here already; the server has not confirmed it yet. */
    LOGGING_OUT,
    /** The server took no proof for the last login: nobody is logged in until the next one. */
    REFUSED,
}

/**
 * This installation at one moment. [isRegistered] and [isTokenRegistered] are what the server has confirmed;
 * the rest counts what was asked for and has not reached it yet.
 */
@ConsistentCopyVisibility
public data class PushState internal constructor(
    /** The server knows this device. */
    val isRegistered: Boolean,
    /** The server has a push token for it, so it can be sent to. */
    val isTokenRegistered: Boolean,
    /**
     * Changes the server has not confirmed: of tags, groups and the user, an erase, and
     * one more while the registration (token, language, switch, permission) has news.
     * Openings, outcomes and events that wait to be counted are not here.
     */
    val pendingChanges: Int,
    val login: LoginStatus,
) {
    public companion object {
        /** Before the SDK has started. */
        @InternalPushApi
        public val UNKNOWN: PushState = PushState(isRegistered = false, isTokenRegistered = false, pendingChanges = 0, login = LoginStatus.LOGGED_OUT)
    }
}

/** What a [RefusedChange] was: the registration of the device, a change of tags or groups, a login or logout, an opening or an erase. */
public enum class ChangeKind { REGISTRATION, TAGS, JOIN_GROUP, LEAVE_GROUP, LOGIN, LOGOUT, OPENING, ERASE }

/**
 * A change the server will not take. It is not sent again, and what `Push.User`
 * shows is back to what the server has.
 *
 * A [ChangeKind.REGISTRATION] is the app itself being refused (its key, its id or
 * the address): nothing more is sent until the app starts again, and nothing is lost.
 */
public class RefusedChange internal constructor(
    public val kind: ChangeKind,
    /** The keys of the tags, or the name of the group. Empty for the rest. */
    public val names: List<String>,
    /** The status of the answer; 0 when the request could not be made, so it never left. */
    public val status: Int,
    /** What the server calls the reason, as "invalid" or "bad_proof". Null when it gave none. */
    public val code: String?,
) {
    override fun toString(): String = "RefusedChange(kind=$kind, status=$status, code=$code)"
}
