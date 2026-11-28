package dev.tendril.openapi

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive

/** An OpenAPI 3 document, read just far enough to list and send its operations. */
class OpenApiDoc(
    val title: String,
    val version: String,
    val servers: List<String>,
    val operations: List<ApiOperation>,
    internal val root: JsonObject,
) {
    /** Follows `$ref`s inside this document (`#/components/schemas/Order`); null for an unknown or external one. */
    fun resolve(element: JsonElement?): JsonObject? {
        var current = element as? JsonObject ?: return null
        repeat(MAX_REF_HOPS) {
            val ref = current.str("\$ref") ?: return current
            current = pointer(ref) ?: return null
        }
        return null
    }

    /** `Order` for `#/components/schemas/Order`. */
    fun refName(element: JsonElement?): String? =
        (element as? JsonObject)?.str("\$ref")?.substringAfterLast('/')

    private fun pointer(ref: String): JsonObject? {
        if (!ref.startsWith("#/")) return null
        var node: JsonElement = root
        for (raw in ref.removePrefix("#/").split('/')) {
            val key = raw.replace("~1", "/").replace("~0", "~")
            node = (node as? JsonObject)?.get(key) ?: return null
        }
        return node as? JsonObject
    }

    private companion object {
        const val MAX_REF_HOPS = 16
    }
}

class ApiOperation(
    val method: String,
    val path: String,
    val tags: List<String>,
    val operationId: String?,
    val summary: String?,
    val description: String?,
    val deprecated: Boolean,
    val parameters: List<ApiParameter>,
    val requestBody: ApiBody?,
    val responses: List<ApiResponse>,
) {
    val title: String get() = summary?.takeIf { it.isNotBlank() } ?: operationId ?: "$method $path"
}

/** [location] is `path`, `query`, `header` or `cookie`. */
class ApiParameter(
    val name: String,
    val location: String,
    val required: Boolean,
    val description: String?,
    val schema: JsonElement?,
)

class ApiBody(val contentType: String, val required: Boolean, val description: String?, val schema: JsonElement?)

class ApiResponse(val status: String, val description: String?, val contentType: String?, val schema: JsonElement?)

/** Reads OpenAPI 3 JSON (YAML goes through [OpenApiYaml] first). Swagger 2 documents are refused. */
object OpenApiParser {
    private val METHODS = listOf("get", "put", "post", "delete", "options", "head", "patch", "trace")

    class Failure(message: String) : Exception(message)

    fun parseJson(text: String): OpenApiDoc {
        val root = try {
            JsonParser.parseString(text)
        } catch (e: Exception) {
            throw Failure("Not JSON: ${e.message?.substringBefore('\n')}")
        }
        return parse(root)
    }

    fun parse(root: JsonElement): OpenApiDoc {
        val doc = root as? JsonObject ?: throw Failure("Not an OpenAPI document")
        if (doc.has("swagger")) throw Failure("Swagger ${doc.str("swagger")} documents are not supported; OpenAPI 3 is")
        val openapi = doc.str("openapi") ?: throw Failure("Not an OpenAPI document: there is no `openapi` field")
        if (!openapi.startsWith("3")) throw Failure("OpenAPI $openapi is not supported; OpenAPI 3 is")

        val info = doc.obj("info")
        val servers = doc.arr("servers").mapNotNull { (it as? JsonObject)?.str("url") }
        val shell = OpenApiDoc(info?.str("title") ?: "API", info?.str("version").orEmpty(), servers, emptyList(), doc)

        val operations = mutableListOf<ApiOperation>()
        for ((path, item) in doc.obj("paths")?.entrySet().orEmpty()) {
            val pathItem = shell.resolve(item) ?: continue
            val shared = pathItem.arr("parameters").mapNotNull { parameter(shell, it) }
            for (method in METHODS) {
                val op = pathItem.obj(method) ?: continue
                val own = op.arr("parameters").mapNotNull { parameter(shell, it) }
                val parameters = (own + shared.filter { s -> own.none { it.name == s.name && it.location == s.location } })
                operations += ApiOperation(
                    method.uppercase(), path,
                    op.arr("tags").mapNotNull { it.asStringOrNull() },
                    op.str("operationId"), op.str("summary"), op.str("description"),
                    op.get("deprecated")?.asBooleanOrNull() == true,
                    parameters,
                    body(shell, op.get("requestBody")),
                    op.obj("responses")?.entrySet().orEmpty().map { (status, r) -> response(shell, status, r) },
                )
            }
        }
        return OpenApiDoc(shell.title, shell.version, servers, operations, doc)
    }

