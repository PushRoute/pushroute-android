package pushroute.core

import java.io.IOException
import pushroute.PushLog

/**
 * The devices that this phone was in other apps, until the server of each has heard that it is not: what they send comes to the
 * same token. They are kept with their secrets, so [store] encrypts them, and no more after 30 days. Blocks, so never on the main thread.
 */
internal class Farewells(private val store: SecretStore?, private val now: () -> Long) {
    var left: List<Map<String, Any?>> = Json.parseObject(store?.read().orEmpty())?.objects("left").orEmpty()
        private set

    fun add(root: String, appKey: String, deviceId: String, secret: String) {
        // The start before may have ended just after this, with its secret written over already: the first is the good one.
        if (left.any { it["id"] == deviceId }) return
        // More wait only on a phone that changes of app again and again with no connection.
        keep((left + mapOf("root" to root, "key" to appKey, "id" to deviceId, "secret" to secret, "at" to now())).takeLast(10))
    }

    private fun keep(new: List<Map<String, Any?>>) {
        left = new
        if (new.isEmpty()) store?.clear() else store?.write(Json.write(mapOf("left" to new)))
    }

    /** One of [left]. False when its server is to be asked again. */
    fun say(transport: HttpTransport, one: Map<String, Any?>): Boolean {
        val heard = heard(transport, one)
        val over = !heard && now() - (one.long("at") ?: 0) >= 30 * 86_400
        if (over) PushLog.warn("the server of an earlier app never answered: it is not asked to erase this phone any more")
        if (heard || over) keep(left - one)
        return heard || over
    }

    private fun heard(transport: HttpTransport, one: Map<String, Any?>): Boolean = try {
        val headers = PushEngine.identity("${one["key"]}", "${one["id"]}", "${one["secret"]}")
        val answer = transport.send(HttpRequest("DELETE", "${one["root"]}device", headers, null))
        // One that refuses has nothing to forget, or never will.
        if (answer.status in 200..299) PushEngine.isPlatformBody(answer.body) else answer.status in PushEngine.FINAL
    } catch (_: CannotSendException) {
        true
    } catch (_: IOException) {
        false
    }
}
