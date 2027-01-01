package pushroute.core

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.http.HttpClient
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import pushroute.ChangeKind
import pushroute.LoginProofProvider
import pushroute.LoginStatus
import pushroute.PushNotification
import pushroute.PushState
import pushroute.RefusedChange
import pushroute.TagValue

/**
 * The engine and its own HTTP calls against a real server, the one of the platform on one machine:
 * `PUSH_SERVER=http://localhost:8081 ./gradlew :core:test`. Each run makes an app of its own there
 * and leaves it, with no device that can be sent to.
 *
 * What it does not show: these calls go through the HTTP client of the desktop JVM, which is not
 * Android's. It refuses PATCH, so its list of methods is changed here, and only here. That Android's
 * takes PATCH is shown by the instrumented test of the module `fcm`.
 */
@EnabledIfEnvironmentVariable(named = "PUSH_SERVER", matches = "http.+")
class LiveServerTest {
    @TempDir lateinit var folder: Path
    private val phones = ArrayList<Phone>()

    @AfterEach fun stop() {
        for (phone in phones) {
            api("DELETE", "/devices/${phone.engine.deviceId}")
            phone.scope.cancel()
        }
    }

    /** One installation. A second one over the same [name] is the app started again. */
    private inner class Phone(name: String = UUID.randomUUID().toString(), val secrets: MemorySecrets = MemorySecrets(), app: String = appId, key: String = appKey) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val platform = FakePlatform().apply { token = "token-" + UUID.randomUUID() }
        val refusals = CopyOnWriteArrayList<RefusedChange>()
        val engine = PushEngine(
            scope, UrlConnectionTransport(), "$server/ingest", app, key, File(folder.toFile(), "$name/state.json"), secrets, platform, "1.2.3",
        ).also { it.onRefused = refusals::add; it.refresh() }

        init { phones += this }

