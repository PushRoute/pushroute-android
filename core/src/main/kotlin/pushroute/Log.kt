package pushroute

import pushroute.core.InternalPushApi

/** How much the SDK writes: each level has the ones before it. `Push.setLogLevel` chooses; WARN by default. */
public enum class LogLevel { NONE, ERROR, WARN, INFO, DEBUG, VERBOSE }

/**
 * Where the SDK writes. No line carries the device secret, a push token, a login
 * proof or a user id, at any level; the device id shows only at [LogLevel.DEBUG].
 */
@InternalPushApi
public object PushLog {
    @Volatile public var level: LogLevel = LogLevel.WARN

    /** Standard error until the Android side puts Logcat here. */
    @Volatile public var sink: (LogLevel, String) -> Unit = { level, message -> System.err.println("push ${level.name}: $message") }

    public fun error(message: String): Unit = write(LogLevel.ERROR, message)
    public fun warn(message: String): Unit = write(LogLevel.WARN, message)
    public fun info(message: String): Unit = write(LogLevel.INFO, message)
    public fun debug(message: String): Unit = write(LogLevel.DEBUG, message)

    private fun write(at: LogLevel, message: String) {
        if (at.ordinal > level.ordinal) return
        // A log line is never worth a crash of the app.
        try { sink(at, message) } catch (_: RuntimeException) {}
    }
}
