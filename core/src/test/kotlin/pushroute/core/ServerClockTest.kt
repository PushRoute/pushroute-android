package pushroute.core

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.PushNotification

class ServerClockTest {
    @TempDir lateinit var folder: Path
    private val file get() = folder.resolve("deep/clock").toFile()

    /** What time it really is, how far the phone is from it, and since when it is on. */
    private var real = 1_800_000_000_000L
    private var ahead = 0L
    private var started = real - DAY
    private var boot = "7"

    private fun clock() = ServerClock(file, uptime = { real - started to boot }, phone = { real + ahead })
    private var sent = 0
    private fun ServerClock.takes(age: Long, life: Int) =
        Inbox(folder.resolve("seen").toFile(), now = ::now).accept(PushNotification.parse(mapOf("title" to "Hi", "push" to """{"id":"m${sent++}"}"""))!!, real - age, life)

    private fun restart(off: Long = MINUTE) {
        real += off
        started = real
        boot += "1"
    }

    @Test fun `until the platform answers it is the time of the phone`() {
        ahead = 6 * MINUTE
        assertEquals(real + ahead, clock().now())
        clock().answered(0)
        assertEquals(real + ahead, clock().now())
    }

    @Test fun `a phone ahead shows a message with a short life, and not one whose time passed`() {
        ahead = 6 * MINUTE
        val clock = clock()
        clock.answered(real)
        real += HOUR
        assertTrue(clock.takes(age = 2_000, life = 300))
        assertFalse(clock.takes(age = 301_000, life = 300))
    }

    @Test fun `a phone behind does not show a message days after its time`() {
        ahead = -3 * DAY
        val clock = clock()
        clock.answered(real)
        real += HOUR
        assertTrue(clock.takes(age = 2_000, life = 300))
        assertFalse(clock.takes(age = 2 * DAY, life = 300))
    }

    @Test fun `the time of the phone changes while it is on`() {
        val clock = clock()
        clock.answered(real)
        for (change in listOf(DAY, -DAY)) {
            ahead = change
            assertEquals(real, clock.now())
        }
    }

    @Test fun `a message that starts the app, before any call, and after the phone started again`() {
        for (wrong in listOf(6 * MINUTE, -3 * DAY)) {
            ahead = wrong
            clock().answered(real)
            assertEquals(real, clock().now())
            restart()
            real += HOUR
            assertEquals(real, clock().now())
        }
    }

    @Test fun `a phone that forgets the time when it is off is never before the last answer`() {
        clock().answered(real)
        val answered = real
        restart()
        ahead = -10_000 * DAY
        real += HOUR
        assertEquals(answered + HOUR, clock().now())
    }

    @Test fun `without the id of the start it goes by how far the phone was`() {
        boot = ""
        ahead = -3 * DAY
        clock().answered(real)
        real += HOUR
        assertEquals(real, clock().now())
    }

    @Test fun `a new answer corrects it, and those that say the same write nothing`() {
        val clock = clock()
        clock.answered(real)
        val first = file.readText()
        real += MINUTE
        clock.answered(real - 1_500)
        assertEquals(first, file.readText())
        assertEquals(real, clock.now())
        // The person sets the time: what a start of the phone later needs is another.
        ahead = DAY
        clock.answered(real)
        restart()
        assertEquals(real, clock().now())
        // An answer that said a time to come is not for ever.
        clock().answered(real + DAY)
        clock().answered(real)
        assertEquals(real, clock().now())
    }

    @Test fun `a file that is broken is no file`() {
        file.parentFile.mkdirs()
        for (text in listOf("", "x\ny\nz\n7", "1\n2")) {
            file.writeText(text)
            assertEquals(real, clock().now())
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
