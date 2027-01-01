package pushroute.core

/**
 * The little JSON the SDK needs, so that an app gets no JSON library with it.
 * Objects are [Map], arrays [List], numbers [Long] or [Double], and null is null.
 */
@InternalPushApi
public object Json {
    public class Malformed(message: String) : IllegalArgumentException(message)

    /** Throws [Malformed]. Never anything else, whatever the text. */
    public fun parse(text: String): Any? {
        val reader = Reader(text)
        val value = reader.value(0)
        reader.skipSpace()
        if (!reader.atEnd) throw Malformed("text after the value")
        return value
    }

    public fun parseObject(text: String): Map<String, Any?>? = try {
        asObject(parse(text))
    } catch (_: Malformed) {
        null
    }

    @Suppress("UNCHECKED_CAST")
    public fun asObject(value: Any?): Map<String, Any?>? = value as? Map<String, Any?>

    public fun write(value: Any?): String = StringBuilder().also { write(value, it) }.toString()

    private fun write(value: Any?, out: StringBuilder) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(value)
            is String -> text(value, out)
            is Int, is Long -> out.append(value)
            is Number -> number(value.toDouble(), out)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) out.append(',')
                    first = false
                    text(key.toString(), out)
                    out.append(':')
                    write(item, out)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    write(item, out)
                }
                out.append(']')
            }
            else -> text(value.toString(), out)
        }
    }

    private fun number(value: Double, out: StringBuilder) {
        when {
            // JSON has no way to say these.
            value.isNaN() || value.isInfinite() -> out.append("null")
            value == Math.rint(value) && Math.abs(value) < 1e15 -> out.append(value.toLong())
            else -> out.append(value)
        }
    }

    private fun text(value: String, out: StringBuilder) {
        out.append('"')
        for (c in value) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    private class Reader(private val text: String) {
        private var at = 0
        val atEnd: Boolean get() = at >= text.length

        fun skipSpace() {
            while (at < text.length && (text[at] == ' ' || text[at] == '\n' || text[at] == '\r' || text[at] == '\t')) at++
        }

        fun value(depth: Int): Any? {
            // A payload can come from anybody: a very deep one must not end the stack.
            if (depth > MAX_DEPTH) throw Malformed("too deep")
            skipSpace()
            if (atEnd) throw Malformed("no value")
            return when (val c = text[at]) {
                '{' -> obj(depth)
                '[' -> array(depth)
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else throw Malformed("unexpected character")
            }
        }

        private fun word(word: String, value: Any?): Any? {
            if (!text.startsWith(word, at)) throw Malformed("unexpected word")
            at += word.length
            return value
        }

        private fun obj(depth: Int): Map<String, Any?> {
            val result = LinkedHashMap<String, Any?>()
            at++
            skipSpace()
            if (peek() == '}') { at++; return result }
            while (true) {
                skipSpace()
                if (peek() != '"') throw Malformed("a key must be a text")
                val key = string()
                skipSpace()
                if (peek() != ':') throw Malformed("no colon after a key")
                at++
                result[key] = value(depth + 1)
                skipSpace()
                when (peek()) {
                    ',' -> at++
                    '}' -> { at++; return result }
                    else -> throw Malformed("an object does not end")
                }
            }
        }

        private fun array(depth: Int): List<Any?> {
            val result = ArrayList<Any?>()
            at++
            skipSpace()
            if (peek() == ']') { at++; return result }
            while (true) {
                result.add(value(depth + 1))
                skipSpace()
                when (peek()) {
                    ',' -> at++
                    ']' -> { at++; return result }
                    else -> throw Malformed("an array does not end")
                }
            }
        }

        private fun peek(): Char = if (atEnd) throw Malformed("the text ends early") else text[at]

        private fun string(): String {
            val out = StringBuilder()
            at++
            while (true) {
                val c = peek()
                at++
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        val escaped = peek()
                        at++
                        when (escaped) {
                            '"', '\\', '/' -> out.append(escaped)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (at + 4 > text.length) throw Malformed("a short escape")
                                val code = text.substring(at, at + 4).toIntOrNull(16) ?: throw Malformed("a bad escape")
                                out.append(code.toChar())
                                at += 4
                            }
                            else -> throw Malformed("a bad escape")
                        }
                    }
                    c < ' ' -> throw Malformed("a control character in a text")
                    else -> out.append(c)
                }
            }
        }

        private fun number(): Any {
            val start = at
            if (peek() == '-') at++
            var whole = true
            while (!atEnd) {
                val c = text[at]
                if (c in '0'..'9') { at++; continue }
                if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') { whole = false; at++; continue }
                break
            }
            val digits = text.substring(start, at)
            if (whole) digits.toLongOrNull()?.let { return it }
            val value = digits.toDoubleOrNull() ?: throw Malformed("a bad number")
            if (value.isNaN() || value.isInfinite()) throw Malformed("a number out of range")
            return value
        }
    }

    private const val MAX_DEPTH = 32
}

// What a field holds, or null when it holds something else. Functions, and not a cast in each place: the SDK reads some two
// hundred fields, and a cast with its other way out is several times the size of a call.

internal fun Map<String, Any?>.string(key: String): String? = this[key] as? String

internal fun Map<String, Any?>.long(key: String): Long? = this[key] as? Long

/** These fields, without the ones that are null. */
internal fun fieldsOf(vararg fields: Pair<String, Any?>): Map<String, Any?> = fields.filter { it.second != null }.toMap()

/** Empty when it is no list. */
internal fun Map<String, Any?>.list(key: String): List<Any?> = this[key] as? List<*> ?: emptyList<Any?>()

/** The texts of a list. */
internal fun Map<String, Any?>.strings(key: String): Set<String> = list(key).filterIsInstance<String>().toSet()

/** The objects of a list. */
internal fun Map<String, Any?>.objects(key: String): List<Map<String, Any?>> = list(key).mapNotNull(Json::asObject)

/** A text that is not blank, up to [max] characters of it. */
internal fun Map<String, Any?>.shown(key: String, max: Int): String? = string(key)?.takeIf { it.isNotBlank() }?.take(max)

/** A text that is all of it as [form] says. */
internal fun Map<String, Any?>.matching(key: String, form: Regex): String? = string(key)?.takeIf(form::matches)
