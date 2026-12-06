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

data class ColumnInfo(
    val name: String,
    val type: String?,
    val nullable: Boolean,
    val primaryKey: Boolean,
    /** `table.column` this column refers to (a foreign key), or null. */
    val references: String?,
)

data class IndexInfo(val name: String, val columns: String, val unique: Boolean)

data class TableDetails(val columns: List<ColumnInfo>, val indexes: List<IndexInfo>)

data class RedisKey(val key: String, val type: String, val ttl: Long)

/** Keys found by a search; [total] is the number of keys in the database, -1 when unknown. */
data class RedisKeys(val keys: List<RedisKey>, val truncated: Boolean, val total: Long = -1)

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
    /** Bytes the key takes in Redis (`MEMORY USAGE`), null when unknown. */
    val memory: Long? = null,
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
        val columns = rows(o.getAsJsonArray("columns")).mapNotNull { r ->
            ColumnInfo(
                name = r.getOrNull(0) ?: return@mapNotNull null,
                type = r.getOrNull(1),
                nullable = r.getOrNull(2) != "not null",
                primaryKey = r.getOrNull(3) == "primary key",
                references = r.getOrNull(4)?.takeIf { it.isNotEmpty() },
            )
        }
        val indexes = rows(o.getAsJsonArray("indexes")).mapNotNull { r ->
            IndexInfo(r.getOrNull(0) ?: return@mapNotNull null, r.getOrNull(1).orEmpty(), r.getOrNull(2) == "unique")
        }
        return TableDetails(columns, indexes)
    }

    fun keys(json: String): RedisKeys {
        val o = JsonParser.parseString(json).asJsonObject
        val keys = rows(o.getAsJsonArray("keys")).mapNotNull { r ->
            RedisKey(r.getOrNull(0) ?: return@mapNotNull null, r.getOrNull(1) ?: "none", r.getOrNull(2)?.toLongOrNull() ?: -1)
        }
        return RedisKeys(keys, o.get("truncated")?.asBoolean ?: false, o.get("total")?.asLong ?: -1)
    }

    /** `{"count":3,"capped":false}` or `{"deleted":3,...}`: the number. */
    fun count(json: String, field: String): Pair<Long, Boolean> {
        val o = JsonParser.parseString(json).asJsonObject
        return (o.get(field)?.asLong ?: 0) to (o.get("capped")?.asBoolean ?: false)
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
            memory = o.get("memory")?.asLong?.takeIf { it >= 0 },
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

    fun redisKeys(project: Project, pattern: String): Result<RedisKeys> =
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

    /** A new key of [type] with its first value; [field] for a hash, [score] for a sorted set. */
    fun redisCreate(project: Project, type: String, key: String, value: String, field: String?, score: String?, ttl: Long): Result<RedisValue> =
        call(project, "/redis", listOfNotNull(
            "op" to "create", "type" to type, "key" to key, "value" to value, "ttl" to ttl.toString(),
            field?.let { "field" to it }, score?.let { "score" to it },
        )).map(AppDataJson::value)

    /** Adds an item to a list (at its end), a set, or a sorted set with [score]. */
    fun redisAdd(project: Project, key: String, value: String, score: String?): Result<RedisValue> =
        call(project, "/redis", listOfNotNull("op" to "add", "key" to key, "value" to value, score?.let { "score" to it }))
            .map(AppDataJson::value)

    fun redisListSet(project: Project, key: String, index: Long, value: String): Result<RedisValue> =
        call(project, "/redis", listOf("op" to "lset", "key" to key, "index" to index.toString(), "value" to value)).map(AppDataJson::value)

    /** Removes the list item at [index], or the set or sorted set member [value]. */
    fun redisRemove(project: Project, key: String, index: Long?, value: String?): Result<RedisValue> =
        call(project, "/redis", listOfNotNull("op" to "remove", "key" to key, index?.let { "index" to it.toString() }, value?.let { "value" to it }))
            .map(AppDataJson::value)

    /** How many keys match [pattern], and whether counting stopped at the limit. */
    fun redisCount(project: Project, pattern: String): Result<Pair<Long, Boolean>> =
        call(project, "/redis", listOf("op" to "count", "pattern" to pattern)).map { AppDataJson.count(it, "count") }

    fun redisDeleteMatching(project: Project, pattern: String): Result<Pair<Long, Boolean>> =
        call(project, "/redis", listOf("op" to "delpattern", "pattern" to pattern)).map { AppDataJson.count(it, "deleted") }
}