    private fun parameter(doc: OpenApiDoc, element: JsonElement): ApiParameter? {
        val p = doc.resolve(element) ?: return null
        val name = p.str("name") ?: return null
        val location = p.str("in") ?: return null
        return ApiParameter(name, location, p.get("required")?.asBooleanOrNull() == true || location == "path", p.str("description"), p.get("schema"))
    }

    private fun body(doc: OpenApiDoc, element: JsonElement?): ApiBody? {
        val b = doc.resolve(element) ?: return null
        val (type, media) = preferredMedia(b.obj("content")) ?: return ApiBody("application/json", false, b.str("description"), null)
        return ApiBody(type, b.get("required")?.asBooleanOrNull() == true, b.str("description"), media.get("schema"))
    }

    private fun response(doc: OpenApiDoc, status: String, element: JsonElement): ApiResponse {
        val r = doc.resolve(element)
        val media = preferredMedia(r?.obj("content"))
        return ApiResponse(status, r?.str("description"), media?.first, media?.second?.get("schema"))
    }

    /** JSON first, then whatever comes first. */
    private fun preferredMedia(content: JsonObject?): Pair<String, JsonObject>? {
        val entries = content?.entrySet()?.mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }.orEmpty()
        return entries.firstOrNull { it.first.contains("json") } ?: entries.firstOrNull()
    }
}

/** A sample value for a schema: its `example`, else one built from its type (one element per array). */
object SchemaSamples {
    private const val MAX_DEPTH = 6

    fun of(doc: OpenApiDoc, schema: JsonElement?): JsonElement? = schema?.let { value(doc, it, 0, mutableSetOf()) }

    private fun value(doc: OpenApiDoc, element: JsonElement, depth: Int, seen: MutableSet<String>): JsonElement {
        val ref = doc.refName(element)
        if (ref != null && !seen.add(ref)) return JsonObject() // a cycle: Order.parent -> Order
        try {
            val s = doc.resolve(element) ?: return JsonNull.INSTANCE
            s.get("example")?.let { return it }
            s.arr("examples").firstOrNull()?.let { return it }
            s.get("default")?.let { return it }
            s.arr("enum").firstOrNull()?.let { return it }
            if (depth > MAX_DEPTH) return JsonNull.INSTANCE

            s.arr("allOf").takeIf { it.size() > 0 }?.let { parts ->
                val merged = JsonObject()
                for (part in parts) (value(doc, part, depth + 1, seen) as? JsonObject)?.entrySet()?.forEach { (k, v) -> merged.add(k, v) }
                return merged
            }
            (s.arr("oneOf").firstOrNull() ?: s.arr("anyOf").firstOrNull())?.let { return value(doc, it, depth + 1, seen) }

            return when (typeOf(s)) {
                "object" -> JsonObject().apply {
                    s.obj("properties")?.entrySet()?.forEach { (name, prop) -> add(name, value(doc, prop, depth + 1, seen)) }
                    if (size() == 0) s.get("additionalProperties")?.takeIf { it is JsonObject }?.let { add("key", value(doc, it, depth + 1, seen)) }
                }
                "array" -> JsonArray().apply { s.get("items")?.let { add(value(doc, it, depth + 1, seen)) } }
                "string" -> JsonPrimitive(stringSample(s.str("format")))
                "integer" -> JsonPrimitive(0)
                "number" -> JsonPrimitive(0.0)
                "boolean" -> JsonPrimitive(true)
                else -> JsonNull.INSTANCE
            }
        } finally {
            if (ref != null) seen.remove(ref)
        }
    }

    /** `type` may be a list in OpenAPI 3.1 (`["string", "null"]`); a schema with properties is an object. */
    fun typeOf(s: JsonObject): String? {
        val type = s.get("type")
        val name = when {
            type is JsonArray -> type.mapNotNull { it.asStringOrNull() }.firstOrNull { it != "null" }
            else -> type?.asStringOrNull()
        }
        return name ?: when {
            s.has("properties") -> "object"
            s.has("items") -> "array"
            else -> null
        }
    }

    private fun stringSample(format: String?) = when (format) {
        "date" -> "2026-01-31"
        "date-time" -> "2026-01-31T12:00:00Z"
        "uuid" -> "3fa85f64-5717-4562-b3fc-2c963f66afa6"
        "email" -> "user@example.com"
        "uri", "url" -> "https://example.com"
        else -> "string"
    }
}

internal fun JsonObject.str(key: String): String? = get(key)?.asStringOrNull()
internal fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray()
internal fun JsonElement.asStringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { !it.isJsonNull }?.asString
internal fun JsonElement.asBooleanOrNull(): Boolean? = (this as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean
