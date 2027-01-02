package pushroute

import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import pushroute.core.Platform

/**
 * The backend of an app on a real server, the one of the platform on one machine, for the tests that
 * are told where it is. It makes an app of its own and leaves it there.
 */
class Backend(private val server: String) {
    val appId = "sdk-android-" + UUID.randomUUID().toString().take(8)
    val ingest = "$server/ingest"
    val appKey: String
    /** What signs who logs in: only the backend of an app has it. */
    val loginKey: String
    private val serverKey: String
    /** False for a server that has no events, or has them off. */
    val hasEvents: Boolean

    init {
        // Through the console, where every device can be asked to confirm what arrives and the outcomes
        // are declared. A person and a team of this run alone: a team has room for 20 apps.
        val person = call("POST", "/console/v1/session", "", JSONObject().put("credential", "dev:$appId@example.com")).getString("token")
        val team = call("POST", "/console/v1/teams", person, JSONObject().put("name", "Android SDK tests")).getString("id")
        val made = call("POST", "/console/v1/teams/$team/apps", person, JSONObject().put("id", appId).put("name", "Tests of the Android SDK"))
        call("PATCH", "/console/v1/apps/$appId", person, JSONObject().put("receiptPercent", 100).put("outcomes", JSONArray().put("purchase").put("signup")))
        appKey = made.getString("publicKey")
        loginKey = made.getString("loginKey")
        // A later server gives no key with the app: it is asked for apart.
        serverKey = made.optString("serverKey").ifEmpty {
            call("POST", "/console/v1/apps/$appId/keys", person, JSONObject().put("name", "Tests").put("role", "fullAccess").put("reason", "The tests of the SDK")).getString("secret")
        }
        hasEvents = try {
            call("PATCH", "/console/v1/apps/$appId", person, JSONObject().put("events", JSONArray().put("cart_updated")))
            true
        } catch (_: IllegalStateException) {
            false
        }
    }

    internal val config get() = Config(appId, appKey, ingest)

    /** Sends it and gives its id and the data as it left for Firebase. */
    fun send(device: String, message: JSONObject): Pair<String, Map<String, String>> {
        val (id, pushes) = sendTo(JSONObject().put("devices", JSONArray().put(device)), message)
        return id to pushes[0]
    }

    /** The same to an audience, with the data of each push that left: there may be none. */
    fun sendTo(audience: JSONObject, message: JSONObject): Pair<String, List<Map<String, String>>> {
        val (id, all) = sent(audience, message)
        return id to all.map { one -> one.getJSONObject("data").let { data -> data.keys().asSequence().associateWith { data.getString(it) } } }
    }

    /** The same, with each push as Firebase gets it. */
    fun sent(audience: JSONObject, message: JSONObject, seconds: Int? = 600): Pair<String, List<JSONObject>> {
        message.put("audience", audience)
        if (!message.optBoolean("silent")) message.put("defaultLanguage", "en")
        if (seconds != null) message.put("ttlSeconds", seconds)
        val id = api("POST", "/messages", message).getString("id")
        eventually("message $id leaves") { message(id).getString("state") == "finished" }
        val pushes = call("GET", "/local/outbox?app=$appId&message=$id", serverKey).getJSONArray("pushes")
        return id to (0 until pushes.length()).map { pushes.getJSONObject(it).getJSONObject("payload").getJSONObject("body").getJSONObject("message") }
    }

    /**
     * Null when the server has the third round of the contract (docs/v3.md), and else what it is missing:
     * a message with a field it does not know is refused, and so is a call it does not have.
     */
    fun missing(): String? {
        val message = content("a", "b").put("color", "#102030").put("defaultLanguage", "en")
            .put("audience", JSONObject().put("devices", JSONArray().put("nobody-" + UUID.randomUUID())))
        return try {
            stats(api("POST", "/messages", message).getString("id"))
            null
        } catch (error: IllegalStateException) {
            "the server does not have docs/v3.md yet: ${error.message}"
        }
    }

    /** How many of each event there were yesterday and today. */
    fun events(): JSONObject {
        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
        return api("GET", "/stats?from=${today.minusDays(1)}&to=$today").optJSONObject("events") ?: JSONObject()
    }

    fun stats(id: String): JSONObject = api("GET", "/messages/$id/stats")

