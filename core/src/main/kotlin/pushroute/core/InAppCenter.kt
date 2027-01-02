package pushroute.core

import pushroute.InAppButton
import pushroute.InAppButtonEvent
import pushroute.InAppMessage
import pushroute.PushLog

/** Where the messages are drawn, and the rest that only the phone does. Everything on the main thread. */
@InternalPushApi
public interface InAppStage {
    /** Milliseconds, of a clock that nobody sets. */
    public fun clock(): Long
    /** Runs [work] after so many milliseconds. A second call takes the place of the first. */
    public fun wait(millis: Long, work: () -> Unit)
    /** Brings the picture of a message, and calls back in a few seconds at most, with it or without. */
    public fun prepare(campaign: InAppCampaign, ready: () -> Unit)
    /** False when there is nowhere to draw it now. [InAppCenter.ended] is to be called once afterwards. */
    public fun show(campaign: InAppCampaign): Boolean
    /** Takes away what is shown, which ends it with no button. */
    public fun dismiss()
    /** The system would still show its question about notifications. */
    public fun canAsk(): Boolean
    public fun ask()
    public fun open(url: String)
    /**
     * Asks the store for its window to review the app. [begins] is called right before, and says whether it may still be asked; [ended]
     * once, always, when the screen is free again. Without [begins], nothing was asked.
     */
    public fun askForReview(begins: () -> Boolean, ended: () -> Unit)
    public fun report(report: InAppReport)
    /** The listeners of the app, in the order they were added. */
    public fun pressed(event: InAppButtonEvent)
    /** Whether the app lets it show. */
    public fun allows(message: InAppMessage): Boolean
}

/**
 * Decides when a message shows: one for each thing that happens, one at a time, the most
 * important first. Only on the main thread.
 */
@InternalPushApi
public class InAppCenter(private val stage: InAppStage) {
    private class Happened(val event: String?, val at: Long)
    private class Pending(val campaign: InAppCampaign, val due: Long)

    /** Null until the files are read. */
    public var store: InAppStore? = null
        set(value) {
            field = value
            step()
        }

    public var isPaused: Boolean = false
        private set
    private var active = false
    private var leftAt: Long? = null
    /** What happened lately and showed nothing: the messages may still be on their way. */
    private val happened = ArrayList<Happened>()
    private val pending = ArrayList<Pending>()
    /** On the screen, or about to be while its picture comes. */
    private var current: InAppCampaign? = null
    /** Which showing [current] is of: a picture that comes for another one is late. */
    private var turn = 0

    // What happens

    public fun appIsActive() {
        if (active) return
        active = true
        val now = stage.clock()
        val left = leftAt
        if (left == null || now - left !in 0 until SESSION) {
            // What waited since the last time is of the last time.
            pending.clear()
            happened.clear()
            happened += Happened(null, now)
        }
        step()
    }

    public fun appIsAway() {
        if (!active) return
        active = false
        leftAt = stage.clock()
    }

    public fun trigger(event: String) {
        if (!PushEngine.messageIds.matches(event)) {
            PushLog.warn("event ignored: its name has 1 to 64 letters, digits, \"_\" or \"-\"")
            return
        }
        happened += Happened(event, stage.clock())
        if (happened.size > 20) happened.removeAt(0)
        step()
    }

    /** The server gave other messages, or the permission changed. */
    public fun changed(): Unit = step()

    /** What waits and what is on the screen were for who left. That it goes is nobody's doing: it is not counted. */
    public fun anotherPerson() {
        pending.clear()
        current = null
        turn++
        stage.dismiss()
        step()
    }

    public fun pause() { isPaused = true }

    public fun resume() {
        isPaused = false
        step()
    }

    // Choosing

    private fun mayShow(store: InAppStore, campaign: InAppCampaign): Boolean =
        // A question that the system will not show again helps nobody.
        store.isDue(campaign) && !(campaign.asksForPermission && !stage.canAsk())

    private fun isFree(campaign: InAppCampaign): Boolean = current?.key != campaign.key && pending.none { it.campaign.key == campaign.key }

