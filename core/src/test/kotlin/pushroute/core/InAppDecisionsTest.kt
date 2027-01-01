package pushroute.core

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Brings no picture until it is told to. */
private class SlowStage(private val stage: FakeStage) : InAppStage by stage {
    val waiting = ArrayList<() -> Unit>()
    var asked = 0
    override fun prepare(campaign: InAppCampaign, ready: () -> Unit) { asked++; waiting += ready }
    /** The first that waits. */
    fun come() = waiting.removeAt(0)()
}

/** What may change between something that happens and the message on the screen. `InAppDecisionsTests` of iOS has the same. */
class InAppDecisionsTest {
    @TempDir lateinit var folder: Path

    private inner class Phone(name: String = "inapp.json") {
        val stage = FakeStage()
        val slow = SlowStage(stage)
        var moved = 0L
        val store = InAppStore(folder.resolve(name).toFile()) { 1_800_000_000 + moved + stage.millis / 1_000 }
        val center = InAppCenter(slow).also { stage.center = it; it.store = store; store.onChange = it::changed }

        fun give(vararg campaigns: Map<String, Any?>) {
            store.want()
            store.take(InAppAnswer.of(Json.write(mapOf("campaigns" to campaigns.toList(), "refreshAfter" to 3_600)))!!, store.turnToAsk()!!)
        }
    }

    /** Once the folder is there. */
    private val phone by lazy { Phone() }
    private val picture = "image" to "https://media.test/a.png"

    @Test fun `it waits for its picture and shows once`() = with(phone) {
        give(campaign("a", picture))
        center.appIsActive()
        // The app says that it is there again, and the server says the same.
        center.appIsActive()
        center.changed()
        assertEquals(emptyList<String>(), stage.shown + stage.reports)
        slow.come()
        assertEquals(listOf("a"), stage.shown)
        assertEquals(1, slow.asked)
        assertEquals(listOf("a shown"), stage.reports)
    }

    @Test fun `held back while its picture comes, it waits for the app`() = with(phone) {
        give(campaign("a", picture))
        center.appIsActive()
        center.pause()
        assertEquals(true, center.isPaused)
        slow.come()
        assertEquals(emptyList<String>(), stage.shown + stage.reports, "not in the middle of a payment")
        center.resume()
        slow.come()
        assertEquals(listOf("a"), stage.shown)
        assertEquals(listOf("a shown"), stage.reports)
    }

    @Test fun `an app that left while its picture came finds it when it comes back`() = with(phone) {
        give(campaign("a", picture))
        center.appIsActive()
        center.appIsAway()
        slow.come()
        assertEquals(emptyList<String>(), stage.shown, "nobody is there to see it")
        stage.pass(60)
        center.appIsActive()
        slow.come()
        assertEquals(listOf("a"), stage.shown)
    }

    @Test fun `taken back by the server while its picture came, it does not show`() = with(phone) {
        give(campaign("a", picture), campaign("b", "event" to "x"))
        center.appIsActive()
        give(campaign("b", "event" to "x"))
        slow.come()
        assertEquals(emptyList<String>(), stage.shown)
        center.trigger("x")
        assertEquals(listOf("b"), stage.shown, "nothing is stuck behind it")
    }

    @Test fun `a picture of who left brings nothing to who came`() = with(phone) {
        give(campaign("ana", picture))
        center.appIsActive()
        store.use("bea")
        center.anotherPerson()
        give(campaign("bea", picture, "event" to "x"))
        center.trigger("x")
        assertEquals(2, slow.asked)
        slow.come()
        assertEquals(emptyList<String>(), stage.shown, "the first to come is of who left")
        slow.come()
        assertEquals(listOf("bea"), stage.shown)
        assertEquals(listOf("bea shown"), stage.reports)
    }

    @Test fun `what happened waits half a minute for the messages, and no more`() {
        with(phone) {
            center.appIsActive()
            stage.pass(40)
            center.trigger("x")
            stage.pass(29)
            give(campaign("opens"), campaign("x", "event" to "x"))
            assertEquals(listOf("x"), stage.shown, "the app opened too long ago")
        }
        with(Phone("late.json")) {
            center.appIsActive()
            center.trigger("x")
            stage.pass(31)
            give(campaign("opens"), campaign("x", "event" to "x"))
            assertEquals(emptyList<String>(), stage.shown, "a message out of place is worse than none")
        }
    }

    @Test fun `of two as important, the first of the server`() = with(phone) {
        give(campaign("one", "event" to "x"), campaign("two", "event" to "x"), campaign("less", "event" to "x", "priority" to 4))
        center.appIsActive()
        for (expected in listOf(listOf("one"), listOf("one", "two"), listOf("one", "two", "less"), listOf("one", "two", "less"))) {
            center.trigger("x")
            stage.dismiss()
            assertEquals(expected, stage.shown)
        }
    }

    @Test fun `a test that the app holds back is not offered for ever`() = with(phone) {
        val asked = ArrayList<String>()
        stage.allowed = { asked += "${it.id} ${it.isTest}"; false }
        give(campaign("a", "test" to 1_800_000_000))
        center.appIsActive()
        repeat(3) { stage.pass(60); center.changed() }
        assertEquals(listOf("a true"), asked)
        assertEquals(emptyList<String>(), stage.shown)
    }

    @Test fun `with the app away nothing shows`() = with(phone) {
        center.appIsAway()
        center.resume()
        give(campaign("a"))
        assertEquals(emptyList<String>(), stage.shown)
        center.appIsActive()
        assertEquals(listOf("a"), stage.shown)
    }

    @Test fun `a phone whose clock was set back still shows it`() = with(phone) {
        give(campaign("a", "event" to "x", "times" to 2, "hoursApart" to 24))
        center.appIsActive()
        center.trigger("x")
        stage.dismiss()
        moved = -90L * 86_400
        center.trigger("x")
        assertEquals(listOf("a", "a"), stage.shown)
    }
}
