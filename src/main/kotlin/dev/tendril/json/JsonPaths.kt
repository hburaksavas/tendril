package dev.tendril.json

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser

/**
 * Where the caret is in a JSON text: the path to the value under it (`$.items[2].price`, `/items/2/price`) and that
 * value's text. Read without a JSON parser that needs valid input, so a body that is cut off or being edited still
 * answers up to where it goes.
 */
object JsonPaths {

    /** A step of a path: a member name or an element index. */
    sealed interface Step {
        data class Key(val name: String) : Step
        data class Index(val index: Int) : Step
    }

    /** The value at a place: its steps from the root and where its text is. */
    class Located(val steps: List<Step>, val start: Int, val end: Int, private val text: CharSequence) {
        val raw: String get() = text.subSequence(start, end).toString()

        /** The value as one would paste it: objects and arrays formatted, a string without its quotes, the rest as written. */
        val value: String get() {
            val parsed = runCatching { JsonParser.parseString(raw) }.getOrNull() ?: return raw
            return when {
                parsed.isJsonObject || parsed.isJsonArray -> PRETTY.toJson(parsed)
                parsed.isJsonPrimitive && parsed.asJsonPrimitive.isString -> parsed.asString
                else -> raw.trim()
            }
        }

        val isContainer: Boolean get() = raw.trimStart().let { it.startsWith("{") || it.startsWith("[") }

        val jsonPath: String get() = jsonPath(steps)
        val pointer: String get() = pointer(steps)
    }

    private val PRETTY = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()
    private val IDENTIFIER = Regex("[A-Za-z_$][A-Za-z0-9_$]*")

    fun jsonPath(steps: List<Step>): String = buildString {
        append('$')
        for (step in steps) when (step) {
            is Step.Index -> append('[').append(step.index).append(']')
            is Step.Key -> if (IDENTIFIER.matches(step.name)) append('.').append(step.name)
            else append("['").append(step.name.replace("\\", "\\\\").replace("'", "\\'")).append("']")
        }
    }

    /** RFC 6901: `~` is `~0`, `/` is `~1`; the root is the empty pointer. */
    fun pointer(steps: List<Step>): String = steps.joinToString("") { step ->
        "/" + when (step) {
            is Step.Index -> step.index.toString()
            is Step.Key -> step.name.replace("~", "~0").replace("/", "~1")
        }
    }

    /** The innermost value at [offset] of [text]; on a member's name, that member's value. Null outside any value. */
    fun at(text: CharSequence, offset: Int): Located? {
        val reader = Reader(text, offset)
        reader.skipSpace()
        if (reader.pos >= text.length) return null
        reader.value(emptyList())
        return reader.best?.let { Located(it.steps, it.start, it.end, text) }
    }

    private class Found(val steps: List<Step>, val start: Int, val end: Int)

    /** A forgiving recursive reader that keeps the smallest value around the offset. */
    private class Reader(val text: CharSequence, val offset: Int) {
        var pos = 0
        var best: Found? = null
        private var depth = 0

        fun skipSpace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        private fun consider(steps: List<Step>, start: Int, end: Int, keyStart: Int = -1, keyEnd: Int = -1) {
            val onValue = offset in start..end.coerceAtLeast(start)
            val onKey = keyStart >= 0 && offset in keyStart..keyEnd
            if (!onValue && !onKey) return
            val current = best
            if (current == null || (end - start) <= (current.end - current.start)) best = Found(steps, start, end)
        }

        fun value(steps: List<Step>, keyStart: Int = -1, keyEnd: Int = -1) {
            skipSpace()
            if (pos >= text.length) return
            val start = pos
            if (++depth > 512) { pos = text.length; return } // nesting this deep is not JSON one reads
            when (text[pos]) {
                '{' -> objectValue(steps)
                '[' -> arrayValue(steps)
                '"' -> string()
                else -> while (pos < text.length && text[pos] !in ",}] \t\r\n") pos++
            }
            depth--
            consider(steps, start, pos, keyStart, keyEnd)
        }

        private fun objectValue(steps: List<Step>) {
            pos++ // {
            while (true) {
                skipSpace()
                if (pos >= text.length) return
                when (text[pos]) {
                    '}' -> { pos++; return }
                    ',' -> { pos++; continue }
                    '"' -> {
                        val keyStart = pos
                        val key = string()
                        val keyEnd = pos
                        skipSpace()
                        if (pos < text.length && text[pos] == ':') pos++
                        value(steps + Step.Key(key), keyStart, keyEnd)
                    }
                    else -> pos++ // not JSON here: step over it
                }
            }
        }

        private fun arrayValue(steps: List<Step>) {
            pos++ // [
            var index = 0
            while (true) {
                skipSpace()
                if (pos >= text.length) return
                when (text[pos]) {
                    ']' -> { pos++; return }
                    ',' -> { pos++; index++ }
                    else -> {
                        val before = pos
                        value(steps + Step.Index(index))
                        if (pos == before) pos++
                    }
                }
            }
        }

        /** Reads a string at [pos] (on its opening quote) and answers what it says. */
        private fun string(): String {
            val start = pos
            pos++
            while (pos < text.length && text[pos] != '"') {
                if (text[pos] == '\\') pos++
                pos++
            }
            val closed = pos < text.length
            if (closed) pos++ // the closing quote
            val literal = text.subSequence(start, pos.coerceAtMost(text.length)).toString()
            // a string cut off at the end of the text is read as if it ended there
            return runCatching { JsonParser.parseString(if (closed) literal else "$literal\"").asString }.getOrDefault(literal.trim('"'))
        }
    }
}
