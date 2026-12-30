package pushroute.core

import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.PushNotification

class InboxTest {
    @TempDir lateinit var folder: Path
    private var time = 10_000_000L
    private val file: File get() = folder.resolve("deep/seen").toFile()
    private fun inbox() = Inbox(file, now = { time })
    private fun message(id: String) = PushNotification.parse(mapOf("title" to "Hi", "push" to """{"id":"$id"}"""))!!

    @Test fun `a message that comes twice is taken once`() {
        val inbox = inbox()
        assertTrue(inbox.accept(message("a")))
        assertTrue(inbox.accept(message("b")))
        assertFalse(inbox.accept(message("a")))
        assertFalse(inbox.accept(message("b")))
    }

    @Test fun `also when the app was closed in between`() {
        assertTrue(inbox().accept(message("a")))
        assertFalse(inbox().accept(message("a")))
    }

    @Test fun `it remembers the last hundred`() {
        val inbox = inbox()
        for (i in 1..101) assertTrue(inbox.accept(message("m$i")))
        assertFalse(inbox.accept(message("m2")))
        assertFalse(inbox.accept(message("m101")))
        // The oldest was forgotten: showing it twice is better than keeping every id for ever.
        assertTrue(inbox.accept(message("m1")))
        assertEquals(100, file.readLines().size)
    }

    @Test fun `a message handed over after its time is not taken, nor remembered`() {
        val inbox = inbox()
        assertFalse(inbox.accept(message("late"), sentAt = time - 61_000, life = 60))
        assertTrue(inbox.accept(message("late"), sentAt = time - 59_000, life = 60))
        // Firebase gave no time or no life: there is nothing to compare.
        assertTrue(inbox.accept(message("a"), sentAt = 0, life = 60))
        assertTrue(inbox.accept(message("b"), sentAt = 1, life = 0))
    }

    @Test fun `a folder that cannot be written shows the message rather than losing it`() {
        File(folder.toFile(), "deep").writeText("a file where the folder should be")
        val inbox = inbox()
        assertTrue(inbox.accept(message("a")))
        assertTrue(inbox.accept(message("a")))
    }

    @Test fun `cleared, it starts again`() {
        val inbox = inbox()
        assertTrue(inbox.accept(message("a")))
        inbox.clear()
        assertTrue(inbox.accept(message("a")))
    }
}
