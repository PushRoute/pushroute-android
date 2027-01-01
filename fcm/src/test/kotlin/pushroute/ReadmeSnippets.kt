package pushroute.readme

// The Kotlin code of the README, so that it is compiled with the tests. `ReadmeTest` checks that
// every block there is here. Nothing calls it.

import android.app.Activity
import android.app.Application
import android.content.Context
import android.util.Log
import android.view.View
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import pushroute.InAppMessage
import pushroute.LogLevel
import pushroute.Push
import pushroute.PushButton
import pushroute.PushChannel
import pushroute.PushFcm
import pushroute.PushImportance
import pushroute.PushNotification
import pushroute.PushOptions
import pushroute.PushState
import pushroute.PushVisibility
import pushroute.TagValue

private object myBackend { fun pushProof(userId: String): String? = userId }
private object router { fun go(url: String) { show(url) } }
private const val proofFromYourBackend = ""
private const val openConversation = ""
private fun show(what: Any) { what.hashCode() }
private fun sync(data: Map<String, String>) = show(data)
private fun sendLater(conversation: String?, text: String) = show(conversation + text)

class LoudApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // In Application.onCreate, before Push.initialize.
        Push.Notifications.createChannel(this, PushChannel("messages", "Messages").apply { importance = PushImportance.HIGH })
        channels(this)
    }
}

private fun channels(context: Context) {
    Push.Notifications.createChannelGroup(context, "shop", "Shop")
    Push.Notifications.createChannel(context, PushChannel("offers", "Offers").apply {
        description = "What is on sale"
        group = "shop"
        importance = PushImportance.HIGH
        sound = "chime"                          // res/raw/chime; "none" for no sound
        vibration = listOf(0, 200, 100, 200)     // milliseconds: wait, vibrate, wait...
        light = "#3366CC"
        badge = false                            // no dot on the icon of the app
        visibility = PushVisibility.PRIVATE      // what a locked phone shows
    })
}

class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Push.initialize(this, appId = "my-app", appKey = "pk_...", baseUrl = "https://api.pushroute.dev")
    }
}

class MyMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = PushFcm.onNewToken()
    override fun onMessageReceived(message: RemoteMessage) {
        if (PushFcm.onMessageReceived(this, message)) return   // it was a message of the platform
        // ... the app's own messages
    }
}

@Suppress("UNUSED_EXPRESSION", "UNUSED_VARIABLE", "unused")
private class Snippets(private val scope: CoroutineScope, private val activity: Activity, private val button: View, private val notification: PushNotification) : Application() {
    fun block2() {
        button.setOnClickListener { Push.Notifications.requestPermission(activity) { granted -> show(granted) } }
    }

    fun block7() {
        Push.initialize(this, appId = "my-app", appKey = "pk_...", baseUrl = "https://api.pushroute.dev")
        val id: String? = Push.deviceId     // for support; null for the first moment
    }

    fun manifest() {
        Push.initialize(this)   // reads pushroute.app_id, app_key and base_url; false when one is missing
        val started: Boolean = Push.isInitialized
        Push.deviceId { id -> show(id) }   // on the main thread, once the SDK has read it
    }

    fun callbacks() {
        Push.synced(30_000) { synced -> show(synced) }
        Push.Notifications.requestPermission(activity) { granted -> if (!granted) Push.Notifications.openSettings(activity) }
        Push.setLogListener { level, line -> show("$level $line") }   // on the thread that writes it
    }

    fun clearing(context: Context) {
        Push.Notifications.clearAll(context)   // the notifications of the platform still on the screen, with their group summaries
        Push.Notifications.setBadge(0)         // false on Android: the launcher counts the notifications on the screen
    }

    fun block8() {
        Push.initialize(this, "my-app", "pk_...", "https://api.pushroute.dev", PushOptions(tokenOnlyWhenAllowed = true))
    }

    fun block9() {
        val now: PushState = Push.state.value   // isRegistered, isTokenRegistered, pendingChanges, login
        scope.launch { Push.state.collect { state -> show(state) } }   // it is a StateFlow
        Push.addStateListener { state -> show(state) }   // the same without coroutines, on the main thread
    }

    suspend fun block10() {
        if (Push.synced(timeoutMillis = 30_000) && Push.state.value.isTokenRegistered) {
            // The platform has the tags, groups, login, language, time zone, permission and token of this device.
        }
    }

    fun block11() {
        Push.addRefusalListener { change ->
            Log.w("app", "${change.kind} ${change.names} ${change.status} ${change.code}")   // JOIN_GROUP [offers] 400 invalid
        }
    }

    fun block12() {
        scope.launch { val allowed: Boolean = Push.Notifications.requestPermission(activity) }   // shows the system's question when it can
        Push.Notifications.requestPermission(activity) { granted -> show(granted) }   // the same without coroutines
        val allowedNow: Boolean = Push.Notifications.permission

        Push.optOut()   // stops every notification; tags, groups and login stay
        Push.optIn()
        val wanted: Boolean = Push.isOptedIn
    }

