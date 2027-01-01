package pushroute

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import pushroute.core.HttpAnswer
import pushroute.core.HttpRequest
import pushroute.core.HttpTransport
import pushroute.core.Platform

/** A server that takes everything and remembers what it was asked. */
class RecordingTransport : HttpTransport {
    val calls = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<String>()
    /** Whether the app was open, as each call said it. */
    val open = CopyOnWriteArrayList<String?>()
    @Volatile var offline = false
    /** The server refuses every change of tags. */
    @Volatile var refusesTags = false
    /** Answered to a call instead of the usual. */
    val answers = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** What time it is at the server, in milliseconds. 0: it does not say. */
    @Volatile var date = 0L

    /** Answered to a call with this status and no known reason. */
    val refused = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** How many times more a call is answered as by a server that lost the device. */
    val unknown = java.util.concurrent.ConcurrentHashMap<String, Int>()

    override fun send(request: HttpRequest): HttpAnswer = answer(request).also { it.date = date }

    private fun answer(request: HttpRequest): HttpAnswer {
        if (offline) throw IOException("no connection")
        calls += request.method + " " + request.url.removePrefix("https://push.test/v1/apps/app_1/")
        // Whether it has the app, as a device that it never saw: it has any.
        if (request.method == "GET" && request.url.endsWith("/device")) return HttpAnswer(404, """{"code":"unknown_device"}""")
        bodies += request.body.orEmpty()
        open += request.headers["X-App-Open"]
        val left = unknown[calls.last()] ?: 0
        if (left > 0) {
            unknown[calls.last()] = left - 1
            return HttpAnswer(404, """{"error":"unknown device","code":"unknown_device"}""")
        }
        if (refusesTags && request.method == "PATCH") return HttpAnswer(400, """{"error":"no","code":"invalid"}""")
        refused[request.method + " " + request.url.removePrefix("https://push.test/v1/apps/app_1/")]?.let { return HttpAnswer(it, """{"error":"no"}""") }
        answers[calls.last()]?.let { return HttpAnswer(200, it) }
        // JSON that is not a device: the SDK keeps what it asked for. A page instead of JSON would be no answer at all.
        return if (request.method == "POST") HttpAnswer(204, "") else HttpAnswer(200, "null")
    }
}

class FakePlatform : Platform {
    @Volatile var allowed = true
    @Volatile var token = "token-1"
    override suspend fun token(): String? = token
    override fun notificationsAllowed(): Boolean = allowed
    override fun language(): String = "en-US"
    @Volatile var zone: String? = null
    override fun timezone(): String? = zone
}

internal val testConfig = Config("app_1", "pk_test", "https://push.test")

fun message(push: String, vararg more: Pair<String, String>): Map<String, String> = mapOf("title" to "Hi", "body" to "there", "push" to push) + more

/** The keystore of a device that works: the tests have none. */
internal object FakeSealer : Sealer {
    override fun seal(text: String): String = "sealed:" + text.reversed()
    override fun open(sealed: String): String? = sealed.takeIf { it.startsWith("sealed:") }?.removePrefix("sealed:")?.reversed()
}

/** What the tests in Java need of what is internal: Java sees it under a name that changes with the build. */
object TestHooks {
    @JvmStatic fun shutdown() = Push.shutdown()
}
