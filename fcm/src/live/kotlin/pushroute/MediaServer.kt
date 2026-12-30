package pushroute

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.concurrent.thread

/**
 * Where the pictures of the tests are, over real sockets. The SDK fetches only `https`, and a test has
 * no certificate: [open] takes `https://media.test` here, and any other address is one it should not have called.
 */
class MediaServer : Closeable {
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val answers = ConcurrentHashMap<String, (OutputStream) -> Unit>()
    /** Every address the SDK opened. */
    val asked = CopyOnWriteArrayList<String>()

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try { socket.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) {
                    try {
                        client.use {
                            val reader = it.getInputStream().bufferedReader()
                            val path = reader.readLine().orEmpty().split(' ').getOrElse(1) { "" }
                            while (!reader.readLine().isNullOrEmpty()) { /* the headers */ }
                            (answers[path] ?: { out -> out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) })(it.getOutputStream())
                        }
                    } catch (_: IOException) {
                        // The SDK hung up, as some tests want.
                    }
                }
            }
        }
    }

    val open: (URL) -> HttpURLConnection = { url ->
        asked += url.toString()
        check(url.protocol == "https" && url.host == "media.test") { "opened $url" }
        URL("http://127.0.0.1:${socket.localPort}${url.path}").openConnection() as HttpURLConnection
    }

    /** Gives the address it is at. */
    fun at(path: String, answer: (OutputStream) -> Unit): String {
        answers[path] = answer
        return "https://media.test$path"
    }

    fun file(path: String, type: String?, bytes: ByteArray, length: Long? = bytes.size.toLong()): String = at(path) { out ->
        out.write(head(type, length))
        out.write(bytes)
    }

    fun head(type: String?, length: Long?): ByteArray =
        ("HTTP/1.1 200 OK\r\nConnection: close\r\n" + (type?.let { "Content-Type: $it\r\n" } ?: "") + (length?.let { "Content-Length: $it\r\n" } ?: "") + "\r\n").toByteArray()

    fun redirect(path: String, to: String): String = at(path) { it.write("HTTP/1.1 302 Found\r\nLocation: $to\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) }

    override fun close() = socket.close()
}

/** Pictures made by hand, so that a huge one needs no memory here. */
object Pictures {
    /** Grey. [rows] fewer than [height] makes a file that promises more than it has. */
    fun png(width: Int, height: Int, rows: Int = height): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        chunk(out, "IHDR", int(width) + int(height) + byteArrayOf(8, 0, 0, 0, 0))
        val data = ByteArrayOutputStream()
        DeflaterOutputStream(data, Deflater(Deflater.BEST_SPEED)).use { deflated ->
            val row = ByteArray(width + 1) { if (it == 0) 0 else 0x80.toByte() }
            repeat(rows) { deflated.write(row) }
        }
        chunk(out, "IDAT", data.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun int(value: Int) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    private fun chunk(out: OutputStream, name: String, data: ByteArray) {
        val body = name.toByteArray() + data
        out.write(int(data.size))
        out.write(body)
        out.write(int(CRC32().apply { update(body) }.value.toInt()))
    }

    /** A bar that goes across, [frames] times a frame of a fifth of a second. */
    fun gif(width: Int, height: Int, frames: Int = 8): ByteArray {
        val out = ByteArrayOutputStream()
        fun short(value: Int) { out.write(value and 0xFF); out.write(value shr 8) }
        out.write("GIF89a".toByteArray())
        short(width); short(height)
        // Four colours: green, white, black, red.
        out.write(byteArrayOf(0xF1.toByte(), 0, 0, 0x1B, 0x7A, 0x43, -1, -1, -1, 0, 0, 0, 0xD0.toByte(), 0x20, 0x20))
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 11) + "NETSCAPE2.0".toByteArray() + byteArrayOf(3, 1, 0, 0, 0))
        repeat(frames) { frame ->
            out.write(byteArrayOf(0x21, 0xF9.toByte(), 4, 0, 20, 0, 0, 0))
            out.write(0x2C); short(0); short(0); short(width); short(height); out.write(0)
            // Codes of three bits and nothing compressed: a clear before the table would grow.
            out.write(2)
            val bits = Bits()
            val from = width * frame / frames
            var since = 0
            bits.add(4)
            for (at in 0 until width * height) {
                if (since == 2) { bits.add(4); since = 0 }
                bits.add(if (at % width in from until from + width / frames) 1 else 0)
                since++
            }
            bits.add(5)
            for (block in bits.bytes().asList().chunked(255)) { out.write(block.size); out.write(block.toByteArray()) }
            out.write(0)
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    private class Bits {
        private val out = ByteArrayOutputStream()
        private var value = 0
        private var count = 0
        fun add(code: Int) {
            value = value or (code shl count)
            count += 3
            while (count >= 8) { out.write(value and 0xFF); value = value ushr 8; count -= 8 }
        }
        fun bytes(): ByteArray { if (count > 0) out.write(value and 0xFF); return out.toByteArray() }
    }
}