    private fun step() {
        val store = store ?: return
        val now = stage.clock()
        val all = store.all
        // One that is gone, or is for somebody else now, does not show any more.
        // The rest, as the server says them now.
        val still = pending.mapNotNull { waiting -> all.firstOrNull { it.key == waiting.campaign.key && mayShow(store, it) }?.let { Pending(it, waiting.due) } }
        pending.clear()
        pending += still
        for (campaign in all) if (campaign.test != null && isFree(campaign) && mayShow(store, campaign)) pending += Pending(campaign, now)
        happened.removeAll { one ->
            if (now - one.at !in 0 until PATIENCE) return@removeAll true
            // The first of the most important: the order is the one of the server.
            val best = all.filter { it.test == null && it.message.event == one.event && isFree(it) && mayShow(store, it) }.maxByOrNull { it.priority }
            if (best != null) pending += Pending(best, one.at + best.after * 1_000)
            best != null
        }
        if (!active || isPaused || current != null) return
        val ready = pending.filter { it.due <= now }
        val next = ready.firstOrNull { it.campaign.test != null } ?: ready.maxByOrNull { it.campaign.priority }
        if (next != null) {
            pending -= next
            prepare(store, next)
        } else {
            pending.minOfOrNull { it.due }?.let { stage.wait(it - now, ::step) }
        }
    }

    // Showing

    private fun prepare(store: InAppStore, next: Pending) {
        val campaign = next.campaign
        if (!stage.allows(campaign.message)) {
            PushLog.info("a message inside the app was held back by the app")
            // One that is being tried would come up again at once.
            if (campaign.test != null) store.shown(campaign)
            step()
            return
        }
        current = campaign
        val mine = ++turn
        if (campaign.message.asksForReview) return askForReview(store, campaign, mine)
        if (campaign.image == null) present(store, next) else stage.prepare(campaign) { if (turn == mine) present(store, next) }
    }

    /** What waits stays behind until the store ends: nothing goes over its window. */
    private fun askForReview(store: InAppStore, campaign: InAppCampaign, mine: Int) {
        var begun = false
        stage.askForReview(
            begins = {
                // The store takes a moment to answer.
                begun = turn == mine && active && !isPaused && store.all.any { it.key == campaign.key } && mayShow(store, campaign)
                if (begun) {
                    store.shown(campaign)
                    tell(store, campaign, "shown")
                }
                begun
            },
            ended = {
                // It is tried again when that happens again. One that is being tried would come up at once.
                if (!begun && campaign.test != null) store.shown(campaign)
                if (turn == mine) {
                    current = null
                    step()
                }
            },
        )
    }

    private fun present(store: InAppStore, next: Pending) {
        val campaign = next.campaign
        // Things may have changed while its picture came.
        val still = store.all.any { it.key == campaign.key } && mayShow(store, campaign)
        if (still && active && !isPaused && stage.show(campaign)) {
            store.shown(campaign)
            tell(store, campaign, "shown")
            return
        }
        current = null
        when {
            !still -> step()
            else -> {
                // It waits for the app to come back, or to be let.
                pending += next
                // Or for somewhere to be drawn.
                if (active && !isPaused) stage.wait(1_000, ::step)
            }
        }
    }

    private fun tell(store: InAppStore, campaign: InAppCampaign, event: String, button: String? = null) {
        store.report(campaign, event, button)?.let(stage::report)
    }

    /** The message on the screen went, by [button] or some other way. */
    public fun ended(button: InAppButton?) {
        // Whoever took it away, the stage is free again.
        val campaign = current ?: return step()
        val store = store ?: return
        current = null
        if (button == null) {
            tell(store, campaign, "closed")
        } else {
            tell(store, campaign, "pressed", button.id)
            val event = InAppButtonEvent(campaign.message, button)
            stage.pressed(event)
            if (!event.prevented) when (button.action) {
                InAppButton.Action.CLOSE -> {}
                InAppButton.Action.LINK -> button.url?.let(stage::open)
                InAppButton.Action.PERMISSION -> stage.ask()
            }
        }
        step()
    }

    private companion object {
        /** How long something that happened waits for the messages to come from the server. */
        const val PATIENCE = 30_000L
        /** Away for longer than this, coming back is opening the app again. */
        const val SESSION = 30 * 60_000L
    }
}
