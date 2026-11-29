package dev.tendril.openapi

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.tendril.calls.clientgen.DtoSpec
import dev.tendril.calls.clientgen.EndpointSpec
import dev.tendril.calls.clientgen.ParamSpec
import dev.tendril.calls.clientgen.TypeRef
import java.net.URI

/**
 * Operations of an OpenAPI document as Feign methods: their parameters (path, query, header), the body and the
 * response, with a DTO for every object schema they reach. What a method cannot carry (cookies, multipart, a
 * `oneOf`) is listed in the notes.
 */
object OpenApiClients {
    class Options(
        /**
         * Query parameters go into one object passed with `@SpringQueryMap` instead of one `@RequestParam` each, for
         * operations that have two or more.
         */
        val queryObject: Boolean = false,
        /** Every method takes an `Authorization` header (for a document with security schemes). */
        val authorization: Boolean = false,
    )

    class Result(val endpoints: List<EndpointSpec>, val dtos: List<DtoSpec>)

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue", "default",
        "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if", "implements", "import",
        "instanceof", "int", "interface", "long", "native", "new", "package", "private", "protected", "public", "return",
        "short", "static", "strictfp", "super", "switch", "synchronized", "this", "throw", "throws", "transient", "try",
        "void", "volatile", "while", "true", "false", "null", "record", "var", "yield", "fun", "val", "object", "when", "is", "in",
    )

    /** Headers Feign or the HTTP stack sets itself; a parameter for them would only get in the way. */
    private val SKIPPED_HEADERS = setOf("accept", "content-type", "content-length", "host", "connection", "authorization")

    /** The service name a new client gets: the Feign client that calls the address, or the document's title. */
    fun serviceName(source: ApiSource, doc: OpenApiDoc): String =
        source.clients.firstOrNull() ?: doc.title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "api" }

    /** The document's own base: the path of its first server (`/api` of `https://host/api`), empty if none. */
    fun basePath(doc: OpenApiDoc): String =
        doc.servers.firstOrNull()?.let { runCatching { URI.create(it).path }.getOrNull() }.orEmpty().trimEnd('/')

    /** Whether the document declares any way to authenticate: then an Authorization parameter is offered. */
    fun hasSecurity(doc: OpenApiDoc): Boolean =
        doc.root.getAsJsonObject("components")?.getAsJsonObject("securitySchemes")?.size()?.let { it > 0 } == true ||
            (doc.root.get("security") as? JsonArray)?.size()?.let { it > 0 } == true

    fun build(doc: OpenApiDoc, source: ApiSource, operations: List<ApiOperation>, options: Options): Result {
        val builder = Builder(doc)
        val service = serviceName(source, doc)
        val base = source.baseUrl ?: doc.servers.firstOrNull()
        val port = base?.let { runCatching { URI.create(it).port }.getOrNull() }?.takeIf { it > 0 }?.toString() ?: "8080"
        val contextPath = basePath(doc)
        val usedNames = mutableSetOf<String>()
        val endpoints = operations.map { op ->
            var name = methodName(op)
            var n = 2
            while (name in usedNames) name = methodName(op) + n++
            usedNames += name
            builder.endpoint(op, name, service, port, contextPath, base?.trimEnd('/')?.removeSuffix(contextPath), options)
        }
        return Result(endpoints, builder.dtos.values.toList())
    }

    /** `getOrder` from the operationId (springdoc's `get_1` suffixes dropped), else from the method and path. */
    fun methodName(op: ApiOperation): String {
        val fromId = op.operationId?.replace(Regex("_\\d+$"), "")?.let(::identifier)?.takeIf { it.isNotEmpty() }
        if (fromId != null) return fromId.replaceFirstChar { it.lowercaseChar() }
        val words = op.path.split('/').filter { it.isNotEmpty() }.map { segment ->
            if (segment.startsWith("{")) "By" + capitalize(identifier(segment.trim('{', '}'))) else capitalize(identifier(segment))
        }
        return op.method.lowercase() + words.joinToString("")
    }

    /** A Java and Kotlin identifier for [text]: `created_at` → `createdAt`, `X-Tenant` → `xTenant`, `class` → `class_`. */
    fun identifier(text: String): String {
        val parts = text.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return ""
        val joined = parts.first().replaceFirstChar { it.lowercaseChar() } + parts.drop(1).joinToString("") { capitalize(it) }
        val safe = if (joined.first().isDigit()) "_$joined" else joined
        return if (safe in JAVA_KEYWORDS) "${safe}_" else safe
    }

    private fun capitalize(s: String) = s.replaceFirstChar { it.uppercaseChar() }

    /** A class name: `Page«Order»` → `PageOrder`, `com.shop.OrderDto` → `OrderDto`. */
    fun className(text: String): String =
        capitalize(identifier(text.substringAfterLast('.')).trimEnd('_')).ifEmpty { "Model" }

    private class Builder(private val doc: OpenApiDoc) {
        val dtos = linkedMapOf<String, DtoSpec>()

        /** Schema reference (or inline hint) to the DTO name given to it, so that each schema is written once. */
        private val names = mutableMapOf<String, String>()

        fun endpoint(
            op: ApiOperation, name: String, service: String, port: String, contextPath: String, baseUrl: String?, options: Options,
        ): EndpointSpec {
            val notes = mutableListOf<String>()
            val cap = capitalize(name)
            val params = mutableListOf<ParamSpec>()
            val taken = mutableSetOf<String>()
            fun paramName(raw: String): String {
                var n = identifier(raw).ifEmpty { "value" }
                while (n in taken) n += "_"
                taken += n
                return n
            }
            val path = op.parameters.filter { it.location == "path" }
            val query = op.parameters.filter { it.location == "query" }
            val headers = op.parameters.filter { it.location == "header" && it.name.lowercase() !in SKIPPED_HEADERS }
            path.forEach { params += ParamSpec(ParamSpec.Role.PATH, paramName(it.name), it.name, type(it.schema, cap + capitalize(identifier(it.name)))) }
            // one query parameter reads better as itself; two or more go into the object when it is chosen
            if (options.queryObject && query.size >= 2) {
                val dtoName = unique("${cap}Query")
                dtos[dtoName] = DtoSpec(
                    dtoName, "the query parameters of ${op.method} ${op.path}", emptyList(),
                    query.map { DtoSpec.Field(identifier(it.name).ifEmpty { "value" }, null, type(it.schema, dtoName + capitalize(identifier(it.name)))) },
                    queryObject = true,
                )
                if (query.any { identifier(it.name) != it.name }) {
                    notes += "${op.method} ${op.path}: query names that are not Java names (${query.filter { identifier(it.name) != it.name }.joinToString { it.name }}) are sent under the field name by @SpringQueryMap"
                }
                params += ParamSpec(ParamSpec.Role.QUERY_MAP, paramName("query"), "query", TypeRef.dto(dtoName))
            } else {
                query.forEach { params += ParamSpec(ParamSpec.Role.QUERY, paramName(it.name), it.name, type(it.schema, cap + capitalize(identifier(it.name))), it.required) }
            }
            headers.forEach { params += ParamSpec(ParamSpec.Role.HEADER, paramName(it.name), it.name, type(it.schema, cap + capitalize(identifier(it.name))), it.required) }
            if (options.authorization) params += ParamSpec(ParamSpec.Role.HEADER, paramName("authorization"), "Authorization", STRING)
            op.parameters.filter { it.location == "cookie" }.forEach { notes += "${op.method} ${op.path}: the cookie ${it.name} is not passed" }

            op.requestBody?.let { body ->
                when {
                    body.contentType.contains("json") || body.contentType == "*/*" ->
                        params += ParamSpec(ParamSpec.Role.BODY, paramName("body"), "body", type(body.schema, "${cap}Request"), body.required)
                    body.contentType.startsWith("text/") -> params += ParamSpec(ParamSpec.Role.BODY, paramName("body"), "body", STRING, body.required)
                    else -> notes += "${op.method} ${op.path}: the ${body.contentType} body is not generated"
                }
            }

            val ok = op.responses.firstOrNull { it.status.startsWith("2") }
            val returns = when {
                ok?.schema == null -> null
                ok.contentType?.startsWith("text/") == true -> STRING
                else -> type(ok.schema, "${cap}Response")
            }
            return EndpointSpec(op.method.uppercase(), op.path, contextPath, name, params, returns, service, port, notes, baseUrl)
        }

        private fun unique(base: String): String {
            var n = base
            var i = 2
            while (n in dtos || n in names.values) n = base + i++
            return n
        }

        /** The Java type of [schema]; an object schema becomes a DTO called after its `$ref`, or [hint] when inline. */
        fun type(schema: JsonElement?, hint: String): TypeRef {
            val ref = doc.refName(schema)
            val resolved = doc.resolve(schema) ?: return OBJECT
            if (ref != null && isModel(resolved)) return dto(ref, ref, resolved)
            return inline(resolved, hint)
        }

        private fun isModel(s: JsonObject) =
            s.has("properties") || s.has("allOf") || s.has("enum") || (s.str("type") == "object" && !s.has("additionalProperties"))

        private fun inline(s: JsonObject, hint: String): TypeRef {
            s.getAsJsonArray("allOf")?.let { return dto("inline:$hint", hint, s) }
            if (s.has("oneOf") || s.has("anyOf")) return OBJECT
            if (s.has("enum") && s.str("type") == "string") return dto("inline:$hint", hint, s)
            return when (s.str("type")) {
                "string" -> when (s.str("format")) {
                    "date" -> TypeRef.cls("java.time.LocalDate")
                    "date-time" -> TypeRef.cls("java.time.OffsetDateTime")
                    "uuid" -> TypeRef.cls("java.util.UUID")
                    "binary", "byte" -> TypeRef(TypeRef.Kind.ARRAY, "", listOf(TypeRef.primitive("byte")))
                    else -> STRING
                }
                "integer" -> if (s.str("format") == "int64") TypeRef.cls("java.lang.Long") else TypeRef.cls("java.lang.Integer")
                "number" -> when (s.str("format")) {
                    "float" -> TypeRef.cls("java.lang.Float")
                    "double" -> TypeRef.cls("java.lang.Double")
                    else -> TypeRef.cls("java.math.BigDecimal")
                }
                "boolean" -> TypeRef.cls("java.lang.Boolean")
                "array" -> {
                    val item = type(s.get("items"), hint.removeSuffix("s") + "Item")
                    TypeRef.cls(if (s.get("uniqueItems")?.asBoolean == true) "java.util.Set" else "java.util.List", item)
                }
                "object", null -> when {
                    s.has("properties") -> dto("inline:$hint", hint, s)
                    s.get("additionalProperties") is JsonObject ->
                        TypeRef.cls("java.util.Map", STRING, type(s.get("additionalProperties"), hint + "Value"))
                    s.has("additionalProperties") -> TypeRef.cls("java.util.Map", STRING, OBJECT)
                    else -> OBJECT
                }
                else -> OBJECT
            }
        }

        /** The DTO for one schema, made once: a record of its properties (with those of `allOf` parts), or an enum. */
        private fun dto(key: String, rawName: String, s: JsonObject): TypeRef {
            names[key]?.let { return TypeRef.dto(it) }
            val values = s.getAsJsonArray("enum")?.mapNotNull { it.takeIf { v -> v.isJsonPrimitive }?.asString }
            // an enum is only written when its values are Java names: Jackson reads it back by name
            if (values != null && (values.isEmpty() || values.any { !Regex("[A-Za-z_][A-Za-z0-9_]*").matches(it) || it in JAVA_KEYWORDS })) {
                return STRING
            }
            val name = unique(className(rawName))
            names[key] = name
            if (values != null) {
                dtos[name] = DtoSpec(name, "the OpenAPI schema $rawName", emptyList(), emptyList(), values.distinct())
                return TypeRef.dto(name)
            }
            dtos[name] = DtoSpec(name, "the OpenAPI schema $rawName", emptyList(), emptyList()) // placeholder for cycles
            val properties = linkedMapOf<String, JsonElement>()
            fun collect(part: JsonObject) {
                part.getAsJsonArray("allOf")?.forEach { p -> doc.resolve(p)?.let(::collect) }
                part.getAsJsonObject("properties")?.entrySet()?.forEach { (k, v) -> properties[k] = v }
            }
            collect(s)
            val fields = properties.map { (json, schema) ->
                val field = identifier(json).ifEmpty { "value" }
                DtoSpec.Field(field, json.takeIf { it != field }, type(schema, name + capitalize(field)))
            }
            dtos[name] = DtoSpec(name, "the OpenAPI schema $rawName", emptyList(), fields)
            return TypeRef.dto(name)
        }
    }

    private val STRING = TypeRef.cls("java.lang.String")
    private val OBJECT = TypeRef.cls("java.lang.Object")

    private fun JsonObject.str(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
}
