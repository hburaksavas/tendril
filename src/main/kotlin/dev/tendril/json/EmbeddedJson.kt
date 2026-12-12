package dev.tendril.json

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.HexFormat

/**
 * JSON that is not JSON at first sight: held in a string (`"payload": "{\"id\":1}"`, a body sent as a JSON string),
 * or bytes shown as Base64 (a recorded message) or hex (`0x7b22…`, a `bytea` / `BLOB` cell, a Redis value).
 */
object EmbeddedJson {

    /** How the JSON was found: what [encode] has to do to put an edited version back. */
    enum class Wrapping { NONE, STRING, BASE64, HEX }

    class Found(val json: JsonElement, val wrapping: Wrapping) {
        val pretty: String get() = PRETTY.toJson(json)
    }

    private val PRETTY = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()
    private val COMPACT = GsonBuilder().serializeNulls().disableHtmlEscaping().create()

    /** The JSON object or array [text] holds, decoding Base64, hex and JSON strings (also one inside another); null when none. */
    fun decode(text: String): Found? {
        val t = text.trim()
        if (t.isEmpty()) return null
        parse(t)?.let { element ->
            if (element.isJsonObject || element.isJsonArray) return Found(element, Wrapping.NONE)
            // a body that is a JSON string holding JSON: sent with the JSON encoded twice
            if (element.isJsonPrimitive && element.asJsonPrimitive.isString) {
                return decode(element.asString)?.let { Found(it.json, Wrapping.STRING) }
            }
            return null
        }
        hex(t)?.let { bytes -> utf8(bytes)?.let { inner -> jsonOf(inner)?.let { return Found(it, Wrapping.HEX) } } }
        base64(t)?.let { bytes -> utf8(bytes)?.let { inner -> jsonOf(inner)?.let { return Found(it, Wrapping.BASE64) } } }
        return null
    }

    /** [json] put back the way [wrapping] says: one line, escaped for a JSON string, or as Base64 or hex bytes. */
    fun encode(json: JsonElement, wrapping: Wrapping): String {
        val compact = COMPACT.toJson(json)
        return when (wrapping) {
            Wrapping.NONE -> compact
            // what goes between the quotes of a JSON string
            Wrapping.STRING -> COMPACT.toJson(compact).let { it.substring(1, it.length - 1) }
            Wrapping.BASE64 -> Base64.getEncoder().encodeToString(compact.toByteArray(StandardCharsets.UTF_8))
            Wrapping.HEX -> "0x" + HexFormat.of().formatHex(compact.toByteArray(StandardCharsets.UTF_8))
        }
    }

    /** A JSON string literal in a text: [start]..[end] is what is between its quotes, [value] what it says. */
    class StringAt(val start: Int, val end: Int, val value: String)

    /**
     * The JSON string literal [offset] is in (or touches), read from the start of [text] so that a quote inside a
     * string is not taken for its end; null when [offset] is not in a string.
     */
    fun stringAt(text: CharSequence, offset: Int): StringAt? {
        var i = 0
        while (i < text.length) {
            if (text[i] != '"') {
                i++
                continue
            }
            val open = i
            i++
            while (i < text.length && text[i] != '"') {
                if (text[i] == '\\') i++
                i++
            }
            val close = i.coerceAtMost(text.length) // an unclosed string runs to the end
            if (offset in open..close) {
                // an unclosed string (a body cut off) is read as if it ended there
                val literal = text.subSequence(open, (close + 1).coerceAtMost(text.length)).toString()
                    .let { if (close >= text.length) "$it\"" else it }
                val value = runCatching { JsonParser.parseString(literal).asString }.getOrNull() ?: return null
                return StringAt(open + 1, close, value)
            }
            if (open > offset) return null
            i++
        }
        return null
    }

    /** The embedded JSON at [offset] of [text]: in the string the caret is in. */
    fun at(text: CharSequence, offset: Int): Pair<StringAt, Found>? {
        val string = stringAt(text, offset) ?: return null
        val found = decode(string.value) ?: return null
        // the JSON found in a string goes back into it escaped (Base64 or hex inside a string stay so)
        val wrapping = if (found.wrapping == Wrapping.NONE) Wrapping.STRING else found.wrapping
        return string to Found(found.json, wrapping)
    }

    /**
     * An object, an array or a string; Gson's parser also takes bare words for strings, which would make any text
     * (Base64 included) a "JSON string" of itself.
     */
    private fun parse(text: String): JsonElement? {
        if (text.first() !in "{[\"") return null
        return runCatching { JsonParser.parseString(text) }.getOrNull()?.takeUnless { it.isJsonNull }
    }

    private fun jsonOf(text: String): JsonElement? {
        val t = text.trim()
        if (!(t.startsWith("{") || t.startsWith("["))) return null
        return parse(t)?.takeIf { it.isJsonObject || it.isJsonArray }
    }

    private val HEX = Regex("""(?:0x|\\x)?([0-9a-fA-F]{2})+""")
    private val BASE64 = Regex("""[A-Za-z0-9+/\-_\s]+={0,2}""")

    private fun hex(text: String): ByteArray? {
        if (!HEX.matches(text)) return null
        val digits = text.removePrefix("0x").removePrefix("\\x")
        return runCatching { HexFormat.of().parseHex(digits) }.getOrNull()
    }

    private fun base64(text: String): ByteArray? {
        if (text.length < 8 || !BASE64.matches(text)) return null
        val compact = text.filterNot(Char::isWhitespace)
        return runCatching {
            if (compact.contains('-') || compact.contains('_')) Base64.getUrlDecoder().decode(compact)
            else Base64.getDecoder().decode(compact)
        }.getOrNull()
    }

    /** The bytes as UTF-8 text, or null when they are not (a binary value is not JSON). */
    private fun utf8(bytes: ByteArray): String? = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        null
    }
}
