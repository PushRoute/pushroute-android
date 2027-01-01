package pushroute

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import pushroute.core.USER_AGENT

/** What was fetched for a notification. Each may be missing: the notification is then drawn without it. */
internal class Media(
    val picture: Bitmap? = null,
    /** The same picture where the system can move it; [picture] is then its first frame. */
    val moving: Uri? = null,
    val largeIcon: Bitmap? = null,
    /** Of who writes, in a conversation. */
    val face: Bitmap? = null,
    /** Two or more pictures of the carousel are in their files: [MediaLoader.page]. */
    val carousel: Boolean = false,
) {
    val isEmpty: Boolean get() = picture == null && moving == null && largeIcon == null && face == null && !carousel

    companion object { val NONE = Media() }
}

/** Lets the system, and nobody else, read a moving picture: it plays one only from an address. */
public class PushMediaProvider : FileProvider()

/**
 * Fetches and decodes the pictures of a notification, within bounds: the address
 * comes in a message, and what is behind it may be slow, huge or no picture at all.
 */
internal object MediaLoader {
    /**
     * For all of it together. Firebase gives a message 20 seconds in all, and 10 on Android 6;
     * the notification, and the receipt, have to fit in what is left.
     */
    const val WAIT = 7_000L
    /** What the platform takes for a picture. */
    const val MAX_BYTES = 10L * 1024 * 1024
    /** Some formats are unpacked whole however small they are shown, so the sample is not enough. */
    const val MAX_PIXELS = 40_000_000L
    private const val MAX_GIF_PIXELS = 16_000_000L
    private const val MAX_SIDE = 1_440
    private const val PAGE_WIDTH = 800
    private const val PAGE_HEIGHT = 400
    /** A picture much longer than the page is not opened whole to cut it. */
    private const val PAGE_MAX_SIDE = 4_096
    private const val MAX_REDIRECTS = 5
    /** Wider than this, it is a logo and not a face: a circle would cut it. */
    private const val MAX_ROUND_RATIO = 1.5
    private const val SYSTEM_UI = "com.android.systemui"
    const val EXTRA_MESSAGE = "pushroute.message"
    private const val SWEEP_AGE = 60_000L
    /** Then the message shows without it. */
    private const val IN_APP_WAIT = 2_000L
    private const val IN_APP_FETCH = 30_000L
    private const val KEPT_FOR = 30L * 86_400_000

    /** Many come at a time, but one is opened after another: some formats take much more memory for it than what is shown. */
    val opening = Semaphore(1)

