package pushroute.core

import java.io.File
import java.io.IOException

/**
 * Puts [text] in this file, whole or not at all if the app is closed in the middle. False when it could not, as with a
 * full disk: what was there stays, and the caller goes on with what it has in memory.
 */
@InternalPushApi
public fun File.replaceText(text: String): Boolean = try {
    parentFile?.mkdirs()
    val new = File("$path.new")
    new.writeText(text)
    new.renameTo(this)
} catch (_: IOException) {
    false
}

/** What this file has. Null when there is none, or it cannot be read. */
@InternalPushApi
public fun File.textOrNull(): String? = try { readText() } catch (_: IOException) { null }