    fun block13() {
        Push.login(userId = "user-1", proof = proofFromYourBackend)
        Push.logout()
        Push.setLoginProofProvider { userId -> myBackend.pushProof(userId) }   // on a background thread: it may block; null if none
        val user: String? = Push.User.id
    }

    fun block14() {
        Push.User.addTag("plan", "pro")
        Push.User.addTag("level", 3)
        Push.User.addTag("score", 4.5)
        Push.User.addTag("beta", true)
        Push.User.addTag("topics", listOf("a", "b"))
        Push.User.addTags(mapOf("plan" to "pro", "level" to 3, "beta" to true, "topics" to listOf("a", "b")))
        Push.User.removeTags(listOf("plan"))
        val tags: Map<String, TagValue> = Push.User.tags   // TagValue.Text, Number, Bool or TextList; .raw is the plain value
    }

    fun block15() {
        Push.User.joinGroup("offers")
        Push.User.leaveGroup("offers")
        val groups: Set<String> = Push.User.groups
    }

    fun block16() {
        Push.User.setLanguage("es-MX")   // null, or a blank one, goes back to the language of the device
        val language: String? = Push.User.language   // the one set, or null
    }

    fun block17() {
        Push.Notifications.addClickListener { event ->
            event.messageId       // the id of the message
            event.buttonId        // null when the notification itself was tapped
            event.button          // the button: id, text, url, reply, destructive, icon
            event.replyText       // what the person wrote, for a button that asks for a text
            event.picture         // the one of a carousel that was tapped, or null
            event.url             // the link of the message, or the one of the button or the picture
            event.data            // Map<String, String>
            event.notification    // everything else
        }
    }

    fun block18() {
        Push.Notifications.addClickListener { event ->
            val text = event.replyText ?: return@addClickListener
            sendLater(event.data["conversation"], text)
        }
    }

    fun block19() {
        Push.initialize(this, "my-app", "pk_...", "https://api.pushroute.dev", PushOptions(opensLinks = false))
        Push.Notifications.addClickListener { event -> event.url?.let(router::go) }
    }

    fun block20() {
        Push.Notifications.addForegroundListener { event ->
            if (event.notification.data["conversation"] == openConversation) event.suppress() else event.display()
        }
    }

    fun block21() {
        Push.Notifications.addSilentListener { message -> sync(message.data) }
    }

    fun usage() {
        // Who is using the app. The proof is a short-lived token signed by your backend.
        Push.login(userId = "user-1", proof = proofFromYourBackend)

        // Who to reach.
        Push.User.addTags(mapOf("plan" to "pro", "level" to 3))
        Push.User.joinGroup("offers")

        // What came of it.
        Push.trackOutcome("purchase", 19.90, id = "order-1234")

        // What happened, for the journeys.
        Push.track("cart_updated", mapOf("items" to 2))

        // What was tapped.
        Push.Notifications.addClickListener { event -> event.url?.let(router::go) }
    }

    fun block22() {
        Push.trackOutcome("signup")
        Push.trackOutcome("purchase", 12.5)
        Push.trackOutcome("purchase", 12.5, id = "order-1234")   // told twice, it counts once
    }

    fun blockEvents() {
        Push.track("cart_updated")
        Push.track("cart_updated", mapOf("items" to 2, "gift" to true, "plan" to "pro"))
    }

    fun block23(button: PushButton) {
        Push.Notifications.countArrival(notification)             // only goes up if the message asks for it
        Push.Notifications.countOpening(notification.messageId)   // when it is tapped
        Push.Notifications.countOpening(notification.messageId, button.id)   // or one of its buttons
    }

    fun blockActivities() {
        Push.Activities.follow("Match")      // at every launch: your backend may start the ones of this type here
        Push.Activities.show("match-1")      // a button "Follow this match"
        Push.Activities.stop("match-1")      // off the screen, for good
    }

    fun blockDrawer() {
        Push.Activities.setDrawer { context, activity, builder ->
            builder.setContentTitle("${activity.contentState["home"]} - ${activity.contentState["away"]}").build()   // null: the one of the SDK
        }
    }

    fun blockInApp() {
        Push.InApp.trigger("order_placed")   // the name stays on the phone
    }

    fun blockInAppControl() {
        Push.InApp.pause()    // a video, a payment: what comes up meanwhile waits
        Push.InApp.resume()
        Push.InApp.setDisplayListener { message -> message.form != InAppMessage.Form.FULL }   // false holds it back, and it does not count as shown
        Push.InApp.addButtonListener { event ->
            if (event.button.url?.startsWith("myapp://offers") == true) event.preventDefault()   // the SDK does not open the link: the app does
        }
        Push.InApp.dismiss()
        Push.InApp.refresh()  // looks now: for a menu of the developers
    }

    fun block24() {
        Push.eraseData()
    }

    fun block25() {
        Push.setLogLevel(LogLevel.DEBUG)   // NONE, ERROR, WARN (default), INFO, DEBUG, VERBOSE
    }
}
