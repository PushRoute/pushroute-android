package pushroute

/**
 * What a tag holds: a text, a number, a boolean or a list of texts. A date is a
 * number, in seconds since 1970.
 */
public sealed class TagValue {
    /** A text, up to 256 characters. */
    public data class Text(val value: String) : TagValue()
    /** A finite number; a date is one, in seconds since 1970. */
    public data class Number(val value: Double) : TagValue()
    /** True or false. */
    public data class Bool(val value: Boolean) : TagValue()
    /** A list of up to 50 texts. */
    public data class TextList(val value: List<String>) : TagValue()

    /** The plain Kotlin value: a String, a Double, a Boolean or a List of String. */
    public val raw: Any
        get() = when (this) {
            is Text -> value
            is Number -> value
            is Bool -> value
            is TextList -> value
        }

    public companion object {
        /** Null for anything a tag cannot hold, such as a number that is not finite or a list of numbers. */
        @JvmStatic
        public fun of(value: Any?): TagValue? = when (value) {
            is TagValue -> value
            is String -> Text(value)
            is Boolean -> Bool(value)
            is kotlin.Number -> value.toDouble().takeIf { !it.isNaN() && !it.isInfinite() }?.let(::Number)
            is Collection<*> -> if (value.all { it is String }) TextList(value.map { it as String }) else null
            else -> null
        }
    }
}
