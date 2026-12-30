package pushroute.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class JsonTest {
    @Test fun `reads what JSON has`() {
        val value = Json.parse(""" {"a": [1, -2.5, 1e3, true, false, null], "b": {"c": "d\n\"\\\/\u00e9\ud83d\ude00"}, "": 9007199254740993} """)
        assertEquals(mapOf("a" to listOf(1L, -2.5, 1000.0, true, false, null), "b" to mapOf("c" to "d\n\"\\/é😀"), "" to 9007199254740993L), value)
        assertEquals("x", Json.parse("\"x\""))
        assertEquals(emptyList<Any?>(), Json.parse("[ ]"))
        assertEquals(emptyMap<String, Any?>(), Json.parse("{ }"))
        assertEquals(1.0E20, Json.parse("100000000000000000000"))
    }

    @Test fun `writes what it reads`() {
        val text = """{"a":[1,-2.5,true,null,"x\ny\"\\\u0001é"],"b":{"c":{}},"d":[]}"""
        assertEquals(text, Json.write(Json.parse(text)))
        assertEquals("""[3,3.5,-0.25,null,1.0E20,7]""", Json.write(listOf(3.0, 3.5, -0.25, Double.NaN, 1e20, 7)))
    }

    @Test fun `refuses what is not JSON, always the same way`() {
        val bad = listOf(
            "", " ", "{", "}", "[1,]", "{\"a\":1,}", "{a:1}", "'a'", "tru", "nul", "1 2", "[1 2]", "{\"a\" 1}", "\"abc", "\"\\x\"", "\"\\u00\"", "\"\\uZZZZ\"",
            "\"a\nb\"", "-", "1e", "--1", "1.2.3", "+1", "NaN", "[".repeat(40) + "]".repeat(40), "{\"a\":{\"a\":".repeat(40),
        )
        for (text in bad) assertThrows(Json.Malformed::class.java, { Json.parse(text) }, text)
        assertNull(Json.parseObject("[1]"))
        assertNull(Json.parseObject("{"))
    }
}
