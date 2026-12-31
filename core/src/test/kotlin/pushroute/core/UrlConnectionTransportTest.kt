package pushroute.core

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Over a real socket. PATCH is left out: the HTTP client of a desktop JVM refuses it, and Android's
 * does not, which the instrumented test of the module `fcm` shows on Android itself.
 */
class UrlConnectionTransportTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val seen = ArrayList<String>()
    private val base get() = "http://127.0.0.1:${server.address.port}"

    private val agents = mutableListOf<String?>()

    @BeforeEach fun start() {
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            agents += exchange.requestHeaders.getFirst("User-Agent")
            seen += listOf(
                exchange.requestMethod, exchange.requestURI.rawPath, exchange.requestHeaders.getFirst("X-Device-Id"),
                exchange.requestHeaders.getFirst("Content-Type"), body,
            ).joinToString(" | ")
            when (exchange.requestURI.path) {
                "/gone" -> { exchange.sendResponseHeaders(204, -1) }
                "/moved" -> { exchange.responseHeaders.add("Location", "$base/elsewhere"); exchange.sendResponseHeaders(302, -1) }
                "/refused" -> { val text = """{"error":"no"}""".toByteArray(); exchange.sendResponseHeaders(401, text.size.toLong()); exchange.responseBody.write(text) }
                else -> { val text = """{"id":"é"}""".toByteArray(); exchange.sendResponseHeaders(200, text.size.toLong()); exchange.responseBody.write(text) }
            }
            exchange.close()
        }
        server.start()
    }

    @AfterEach fun stop() = server.stop(0)

    private fun send(method: String, path: String, body: String? = null) =
        UrlConnectionTransport(2_000, 2_000).send(HttpRequest(method, base + path, mapOf("X-Device-Id" to "device-1"), body))

    @Test fun `sends the method, the headers and the body, and reads the answer`() {
        val answer = send("PUT", "/v1/apps/a/device", """{"language":"é"}""")
        assertEquals(200, answer.status)
        assertEquals("""{"id":"é"}""", answer.body)
        assertEquals("""PUT | /v1/apps/a/device | device-1 | application/json | {"language":"é"}""", seen.single())
    }

    @Test fun `says its name and the version of the build, and nothing of the phone`() {
        send("GET", "/v1/apps/a/device")
        assertEquals("pushroute-android/" + System.getProperty("sdkVersion"), agents.single())
    }

    @Test fun `a call with no body`() {
        assertEquals(204, send("DELETE", "/gone").status)
        assertEquals(200, send("PUT", "/v1/apps/a/device/groups/a%20b").status)
        assertEquals(204, send("POST", "/gone").status)
        assertEquals("DELETE | /gone | device-1 | null | ", seen[0])
        assertEquals("PUT | /v1/apps/a/device/groups/a%20b | device-1 | application/json | ", seen[1])
        assertEquals("", send("DELETE", "/gone").body)
    }

    @Test fun `a refusal is an answer, with its text`() {
        val answer = send("PUT", "/refused", "{}")
        assertEquals(401, answer.status)
        assertEquals("""{"error":"no"}""", answer.body)
    }

    @Test fun `an answer says what time it is there, also a refusal`() {
        for (path in listOf("/v1/apps/a/device", "/refused")) {
            assertTrue(kotlin.math.abs(send("GET", path).date - System.currentTimeMillis()) < 60_000)
        }
    }

    @Test fun `does not follow a redirect, which would carry the secret elsewhere`() {
        assertEquals(302, send("DELETE", "/moved").status)
        assertEquals(1, seen.size)
        assertNull(seen.firstOrNull { "elsewhere" in it })
    }

    @Test fun `no server, or no address, is no answer`() {
        server.stop(0)
        assertThrows(IOException::class.java) { send("DELETE", "/gone") }
        assertThrows(IOException::class.java) { UrlConnectionTransport().send(HttpRequest("GET", "not an address", emptyMap(), null)) }
        assertThrows(IOException::class.java) { UrlConnectionTransport().send(HttpRequest("GET", "file:///etc/hosts", emptyMap(), null)) }
    }

    @Test fun `what can never be sent is told apart from a server that does not answer`() {
        fun never(method: String, url: String, headers: Map<String, String> = emptyMap()) =
            assertThrows(CannotSendException::class.java) { UrlConnectionTransport().send(HttpRequest(method, url, headers, null)) }
        never("BREW", "$base/x")
        never("GET", "not an address")
        never("GET", "file:///etc/hosts")
        never("GET", "$base/x", mapOf("X-App-Key" to "a\nb"))
        assertEquals(0, seen.size)
        server.stop(0)
        assertEquals(false, assertThrows(IOException::class.java) { send("DELETE", "/gone") } is CannotSendException)
    }
}
