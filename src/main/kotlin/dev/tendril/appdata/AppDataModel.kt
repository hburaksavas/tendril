package dev.tendril.appdata

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import dev.tendril.recordings.RecorderServer

/** Rows a query or a Redis read answered with. */
data class ResultTable(
    val columns: List<String>,
    val rows: List<List<String?>>,
    val truncated: Boolean = false,
    val updateCount: Long? = null,
    val millis: Long? = null,
) {
    /** "2 rows in 8 ms", "first 500 rows (more not shown)", "3 rows changed". */
    fun summary(): String {
        val time = millis?.let { " in $it ms" }.orEmpty()
        updateCount?.let { return "$it row${if (it == 1L) "" else "s"} changed$time" }
        val count = rows.size
        return if (truncated) "First $count rows$time (more not shown)" else "$count row${if (count == 1) "" else "s"}$time"
    }
}

data class TableRef(val schema: String?, val name: String, val type: String) {
    val isView: Boolean get() = type.contains("VIEW", ignoreCase = true)
}

data class Schema(val dataSources: List<String>, val product: String?, val tables: List<TableRef>)

data class TableDetails(val columns: List<List<String?>>, val indexes: List<List<String?>>)

data class RedisKey(val key: String, val type: String, val ttl: Long)

data class RedisValue(
    val key: String,
    val type: String,
    val ttl: Long,
    /** A string value; null for the other types. */
    val value: String?,
    /** Saving [value] (or a hash value) back as text gives the same bytes. */
    val editable: Boolean,
    /** The serializer that read a binary value, or "hex". */
    val decodedBy: String?,
    /** Hash, list, set or sorted set members. */
    val table: ResultTable?,
    val size: Long?,
)

/** Parses what the recorder's data endpoints answer. */
internal object AppDataJson {
    fun table(json: String): ResultTable = table(JsonParser.parseString(json).asJsonObject)

    private fun table(o: JsonObject) = ResultTable(
        columns = o.getAsJsonArray("columns")?.map { it.asString }.orEmpty(),
        rows = rows(o.getAsJsonArray("rows")),
        truncated = o.get("truncated")?.asBoolean ?: false,
        updateCount = o.get("updateCount")?.asLong,
        millis = o.get("millis")?.asLong,
    )

    private fun rows(array: JsonArray?): List<List<String?>> =
        array?.map { row -> row.asJsonArray.map { text(it) } }.orEmpty()

    private fun text(e: JsonElement?): String? = if (e == null || e.isJsonNull) null else e.asString

    fun schema(json: String): Schema {
        val o = JsonParser.parseString(json).asJsonObject
        return Schema(
            dataSources = o.getAsJsonArray("dataSources")?.map { it.asString }.orEmpty(),
            product = o.get("product")?.asString,
            tables = rows(o.getAsJsonArray("tables")).mapNotNull { r ->
                TableRef(r.getOrNull(0), r.getOrNull(1) ?: return@mapNotNull null, r.getOrNull(2) ?: "TABLE")
            },
        )
    }

    fun details(json: String): TableDetails {
        val o = JsonParser.parseString(json).asJsonObject
        return TableDetails(rows(o.getAsJsonArray("columns")), rows(o.getAsJsonArray("indexes")))
    }

    fun keys(json: String): Pair<List<RedisKey>, Boolean> {
        val o = JsonParser.parseString(json).asJsonObject
        val keys = rows(o.getAsJsonArray("keys")).mapNotNull { r ->
            RedisKey(r.getOrNull(0) ?: return@mapNotNull null, r.getOrNull(1) ?: "none", r.getOrNull(2)?.toLongOrNull() ?: -1)
        }
        return keys to (o.get("truncated")?.asBoolean ?: false)
    }

    fun value(json: String): RedisValue {
        val o = JsonParser.parseString(json).asJsonObject
        return RedisValue(
            key = o.get("key")?.asString.orEmpty(),
            type = o.get("type")?.asString ?: "none",
            ttl = o.get("ttl")?.asLong ?: -1,
            value = text(o.get("value")),
            editable = o.get("editable")?.asBoolean ?: false,
            decodedBy = text(o.get("decodedBy")),
            table = if (o.has("rows")) table(o) else null,
            size = o.get("size")?.asLong,
        )
    }
}

/**
 * Parameters of a statement, in order of first use: `:name` and `?1` in JPQL, `:name` and `?` in SQL (a plain `?` is
 * named by its position). Quotes and comments are skipped; `::type` (a PostgreSQL cast) is not a parameter.
 */
