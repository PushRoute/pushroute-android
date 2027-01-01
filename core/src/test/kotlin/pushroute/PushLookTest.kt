package pushroute

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PushLookTest {
    private fun look(push: String) = PushNotification.parse(mapOf("title" to "t", "push" to """{"id":"m"$push}"""))!!.look

    @Test fun `reads each key, and it goes on in the intent of the notification`() {
        val sent = ""","visibility":"secret","publicText":"One","ongoing":true,"timeout":60,"localOnly":true,"eventAt":1800000000,"lines":["a","b"],""" +
            """"smallIcon":"ic_sale","ticker":"New","vibration":[0,200],"light":"#112233""""
        val first = PushNotification.parse(mapOf("title" to "t", "push" to """{"id":"m"$sent}"""))!!
        for (message in listOf(first, PushNotification.fromJson(first.toJson())!!)) {
            val look = message.look
            assertEquals(PushVisibility.SECRET, look.visibility)
            assertEquals(listOf("One", "ic_sale", "New", "#112233"), listOf(look.publicText, look.smallIcon, look.ticker, look.light))
            assertTrue(look.ongoing && look.localOnly)
            assertEquals(listOf(60L, 1_800_000_000L), listOf(look.timeoutSeconds, look.eventAt))
            assertEquals(listOf("a", "b"), look.lines)
            assertEquals(listOf(0L, 200L), look.vibration)
        }
    }

    @Test fun `a message that says nothing looks as always`() {
        val look = look("")
        assertEquals(PushVisibility.PRIVATE, look.visibility)
        assertFalse(look.ongoing || look.localOnly)
        assertTrue(look.fields().isEmpty())
        // The text of before, with no key more.
        assertFalse("visibility" in PushNotification.parse(mapOf("push" to """{"id":"m"}"""))!!.toJson())
    }

    @Test fun `a value that is not one counts as missing`() {
        val wrong = look(
            ""","visibility":"hidden","publicText":" ","ongoing":"true","timeout":0,"localOnly":1,"eventAt":1800000000000,"lines":[1," ","a"],""" +
                """"smallIcon":"../x","ticker":7,"vibration":[0,"a"],"light":"red"""",
        )
        assertEquals(PushVisibility.PRIVATE, wrong.visibility)
        assertEquals(mapOf("lines" to listOf("a")), wrong.fields())
        for (pattern in listOf("[1]", "[0,-1]", "[0,10001]", "{}", "[" + List(21) { 1 }.joinToString() + "]")) assertTrue(look(""","vibration":$pattern""").vibration.isEmpty(), pattern)
        assertNull(look(""","timeout":2419201""").timeoutSeconds)
        assertEquals(7, look(""","lines":[${List(9) { "\"${"x".repeat(200)}\"" }.joinToString()}]""").lines.size)
        assertEquals(100, look(""","lines":["${"x".repeat(200)}"]""").lines.single().length)
    }
}
