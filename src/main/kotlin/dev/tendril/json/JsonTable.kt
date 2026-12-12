package dev.tendril.json

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.tendril.appdata.ResultTable

/**
 * A JSON array as rows and columns: one row per element, one column per field. Nested objects are spread into
 * `address.city` columns (up to [MAX_DEPTH] levels); arrays and deeper objects stay in one cell as JSON. An array of
 * plain values gets a single `value` column.
 */
object JsonTable {
    const val MAX_ROWS = 10_000
    private const val MAX_DEPTH = 3
    private val COMPACT = GsonBuilder().serializeNulls().disableHtmlEscaping().create()

    /** The table of [json] when it is an array (or an object holding exactly one array); null otherwise. */
    fun of(json: JsonElement): ResultTable? {
        val array = when {
            json.isJsonArray -> json.asJsonArray
            json.isJsonObject -> json.asJsonObject.entrySet().map { it.value }.filter { it.isJsonArray }.singleOrNull()?.asJsonArray
            else -> null
        } ?: return null
        return table(array)
    }

    fun of(text: String): ResultTable? = runCatching { JsonParser.parseString(text) }.getOrNull()?.let(::of)

    private fun table(array: JsonArray): ResultTable {
        val elements = array.take(MAX_ROWS)
        val objects = elements.isNotEmpty() && elements.all { it.isJsonObject || it.isJsonNull }
        if (!objects) {
            return ResultTable(listOf("value"), elements.map { listOf(cell(it)) }, truncated = array.size() > MAX_ROWS)
        }
        val columns = LinkedHashSet<String>()
        val rows = elements.map { element ->
            val row = LinkedHashMap<String, String?>()
            if (element.isJsonObject) flatten(element.asJsonObject, "", 1, row)
            columns.addAll(row.keys)
            row
        }
        val order = columns.toList()
        return ResultTable(order, rows.map { row -> order.map { row[it] } }, truncated = array.size() > MAX_ROWS)
    }

    private fun flatten(obj: JsonObject, prefix: String, depth: Int, into: MutableMap<String, String?>) {
        for ((key, value) in obj.entrySet()) {
            val name = prefix + key
            if (value.isJsonObject && depth < MAX_DEPTH && value.asJsonObject.size() > 0) flatten(value.asJsonObject, "$name.", depth + 1, into)
            else into[name] = cell(value)
        }
    }

    /** Text as it is, numbers and booleans as written, null as NULL, arrays and objects as one-line JSON. */
    private fun cell(value: JsonElement): String? = when {
        value.isJsonNull -> null
        value.isJsonPrimitive -> value.asJsonPrimitive.let { if (it.isString) it.asString else it.toString() }
        else -> COMPACT.toJson(value)
    }

    /**
     * The array [offset] is in, as text: the innermost `[` … `]` around it, strings skipped so that a bracket in
     * a string does not count; null when the offset is in no array.
     */
    fun arrayAt(text: CharSequence, offset: Int): String? {
        val open = ArrayDeque<Pair<Char, Int>>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when (c) {
                '"' -> {
                    i++
                    while (i < text.length && text[i] != '"') {
                        if (text[i] == '\\') i++
                        i++
                    }
                }
                '[', '{' -> open.addLast(c to i)
                ']', '}' -> {
                    val start = open.removeLastOrNull() ?: return null
                    // the first array that closes around the offset is the innermost one: those closing earlier end
                    // before it, those opened after it start after it
                    if (c == ']' && start.first == '[' && start.second <= offset && offset <= i) {
                        return text.subSequence(start.second, i + 1).toString()
                    }
                }
            }
            i++
        }
        return null
    }
}
