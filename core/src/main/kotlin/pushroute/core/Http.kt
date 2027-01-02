package pushroute.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.URL

@InternalPushApi
public class HttpRequest(
    public val method: String,
    public val url: String,
    public val headers: Map<String, String>,
    /** Null for a call that sends none. */
    public val body: String?,
)

@InternalPushApi
public class HttpAnswer(
    public val status: Int,
    public val body: String,
    /** The header `Retry-After`, as it came. */
    public val retryAfter: String? = null,
) {
    /** The header `Date`, in milliseconds since 1970: what time it is there. 0 when it has none. */
    public var date: Long = 0
}

/** The request cannot be made on this device, now or later: trying again is of no use. */
@InternalPushApi
public class CannotSendException(cause: Exception) : IOException("the request cannot be made", cause)

/**
 * One blocking call. An [IOException] means the server gave no answer; a
 * [CannotSendException], that there was nothing to answer.
 */
@InternalPushApi
public fun interface HttpTransport {
    @Throws(IOException::class)
    public fun send(request: HttpRequest): HttpAnswer
}

/**
 * The HTTP client every Android has, so that an app gets no network library with
 * the SDK. Android's own takes PATCH since before the oldest version the SDK runs
 * on; the one of a desktop JVM does not, which only matters to tests.
 */
@InternalPushApi
public class UrlConnectionTransport(
    private val connectMillis: Int = 10_000,
    private val readMillis: Int = 15_000,
) : HttpTransport {
    override fun send(request: HttpRequest): HttpAnswer {
        val connection = try {
            URL(request.url).openConnection() as HttpURLConnection
        } catch (error: ClassCastException) {
            throw CannotSendException(error)
        } catch (error: MalformedURLException) {
            throw CannotSendException(error)
        }
        try {
            // Only here: later on, the same exception is a server that answers badly, which passes.
            try { connection.requestMethod = request.method } catch (error: ProtocolException) { throw CannotSendException(error) }
            connection.connectTimeout = connectMillis
            connection.readTimeout = readMillis
            connection.useCaches = false
            // A redirect would carry the secret to another address.
            connection.instanceFollowRedirects = false
            // The one of the system says the model of the phone, and nobody asked the app for it.
            connection.setRequestProperty("User-Agent", USER_AGENT)
            // A key with a line break in it, for instance.
            try {
                for ((name, value) in request.headers) connection.setRequestProperty(name, value)
            } catch (error: IllegalArgumentException) {
                throw CannotSendException(error)
            }
            val body = request.body ?: if (request.method == "PUT" || request.method == "POST") "" else null
            if (body != null) {
                val bytes = body.toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                // Not in streaming mode: with it, a 401 comes out as an exception instead of an answer.
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            val stream: InputStream? = if (status >= 400) connection.errorStream else connection.inputStream
            return HttpAnswer(status, stream?.use(::read).orEmpty(), connection.getHeaderField("Retry-After")).also { it.date = connection.date }
        } catch (error: RuntimeException) {
            // Some versions of Android throw these for a broken address or a dead socket.
            throw IOException("the call failed", error)
        } finally {
            connection.disconnect()
        }
    }

    /** A device with all its groups and tags takes under 300 KB: more than this is not read. */
    private fun read(stream: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < MAX_ANSWER) {
            val count = stream.read(buffer)
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private companion object { const val MAX_ANSWER = 512 * 1024 }
}

/** The version of the library, which goes in every call. The build says the same: a test looks at it. */
@InternalPushApi public const val SDK_VERSION: String = "0.7.1"

/** Who calls: the SDK and its version, and nothing of the phone nor of the app. */
@InternalPushApi public const val USER_AGENT: String = "pushroute-android/$SDK_VERSION"
