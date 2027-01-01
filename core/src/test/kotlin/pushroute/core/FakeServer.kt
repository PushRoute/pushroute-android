package pushroute.core

import java.io.IOException
import java.net.ConnectException
import java.net.URLDecoder
import java.util.TreeMap
import java.util.TreeSet
import pushroute.TagValue

/** The calls of the SDK as the server answers them, kept in memory. */
class FakeServer(private val app: String = "app_1", var key: String = "pk_test") : HttpTransport {
    class Seen(val method: String, val path: String, val headers: Map<String, String>, val body: String?) {
        val call: String get() = "$method $path"
        val json: Map<String, Any?> get() = Json.parseObject(body!!)!!
    }

    class Device(val secret: String) {
        var token: String? = null
        var language = ""
        var appVersion = ""
        var allowed = false
        var timezone: String? = null
        var user: String? = null
        val tags = TreeMap<String, Any?>()
        val groups = TreeSet<String>()
    }

    val requests = ArrayList<Seen>()
    val devices = LinkedHashMap<String, Device>()
    /** No answer at all, as without connection. */
    var offline = false
    /** The calls arrive, and their answers do not. */
    var losesAnswers = false
    /** The refusals say their code, as the server has done since its second round. */
    var codes = true
    /** A network that lets every method pass but this one. */
    var blocked: String? = null
    /** A device that cannot make a request with this method. */
    var unsendable: String? = null
    /** Answered to the next calls instead of the real thing. */
    val failures = ArrayDeque<Int>()
    val answers = ArrayDeque<HttpAnswer>()
    /** The same, to the first call that is this one. */
    val instead = HashMap<String, HttpAnswer>()
    val validProofs = HashSet<String>()
    /** What a user's other device has: a device that logs in gets it under its own. */
    val inherited = HashMap<String, Map<String, Any?>>()
    val received = ArrayList<String>()
    val opened = ArrayList<String>()
    val outcomes = ArrayList<Map<String, Any?>>()
    val events = ArrayList<Map<String, Any?>>()
    /** Off, as a server from before the events, or with them off: it answers as to a call that never was. */
    var hasEvents = true
    /** A server from before the third round has no outcomes. */
    var hasOutcomes = true
    /** One from before the fourth round has no time zones, and refuses the field. */
    var hasTimezones = true

    /** What it answers to `GET in-app`. Null: a server from before the messages inside the app. */
    var inApp: Map<String, Any?>? = null
    val happened = ArrayList<String>()

    val calls: List<String> get() = requests.map { it.call }
    val device: Device get() = devices.values.single()
    fun forget() = devices.clear()

    /** Run once, while the next call is on its way. */
    var during: (() -> Unit)? = null

    override fun send(request: HttpRequest): HttpAnswer {
        if (offline) throw ConnectException("no connection")
        return answer(request).also { if (losesAnswers) throw IOException("the answer was lost") }
    }

    private fun answer(request: HttpRequest): HttpAnswer {
        if (request.method == unsendable) throw CannotSendException(java.net.ProtocolException("Invalid HTTP method"))
        if (request.method == blocked) return HttpAnswer(403, "<html>blocked</html>")
        during?.also { during = null }?.invoke()
        val path = request.url.removePrefix(HOST)
        requests += Seen(request.method, path.removePrefix("/v1/apps/$app/"), request.headers, request.body)
        answers.removeFirstOrNull()?.let { return it }
        instead.remove(requests.last().call)?.let { return it }
        failures.removeFirstOrNull()?.let { return refuse(it, "made to fail", null) }

        val prefix = "/v1/apps/$app/"
        if (!path.startsWith(prefix)) return refuse(404, "unknown app", "unknown_app")
        if (request.headers["X-App-Key"] != key) return refuse(401, "X-App-Key is not the key of the app", "bad_app_key")
        val id = request.headers["X-Device-Id"]?.takeIf(Regex("[A-Za-z0-9_-]{16,64}")::matches) ?: return refuse(400, "X-Device-Id")
        val secret = request.headers["X-Device-Secret"]?.takeIf { it.length >= 32 } ?: return refuse(400, "X-Device-Secret")
        val known = devices[id]
        if (known != null && known.secret != secret) return refuse(401, "X-Device-Secret is not the secret of the device", "bad_device_secret")

        val rest = path.removePrefix(prefix).split('/')
        val call = request.method to rest
        if (call == "PUT" to listOf("device")) return register(id, known ?: Device(secret), request.body)
        if (known == null) return refuse(404, "unknown device", "unknown_device")
        return when {
            call == "DELETE" to listOf("device") -> { devices.remove(id); HttpAnswer(204, "") }
            call == "PATCH" to listOf("device", "tags") -> tags(id, known, request.body)
            request.method == "PUT" && rest.size == 3 && rest.take(2) == listOf("device", "groups") -> {
                known.groups += URLDecoder.decode(rest[2].replace("+", "%2B"), "UTF-8")
                if (known.groups.size > 1_000) { known.groups -= URLDecoder.decode(rest[2].replace("+", "%2B"), "UTF-8"); refuse(400, "a device has at most 1000 groups") } else seen(id, known)
            }
            request.method == "DELETE" && rest.size == 3 && rest.take(2) == listOf("device", "groups") -> {
                known.groups -= URLDecoder.decode(rest[2].replace("+", "%2B"), "UTF-8")
                seen(id, known)
            }
            call == "PUT" to listOf("device", "user") -> {
                val body = request.body?.let(Json::parseObject)?.takeIf { it.keys == setOf("user", "proof") } ?: return refuse(400, "the body")
                if (body["proof"] !in validProofs) return refuse(401, "the proof is not valid or has expired", "bad_proof")
                known.user = body["user"] as String
                inherited[known.user]?.forEach { (tag, value) -> if (tag !in known.tags) known.tags[tag] = value }
                seen(id, known)
            }
            call == "DELETE" to listOf("device", "user") -> { known.user = null; seen(id, known) }
            call == "POST" to listOf("device", "test-code") -> HttpAnswer(201, """{"code":"ABCDEFGHJK","expiresAt":1800000600}""")
            request.method == "POST" && rest.size == 3 && rest[0] == "messages" && rest[2] == "received" -> { received += rest[1]; HttpAnswer(204, "") }
            request.method == "POST" && rest.size == 3 && rest[0] == "messages" && rest[2] == "opened" -> {
                val body = request.body?.let { Json.parseObject(it) ?: return refuse(400, "the body") }.orEmpty()
                if (!setOf("button").containsAll(body.keys)) return refuse(400, "the body")
                opened += rest[1] + (body["button"]?.let { " $it" } ?: "")
                HttpAnswer(204, "")
            }
            hasOutcomes && call == "POST" to listOf("device", "outcomes") -> {
                val body = request.body?.let(Json::parseObject) ?: return refuse(400, "the body")
                if (!setOf("name", "value", "message", "id").containsAll(body.keys) || !Regex("[A-Za-z0-9_-]{1,64}").matches(body["name"] as String)) return refuse(400, "the body")
                outcomes += body
                HttpAnswer(204, "")
            }
            hasEvents && call == "POST" to listOf("device", "events") -> {
                val body = request.body?.let(Json::parseObject) ?: return refuse(400, "the body")
                if (!setOf("name", "properties", "id").containsAll(body.keys) || !Regex("[A-Za-z0-9_-]{1,64}").matches(body["name"] as String)) return refuse(400, "the body")
                events += body
                HttpAnswer(204, "")
            }
            inApp != null && call == "GET" to listOf("in-app") -> HttpAnswer(200, Json.write(inApp))
            inApp != null && request.method == "POST" && rest.size == 3 && rest[0] == "in-app" && rest[2] == "events" -> {
                val body = Json.parseObject(request.body!!)!!
                if (!setOf("event", "ticket", "button").containsAll(body.keys)) return refuse(400, "the body")
                happened += listOfNotNull(rest[1], body["event"], body["button"], body["ticket"]).joinToString(" ")
                HttpAnswer(204, "")
            }
            else -> refuse(404, "no such call", "not_found")
        }
    }

