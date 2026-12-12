package dev.tendril.json

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * The quick conversions of the "JSON Conversions" menu. Each takes JSON text and gives text, or null when the text is
 * not JSON. Numbers are kept exactly as they are written: Gson does not turn them into doubles.
 */
internal object JsonConversions {

    private val PRETTY = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()
    private val COMPACT = GsonBuilder().serializeNulls().disableHtmlEscaping().create()

    /**
     * The JSON [text] holds: the text itself, or, when it is not JSON, the JSON it carries as a JSON string, Base64
     * or hex (as Tendril shows message bodies and binary columns).
     */
    fun parse(text: String): JsonElement? {
        val t = text.trim()
        if (t.isEmpty()) return null
        if (t.first() in "{[") runCatching { JsonParser.parseString(t) }.getOrNull()?.let { return it }
        return EmbeddedJson.decode(t)?.json
    }

    fun format(text: String): String? = parse(text)?.let { PRETTY.toJson(it) }

    fun minify(text: String): String? = parse(text)?.let { COMPACT.toJson(it) }

    /** Formatted, with the keys of every object in alphabetical order (arrays keep their order). */
    fun sortKeys(text: String): String? = parse(text)?.let { PRETTY.toJson(sorted(it)) }

    private fun sorted(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject().also { o -> e.keySet().sorted().forEach { o.add(it, sorted(e.get(it))) } }
        is JsonArray -> JsonArray().also { a -> e.forEach { a.add(sorted(it)) } }
        else -> e
    }

    /** The minified JSON as the inside of a JSON string: `{\"id\":1}`, ready to put between quotes. */
    fun escape(text: String): String? = minify(text)?.let { quoted(it).removeSurrounding("\"") }

    /**
     * The reverse of [escape]: `{\"id\":1}` or `"{\"id\":1}"` back to text, formatted when it is JSON. Null when the
     * text is not an escaped string.
     */
    fun unescape(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        val literal = if (t.length >= 2 && t.startsWith('"') && t.endsWith('"')) t else "\"$t\""
        val inner = runCatching { JsonParser.parseString(literal) }.getOrNull()
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString ?: return null
        val trimmed = inner.trim()
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            runCatching { JsonParser.parseString(trimmed) }.getOrNull()?.let { return PRETTY.toJson(it) }
        }
        return inner
    }

    /** A Java string literal holding the minified JSON. */
    fun javaLiteral(text: String): String? = minify(text)?.let(::quoted)

    /** A Kotlin string literal holding the minified JSON; `$` is escaped so no template is made of it. */
    fun kotlinLiteral(text: String): String? = javaLiteral(text)?.replace("$", "\\$")

    /** The body of a `.http` request: the content type, a blank line and the formatted JSON. */
    fun httpBody(text: String): String? = format(text)?.let { "Content-Type: application/json\n\n$it" }

    /** The cURL arguments that send the minified JSON, quoted for a POSIX shell. */
    fun curlData(text: String): String? = minify(text)?.let { "-H 'Content-Type: application/json' -d '${it.replace("'", "'\\''")}'" }

    private fun quoted(s: String): String = COMPACT.toJson(JsonPrimitive(s))

    /** The JSON as YAML, in block style; strings that YAML would read as something else are quoted. */
    fun yaml(text: String): String? = parse(text)?.let { Yaml.of(it) }

    private object Yaml {

        fun of(e: JsonElement): String = when {
            e.isJsonObject && !e.asJsonObject.isEmpty -> StringBuilder().also { block(e, 0, it) }.toString().trimEnd('\n')
            e.isJsonArray && !e.asJsonArray.isEmpty -> StringBuilder().also { block(e, 0, it) }.toString().trimEnd('\n')
            else -> scalar(e)
        }

        private fun isBlock(e: JsonElement) =
            (e.isJsonObject && !e.asJsonObject.isEmpty) || (e.isJsonArray && !e.asJsonArray.isEmpty)

        private fun block(e: JsonElement, indent: Int, out: StringBuilder) {
            val pad = " ".repeat(indent)
            if (e.isJsonObject) {
                for ((key, value) in e.asJsonObject.entrySet()) {
                    out.append(pad).append(string(key)).append(':')
                    if (isBlock(value)) {
                        out.append('\n')
                        block(value, indent + 2, out)
                    } else {
                        out.append(' ').append(scalar(value)).append('\n')
                    }
                }
            } else {
                for (item in e.asJsonArray) {
                    out.append(pad).append('-')
                    if (isBlock(item)) {
                        // The item's first line goes on the dash's line, the rest under it.
                        val nested = StringBuilder().also { block(item, indent + 2, it) }
                        out.append(' ').append(nested, indent + 2, nested.length)
                    } else {
                        out.append(' ').append(scalar(item)).append('\n')
                    }
                }
            }
        }

        private fun scalar(e: JsonElement): String = when {
            e.isJsonNull -> "null"
            e.isJsonObject -> "{}"
            e.isJsonArray -> "[]"
            e.asJsonPrimitive.isString -> string(e.asString)
            else -> e.asJsonPrimitive.toString()
        }

        private val RESERVED = setOf("", "~", "null", "true", "false", "yes", "no", "on", "off", "y", "n")
        private val NUMBER_LIKE = Regex("""[-+]?(\.?[0-9][0-9_.]*([eE][-+]?[0-9]+)?|\.inf|\.nan|0x[0-9a-fA-F]+|0o[0-7]+)""", RegexOption.IGNORE_CASE)

        /** Plain when YAML reads it back as the same string; else double quoted, with JSON's escapes (valid in YAML). */
        private fun string(s: String): String {
            val plain = s.lowercase() !in RESERVED && !NUMBER_LIKE.matches(s) &&
                s.first() !in "-?:,[]{}#&*!|>'\"%@` " && s.last() != ' ' && s.last() != ':' &&
                ": " !in s && " #" !in s && s.none { it < ' ' || it == '\u007f' || it == '\u0085' || it == ' ' || it == ' ' }
            return if (plain) s else quoted(s)
        }
    }
}
