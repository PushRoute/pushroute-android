package pushroute.core

import java.io.File
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.InAppButtonEvent
import pushroute.InAppMessage

fun palette(background: String = "#FFFFFF"): Map<String, Any?> = mapOf("background" to background, "text" to "#000000", "button" to "#0B57D0", "buttonText" to "#FFFFFF")

fun campaign(id: String, vararg more: Pair<String, Any?>): Map<String, Any?> = mapOf(
    "id" to id, "ticket" to "t-$id", "form" to "card", "title" to "Hi", "body" to "there",
    "buttons" to listOf(mapOf("id" to "go", "text" to "Go", "action" to "link", "url" to "shop://offer"), mapOf("id" to "no", "text" to "No", "action" to "close")),
    "light" to palette(), "dark" to palette("#EEEEEE"), "after" to 0, "priority" to 5, "times" to 1, "hoursApart" to 0,
) + more

/** The part that decides, with a clock that the test moves. */
class FakeStage : InAppStage {
    var millis = 0L
    var ready = true
    var asks = true
    var asked = 0
    val shown = ArrayList<String>()
    val opened = ArrayList<String>()
    val reports = ArrayList<String>()
    var allowed: (InAppMessage) -> Boolean = { true }
    var onPressed: (InAppButtonEvent) -> Unit = {}
    lateinit var center: InAppCenter
    private var on: InAppCampaign? = null
    private var waiting: Pair<Long, () -> Unit>? = null

    override fun clock() = millis
    override fun wait(millis: Long, work: () -> Unit) { waiting = this.millis + millis to work }
    override fun prepare(campaign: InAppCampaign, ready: () -> Unit) = ready()
    override fun show(campaign: InAppCampaign): Boolean {
        if (!ready) return false
        on = campaign
        shown += campaign.id
        return true
    }
    override fun dismiss() { if (on != null) { on = null; center.ended(null) } }
    fun press(id: String) { val button = on!!.message.buttons.single { it.id == id }; on = null; center.ended(button) }
    override fun canAsk() = asks
    override fun ask() { asked++ }
    override fun open(url: String) { opened += url }
    /** Of the store: whether it answers, and what it is told when its window goes. */
    var hasStore = true
    var reviews = 0
    var closeReview: (() -> Unit)? = null
    override fun askForReview(begins: () -> Boolean, ended: () -> Unit) {
        if (!hasStore || !begins()) return ended()
        reviews++
        closeReview = ended
    }
    override fun report(report: InAppReport) { reports += listOfNotNull(report.campaign, report.event, report.button).joinToString(" ") }
    override fun pressed(event: InAppButtonEvent) = onPressed(event)
    override fun allows(message: InAppMessage) = allowed(message)

