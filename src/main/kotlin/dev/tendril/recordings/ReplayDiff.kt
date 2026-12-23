package dev.tendril.recordings

import com.google.gson.JsonElement
import com.google.gson.JsonParser

/** JSON Pointer paths only. A masked value in the recording matches any present value. */
internal class ReplayDiff private constructor() {
    private val changes = mutableListOf<String>()
    private var count = 0
    val same get() = count == 0

    fun summary() = buildString {
        appendLine("JSON changes ($count)")
        changes.forEach { appendLine(it) }
        if (count > changes.size) appendLine("… and ${count - changes.size} more")
    }

    private fun visit(a: JsonElement?, b: JsonElement?, path: String, depth: Int) {
        require(depth <= 128)
        val change = when {
            a == null -> "Added"
            b == null -> "Removed"
            a.isJsonPrimitive && a.asString == "***" -> return
            a.isJsonObject && b.isJsonObject -> {
                val left = a.asJsonObject
                val right = b.asJsonObject
                for (key in left.keySet() + right.keySet()) {
                    val escaped = key.replace("~", "~0").replace("/", "~1")
                    visit(left.get(key), right.get(key), "$path/$escaped", depth + 1)
                }
                return
            }
            a.isJsonArray && b.isJsonArray -> {
                val left = a.asJsonArray
                val right = b.asJsonArray
                for (i in 0 until maxOf(left.size(), right.size())) {
                    visit(if (i < left.size()) left[i] else null, if (i < right.size()) right[i] else null, "$path/$i", depth + 1)
                }
                return
            }
            a.isJsonNull && b.isJsonNull -> return
            a.isJsonPrimitive && b.isJsonPrimitive && a.toString() == b.toString() -> return
            else -> "Changed"
        }
        count++
        if (changes.size < 20) changes.add("$change  " + path.ifEmpty { "(root)" }.replace('\n', ' ').replace('\r', ' '))
    }

    companion object {
        fun compare(before: String, after: String): ReplayDiff? {
            if (listOf(before, after).any { it.trimStart().firstOrNull() !in listOf('{', '[') }) return null
            return runCatching {
                ReplayDiff().apply { visit(JsonParser.parseString(before), JsonParser.parseString(after), "", 0) }
            }.getOrNull()
        }
    }
}
