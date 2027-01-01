package pushroute.core

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LiveStoreTest {
    @TempDir lateinit var folder: File
    private val store by lazy { followed() }

    private fun again() = LiveStore(File(folder, "live.json"))
    private fun followed() = again().apply { type(LiveType("Match", true)) }

    private fun push(event: String, timestamp: Long, more: String = "", title: String = "$timestamp") =
        Json.parseObject("""{"id":"m1","type":"Match","event":"$event","timestamp":$timestamp,"state":{"n":$timestamp},"android":{"title":"$title"},"expiresAt":100000$more}""")!!

    @Test fun `a change that comes before it is known who uses the app leaves it to the person it was for`() {
        val mine = ""","forUser":true"""
        store.push(push("start", 10, mine), "user-1", 10)
        val next = again()
        assertEquals("user-1", next.push(push("update", 20, mine), null, 11)!!.user)
        // Nobody uses the app, as it turns out.
        assertEquals(listOf("m1"), next.ofOthers(null).map { it.id })
        assertEquals(null, next.push(push("update", 30), "user-1", 12)!!.user, "it is for nobody in particular now")
    }

    @Test fun `the newest change stays, whatever comes first and also after the process ends`() {
        assertEquals(LiveDebt.FOLLOW, store.push(push("start", 10, ""","attributes":{"home":"Reds"}"""), null, 10)!!.debt)
        assertEquals("30", store.push(push("update", 30), null, 11)!!.shown(11)!!.title)
        for (old in listOf(20L, 30L)) assertNull(store.push(push("update", old), null, 12))
        val next = again()
        assertNull(next.push(push("update", 29), null, 13))
        val shown = next.push(push("update", 31), null, 13)!!.shown(13)!!
        assertEquals("Reds", shown.attributes["home"])
        assertEquals(31L, shown.contentState["n"])
        // The start again, as Firebase may deliver it.
        assertNull(next.push(push("start", 10), null, 14))
    }

    @Test fun `only what the app follows starts, and an unknown update is told to the server`() {
        assertNull(again().push(push("start", 10), null, 10))
        assertNull(again()["m1"])
        assertNull(store.push(push("update", 10), null, 10))
        assertEquals(LiveDebt.LEAVE, store["m1"]!!.debt)
        store.type(LiveType("Match", false))
        val other = push("start", 10) + ("id" to "m2")
        assertNull(store.push(other, null, 10))
    }

    @Test fun `what the person took away stays away, until they ask for it`() {
        store.push(push("start", 10), null, 10)
        assertEquals(LiveDebt.LEAVE, store.remove("m1", tell = true)!!.debt)
        assertNull(store.remove("m1", tell = true))
        for (event in listOf("start", "update", "end")) assertNull(store.push(push(event, 50), null, 11), event)
        store.ask("m1", 12)
        assertNotNull(store.answer("m1", push("", 50) + ("ended" to false), null, 12)!!.shown(12))
    }

    @Test fun `it goes by itself, and at its end stays for as long as it is told`() {
        val day = 86_400L
        val long = push("start", 10) + ("expiresAt" to 7 * day)
        val twelve = 12 * 3_600L
        assertEquals(10 + twelve, store.push(long, null, 10)!!.leavesAt)
        assertNull(store["m1"]!!.shown(10 + twelve))
        assertTrue(store["m1"]!!.goesOn(10 + twelve))
        val end = store.push(push("end", 20), null, 20)!!
        assertTrue(end.shown(20)!!.isEnded)
        assertEquals(20 + 4 * 3_600L, end.leavesAt)
        assertFalse(end.goesOn(20))
        assertNull(store.push(push("update", 90), null, 21), "nothing comes after the end")

        val at = push("start", 10) + ("id" to "m2")
        store.push(at, null, 10)
        assertTrue(store.push(push("end", 20, ""","dismissAt":5""") + ("id" to "m2"), null, 20)!!.gone)
    }

    @Test fun `it is out of date from the moment that was said`() {
        val record = store.push(push("start", 10, ""","staleAt":60"""), null, 10)!!
        assertEquals(60, record.nextChange(10))
        assertFalse(record.shown(59)!!.isStale)
        assertTrue(record.shown(60)!!.isStale)
        assertEquals(record.leavesAt, record.nextChange(60))
    }

    @Test fun `one of a person goes with them`() {
        val hers = push("start", 10, ""","forUser":true""")
        assertNull(store.push(hers, null, 10))
        store.push(hers, "ana", 10)
        assertTrue(store.ofOthers("ana").isEmpty())
        assertEquals(listOf("m1"), store.ofOthers(null).map { it.id })
        assertEquals(listOf("m1"), again().ofOthers("bob").map { it.id })
    }

    @Test fun `a shared one is left at its end, and is not followed again with a new token`() {
        val shared = store.push(push("start", 10, ""","topic":"pushroute.a.m1""""), null, 10)!!
        assertEquals("pushroute.a.m1", shared.topic)
        store.paid("m1", LiveDebt.FOLLOW)
        store.followAgain()
        assertEquals(LiveDebt.NONE, store["m1"]!!.debt)
        assertEquals(LiveDebt.LEAVE, store.push(push("end", 20), null, 20)!!.debt)
        assertNull(LiveRecord("x", mapOf("topic" to "../a b"), 0).topic)
    }

    @Test fun `one the server does not know is asked for five times`() {
        store.ask("m1", 1)
        val last = (1..5).map { store.unknown("m1") }
        assertEquals(listOf(false, false, false, false, true), last)
        store.ask("no/good", 1)
        assertNull(store["no/good"])
    }

    @Test fun `what cannot be shown shows nothing, and the rest of it is cleaned`() {
        for (bad in listOf("""{}""", """{"title":""}""", """{"title":5}""")) {
            val fields = push("start", 10) + ("android" to Json.parseObject(bad)) + ("id" to "b")
            assertTrue(store.push(fields, null, 10)?.gone != false, bad)
        }
        val look = """{"title":"a","url":"javascript:x","largeIcon":"http://x/a.png","color":"red","progress":{"value":-5,"max":0},"buttons":[{"text":"a","url":"file:///x"},{"text":"b","url":"app://x"},3]}"""
        val shown = store.push(push("start", 10) + ("android" to Json.parseObject(look)), null, 10)!!.shown(10)!!
        assertNull(shown.url)
        assertNull(shown.largeIcon)
        assertNull(shown.color)
        assertEquals(0 to 1, shown.progress!!.let { it.value to it.max })
        assertEquals(listOf("app://x"), shown.buttons.map { it.url })
        File(folder, "live.json").writeText("{{{")
        assertTrue(again().all.isEmpty())
    }

    @Test fun `it keeps no more than fifty, and the ones on the screen first`() {
        store.push(push("start", 10), null, 10)
        for (i in 1..80) {
            store.push(push("start", 10) + ("id" to "x$i"), null, 10)
            store.remove("x$i", tell = false)
        }
        assertEquals(50, store.all.size)
        assertNotNull(store["m1"])
    }
}
