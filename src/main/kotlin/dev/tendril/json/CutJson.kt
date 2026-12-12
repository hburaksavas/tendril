package dev.tendril.json

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/**
 * Closes off JSON that stops part-way, such as the first 64 KB the recorder keeps of a large body, so it can still be
 * browsed: a cut string is closed, a member left without a value gets null, a half-written `tru` or `1.` is dropped,
 * a trailing comma is removed and the open objects and arrays are closed.
 */
internal object CutJson {

    /** The closed-off text and what it parses to. */
    class Closed(val text: String, val json: JsonElement)

    /** What [close] puts where the text was cut, when asked to mark it. */
    const val MARK = "… cut off here"

    private enum class Expect { FIRST_KEY, KEY, COLON, VALUE_AFTER_COLON, FIRST_VALUE, VALUE_AFTER_COMMA, COMMA_OR_END }

    private val NUMBER = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][-+]?[0-9]+)?""")
    private val CUT_UNICODE_ESCAPE = Regex("""\\u[0-9a-fA-F]{0,3}$""")

    /**
     * [text] closed off, or null when it is not cut-off JSON: when it is whole (nothing to close), when it does not
     * start with an object or an array, or when it goes wrong before its end. With [mark], the innermost open object
     * or array gets a last [MARK] entry to show where the text stopped.
     */
    fun close(text: String, mark: Boolean = false): Closed? {
        var i = text.indexOfFirst { !it.isWhitespace() }
        if (i < 0 || text[i] !in "{[") return null

        val open = ArrayList<Char>()
        val expect = ArrayList<Expect>()
        var lastComma = -1
        var stringStart = -1
        var stringIsKey = false
        var literalStart = -1

        fun valueDone() {
            if (expect.isNotEmpty()) expect[expect.lastIndex] = Expect.COMMA_OR_END
        }

        fun startValue(): Boolean {
            val top = expect.lastOrNull() ?: return false
            return top == Expect.VALUE_AFTER_COLON || top == Expect.FIRST_VALUE || top == Expect.VALUE_AFTER_COMMA
        }

        scan@ while (i < text.length) {
            val c = text[i]
            if (c.isWhitespace()) { i++; continue }
            val top = expect.lastOrNull()
            when {
                c == '{' || c == '[' -> {
                    if (open.isNotEmpty() && !startValue()) return null
                    open.add(c)
                    expect.add(if (c == '{') Expect.FIRST_KEY else Expect.FIRST_VALUE)
                    i++
                }
                c == '}' || c == ']' -> {
                    val opener = open.lastOrNull() ?: return null
                    if ((c == '}') != (opener == '{')) return null
                    if (top != Expect.COMMA_OR_END && top != Expect.FIRST_KEY && top != Expect.FIRST_VALUE) return null
                    open.removeAt(open.lastIndex)
                    expect.removeAt(expect.lastIndex)
                    if (open.isEmpty()) return null // the root closed: whole JSON, or something after it
                    valueDone()
                    i++
                }
                c == ',' -> {
                    if (top != Expect.COMMA_OR_END) return null
                    expect[expect.lastIndex] = if (open.last() == '{') Expect.KEY else Expect.VALUE_AFTER_COMMA
                    lastComma = i
                    i++
                }
                c == ':' -> {
                    if (top != Expect.COLON) return null
                    expect[expect.lastIndex] = Expect.VALUE_AFTER_COLON
                    i++
                }
                c == '"' -> {
                    stringIsKey = top == Expect.FIRST_KEY || top == Expect.KEY
                    if (!stringIsKey && !startValue()) return null
                    stringStart = i
                    i++
                    while (i < text.length && text[i] != '"') i += if (text[i] == '\\') 2 else 1
                    if (i >= text.length) break@scan // cut inside the string
                    stringStart = -1
                    if (stringIsKey) expect[expect.lastIndex] = Expect.COLON else valueDone()
                    i++
                }
                else -> {
                    if (!startValue()) return null
                    literalStart = i
                    while (i < text.length && (text[i].isLetterOrDigit() || text[i] in "+-.")) i++
                    if (i >= text.length) break@scan // cut inside the number or word
                    val literal = text.substring(literalStart, i)
                    if (literal != "true" && literal != "false" && literal != "null" && !NUMBER.matches(literal)) return null
                    literalStart = -1
                    valueDone()
                }
            }
        }
        if (open.isEmpty()) return null

        var kept: String
        var suffix = ""
        when {
            stringStart >= 0 -> {
                var inside = text.substring(stringStart + 1).replace(CUT_UNICODE_ESCAPE, "")
                if (inside.takeLastWhile { it == '\\' }.length % 2 == 1) inside = inside.dropLast(1)
                kept = text.substring(0, stringStart) + '"' + inside + '"'
                if (stringIsKey) suffix = ": null"
                valueDone()
            }
            literalStart >= 0 -> {
                val literal = text.substring(literalStart)
                if (NUMBER.matches(literal)) {
                    kept = text
                    valueDone()
                } else {
                    kept = text.substring(0, literalStart).trimEnd()
                }
            }
            else -> kept = text.trimEnd()
        }
        when (expect.last()) {
            Expect.COLON -> { suffix = ": null"; valueDone() }
            Expect.VALUE_AFTER_COLON -> { suffix = "null"; valueDone() }
            Expect.KEY, Expect.VALUE_AFTER_COMMA -> { kept = kept.substring(0, lastComma); valueDone() }
            else -> {}
        }

        val closing = StringBuilder(kept).append(suffix)
        if (mark) {
            val empty = expect.last() != Expect.COMMA_OR_END
            val markText = JsonPrimitive(MARK).toString()
            if (!empty) closing.append(", ")
            closing.append(if (open.last() == '{') "\"…\": $markText" else markText)
        }
        for (opener in open.asReversed()) closing.append(if (opener == '{') '}' else ']')
        val closed = closing.toString()
        val json = runCatching { JsonParser.parseString(closed) }.getOrNull() ?: return null
        return Closed(closed, json)
    }
}
