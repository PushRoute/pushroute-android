package pushroute

/**
 * Gives a new login proof for a user when the one passed to `login` no longer
 * works: it lasts an hour at most, and the phone may have been offline for longer.
 *
 * Called on a background thread, so it may block on a call to the app's own
 * backend, which is the only place that can make a proof. Null means there is
 * none now: the device then stays logged out until the next `login`.
 */
public fun interface LoginProofProvider {
    public fun proof(userId: String): String?
}