internal object QueryParameters {
    fun of(text: String): List<String> {
        val names = LinkedHashSet<String>()
        var positional = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '\'' || c == '"' || c == '`' -> {
                    val end = text.indexOf(c, i + 1)
                    i = if (end < 0) text.length else end + 1
                    continue
                }
                text.startsWith("--", i) -> {
                    val end = text.indexOf('\n', i)
                    i = if (end < 0) text.length else end
                    continue
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                    continue
                }
                text.startsWith("::", i) -> i += 2
                c == ':' && i + 1 < text.length && Character.isJavaIdentifierStart(text[i + 1]) &&
                    (i == 0 || !text[i - 1].isLetterOrDigit()) -> {
                    var end = i + 1
                    while (end < text.length && Character.isJavaIdentifierPart(text[end])) end++
                    names += text.substring(i + 1, end)
                    i = end
                }
                c == '?' -> {
                    var end = i + 1
                    while (end < text.length && text[end].isDigit()) end++
                    names += if (end > i + 1) text.substring(i + 1, end) else (++positional).toString()
                    i = end
                }
                else -> i++
            }
        }
        return names.toList()
    }

    /** How a parameter is written in the statement, for labels: `:id`, `?1`. */
    fun label(name: String) = if (name.all(Char::isDigit)) "?$name" else ":$name"

    private val READ = setOf("select", "with", "show", "explain", "values", "describe", "desc", "table")

    /** The first word of the statement, after comments and parentheses, lower case. */
    fun firstWord(text: String): String {
        var s = text.trim()
        while (true) {
            s = when {
                s.startsWith("--") -> s.substringAfter('\n', "").trim()
                s.startsWith("/*") -> s.substringAfter("*/", "").trim()
                s.startsWith("(") -> s.substring(1).trim()
                else -> break
            }
        }
        return s.takeWhile { it.isLetter() }.lowercase()
    }

    /** True for a statement that changes data (what the console asks about before it runs). */
    fun isWrite(text: String) = firstWord(text).let { it.isNotEmpty() && it !in READ }
}

/** Calls to the running application's data endpoints. Every function blocks: call off the EDT. */
internal object AppDataClient {
    private fun call(project: Project, path: String, form: List<Pair<String, String>>): Result<String> =
        RecorderServer.getInstance().call(project, path, form)

    private fun params(values: Map<String, String>) = values.map { (name, value) -> "p.$name" to value }

    fun sql(project: Project, sql: String, params: Map<String, String>, write: Boolean, dataSource: String?, maxRows: Int): Result<ResultTable> =
        call(project, "/sql", listOf("sql" to sql, "write" to write.toString(), "maxRows" to maxRows.toString(), "dataSource" to dataSource.orEmpty()) + params(params))
            .map(AppDataJson::table)

    fun jpql(project: Project, jpql: String, params: Map<String, String>, write: Boolean, maxRows: Int): Result<ResultTable> =
        call(project, "/jpql", listOf("jpql" to jpql, "write" to write.toString(), "maxRows" to maxRows.toString()) + params(params))
            .map(AppDataJson::table)

    fun schema(project: Project, dataSource: String?): Result<Schema> =
        call(project, "/schema", listOf("dataSource" to dataSource.orEmpty())).map(AppDataJson::schema)

    fun table(project: Project, dataSource: String?, table: TableRef): Result<TableDetails> =
        call(project, "/schema", listOf("dataSource" to dataSource.orEmpty(), "table" to table.name, "schema" to table.schema.orEmpty()))
            .map(AppDataJson::details)

    fun redisKeys(project: Project, pattern: String): Result<Pair<List<RedisKey>, Boolean>> =
        call(project, "/redis", listOf("op" to "scan", "pattern" to pattern)).map(AppDataJson::keys)

    fun redisGet(project: Project, key: String): Result<RedisValue> =
        call(project, "/redis", listOf("op" to "get", "key" to key)).map(AppDataJson::value)

    fun redisSet(project: Project, key: String, value: String): Result<RedisValue> =
        call(project, "/redis", listOf("op" to "set", "key" to key, "value" to value)).mapCatching { redisGet(project, key).getOrThrow() }

    fun redisHashSet(project: Project, key: String, field: String, value: String): Result<RedisValue> =
        call(project, "/redis", listOf("op" to "hset", "key" to key, "field" to field, "value" to value)).map(AppDataJson::value)

    fun redisHashDelete(project: Project, key: String, field: String): Result<RedisValue> =
        call(project, "/redis", listOf("op" to "hdel", "key" to key, "field" to field)).map(AppDataJson::value)

    fun redisExpire(project: Project, key: String, seconds: Long): Result<RedisValue> =
        call(project, "/redis", listOf("op" to "expire", "key" to key, "ttl" to seconds.toString())).map(AppDataJson::value)

    fun redisDelete(project: Project, key: String): Result<Unit> =
        call(project, "/redis", listOf("op" to "del", "key" to key)).map { }
}