    fun pass(seconds: Long) {
        millis += seconds * 1_000
        waiting?.takeIf { it.first <= millis }?.also { waiting = null }?.second?.invoke()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class InAppTest {
    @TempDir lateinit var folder: Path
    private val stage = FakeStage()
    private val file: File get() = folder.resolve("inapp.json").toFile()
    private val now: Long get() = 1_800_000_000 + stage.millis / 1_000
    private val store by lazy { InAppStore(file) { now } }

    private fun center(store: InAppStore = this.store) = InAppCenter(stage).also { stage.center = it; it.store = store; store.onChange = it::changed }

    private fun give(vararg campaigns: Map<String, Any?>) {
        store.want()
        store.take(InAppAnswer.of(Json.write(mapOf("campaigns" to campaigns.toList(), "refreshAfter" to 3_600)))!!, store.turnToAsk()!!)
    }

    @Test fun `one shows when the app opens, and each thing is told once`() {
        val center = center()
        center.appIsActive()
        stage.pass(2)
        // The first time they come from the server a moment later.
        give(campaign("low", "priority" to 1), campaign("high", "priority" to 9, "times" to 2))
        assertEquals(listOf("high"), stage.shown)
        stage.press("go")
        assertEquals(listOf("shop://offer"), stage.opened)
        assertEquals(listOf("high shown", "high pressed go"), stage.reports)
        // A short absence is not opening it again.
        center.appIsAway(); stage.pass(60); center.appIsActive()
        assertEquals(1, stage.shown.size)
        center.appIsAway(); stage.pass(31 * 60); center.appIsActive()
        stage.dismiss()
        assertEquals(listOf("high shown", "high pressed go", "high closed"), stage.reports)
        center.appIsAway(); stage.pass(31 * 60); center.appIsActive()
        assertEquals(listOf("high", "high", "low"), stage.shown)
    }

    @Test fun `what was shown is remembered in the next run`() {
        give(campaign("a", "times" to 3, "hoursApart" to 24))
        center().appIsActive()
        stage.press("no")
        store.save()
        for ((hours, count) in listOf(1L to 1, 24L to 2, 12L to 2, 12L to 3, 100L to 3)) {
            stage.pass(hours * 3_600)
            val again = InAppStore(file) { now }
            center(again).appIsActive()
            stage.dismiss()
            again.save()
            assertEquals(count, stage.shown.size, "$hours")
        }
        file.writeText("not what was written")
        assertEquals(emptyList<InAppCampaign>(), InAppStore(file) { now }.all)
    }

    @Test fun `an event, some seconds later, one at a time`() {
        give(campaign("cart", "event" to "cart", "after" to 10, "times" to 5), campaign("now", "event" to "cart", "priority" to 1))
        val center = center()
        center.appIsActive()
        center.trigger("other")
        center.trigger("not a name")
        stage.pass(20)
        assertEquals(emptyList<String>(), stage.shown)
        center.trigger("cart")
        stage.pass(5)
        assertEquals(emptyList<String>(), stage.shown)
        stage.pass(5)
        assertEquals(listOf("cart"), stage.shown)
        center.trigger("cart")
        assertEquals(listOf("cart"), stage.shown)
        stage.dismiss()
        assertEquals(listOf("cart", "now"), stage.shown)
    }

    @Test fun `the app holds them back, and does what a button says itself`() {
        give(campaign("a", "event" to "x"))
        val center = center()
        center.appIsActive()
        center.pause()
        center.trigger("x")
        stage.pass(100)
        assertEquals(emptyList<String>(), stage.shown)
        stage.allowed = { false }
        center.resume()
        assertEquals(emptyList<String>(), stage.shown + stage.reports)
        stage.allowed = { true }
        center.trigger("x")
        stage.onPressed = { it.preventDefault() }
        stage.press("go")
        assertEquals(emptyList<String>(), stage.opened)
        assertEquals(listOf("a shown", "a pressed go"), stage.reports)
    }

    @Test fun `the gentle question shows only while the system would ask`() {
        give(campaign("ask", "buttons" to listOf(mapOf("id" to "yes", "text" to "Yes", "action" to "permission")), "event" to "x", "times" to 9))
        val center = center()
        center.appIsActive()
        stage.asks = false
        center.trigger("x")
        assertEquals(emptyList<String>(), stage.shown)
        stage.asks = true
        center.trigger("x")
        stage.press("yes")
        assertEquals(1, stage.asked)
    }

    @Test fun `dates, and another person`() {
        give(campaign("later", "event" to "x", "startsAt" to now + 100, "endsAt" to now + 200, "times" to 9))
        val center = center()
        center.appIsActive()
        for ((seconds, count) in listOf(0L to 0, 110L to 1, 100L to 1)) {
            stage.pass(seconds)
            center.trigger("x")
            stage.dismiss()
            assertEquals(count, stage.shown.size)
        }
        give(campaign("mine", "event" to "x", "after" to 10))
        center.trigger("x")
        store.use("bea")
        center.anotherPerson()
        stage.pass(20)
        assertEquals(1, stage.shown.size)
        assertNotNull(store.turnToAsk())
    }

    @Test fun `a test shows at once, once, and counts nothing`() {
        val center = center()
        center.appIsActive()
        stage.pass(500)
        val test = campaign("a", "test" to 1_800_000_500, "event" to "never")
        give(campaign("b"), test)
        assertEquals(listOf("a"), stage.shown)
        stage.press("no")
        give(test)
        assertEquals(listOf("a"), stage.shown)
        stage.allowed = { false }
        give(campaign("a", "test" to 1_800_000_900))
        assertEquals(listOf("a"), stage.shown, "and the app may hold it back")
        assertEquals(emptyList<String>(), stage.reports)
    }

    @Test fun `it waits for somewhere to be drawn`() {
        stage.ready = false
        give(campaign("a"))
        center().appIsActive()
        stage.ready = true
        stage.pass(1)
        assertEquals(listOf("a"), stage.shown)
    }

    @Test fun `what this version does not know is left out, and nothing else`() {
        fun reads(vararg more: Pair<String, Any?>) = InAppCampaign.of(campaign("a", *more)) != null
        fun button(vararg more: Pair<String, Any?>) = mapOf("id" to "a", "text" to "A", "action" to "close") + more
        assertTrue(reads())
        assertTrue(reads("somethingNew" to listOf(1), "position" to "bottom", "buttons" to emptyList<Any>(), "image" to "http://not-safe.example/a.png"))
        for (bad in listOf(
            "form" to "carousel", "form" to 3, "id" to "a b", "ticket" to "", "title" to "", "body" to 4, "position" to "left",
            "light" to mapOf("background" to "#FFFFFF"), "dark" to palette("white"), "dark" to palette("#+12345"), "event" to "a b", "event" to 5,
            "title" to "x".repeat(20_000), "buttons" to listOf(button("action" to "script")), "buttons" to listOf(button("action" to "link")),
            "buttons" to listOf(button("action" to "link", "url" to "javascript:alert(1)")), "buttons" to listOf(button(), button()),
            "buttons" to listOf(button(), button("id" to "b"), button("id" to "c")), "buttons" to listOf(7),
        )) assertEquals(false, reads(bad), "$bad")
        val answer = InAppAnswer.of(Json.write(mapOf("campaigns" to listOf(campaign("a"), campaign("b", "form" to "new"), 7, campaign("c")))))!!
        assertEquals(listOf("a", "c"), answer.campaigns.map { it.id })
        assertNull(answer.refreshAfter)
        for (not in listOf("", "[]", "<html>", "{}", "{\"campaigns\":3}")) assertNull(InAppAnswer.of(not), not)
        val odd = InAppCampaign.of(campaign("a", "after" to -5, "times" to 1e300, "hoursApart" to -1, "priority" to 1e300))!!
        assertEquals(listOf(0L, 1_000L, 0L, 100L), listOf(odd.after, odd.times, odd.hoursApart, odd.priority))
    }

    // With the server

    private val server = FakeServer()
    private val secrets = MemorySecrets()

    private fun TestScope.engine() = PushEngine(
        backgroundScope, server, FakeServer.HOST, "app_1", "pk_test", folder.resolve("state.json").toFile(), secrets, FakePlatform(), "1.2.3",
        io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { now }, retryDelays = emptyList(), inApp = store,
    )

    private fun TestScope.look(engine: PushEngine) { engine.refresh(); runCurrent() }

    @Test fun `an app without messages is asked nothing more`() = runTest {
        val engine = engine()
        look(engine)
        look(engine)
        assertEquals(listOf("PUT device"), server.calls)
    }

    @Test fun `they are asked for once in an hour, until the app has none`() = runTest {
        server.inApp = mapOf("campaigns" to listOf(campaign("a")), "refreshAfter" to 3_600)
        val engine = engine()
        look(engine)
        look(engine)
        assertEquals(listOf("PUT device", "GET in-app"), server.calls)
        assertEquals(listOf("a"), store.all.map { it.id })
        stage.pass(3_700)
        look(engine)
        assertEquals(3, server.calls.size)
        assertEquals(listOf("a"), InAppStore(file) { now }.all.map { it.id }, "kept for the next run")
        server.inApp = mapOf("campaigns" to emptyList<Any>())
        repeat(3) { stage.pass(3_700); look(engine) }
        assertEquals(4, server.calls.size)
        assertEquals(emptyList<InAppCampaign>(), store.all)
    }

    @Test fun `another person asks again, and a tag after a while`() = runTest {
        server.inApp = mapOf("campaigns" to listOf(campaign("a")), "refreshAfter" to 3_600)
        val engine = engine()
        look(engine)
        engine.setTags(mapOf("plan" to pushroute.TagValue.Text("pro")))
        runCurrent()
        assertEquals("PATCH device/tags", server.calls.last())
        stage.pass(61)
        look(engine)
        assertEquals("GET in-app", server.calls.last())
        server.validProofs += "good"
        engine.login("ana", "good")
        assertEquals(emptyList<InAppCampaign>(), store.all, "what was for the other does not show")
        runCurrent()
        assertEquals(listOf("PUT device/user", "GET in-app"), server.calls.takeLast(2))
        engine.logout()
        runCurrent()
        assertEquals(listOf("DELETE device/user", "GET in-app"), server.calls.takeLast(2))
        engine.erase()
        runCurrent()
        assertEquals(emptyList<InAppCampaign>(), store.all)
        assertEquals("DELETE device", server.calls.last())
    }

    /** On a phone of several people: the texts may have the name of who left. */
    @Test fun `who leaves takes their messages, also from the disk and the screen`() = runTest {
        server.inApp = mapOf(
            "campaigns" to listOf(campaign("a", "title" to "Hi Ana"), campaign("b", "title" to "Ana, more", "event" to "x", "after" to 60)), "refreshAfter" to 3_600,
        )
        server.validProofs += "good"
        val engine = engine()
        engine.login("ana", "good")
        look(engine)
        val center = center()
        store.onAnotherPerson = center::anotherPerson
        center.appIsActive()
        center.trigger("x")
        assertEquals(listOf("a"), stage.shown)
        assertTrue("Ana" in file.readText())
        server.offline = true
        engine.logout()
        // Before anything else runs, and without the server.
        assertEquals(emptyList<InAppCampaign>(), store.all)
        assertEquals(0, stage.reports.count { "closed" in it }, "nobody closed it")
        runCurrent()
        assertTrue("Ana" !in file.readText())
        stage.pass(100)
        assertEquals(listOf("a"), stage.shown, "nor does the one that waited show")
    }

    @Test fun `the server may also say that the person is another`() = runTest {
        server.inApp = mapOf("campaigns" to listOf(campaign("a")), "refreshAfter" to 3_600)
        val engine = engine()
        look(engine)
        assertEquals(1, store.all.size)
        server.device.user = "bea"
        server.instead["GET in-app"] = HttpAnswer(500, "")
        engine.setTags(mapOf("a" to pushroute.TagValue.Text("b")))
        runCurrent()
        assertEquals("bea", engine.userId)
        assertEquals(emptyList<InAppCampaign>(), store.all)
    }

    @Test fun `an app that was closed halfway finds out when it starts`() = runTest {
        give(campaign("a"))
        store.use("ana")
        give(campaign("a", "title" to "Hi Ana"))
        store.save()
        val next = InAppStore(file) { now }
        assertEquals(1, next.all.size)
        PushEngine(
            backgroundScope, server, FakeServer.HOST, "app_1", "pk_test", folder.resolve("state.json").toFile(), secrets, FakePlatform(), "1.2.3",
            io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { now }, retryDelays = emptyList(), inApp = next,
        )
        // Before the message may be shown: the store is given to who shows it after this.
        assertEquals(emptyList<InAppCampaign>(), next.all)
    }

    @Test fun `of two that write the file at once, the last has the newest`() {
        // The one it waits for while another writes.
        val place = file
        val store = InAppStore(place) { now }
        store.want()
        store.take(InAppAnswer.of(Json.write(mapOf("campaigns" to listOf(campaign("a")), "refreshAfter" to 3_600)))!!, store.turnToAsk()!!)
        fun write() = Thread { store.save() }.also {
            it.start()
            val end = System.nanoTime() + 5_000_000_000
            while (it.state != Thread.State.BLOCKED && System.nanoTime() < end) Thread.sleep(1)
        }
        val writers = synchronized(place) {
            val first = write()
            store.shown(store.all.single())
            listOf(first, write())
        }
        writers.forEach(Thread::join)
        val next = InAppStore(place) { now }
        assertEquals(false, next.isDue(next.all.single()), "it was shown already")
    }

    @Test fun `what happened waits for a connection`() = runTest {
        server.inApp = mapOf("campaigns" to listOf(campaign("a")), "refreshAfter" to 3_600)
        val engine = engine()
        look(engine)
        server.offline = true
        engine.inApp(InAppReport("a", "t-a", "shown", null))
        engine.inApp(InAppReport("a", "t-a", "pressed", "go"))
        runCurrent()
        assertEquals(0, engine.statusNow.pendingChanges)
        server.offline = false
        look(engine())
        assertEquals(listOf("a shown t-a", "a pressed go t-a"), server.happened)
    }

    @Test fun `a server from before them, and one in trouble`() = runTest {
        val engine = engine()
        engine.refreshInApp()
        runCurrent()
        look(engine)
        assertEquals(listOf("PUT device", "GET in-app"), server.calls)
        server.inApp = mapOf("campaigns" to listOf(campaign("a")), "refreshAfter" to 3_600)
        server.instead["GET in-app"] = HttpAnswer(500, "")
        engine.refreshInApp()
        runCurrent()
        assertTrue(engine.confirmed(engine.mark()))
        look(engine)
        assertEquals(listOf("a"), store.all.map { it.id })
    }
}
