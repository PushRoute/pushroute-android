package pushroute

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PushNotificationTest {
    /** As the platform's server handed it to Firebase, taken from the outbox of one that runs on a machine. */
    @Test fun `reads a message as the real server sends it`() {
        val message = PushNotification.parse(
            mapOf(
                "badge" to "3", "body" to "a\u00f1o\n2", "collapseId" to "offers", "silent" to "false", "sound" to "chime.wav", "subtitle" to "For you", "title" to "Hi \"you\"",
                "push" to """{"buttons":[{"id":"open","text":"Open","url":"https://example.com/x"},{"id":"no","text":"No"}],"channel":"offers","data":{"k":"v"},"group":"news",""" +
                    """"id":"db80100e93d6b36315fd24a3fbe3c5f5","image":"https://example.com/a.jpg","receipt":false,"url":"https://example.com/p?a=1&b=2"}""",
            ),
        )!!
        assertEquals("db80100e93d6b36315fd24a3fbe3c5f5", message.messageId)
        assertEquals(listOf("Hi \"you\"", "a\u00f1o\n2", "For you", "chime.wav", "offers"), listOf(message.title, message.body, message.subtitle, message.sound, message.collapseId))
        assertEquals(listOf("news", "offers", "https://example.com/a.jpg", "https://example.com/p?a=1&b=2"), listOf(message.group, message.channel, message.image, message.url))
        assertEquals(listOf("open", "no"), message.buttons.map { it.id })
        assertEquals(3, message.badge)
        assertEquals(mapOf("k" to "v"), message.data)
    }

    private val full = mapOf(
        "title" to "Hi", "body" to "there", "subtitle" to "you", "sound" to "chime", "badge" to "3", "collapseId" to "offers", "silent" to "false",
        "push" to """{"id":"msg_1","receipt":true,"url":"https://example.com/page","data":{"k":"v"},"image":"https://example.com/a.jpg",
            "buttons":[{"id":"open","text":"Open","url":"https://example.com/x"},{"id":"later","text":"Later"}],"group":"news","channel":"alerts"}""",
    )

    private fun push(json: String, vararg more: Pair<String, String>) = PushNotification.parse(mapOf("title" to "t", "push" to json) + more)

    @Test fun `reads every key`() {
        val message = PushNotification.parse(full)!!
        assertEquals("msg_1", message.messageId)
        assertEquals("Hi", message.title)
        assertEquals("there", message.body)
        assertEquals("you", message.subtitle)
        assertEquals("chime", message.sound)
        assertEquals(3, message.badge)
        assertEquals("offers", message.collapseId)
        assertEquals("offers", message.tag)
        assertFalse(message.silent)
        assertTrue(message.isVisible)
        assertTrue(message.receipt)
        assertEquals("https://example.com/page", message.url)
        assertEquals(mapOf("k" to "v"), message.data)
        assertEquals("https://example.com/a.jpg", message.image)
        assertEquals(listOf("open", "later"), message.buttons.map { it.id })
        assertEquals(listOf("Open", "Later"), message.buttons.map { it.text })
        assertEquals(listOf("https://example.com/x", null), message.buttons.map { it.url })
        assertEquals("news", message.group)
        assertEquals("alerts", message.channel)
    }

    @Test fun `the least a message has is its id`() {
        val message = PushNotification.parse(mapOf("push" to """{"id":"m"}"""))!!
        assertEquals("m", message.tag)
        assertNull(message.title)
        assertNull(message.collapseId)
        assertNull(message.badge)
        assertEquals(emptyMap<String, String>(), message.data)
        assertEquals(0, message.buttons.size)
        assertFalse(message.receipt)
        assertFalse(message.silent)
        // Nothing to draw.
        assertFalse(message.isVisible)
    }

    @Test fun `a message of somebody else is not one`() {
        assertNull(PushNotification.parse(emptyMap()))
        assertNull(PushNotification.parse(mapOf("title" to "Hi", "body" to "there")))
        for (push in listOf("", "null", "5", "[]", "\"id\"", "{", "{\"id\":\"m\"", "{}", """{"id":5}""", """{"id":null}""", """{"id":""}""", """{"id":"a/b"}""", """{"id":"${"x".repeat(65)}"}""", """{"id":"m"} x""")) {
            assertNull(PushNotification.parse(mapOf("title" to "Hi", "push" to push)), push)
        }
    }

    @Test fun `a key with the wrong kind of value counts as missing`() {
        val message = push(
            """{"id":"m","receipt":"true","url":5,"data":["a"],"image":{"a":1},"buttons":{"id":"a"},"group":7,"channel":false}""",
            "badge" to "many", "silent" to "yes", "sound" to " ", "subtitle" to "", "collapseId" to "  ",
        )!!
        assertFalse(message.receipt)
        assertNull(message.url)
        assertEquals(emptyMap<String, String>(), message.data)
        assertNull(message.image)
        assertEquals(0, message.buttons.size)
        assertNull(message.group)
        assertNull(message.channel)
        assertNull(message.badge)
        assertFalse(message.silent)
        assertNull(message.sound)
        assertNull(message.subtitle)
        assertEquals("m", message.tag)
    }

    @Test fun `keys it does not know are ignored`() {
        val message = PushNotification.parse(mapOf("title" to "Hi", "new" to "thing", "push" to """{"id":"m","later":{"a":[1,2]},"receipt":true}"""))!!
        assertEquals("Hi", message.title)
        assertTrue(message.receipt)
    }

    @Test fun `the receipt is asked for only with a plain true`() {
        assertTrue(push("""{"id":"m","receipt":true}""")!!.receipt)
        for (value in listOf("false", "1", "100", "\"true\"", "null", "[true]")) assertFalse(push("""{"id":"m","receipt":$value}""")!!.receipt, value)
        assertFalse(push("""{"id":"m"}""")!!.receipt)
    }

    @Test fun `silent, and its spellings`() {
        for (value in listOf("true", "TRUE", " true ")) assertTrue(push("""{"id":"m"}""", "silent" to value)!!.silent, value)
        for (value in listOf("false", "1", "", "yes")) assertFalse(push("""{"id":"m"}""", "silent" to value)!!.silent, value)
        assertFalse(push("""{"id":"m"}""", "silent" to "true")!!.isVisible)
    }

    @Test fun `the badge is a number from 0 to 99999`() {
        assertEquals(0, push("""{"id":"m"}""", "badge" to "0")!!.badge)
        assertEquals(99_999, push("""{"id":"m"}""", "badge" to " 99999 ")!!.badge)
        for (value in listOf("-1", "100000", "1.5", "3e2", "", "99999999999999999999")) assertNull(push("""{"id":"m"}""", "badge" to value)!!.badge, value)
    }

    @Test fun `only a picture over TLS is fetched`() {
        assertNotNull(push("""{"id":"m","image":"https://example.com/a.png"}""")!!.image)
        for (value in listOf("http://example.com/a.png", "file:///data/a.png", "content://x/1", "example.com/a.png", "")) {
            assertNull(push("""{"id":"m","image":"$value"}""")!!.image, value)
        }
        assertNull(push("""{"id":"m","image":"https://example.com/${"a".repeat(2_100)}"}""")!!.image)
    }

    @Test fun `reads what the third round added, and it comes back from an intent`() {
        val read = push(
            """{"id":"m","image":"https://e.com/a.jpg","video":"https://e.com/v.mp4","largeIcon":"https://e.com/i.png","color":"#1b7A43","audio":"https://e.com/a.mp3",
               "buttons":[{"id":"say","text":"Reply","reply":true,"placeholder":"Your answer","icon":"ic_reply"},{"id":"del","text":"Delete","destructive":true,"url":"shop://x"}]}""",
        )!!
        for (message in listOf(read, PushNotification.fromJson(read.toJson())!!)) {
            assertEquals(listOf("https://e.com/v.mp4", "https://e.com/i.png", "#1b7A43"), listOf(message.video, message.largeIcon, message.color))
            val (say, del) = message.buttons
            assertEquals(listOf(true, "Your answer", false, "ic_reply", null), listOf(say.reply, say.placeholder, say.destructive, say.icon, say.url))
            assertEquals(listOf(false, null, true, null, "shop://x"), listOf(del.reply, del.placeholder, del.destructive, del.icon, del.url))
        }
        // As an app of 0.1 makes one.
        assertFalse(PushButton("a", "A", null).reply)
    }

    @Test fun `what is new and malformed counts as missing`() {
        val message = push(
            """{"id":"m","video":"http://e.com/v.mp4","largeIcon":7,"color":"red","buttons":[{"id":"a","text":"A","reply":"true","placeholder":"x","destructive":1,"icon":"../x"},
               {"id":"a","text":"Same id"},{"id":"b","text":"B","reply":true,"url":"https://e.com","placeholder":5}]}""",
        )!!
        assertEquals(listOf(null, null, null), listOf(message.video, message.largeIcon, message.color))
        assertEquals(listOf("A", "B"), message.buttons.map { it.text })
        assertEquals(listOf(false, null, false, null), message.buttons[0].let { listOf(it.reply, it.placeholder, it.destructive, it.icon) })
        // A button that asks has no link.
        assertEquals(listOf(true, null, null), message.buttons[1].let { listOf(it.reply, it.url, it.placeholder) })
        for (color in listOf("\"#fff\"", "\"#12345G\"", "\"1b7a43\"", "\"#1b7a4300\"", "1")) assertNull(push("""{"id":"m","color":$color}""")!!.color, color)
    }

    @Test fun `a dangerous link is as good as none, for the message and for a button`() {
        val bad = listOf(
            "intent://x#Intent;component=a/.B;end", "INTENT:x", "file:///data/x", "content://x/1", "javascript:alert(1)", "JavaScript:alert(1)", "data:text/html,x",
            "blob:x", "about:blank", "android-app://com.x", " javascript:alert(1)", "java\\nscript:alert(1)", "java\\u0000script:x", "https://e.com/a b",
            "http://e.com", "HTTP://e.com/a",
        )
        for (url in bad) {
            val message = push("""{"id":"m","url":"$url","buttons":[{"id":"a","text":"A","url":"$url"}]}""")!!
            assertNull(message.url, url)
            assertNull(message.buttons.single().url, url)
        }
        for (url in listOf("https://e.com/p?a=1#b", "shop://orders/5", "SHOP:x", "com.example.app+x://y", "orders/5")) {
            assertEquals(url, push("""{"id":"m","url":"$url"}""")!!.url)
        }
    }

    @Test fun `a payload far larger than any message is read in part or not at all`() {
        assertNull(push("""{"id":"m","data":{"a":"${"x".repeat(70_000)}"}}"""))
        assertNull(push("[".repeat(1_000_000)))
        val long = push("""{"id":"m"}""", "body" to "x".repeat(1_000_000), "badge" to "9".repeat(100_000))!!
        assertEquals(4_096, long.body!!.length)
        assertNull(long.badge)
    }

    @Test fun `at most three buttons, and only the ones that are whole`() {
        val message = push(
            """{"id":"m","buttons":[{"id":"a","text":"A"},"b",{"id":"no text"},{"text":"no id"},{"id":"bad id!","text":"X"},{"id":"b","text":" "},
               {"id":"c","text":"C","url":9,"more":1},{"id":"d","text":"D"},{"id":"e","text":"E"}]}""",
        )!!
        assertEquals(listOf("a", "c", "d"), message.buttons.map { it.id })
        assertNull(message.buttons[1].url)
    }

    @Test fun `data that is not text comes as its JSON`() {
        val message = push("""{"id":"m","data":{"text":"a","number":5,"ratio":1.5,"yes":true,"nothing":null,"list":[1,"b"],"object":{"k":"v"}}}""")!!
        assertEquals(mapOf("text" to "a", "number" to "5", "ratio" to "1.5", "yes" to "true", "list" to """[1,"b"]""", "object" to """{"k":"v"}"""), message.data)
    }

    @Test fun `no text makes it throw`() {
        val odd = listOf(
            "{\"id\":\"m\",\"data\":" + "[".repeat(5_000) + "}", "{\"id\":\"m\",\"url\":\"\\u12\"}", "{\"id\":\"m\",\"url\":\"\\", "{\"id\":\"m\",\"badge\":1e999}",
            "{\"id\":\"m\",\"data\":{\"a\":-}}", "{\"id\":\"m\",,}", "\u0000", "{\"id\":\"m\",\"data\":{\"a\":tru}}", "{\"id\":\"m\" \"url\":\"x\"}", "{'id':'m'}",
        )
        for (push in odd) assertNull(PushNotification.parse(mapOf("push" to push)), push.take(40))
    }

    @Test fun `travels inside an intent and comes back the same`() {
        val back = PushNotification.fromJson(PushNotification.parse(full)!!.toJson())!!
        assertEquals("msg_1", back.messageId)
        assertEquals("Hi", back.title)
        assertEquals("there", back.body)
        assertEquals("you", back.subtitle)
        assertEquals("chime", back.sound)
        assertEquals(3, back.badge)
        assertEquals("offers", back.collapseId)
        assertTrue(back.receipt)
        assertEquals("https://example.com/page", back.url)
        assertEquals(mapOf("k" to "v"), back.data)
        assertEquals("https://example.com/a.jpg", back.image)
        assertEquals(listOf("https://example.com/x", null), back.buttons.map { it.url })
        assertEquals("news", back.group)
        assertEquals("alerts", back.channel)

        val silent = PushNotification.fromJson(push("""{"id":"m"}""", "silent" to "true")!!.toJson())!!
        assertTrue(silent.silent)
        assertNull(PushNotification.fromJson("not it"))
    }

    @Test fun `a tag holds a text, a number, a boolean or a list of texts`() {
        assertEquals(TagValue.Text("a"), TagValue.of("a"))
        assertEquals(TagValue.Number(3.0), TagValue.of(3))
        assertEquals(TagValue.Number(3.5), TagValue.of(3.5f))
        assertEquals(TagValue.Number(4.0), TagValue.of(4L))
        assertEquals(TagValue.Bool(false), TagValue.of(false))
        assertEquals(TagValue.TextList(listOf("a")), TagValue.of(setOf("a")))
        assertEquals(TagValue.TextList(emptyList()), TagValue.of(emptyList<String>()))
        for (value in listOf(null, Double.NaN, Double.POSITIVE_INFINITY, listOf(1, 2), listOf("a", null), mapOf("a" to 1), Any())) assertNull(TagValue.of(value))
        assertEquals(3.0, TagValue.Number(3.0).raw)
        assertEquals(listOf("a"), TagValue.TextList(listOf("a")).raw)
    }
}
