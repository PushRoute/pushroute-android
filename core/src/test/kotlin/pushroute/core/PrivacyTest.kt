package pushroute.core

import java.io.File
import java.nio.file.Path
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import pushroute.TagValue

/**
 * Everything the SDK can send, as the README's "Privacy" says it and the Data safety form of Google Play is filled in
 * from it. A field that is added fails here: it goes into the README, and into the answers for the form, first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivacyTest {
    @TempDir lateinit var folder: Path
    private val server = FakeServer()
    private val platform = FakePlatform().apply { timezone = "America/Sao_Paulo" }
    private val file: File get() = folder.resolve("state.json").toFile()

    private fun TestScope.engine() = PushEngine(
        backgroundScope, server, "${FakeServer.HOST}/", "app_1", "pk_test", file, MemorySecrets(), platform, "1.2.3",
        io = backgroundScope.coroutineContext[ContinuationInterceptor]!!, now = { 1_000_000L }, retryDelays = emptyList(), jitter = { 0.0 },
    )

    /** The names in a body, the ones inside an object as `outer.inner`. What the app named (a tag, a property of an event) is `*`. */
    private fun names(body: String?, call: String): List<String> {
        val fields = body?.let(Json::parseObject) ?: return emptyList()
        return fields.flatMap { (key, value) ->
            val inner = Json.asObject(value)
            when {
                inner == null -> listOf(key)
                // The tags of the app and the properties of its events: their names are the app's.
                call == "PATCH device/tags" || call == "POST device/events" -> listOf("$key.*")
                else -> inner.keys.map { "$key.$it" }
            }
        }.sorted()
    }

    /** The call with what the app or a message named in its path left out. */
    private fun shape(call: String): String = call
        .replace(Regex("^(PUT|DELETE) device/groups/.+"), "$1 device/groups/*")
        .replace(Regex("^POST messages/[^/]+/"), "POST messages/*/")
        .replace(Regex("^POST in-app/[^/]+/"), "POST in-app/*/")
        .replace(Regex("^(PUT|DELETE) device/(activities|activity-types)/.+"), "$1 device/$2/*")

    @Test fun `what is sent is what the README says, and nothing else`() = runTest {
        server.validProofs += "proof-1"
        val engine = engine()
        engine.refresh()
        engine.setTags(mapOf("plan" to TagValue.Text("pro"), "level" to TagValue.Number(3.0)))
        engine.joinGroup("offers")
        engine.login("user-1", "proof-1")
        runCurrent()
        engine.received("m1")
        engine.opened("m1", "yes")
        engine.outcome("purchase", 9.99, "order-1")
        engine.event("cart_updated", mapOf("items" to 2))
        engine.inApp(InAppReport("c1", "t1", "pressed", "go"))
        // As fcm does for the live activities and the widgets.
        engine.live("PUT", "device/activity-types/Match", "{}")
        engine.live("PUT", "device/activities/m1", """{"follow":true}""")
        engine.live("DELETE", "device/activities/m1", null)
        engine.live("PUT", "device/widgets", """{"widgets":true}""")
        engine.leaveGroup("offers")
        engine.removeTags(setOf("level"))
        engine.logout()
        runCurrent()

        val sent = server.requests.map { request -> shape(request.call) to names(request.body, request.call) }.distinct().sortedBy { it.first }
        assertEquals(
            listOf(
                "DELETE device/activities/*" to emptyList(),
                "DELETE device/groups/*" to emptyList(),
                "DELETE device/user" to emptyList(),
                "PATCH device/tags" to listOf("set.*"),
                "PATCH device/tags" to listOf("remove"),
                "POST device/events" to listOf("id", "name", "properties.*"),
                // The message is the last one opened, which the outcome is credited to.
                "POST device/outcomes" to listOf("id", "message", "name", "value"),
                "POST in-app/*/events" to listOf("button", "event", "ticket"),
                "POST messages/*/opened" to listOf("button"),
                "POST messages/*/received" to emptyList(),
                "PUT device" to listOf("allowed", "appVersion", "language", "platform", "timezone", "token"),
                "PUT device/activities/*" to listOf("follow"),
                "PUT device/activity-types/*" to emptyList(),
                "PUT device/groups/*" to emptyList(),
                "PUT device/user" to listOf("proof", "user"),
                "PUT device/widgets" to listOf("widgets"),
            ),
            sent,
        )
        // And in the headers: the app's public key, the device id and its secret, and whether a screen shows.
        val headers = server.requests.flatMap { it.headers.keys }.toSortedSet()
        assertEquals(sortedSetOf("Accept", "X-App-Key", "X-App-Open", "X-Device-Id", "X-Device-Secret"), headers)
    }
}