        fun synced(): Boolean = runBlocking { withTimeoutOrNull(10_000) { engine.confirmed(engine.mark()) } ?: throw AssertionError("never confirmed: $state") }
        val state: PushState get() = runBlocking { engine.status.first() }
        /** As the SDK may read it. */
        fun seen(): Map<String, Any?>? {
            val headers = mapOf("X-App-Key" to appKey, "X-Device-Id" to engine.deviceId, "X-Device-Secret" to secrets.secret!!)
            val (status, body) = call("GET", "$server/ingest/v1/apps/$appId/device", null, headers)
            return if (status == 200) body else null.also { assertEquals(404, status) }
        }
    }

    @Test fun `it says whether it has an app with that key`() {
        val transport = UrlConnectionTransport()
        assertEquals("", KnownApp.refusal(transport, server, appId, appKey))
        assertEquals("the server refused the app key", KnownApp.refusal(transport, server, appId, appKey + "x"))
        assertEquals("the server knows no app with this id", KnownApp.refusal(transport, server, appId + "x", appKey))
    }

    @Test fun `registers with its token, and changes every kind of thing`() {
        val phone = Phone()
        assertTrue(phone.synced())
        val first = phone.seen()!!
        assertEquals(phone.platform.token, first["token"])
        assertEquals("android", first["platform"])
        assertEquals("en-US", first["language"])
        assertEquals("1.2.3", first["appVersion"])
        assertEquals(true, first["allowed"])
        assertTrue(phone.state.isRegistered && phone.state.isTokenRegistered)

        val tags = mapOf(
            "text" to TagValue.Text("año \"1\" \\ \n\uD83D\uDE00"), "whole" to TagValue.Number(3.0), "ratio" to TagValue.Number(-0.25), "large" to TagValue.Number(1.5e18),
            "date" to TagValue.Number(1_800_000_000.0), "yes" to TagValue.Bool(true), "no" to TagValue.Bool(false),
            "list" to TagValue.TextList(listOf("a", "ñ")), "empty" to TagValue.TextList(emptyList()), "blank" to TagValue.Text(""),
        )
        phone.engine.setTags(tags)
        assertTrue(phone.synced())
        // What the SDK reads back is what the server answered.
        assertEquals(tags, phone.engine.tags)
        val there = Json.asObject(phone.seen()!!["tags"])!!.mapValues { TagValue.of(it.value) }
        assertEquals(tags, there)
        phone.engine.removeTags(tags.keys - "text")
        phone.engine.setTags(mapOf("text" to TagValue.Text("new")))
        assertTrue(phone.synced())
        assertEquals(mapOf("text" to "new"), phone.seen()!!["tags"])

        val groups = listOf("offers", "año nuevo/1+1 %20?#&", "\uD83D\uDE00".repeat(64), "a.b~c_d-e")
        groups.forEach(phone.engine::joinGroup)
        assertTrue(phone.synced())
        assertEquals(groups.toSet(), (phone.seen()!!["groups"] as List<*>).toSet())
        groups.drop(1).forEach(phone.engine::leaveGroup)
        phone.engine.setLanguage("es-MX")
        assertTrue(phone.synced())
        assertEquals(listOf("offers"), phone.seen()!!["groups"])
        assertEquals("es-MX", phone.seen()!!["language"])
        assertEquals(setOf("offers"), phone.engine.groups)

        phone.engine.optOut()
        assertTrue(phone.synced())
        assertEquals(false, phone.seen()!!["allowed"])
        assertEquals(phone.platform.token, phone.seen()!!["token"])
        assertNull(send(phone).push)
        phone.engine.optIn()
        assertTrue(phone.synced())
        assertEquals(true, phone.seen()!!["allowed"])
        assertEquals(emptyList<RefusedChange>(), phone.refusals)
    }

    @Test fun `what the server refuses is told with its code, and the rest goes on`() {
        val phone = Phone()
        // Within every limit the SDK checks, and over the 16 KB for all the tags.
        val heavy = (0 until 90).associate { "k$it" to TagValue.Text("x".repeat(250)) }
        phone.engine.setTags(heavy)
        phone.engine.joinGroup("g")
        assertFalse(phone.synced())
        assertEquals(listOf("TAGS 400 invalid 90"), phone.refusals.map { "${it.kind} ${it.status} ${it.code} ${it.names.size}" })
        assertEquals(listOf("g"), phone.seen()!!["groups"])
        phone.engine.removeTags(heavy.keys)
        assertTrue(phone.synced())
        phone.refusals.clear()

        // A thousand groups fit, and one more does not. The backend adds most of them, to be quick.
        val (status, _) = api("PATCH", "/devices/${phone.engine.deviceId}", mapOf("groups" to mapOf("add" to List(998) { "n$it" })))
        assertEquals(200, status)
        phone.engine.joinGroup("last")
        assertTrue(phone.synced())
        assertEquals(1_000, phone.engine.groups.size)
        phone.engine.joinGroup("too many")
        assertFalse(phone.synced())
        assertEquals(ChangeKind.JOIN_GROUP, phone.refusals.single().kind)
        assertEquals(1_000, phone.engine.groups.size)

        phone.engine.leaveGroup("n1")
        phone.synced()
        assertEquals(999, phone.engine.groups.size)
        assertEquals(phone.engine.groups, (phone.seen()!!["groups"] as List<*>).toSet())
    }

    /** The third round (docs/v3.md). Skipped, and told why, against a server that does not have it. */
    @Test fun `outcomes and the button of an opening reach the server`() {
        val phone = Phone()
        assertTrue(phone.synced())
        val headers = mapOf("X-App-Key" to appKey, "X-Device-Id" to phone.engine.deviceId, "X-Device-Secret" to phone.secrets.secret!!)
        val (status, body) = call("POST", "$server/ingest/v1/apps/$appId/device/outcomes", mapOf("name" to "probe"), headers)
        val missing = status == 404 && body?.get("code") == "not_found"
        if (missing) System.err.println("SKIPPED: the server does not have docs/v3.md yet: POST device/outcomes answers $status")
        Assumptions.assumeFalse(missing, "the server does not have docs/v3.md yet: POST device/outcomes answers $status")

        // The server counts only the buttons the message has.
        val id = send(phone, mapOf("buttons" to listOf(mapOf("id" to "yes", "text" to "Yes")))).id
        phone.engine.opened(id, "yes")
        phone.engine.opened(id, "other")
        phone.engine.opened(id, "yes")
        phone.engine.outcome("purchase", 2.5, "o-1")
        phone.engine.outcome("purchase", 2.5, "o-1")
        phone.engine.outcome("purchase", 1.0)
        assertTrue(phone.synced())
        val stats = api("GET", "/messages/$id/stats").second!!
        assertEquals(1L, stats["opened"])
        assertEquals(mapOf("yes" to 1L), stats["buttons"])
        assertEquals(mapOf("purchase" to mapOf("count" to 2L, "value" to 3.5)), stats["outcomes"])
    }

    @Test fun `logs in with a proof signed by the login key, and out`() {
        val phone = Phone()
        val user = "user-" + UUID.randomUUID() + " ñ"
        phone.engine.setTags(mapOf("own" to TagValue.Text("first")))
        phone.engine.login(user, proof(user))
        assertTrue(phone.synced())
        assertEquals(user, phone.seen()!!["user"])
        assertEquals(LoginStatus.LOGGED_IN, phone.state.login)

        // Another device of the same person gets what the first one has, under its own.
        val second = Phone()
        second.engine.setTags(mapOf("mine" to TagValue.Bool(true)))
        second.engine.login(user, proof(user))
        assertTrue(second.synced())
        assertEquals(mapOf("own" to TagValue.Text("first"), "mine" to TagValue.Bool(true)), second.engine.tags)

        phone.engine.logout()
        assertTrue(phone.synced())
        assertNull(phone.seen()!!["user"])
        assertEquals(LoginStatus.LOGGED_OUT, phone.state.login)
    }

    @Test fun `a wrong proof logs nobody in, and a new one is asked for`() {
        val phone = Phone()
        phone.engine.login("ana", proof("ana"))
        assertTrue(phone.synced())
        val id = phone.engine.deviceId
        for (wrong in listOf("not a proof", proof("somebody else"), proof("bea", seconds = -10), proof("bea", seconds = 7_200), proof("bea", audience = "another"))) {
            phone.refusals.clear()
            phone.engine.login("bea", wrong)
            phone.engine.joinGroup("after")
            assertFalse(phone.synced())
            assertEquals(listOf("LOGIN 401 bad_proof"), phone.refusals.map { "${it.kind} ${it.status} ${it.code}" })
            assertEquals(LoginStatus.REFUSED, phone.state.login)
            assertNull(phone.engine.userId)
            // Nor is the one who was there before.
            assertNull(phone.seen()!!["user"])
        }
        assertEquals(id, phone.engine.deviceId)

        phone.engine.proofProvider = LoginProofProvider { proof(it) }
        phone.engine.login("bea", proof("bea", seconds = -10))
        assertTrue(phone.synced())
        assertEquals("bea", phone.seen()!!["user"])
    }

    @Test fun `a device the server lost registers again, with everything`() {
        val phone = Phone()
        phone.engine.setTags(mapOf("a" to TagValue.Number(1.0)))
        phone.engine.joinGroup("g")
        phone.engine.login("ana", proof("ana"))
        assertTrue(phone.synced())
        val id = phone.engine.deviceId
        assertEquals(204, api("DELETE", "/devices/$id").first)
        assertNull(phone.seen())

        phone.engine.joinGroup("h")
        assertTrue(phone.synced())
        val again = phone.seen()!!
        assertEquals(id, again["id"])
        assertEquals(phone.platform.token, again["token"])
        assertEquals(mapOf("a" to 1.0), Json.asObject(again["tags"])!!.mapValues { (it.value as Number).toDouble() })
        assertEquals(listOf("g", "h"), again["groups"])
        assertEquals("ana", again["user"])
    }

    @Test fun `a wrong app key or id stops it, and a wrong secret makes a new device`() {
        val badKey = Phone(key = "wrong")
        val id = badKey.engine.deviceId
        assertFalse(badKey.synced())
        assertEquals(listOf("REGISTRATION 401 bad_app_key"), badKey.refusals.map { "${it.kind} ${it.status} ${it.code}" })
        assertEquals(id, badKey.engine.deviceId)
        val badApp = Phone(app = "no-such-app")
        assertFalse(badApp.synced())
        assertEquals(listOf("REGISTRATION 404 unknown_app"), badApp.refusals.map { "${it.kind} ${it.status} ${it.code}" })

        val phone = Phone(name = "same")
        phone.engine.joinGroup("g")
        assertTrue(phone.synced())
        phone.secrets.secret = "0".repeat(64)
        val again = Phone(name = "same", secrets = phone.secrets)
        again.engine.joinGroup("h")
        assertTrue(again.synced())
        assertNotEquals(phone.engine.deviceId, again.engine.deviceId)
        assertEquals(listOf("g", "h"), again.seen()!!["groups"])
    }

    @Test fun `a message reaches the device, is read whole, and counts once`() {
        val phone = Phone()
        assertTrue(phone.synced())
        val full = mapOf(
            "content" to mapOf("en" to mapOf("title" to "Hi \"you\"", "body" to "año\n2", "subtitle" to "For you")), "data" to mapOf("k" to "v"),
            "url" to "https://example.com/p?a=1&b=2", "image" to "https://example.com/a.jpg",
            "buttons" to listOf(mapOf("id" to "open", "text" to "Open", "url" to "https://example.com/x"), mapOf("id" to "no", "text" to "No")),
            "sound" to "chime.wav", "badge" to 3, "collapseId" to "offers", "group" to "news", "androidChannel" to "offers",
        )
        val sent = send(phone, full)
        val notification = PushNotification.parse(sent.push!!)!!
        assertEquals(sent.id, notification.messageId)
        assertEquals("Hi \"you\"", notification.title)
        assertEquals("año\n2", notification.body)
        assertEquals("For you", notification.subtitle)
        assertEquals(mapOf("k" to "v"), notification.data)
        assertEquals("https://example.com/p?a=1&b=2", notification.url)
        assertEquals("https://example.com/a.jpg", notification.image)
        assertEquals(listOf("open Open https://example.com/x", "no No null"), notification.buttons.map { "${it.id} ${it.text} ${it.url}" })
        assertEquals(listOf("chime.wav", 3, "offers", "news", "offers"), listOf(notification.sound, notification.badge, notification.collapseId, notification.group, notification.channel))
        assertTrue(notification.isVisible && !notification.silent)

        val silent = PushNotification.parse(send(phone, mapOf("silent" to true, "data" to mapOf("n" to "1"))).push!!)!!
        assertTrue(silent.silent && !silent.isVisible)
        assertEquals(mapOf("n" to "1"), silent.data)

        assertEquals(0L to 0L, counts(sent.id))
        repeat(3) { runBlocking { phone.engine.received(sent.id) } }
        repeat(3) { phone.engine.opened(sent.id) }
        assertTrue(phone.synced())
        assertEquals(1L to 1L, counts(sent.id))
    }

    @Test fun `an app installed again with the same token gets one push, not two`() {
        val old = Phone()
        old.engine.setTags(mapOf("who" to TagValue.Text("same person")))
        assertTrue(old.synced())
        val new = Phone()
        new.platform.token = old.platform.token
        assertTrue(new.synced())
        assertNotEquals(old.engine.deviceId, new.engine.deviceId)
        assertNull(old.seen()!!["token"])

        val filter = mapOf("audience" to mapOf("devices" to listOf(old.engine.deviceId, new.engine.deviceId)))
        assertEquals(listOf(new.engine.deviceId), pushes(send(new, filter).id).map { it["device"] })
    }

    @Test fun `erasing leaves nothing on the server, and the next choice is a new device`() {
        val phone = Phone()
        phone.engine.setTags(mapOf("a" to TagValue.Text("1")))
        assertTrue(phone.synced())
        val old = phone.engine.deviceId
        phone.engine.erase()
        assertTrue(phone.synced())
        assertEquals(404, api("GET", "/devices/$old").first)
        assertFalse(phone.state.isRegistered)
        assertNull(phone.seen())

        phone.engine.joinGroup("g")
        assertTrue(phone.synced())
        assertNotEquals(old, phone.engine.deviceId)
        assertEquals(listOf("g"), phone.seen()!!["groups"])
        assertEquals(emptyMap<String, Any?>(), phone.seen()!!["tags"])
    }

    /** A server of before the fourth round takes the device without it, which the rest of these tests show too. */
    @Test fun `the time zone is there, and follows the phone`() {
        val phone = Phone()
        phone.platform.timezone = "America/Sao_Paulo"
        assertTrue(phone.synced())
        assertTrue(phone.state.isRegistered && phone.state.isTokenRegistered)
        assertEquals(emptyList<RefusedChange>(), phone.refusals)
        val zone = phone.seen()!!["timezone"]
        if (zone == null) System.err.println("SKIPPED: the server does not take time zones yet (docs/v4.md section 2); the device registered without it")
        Assumptions.assumeTrue(zone != null, "the server does not take time zones yet (docs/v4.md section 2)")
        assertEquals("America/Sao_Paulo", zone)
        phone.platform.timezone = "Europe/Madrid"
        assertTrue(phone.synced())
        assertEquals("Europe/Madrid", phone.seen()!!["timezone"])

        // One that is on no list leaves the device registered, with its token.
        val odd = Phone()
        odd.platform.timezone = "Mars/Olympus_Mons"
        assertTrue(odd.synced())
        assertTrue(odd.state.isTokenRegistered)
        assertNull(odd.seen()!!["timezone"])
    }

    // The app's backend, which is not the SDK: with another HTTP client

    private class Sent(val id: String, val push: Map<String, String>?)

    private val plain = mapOf("content" to mapOf("en" to mapOf("title" to "Hi", "body" to "there")))

    /** Sends to the phone unless [more] says to whom, and waits until everything left. */
    private fun send(phone: Phone, more: Map<String, Any> = emptyMap()): Sent {
        val text = if (more["silent"] == true) emptyMap() else plain
        val (status, answer) = api("POST", "/messages", mapOf("audience" to mapOf("devices" to listOf(phone.engine.deviceId)), "defaultLanguage" to "en", "ttlSeconds" to 600) + text + more)
        assertEquals(202, status, answer.toString())
        val id = answer!!["id"] as String
        val end = System.currentTimeMillis() + 10_000
        while (api("GET", "/messages/$id").second!!["state"] != "finished") {
            assertTrue(System.currentTimeMillis() < end, "message $id never finished")
            Thread.sleep(50)
        }
        val message = pushes(id).firstOrNull()?.let { Json.asObject(Json.asObject(Json.asObject(it["payload"])!!["body"])!!["message"])!! }
        if (message != null && "audience" !in more) assertEquals(phone.platform.token, message["token"])
        return Sent(id, message?.let { Json.asObject(it["data"])!!.mapValues { value -> value.value as String } })
    }

    private fun pushes(message: String): List<Map<String, Any?>> =
        (call("GET", "$server/local/outbox?app=$appId&message=$message", null, emptyMap()).second!!["pushes"] as List<*>).map { Json.asObject(it)!! }

    private fun counts(message: String): Pair<Long, Long> = api("GET", "/messages/$message").second!!.let { it["received"] as Long to it["opened"] as Long }

    companion object {
        private val server = System.getenv("PUSH_SERVER").orEmpty().trimEnd('/')
        private val http by lazy { HttpClient.newHttpClient() }
        private lateinit var appId: String
        private lateinit var appKey: String
        private lateinit var serverKey: String
        private lateinit var loginKey: String

        @JvmStatic @BeforeAll fun makeApp() {
            allowPatch()
            val id = "sdk-android-" + UUID.randomUUID().toString().take(8)
            // Through the console, where every device can be asked to confirm what arrives and the outcomes
            // are declared. A person and a team of this run alone: a team has room for 20 apps.
            val session = call("POST", "$server/console/v1/session", mapOf("credential" to "dev:$id@example.com"), emptyMap()).second!!
            val person = mapOf("Authorization" to "Bearer ${session["token"]}")
            val team = call("POST", "$server/console/v1/teams", mapOf("name" to "Android SDK tests"), person).second!!["id"]
            val (status, made) = call("POST", "$server/console/v1/teams/$team/apps", mapOf("id" to id, "name" to "Tests of the Android SDK"), person)
            assertEquals(201, status, made.toString())
            val (set, answer) = call("PATCH", "$server/console/v1/apps/$id", mapOf("receiptPercent" to 100, "outcomes" to listOf("purchase", "signup")), person)
            assertEquals(200, set, answer.toString())
            appId = id
            appKey = made!!["publicKey"] as String
            // A later server gives no key with the app: it is asked for apart.
            serverKey = made["serverKey"] as String?
                ?: call("POST", "$server/console/v1/apps/$id/keys", mapOf("name" to "Tests", "role" to "fullAccess", "reason" to "The tests of the SDK"), person).second!!["secret"] as String
            loginKey = made["loginKey"] as String
        }

        /** The array of the methods the desktop's client takes: one it has no use for gives its place. */
        private fun allowPatch() {
            val field = HttpURLConnection::class.java.getDeclaredField("methods").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST") val methods = field.get(null) as Array<String>
            methods[methods.indexOf("TRACE").takeIf { it >= 0 } ?: return] = "PATCH"
        }

        private fun api(method: String, path: String, body: Any? = null) = call(method, "$server/api/v1/apps/$appId$path", body, mapOf("Authorization" to "Bearer $serverKey"))

        private fun call(method: String, url: String, body: Any?, headers: Map<String, String>): Pair<Int, Map<String, Any?>?> {
            val request = java.net.http.HttpRequest.newBuilder(URI(url))
                .method(method, if (body == null) java.net.http.HttpRequest.BodyPublishers.noBody() else java.net.http.HttpRequest.BodyPublishers.ofString(Json.write(body)))
            headers.forEach(request::header)
            val answer = http.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofString())
            return answer.statusCode() to Json.parseObject(answer.body())
        }

        /** As the app's backend makes it: ES256, with the login key the server gave once. */
        private fun proof(user: String, seconds: Long = 600, audience: String = appId): String {
            val encoder = Base64.getUrlEncoder().withoutPadding()
            fun part(value: Map<String, Any>) = encoder.encodeToString(Json.write(value).toByteArray())
            val text = part(mapOf("alg" to "ES256", "typ" to "JWT")) + "." + part(mapOf("sub" to user, "aud" to audience, "exp" to System.currentTimeMillis() / 1_000 + seconds))
            val der = Base64.getMimeDecoder().decode(loginKey.lines().filterNot { it.startsWith("-----") }.joinToString(""))
            val signature = Signature.getInstance("SHA256withECDSAinP1363Format").apply {
                initSign(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der)))
                update(text.toByteArray())
            }
            return text + "." + encoder.encodeToString(signature.sign())
        }
    }
}