    // Changed only by tests.
    @Volatile var wait = WAIT
    @Volatile var open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection }

    fun folder(context: Context) = File(context.cacheDir, "pushroute")

    private fun inAppFolder(context: Context) = File(context.cacheDir, "pushroute-inapp")

    /** Somebody erased their data: what was drawn inside the app was for them. */
    fun forgetInApp(context: Context) { inAppFolder(context).deleteRecursively() }

    /** Blocks for [wait] at most, whatever the servers do. */
    fun load(context: Context, notification: PushNotification): Media {
        // A conversation has no place for it.
        val image = notification.image.takeIf { notification.conversation == null }
        val photo = notification.conversation?.sender?.image
        val pages = if (Carousel.works && notification.conversation == null) notification.carousel else emptyList()
        if (image == null && notification.largeIcon == null && photo == null && pages.isEmpty()) return Media.NONE
        val end = System.nanoTime() + wait * 1_000_000
        val picture = image?.let { start(context, it, end) { file -> picture(context, notification, file) } }
        val icon = notification.largeIcon?.let { start(context, it, end) { file -> largeIcon(context, file) } }
        val face = photo?.let { start(context, it, end) { file -> largeIcon(context, file) } }
        val carousel = pages.mapIndexed { index, one -> start(context, one.image, end) { file -> keep(file, page(context, notification, index)) } }
        val drawn = picture?.result(end)
        return Media(drawn?.first, drawn?.second, icon?.result(end), face?.result(end), carousel.count { it.result(end) == true } > 1)
    }

    /** The file of one picture of a carousel, there while its notification is on the screen: each arrow reads one. */
    fun page(context: Context, notification: PushNotification, index: Int) = File(folder(context), "${notification.messageId}.$index")

    /** Cut to what the layout shows: the system refuses a notification with large pictures in it. */
    private fun keep(file: File, to: File): Boolean? {
        val whole = decode(file) { width, height ->
            minOf(maxOf(PAGE_WIDTH.toDouble() / width, PAGE_HEIGHT.toDouble() / height), PAGE_MAX_SIDE.toDouble() / maxOf(width, height))
        } ?: return null
        val width = minOf(whole.width, PAGE_WIDTH)
        val height = minOf(whole.height, PAGE_HEIGHT)
        val cut = Bitmap.createBitmap(whole, (whole.width - width) / 2, (whole.height - height) / 2, width, height)
        return to.outputStream().use { cut.compress(if (cut.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 85, it) }
    }

    /** The small picture of a live activity, as of a notification. Blocks for [wait] at most. */
    fun icon(context: Context, address: String): Bitmap? {
        val end = System.nanoTime() + wait * 1_000_000
        return start(context, address, end) { file -> largeIcon(context, file) }.result(end)
    }

    private fun <T> start(context: Context, address: String, end: Long, read: (File) -> T?): FutureTask<T?> {
        val task = FutureTask {
            var file: File? = null
            try {
                val folder = folder(context).apply { mkdirs() }
                file = File.createTempFile("fetch", ".part", folder)
                download(address, file, end)
                if (!opening.tryAcquire(left(end).toLong(), TimeUnit.MILLISECONDS)) throw Refused("out of time")
                try { read(file) } finally { opening.release() }
            } catch (_: IOException) {
                null
            } catch (_: RuntimeException) {
                null
            } catch (_: OutOfMemoryError) {
                null
            } finally {
                file?.delete()
            }
        }
        // Not a pool: one that does not come back, as in a name that does not resolve, must not hold the next.
        thread(isDaemon = true, name = "push-media") { task.run() }
        return task
    }

    private fun <T> FutureTask<T?>.result(end: Long): T? = try {
        // Once the time is over, what is ready still counts.
        get(maxOf(0, end - System.nanoTime()), TimeUnit.NANOSECONDS)
    } catch (_: TimeoutException) {
        PushLog.info("a picture took too long: the notification shows without it")
        null
    } catch (_: ExecutionException) {
        null
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    }

    private class Refused(why: String) : IOException(why)

    private fun left(end: Long): Int {
        val millis = (end - System.nanoTime()) / 1_000_000
        if (millis <= 0) throw Refused("out of time")
        return millis.toInt()
    }

    private fun download(address: String, to: File, end: Long) {
        var url = URL(address)
        repeat(MAX_REDIRECTS + 1) {
            if (!url.protocol.equals("https", ignoreCase = true)) throw Refused("not https")
            val connection = open(url)
            try {
                connection.connectTimeout = left(end)
                connection.readTimeout = left(end)
                connection.useCaches = false
                // By hand: each address on the way has to be looked at.
                connection.instanceFollowRedirects = false
                // The one of the system says the model of the phone, which is nobody's business.
                connection.setRequestProperty("User-Agent", USER_AGENT)
                when (connection.responseCode) {
                    200 -> {
                        save(connection, to, end)
                        return
                    }
                    301, 302, 303, 307, 308 -> url = URL(url, connection.getHeaderField("Location") ?: throw Refused("a redirect to nowhere"))
                    else -> throw Refused("status ${connection.responseCode}")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw Refused("too many redirects")
    }

    private fun save(connection: HttpURLConnection, to: File, end: Long) {
        val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase()
        // A store that does not know what it keeps says octet-stream; what it is shows when it is decoded.
        if (type != null && !type.startsWith("image/") && !type.endsWith("/octet-stream")) throw Refused("not a picture")
        if ((connection.getHeaderField("Content-Length")?.trim()?.toLongOrNull() ?: 0) > MAX_BYTES) throw Refused("too large")
        connection.inputStream.use { stream ->
            to.outputStream().use { out ->
                val buffer = ByteArray(16 * 1024)
                var size = 0L
                while (true) {
                    // A server that sends a byte now and then never reaches the time of one read.
                    left(end)
                    val count = stream.read(buffer)
                    if (count < 0) break
                    size += count
                    // The length may have been missing, or a lie.
                    if (size > MAX_BYTES) throw Refused("too large")
                    out.write(buffer, 0, count)
                }
            }
        }
    }

    /**
     * The picture of a message inside the app, kept for a while: one that shows again, or without
     * a connection, does not fetch it again. Blocks for [millis] at most: one that takes longer goes
     * on coming, and is there the next time.
     */
    fun inApp(context: Context, address: String, millis: Long = IN_APP_WAIT): Bitmap? {
        val folder = inAppFolder(context)
        val name = MessageDigest.getInstance("SHA-256").digest(address.toByteArray()).joinToString("") { "%02x".format(it) }
        val kept = File(folder, name)
        val draw = { file: File ->
            val screen = context.resources.displayMetrics
            val side = maxOf(screen.widthPixels, screen.heightPixels).coerceIn(320, MAX_SIDE)
            decode(file) { width, height -> side.toDouble() / maxOf(width, height) }
        }
        val end = System.nanoTime() + millis * 1_000_000
        val whole = System.nanoTime() + IN_APP_FETCH * 1_000_000
        try {
            val old = System.currentTimeMillis() - KEPT_FOR
            folder.listFiles().orEmpty().forEach { if (it.lastModified() < old) it.delete() }
            if (kept.exists()) draw(kept)?.let { return it }
        } catch (_: RuntimeException) {
            // It is fetched again.
        }
        return start(context, address, whole) { file ->
            draw(file)?.also {
                folder.mkdirs()
                file.renameTo(kept)
            }
        }.result(end)
    }

    // What is shown

    private fun picture(context: Context, notification: PushNotification, file: File): Pair<Bitmap, Uri?>? {
        val screen = context.resources.displayMetrics
        val side = minOf(screen.widthPixels, screen.heightPixels).coerceIn(320, MAX_SIDE)
        val still = decode(file) { width, height -> side.toDouble() / maxOf(width, height) } ?: return null
        if (notification.video != null) return playMark(still) to null
        return still to moving(context, notification, file)
    }

    /** Null where it cannot move, or is no GIF: the still is drawn. */
    private fun moving(context: Context, notification: PushNotification, file: File): Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !isGif(file)) return null
        val kept = File(folder(context), notification.messageId + ".gif")
        if (!file.renameTo(kept)) return null
        return try {
            FileProvider.getUriForFile(context, context.packageName + ".pushroute.media", kept).also {
                // Some versions do not pass on the right to read the picture of a notification.
                try { context.grantUriPermission(SYSTEM_UI, it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: RuntimeException) {}
            }
        } catch (_: IllegalArgumentException) {
            // The app took the provider out of the manifest.
            kept.delete()
            null
        }
    }

    private fun isGif(file: File): Boolean {
        val start = ByteArray(4)
        return file.inputStream().use { it.read(start) } == 4 && String(start, Charsets.US_ASCII) == "GIF8"
    }

    private fun largeIcon(context: Context, file: File): Bitmap? {
        val side = context.resources.getDimensionPixelSize(android.R.dimen.notification_large_icon_width).coerceIn(64, 512)
        val bitmap = decode(file) { width, height -> minOf(side.toDouble() / minOf(width, height), MAX_SIDE.toDouble() / maxOf(width, height)) } ?: return null
        val wide = maxOf(bitmap.width, bitmap.height).toDouble() / minOf(bitmap.width, bitmap.height) > MAX_ROUND_RATIO
        // With clear corners it has a shape of its own, as a crest does.
        return if (wide || hasClearCorner(bitmap)) bitmap else round(bitmap)
    }

    private fun hasClearCorner(bitmap: Bitmap): Boolean {
        val right = bitmap.width - 1
        val bottom = bitmap.height - 1
        fun isClear(x: Int, y: Int) = Color.alpha(bitmap.getPixel(x, y)) < 128
        return isClear(0, 0) || isClear(right, 0) || isClear(0, bottom) || isClear(right, bottom)
    }

    private fun round(bitmap: Bitmap): Bitmap {
        val side = minOf(bitmap.width, bitmap.height)
        val left = (bitmap.width - side) / 2f
        val top = (bitmap.height - side) / 2f
        val circle = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
        Canvas(circle).apply { translate(-left, -top) }.drawCircle(left + side / 2f, top + side / 2f, side / 2f, paint)
        return circle
    }

    /** In the middle, which is what every version of Android keeps when it crops. */
    private fun playMark(bitmap: Bitmap): Bitmap {
        val marked = if (bitmap.isMutable) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, true) ?: return bitmap
        val x = marked.width / 2f
        val y = marked.height / 2f
        val radius = minOf(marked.width, marked.height) * 0.17f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        Canvas(marked).apply {
            paint.color = Color.argb(160, 0, 0, 0)
            drawCircle(x, y, radius, paint)
            paint.color = Color.WHITE
            // Its weight, not its box, is what has to be in the middle.
            drawPath(
                Path().apply {
                    moveTo(x - radius * 0.3f, y - radius * 0.5f)
                    lineTo(x + radius * 0.55f, y)
                    lineTo(x - radius * 0.3f, y + radius * 0.5f)
                    close()
                },
                paint,
            )
        }
        return marked
    }

    /** Never larger than [scale] asks for its size, nor enlarged. Null for what is not a picture, or is too large to open. */
    private fun decode(file: File, scale: (Int, Int) -> Double): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, size)
        if (size.outWidth <= 0 || size.outHeight <= 0) return null
        val most = if (size.outMimeType == "image/gif") MAX_GIF_PIXELS else MAX_PIXELS
        if (size.outWidth.toLong() * size.outHeight > most) return null
        val wanted = scale(size.outWidth, size.outHeight).coerceAtMost(1.0)
        var sample = 1
        while (wanted * sample * 2 <= 1.0) sample *= 2
        // The decoder skips what is not needed, and only the last step is done on pixels.
        val rough = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true }) ?: return null
        val width = (size.outWidth * wanted).toInt().coerceAtLeast(1)
        val height = (size.outHeight * wanted).toInt().coerceAtLeast(1)
        return if (rough.width <= width && rough.height <= height) rough else Bitmap.createScaledBitmap(rough, width, height, true)
    }

    // What is left behind

    /** Moving pictures and carousels whose notification is gone, and downloads that the end of a process cut. Reads the disk. */
    fun sweep(context: Context) {
        try {
            val files = folder(context).listFiles().orEmpty()
            if (files.isEmpty()) return
            val manager = context.notifications ?: return
            val shown = manager.activeNotifications.mapNotNullTo(HashSet()) { it.notification.extras.getString(EXTRA_MESSAGE) }
            val old = System.currentTimeMillis() - SWEEP_AGE
            for (file in files) if (file.nameWithoutExtension !in shown && file.lastModified() < old) file.delete()
        } catch (_: RuntimeException) {
            // The system does not say what is on the screen: next time.
        }
    }
}
