package pushroute.core

import java.io.File
import kotlin.math.abs

/**
 * What time it is at the platform, also on a phone whose own time is wrong: each answer of the platform says it, in the
 * header `Date`, and from there the clock that no change of the phone's time moves counts. Until the first answer, it is
 * the time of the phone. docs/server-clock.md says what happens in each case.
 */
@InternalPushApi
public class ServerClock(
    /** What the last answers said, for a message that starts the app before any call. */
    private val file: File,
    /** As [PushEngine.uptime]. */
    private val uptime: () -> Pair<Long, String>?,
    private val phone: () -> Long = System::currentTimeMillis,
) {
    /** At [date] of the platform the phone said [phone], and its other clock [uptime] since the start [boot]. All in milliseconds. */
    private class Seen(val date: Long, val phone: Long, val uptime: Long, val boot: String)

    private var seen: Seen? = null
    private var isRead = false

    /** The platform answered, and said that it was [date]. */
    @Synchronized
    public fun answered(date: Long) {
        if (date <= 0) return
        val clock = uptime()
        val new = Seen(date, phone(), clock?.first ?: 0, clock?.second.orEmpty())
        val old = read()
        // An answer takes a moment to come, and its date has no milliseconds: not every call writes a file.
        if (old != null && old.boot == new.boot && date - old.date in 0 until REFRESH && abs((new.date - new.phone) - (old.date - old.phone)) < CLOSE) return
        seen = new
        // With a full disk it is known until the app ends.
        file.replaceText(listOf(new.date, new.phone, new.uptime, new.boot).joinToString("\n"))
    }

    @Synchronized
    public fun now(): Long {
        val seen = read() ?: return phone()
        val clock = uptime()
        val byPhone = phone() + (seen.date - seen.phone)
        return when {
            clock == null || clock.second.isEmpty() || seen.boot.isEmpty() -> maxOf(byPhone, seen.date)
            clock.second == seen.boot && clock.first >= seen.uptime -> seen.date + (clock.first - seen.uptime)
            // The phone started again after that answer: at least the time that it has been on has passed.
            else -> maxOf(byPhone, seen.date + clock.first)
        }
    }

    private fun read(): Seen? {
        if (!isRead) {
            isRead = true
            val lines = file.textOrNull()?.split("\n").orEmpty()
            seen = try {
                Seen(lines[0].toLong(), lines[1].toLong(), lines[2].toLong(), lines[3])
            } catch (_: RuntimeException) {
                // Fewer lines, or something else than numbers in them.
                null
            }
        }
        return seen
    }

    private companion object {
        const val CLOSE = 5_000L
        const val REFRESH = 3_600_000L
    }
}
