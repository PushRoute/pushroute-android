package pushroute.example

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import pushroute.ClickListener
import pushroute.ForegroundListener
import pushroute.Push
import pushroute.StateListener

/** One button for each thing the SDK does, and a line that says what it knows. */
class MainActivity : Activity() {
    private lateinit var status: TextView

    /** The one of the application has already kept what to show. */
    private val onClick = ClickListener { show() }

    // On a background thread: nothing of the screen is touched from here without runOnUiThread.
    private val onForeground = ForegroundListener { event ->
        if (event.notification.data["quiet"] == "true") event.preventDefault()
        runOnUiThread { say("arrived ${event.notification.messageId}") }
    }

    private val onState = StateListener { show() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        status = TextView(this).also(column::addView)

        fun button(text: String, action: () -> Unit) = column.addView(Button(this).apply { this.text = text; setOnClickListener { action(); show() } })
        button("Ask for the permission") { Push.Notifications.requestPermission(this) { granted -> say("permission: $granted") } }
        // After two no's the system asks no more: only its settings can change it.
        button("Open the notification settings") { Push.Notifications.openSettings(this) }
        button("Is everything on the server?") { Push.synced(10_000) { synced -> say("synced: $synced") } }
        button("Tag: plan = pro, visits = 3") { Push.User.addTags(mapOf("plan" to "pro", "visits" to 3, "likes" to listOf("a", "b"))) }
        button("Remove the tags") { Push.User.removeTags(listOf("plan", "visits", "likes")) }
        button("Join the group \"offers\"") { Push.User.joinGroup("offers") }
        button("Leave it") { Push.User.leaveGroup("offers") }
        button("Language: es-MX") { Push.User.setLanguage("es-MX") }
        // A real app asks its own backend for the proof. This one has no backend, so the login is refused.
        button("Log in (refused: no backend)") { Push.login("user-1", "not-a-proof") }
        button("Log out") { Push.logout() }
        // With the id of the order, pressing it twice for the same one counts once.
        button("Outcome: a purchase of 12.50") { Push.trackOutcome("purchase", 12.5, "order-" + System.currentTimeMillis() / 60_000); say("purchase told") }
        button("Outcome: a sign-up") { Push.trackOutcome("signup"); say("sign-up told") }
        // For the journeys of the platform, once its name is declared there.
        button("Event: the cart changed") { Push.track("cart_updated", mapOf("items" to 2, "gift" to true)); say("event told") }
        // A message inside the app that waits for the event "cart" shows now.
        button("Event: cart") { Push.InApp.trigger("cart") }
        button("Ask for the messages inside the app") { Push.InApp.refresh() }
        button("Opt out") { Push.optOut() }
        button("Opt in") { Push.optIn() }
        button("Erase my data") { Push.eraseData() }
        button("Refresh this screen") {}
        setContentView(ScrollView(this).apply { addView(column) })
        followLink(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        followLink(intent)
    }

    /** A tap on a message whose link is pushexample://... lands here; a real app would go to that screen. */
    private fun followLink(intent: Intent) {
        intent.data?.let { say("link $it") }
    }

    override fun onStart() {
        super.onStart()
        Push.Notifications.addClickListener(onClick)
        Push.Notifications.addForegroundListener(onForeground)
        Push.addStateListener(onState)
        show()
    }

    override fun onStop() {
        Push.removeStateListener(onState)
        Push.Notifications.removeClickListener(onClick)
        Push.Notifications.removeForegroundListener(onForeground)
        super.onStop()
    }

    private var last = ""

    private fun say(what: String) {
        last = what
        show()
    }

    private fun show() {
        status.text = listOf(
            "device: ${Push.deviceId ?: "starting"}", "permission: ${Push.Notifications.permission}", "user: ${Push.User.id ?: "nobody"}",
            "tags: ${Push.User.tags.mapValues { it.value.raw }}", "groups: ${Push.User.groups}",
            "the server has: ${Push.state.value}", ExampleApp.lastTap, last,
        ).joinToString("\n")
    }
}