/** Rows of a result as text for the clipboard: CSV, TSV, JSON or SQL INSERT statements. */
internal object ResultExport {
    fun csv(columns: List<String>, rows: List<List<String?>>): String =
        (listOf(columns) + rows).joinToString("\r\n") { row -> row.joinToString(",") { csvCell(it) } }

    private fun csvCell(value: String?): String = when {
        value == null -> ""
        value.any { it == ',' || it == '"' || it == '\n' || it == '\r' } || value != value.trim() -> "\"" + value.replace("\"", "\"\"") + "\""
        else -> value
    }

    /** Tab-separated, as spreadsheets paste it; tabs and line breaks inside a value become spaces. */
    fun tsv(columns: List<String>?, rows: List<List<String?>>): String =
        (listOfNotNull(columns) + rows).joinToString("\n") { row ->
            row.joinToString("\t") { it?.replace(Regex("[\t\r\n]"), " ") ?: "" }
        }

    /** An array of objects, column name to value; numbers and booleans stay unquoted, NULL is null. */
    fun json(columns: List<String>, rows: List<List<String?>>): String {
        val array = JsonArray()
        for (row in rows) {
            val o = JsonObject()
            columns.forEachIndexed { i, c -> o.add(c, jsonValue(row.getOrNull(i))) }
            array.add(o)
        }
        return com.google.gson.GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create().toJson(array)
    }

    private fun jsonValue(value: String?): JsonElement = when {
        value == null -> com.google.gson.JsonNull.INSTANCE
        value == "true" || value == "false" -> com.google.gson.JsonPrimitive(value.toBoolean())
        NUMBER.matches(value) -> com.google.gson.JsonPrimitive(java.math.BigDecimal(value))
        else -> com.google.gson.JsonPrimitive(value)
    }

    /** One `INSERT INTO table (...) VALUES (...);` per row; numbers unquoted, quotes doubled. */
    fun inserts(table: String, columns: List<String>, rows: List<List<String?>>): String =
        rows.joinToString("\n") { row ->
            "INSERT INTO $table (${columns.joinToString(", ")}) VALUES (${row.joinToString(", ") { sqlLiteral(it) }});"
        }

    fun sqlLiteral(value: String?): String = when {
        value == null -> "NULL"
        NUMBER.matches(value) -> value
        else -> "'" + value.replace("'", "''") + "'"
    }

    private val NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?""")

    /** The table a `select ... from <table>` reads, for INSERT statements; null for joins and anything else. */
    fun tableOf(sql: String): String? {
        val match = Regex("""(?is)^\s*select\b.*?\bfrom\s+([\w.$"`\[\]]+)\s*(?:(?:as\s+)?\w+\s*)?(?:where\b.*|order\b.*|limit\b.*|fetch\b.*|offset\b.*)?;?\s*$""")
            .find(sql) ?: return null
        return match.groupValues[1].takeIf { !Regex("""(?i)\bjoin\b""").containsMatchIn(sql) }
    }

    /** [text] indented when it is a JSON object or array, else null. */
    fun prettyJson(text: String): String? {
        val t = text.trim()
        if (!(t.startsWith("{") && t.endsWith("}")) && !(t.startsWith("[") && t.endsWith("]"))) return null
        return try {
            val element = JsonParser.parseString(t)
            com.google.gson.GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create().toJson(element)
        } catch (e: Exception) {
            null
        }
    }

    /** [text] on one line when it is JSON (for saving an indented value back as it was), else null. */
    fun compactJson(text: String): String? = try {
        val element = JsonParser.parseString(text.trim())
        if (element.isJsonObject || element.isJsonArray) com.google.gson.GsonBuilder().serializeNulls().disableHtmlEscaping().create().toJson(element) else null
    } catch (e: Exception) {
        null
    }
}