    fun message(id: String): JSONObject = api("GET", "/messages/$id")
    fun device(id: String): JSONObject = api("GET", "/devices/$id")
    fun erase(id: String) { api("DELETE", "/devices/$id") }

    /** Null where the server has no such thing. */
    fun kept(path: String): JSONObject? = try { api("GET", path) } catch (error: IllegalStateException) { if (": 404 " in error.message.orEmpty()) null else throw error }

    fun api(method: String, path: String, body: JSONObject? = null) = call(method, "/api/v1/apps/$appId$path", serverKey, body)

    /** A call about a live activity, as [api]: another word for it so that a test reads as what a backend does. */
    fun activity(method: String, path: String, body: JSONObject): JSONObject = api(method, path, body)

    /** False for a server that does not know the field: it refuses the whole activity. */
    fun takesAndroidActivities(): Boolean = try {
        val probe = JSONObject().put("id", "probe").put("type", "Probe").put("audience", JSONObject().put("devices", JSONArray().put("nobody-" + UUID.randomUUID())))
            .put("remoteStart", false).put("contentState", JSONObject()).put("android", JSONObject().put("title", "a"))
        api("POST", "/activities", probe)
        true
    } catch (error: IllegalStateException) {
        if (" 400 " !in error.message.orEmpty()) throw error
        false
    }

    /** The data of the pushes of live activities to a token or a topic of Google, the last one first. */
    fun activityPushes(target: String): List<Map<String, String>> {
        val pushes = call("GET", "/local/outbox?app=$appId", serverKey).getJSONArray("pushes")
        return (0 until pushes.length()).map(pushes::getJSONObject).filter { it.optBoolean("liveActivity") && it.optString("target") == target }.map { push ->
            val data = push.getJSONObject("payload").getJSONObject("body").getJSONObject("message").getJSONObject("data")
            data.keys().asSequence().associateWith { data.getString(it) }
        }
    }

    private fun call(method: String, path: String, key: String, body: JSONObject? = null): JSONObject {
        val connection = URL(server + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
        } catch (_: java.net.ProtocolException) {
            // Android knows PATCH and the client of a desktop does not: there it is put in by hand.
            HttpURLConnection::class.java.getDeclaredField("method").apply { isAccessible = true }.set(connection, method)
        }
        connection.setRequestProperty("Authorization", "Bearer $key")
        if (body != null) {
            connection.doOutput = true
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
        }
        val status = connection.responseCode
        val text = (if (status < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        check(status < 400) { "$method $path: $status $text" }
        return if (text.isBlank() || text == "null") JSONObject() else JSONObject(text)
    }

    companion object {
        /** The data of every Android message in the outbox of the server. The live activities are read apart. */
        fun outbox(server: String): List<Map<String, String>> {
            val text = (URL("$server/local/outbox?limit=1000").openConnection() as HttpURLConnection).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val pushes = JSONObject(text).getJSONArray("pushes")
            return (0 until pushes.length()).mapNotNull { at ->
                val data = pushes.getJSONObject(at).optJSONObject("payload")?.optJSONObject("body")?.optJSONObject("message")?.optJSONObject("data")
                data?.takeUnless { it.has("activity") }?.let { fields -> fields.keys().asSequence().associateWith { fields.getString(it) } }
            }
        }

        fun content(title: String, body: String): JSONObject =
            JSONObject().put("content", JSONObject().put("en", JSONObject().put("title", title).put("body", body)))
    }
}

/** A token of its own: the server gives a token to one device only. */
class LivePlatform : Platform {
    val token = "token-" + UUID.randomUUID()
    @Volatile var allowed = true
    override suspend fun token(): String? = token
    override fun notificationsAllowed(): Boolean = allowed
    override fun language(): String = "en-US"
}

/** Other threads do the work: wait for what they are expected to do. Long enough for a busy CI machine. */
fun eventually(what: String, check: () -> Boolean) {
    val end = System.currentTimeMillis() + 30_000
    while (!check()) {
        if (System.currentTimeMillis() > end) {
            // Apart, as the engine may be done with something that the app was not told.
            throw AssertionError("never happened: $what. The app sees ${Push.state.value}, and the engine has ${Push.runtime?.engine?.statusNow}")
        }
        Thread.sleep(10)
    }
}