    private fun register(id: String, device: Device, text: String?): HttpAnswer {
        val body = text?.let(Json::parseObject) ?: return refuse(400, "the body")
        // The real one refuses a field it does not know.
        if (!setOf("platform", "token", "sandbox", "language", "appVersion", "allowed").plus(if (hasTimezones) setOf("timezone") else emptySet()).containsAll(body.keys)) return refuse(400, "the body")
        if ("timezone" in body) device.timezone = (body["timezone"] as? String)?.takeIf { it in java.time.ZoneId.getAvailableZoneIds() } ?: return refuse(400, "timezone")
        if (body["platform"] != "android") return refuse(400, "the body")
        device.language = (body["language"] as? String)?.takeIf { it.isNotEmpty() && it.length <= 35 } ?: return refuse(400, "language")
        device.appVersion = (body["appVersion"] as? String)?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return refuse(400, "appVersion")
        device.allowed = body["allowed"] as? Boolean ?: return refuse(400, "the body")
        (body["token"] as? String)?.let { device.token = it }
        devices[id] = device
        return seen(id, device)
    }

    private fun tags(id: String, device: Device, text: String?): HttpAnswer {
        val body = text?.let(Json::parseObject)?.takeIf { setOf("set", "remove").containsAll(it.keys) } ?: return refuse(400, "the body")
        val set = Json.asObject(body["set"]).orEmpty()
        if (set.any { (key, value) -> key.isEmpty() || key.length > 64 || TagValue.of(value) == null || (value as? String).orEmpty().let { it.codePointCount(0, it.length) } > 256 }) return refuse(400, "a tag")
        val after = TreeMap(device.tags)
        (body["remove"] as? List<*>).orEmpty().forEach { after.remove(it) }
        after.putAll(set)
        if (after.size > 100) return refuse(400, "a device has at most 100 tags")
        device.tags.clear()
        device.tags.putAll(after)
        return seen(id, device)
    }

    private fun seen(id: String, device: Device) = HttpAnswer(
        200,
        Json.write(
            linkedMapOf(
                "id" to id, "platform" to "android", "language" to device.language, "allowed" to device.allowed, "lastSeen" to 1,
                "tags" to device.tags, "groups" to device.groups, "token" to device.token, "sandbox" to false, "user" to device.user,
                "appVersion" to device.appVersion, "createdAt" to 1,
            ) + (inApp?.get("refreshAfter")?.let { mapOf("inApp" to mapOf("refreshAfter" to it)) } ?: emptyMap()),
        ),
    )

    private fun refuse(status: Int, error: String, code: String? = "invalid") =
        HttpAnswer(status, Json.write(if (codes && code != null) mapOf("error" to error, "code" to code) else mapOf("error" to error)))

    companion object { const val HOST = "https://push.test" }
}

class MemorySecrets : SecretStore {
    var secret: String? = null
    override fun read(): String? = secret
    override fun write(secret: String) { this.secret = secret }
}

class FakePlatform : Platform {
    var token: String? = "token-1"
    var allowed = true
    var language = "en-US"
    /** Null in most tests, whose bodies say nothing of it. */
    var timezone: String? = null
    override fun timezone(): String? = timezone
    override suspend fun token(): String? = token
    override fun notificationsAllowed(): Boolean = allowed
    override fun language(): String = language
}
