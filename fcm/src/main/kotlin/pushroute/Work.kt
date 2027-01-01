package pushroute

import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import pushroute.core.PushEngine

// What several parts of the SDK do in the same way. Each `launch`, `withTimeoutOrNull` or `runBlocking` written apart brings
// a class of its own to every app, of more than 1 KB; a plain lambda given to one of these brings none.

/** Runs [work] away from the main thread, where it may read the disk or ask the system. */
internal fun CoroutineScope.away(on: CoroutineContext = Dispatchers.IO, work: () -> Unit): Job = launch(on) { work() }

/** Waits here for [what], [millis] at most. Null when it did not come. Never on the main thread. */
internal fun <T> waitFor(millis: Long, what: suspend CoroutineScope.() -> T): T? = runBlocking { withTimeoutOrNull(millis, what) }

/** Waits until the server has answered what was asked for up to now, [millis] at most. False when it did not. */
internal suspend fun PushEngine.answers(millis: Long): Boolean = withTimeoutOrNull(millis) { confirmed(mark()) } != null

/** Not the one of the SDK: the system may start the process only for a receiver, and the app may not have called `initialize`. */
private val receivers = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** What a receiver has still to do once it has returned. The system gives 10 seconds for all of it. */
internal fun BroadcastReceiver.goOn(on: CoroutineContext = Dispatchers.IO, work: () -> Unit) {
    val pending: BroadcastReceiver.PendingResult? = goAsync()
    receivers.away(on) { try { work() } finally { pending?.finish() } }
}

/** The app's code: what it throws must not take the message, or the SDK, with it. */
internal fun guarded(listener: () -> Unit) {
    try {
        listener()
    } catch (error: RuntimeException) {
        PushLog.error("a listener of the app threw ${error.javaClass.simpleName}")
    }
}

/** [what] could not be, and the kind of the error. */
internal fun warn(what: String, error: RuntimeException) { PushLog.warn("$what: ${error.javaClass.simpleName}") }

/** What tells one `PendingIntent` from another: `pushroute://` and [parts]. */
internal fun address(kind: String, vararg parts: String?): Uri =
    Uri.Builder().scheme("pushroute").authority(kind).also { made -> for (part in parts) if (part != null) made.appendPath(part) }.build()

internal val Context.notifications: NotificationManager? get() = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

/** The entries `<meta-data>` of the manifest of the app. */
internal val Context.metaData: Bundle? get() = try {
    packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA).metaData
} catch (_: PackageManager.NameNotFoundException) {
    null
}

/** As text whatever its kind: an id written as a number comes as a number. */
@Suppress("DEPRECATION")
internal fun Bundle?.text(name: String): String? = this?.get(name)?.toString()?.trim()?.takeIf { it.isNotEmpty() }

/** False when nothing on the phone opens it. */
internal fun Context.opens(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
