package dev.tendril.contracts

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import dev.tendril.calls.AppInfo
import dev.tendril.calls.EndpointNode
import dev.tendril.calls.ServiceSource
import dev.tendril.openapi.ApiOperation
import dev.tendril.openapi.OpenApiDoc
import dev.tendril.openapi.SchemaSamples
import dev.tendril.openapi.arr
import dev.tendril.openapi.asBooleanOrNull
import dev.tendril.openapi.asStringOrNull
import dev.tendril.openapi.obj
import dev.tendril.openapi.str

/** The operations of an OpenAPI document as endpoints with contracts. */
class OpenApiContracts(private val doc: OpenApiDoc) {
    private val table = LinkedHashMap<String, TypeShape>().apply { put(ANY_TYPE, TypeShape(TypeShape.Kind.ANY)) }

    /** [service] is the name to call the application by. */
    fun surface(service: String): ServiceSurface {
        val endpoints = doc.operations.map { op ->
            EndpointNode(0, op.method, op.path, op.operationId ?: op.title, null, emptyList(), contract(op))
        }
        return ServiceSurface("", ServiceSource.State.NONE, null, listOf(AppInfo(service, "", "")), endpoints, emptyMap()) { i ->
            endpoints[i].contract?.let { it to table }
        }
    }

    private fun contract(op: ApiOperation): Contract {
        val params = op.parameters.flatMap { p ->
            val schema = doc.resolve(p.schema)
            when (p.location) {
                "header" -> listOf(ContractParam(ContractParam.Role.HEADER, p.name, p.required))
                // springdoc writes a bound object, such as a Pageable, as one parameter: its properties are what is read
                "query" -> if (schema?.has("properties") == true) {
                    schema.obj("properties")!!.keySet().map { ContractParam(ContractParam.Role.QUERY, it, false) }
                } else listOf(ContractParam(ContractParam.Role.QUERY, p.name, p.required))
                else -> emptyList()
            }
        }
        val queryOpen = op.parameters.any { p ->
            p.location == "query" && doc.resolve(p.schema)?.let { SchemaSamples.typeOf(it) == "object" && !it.has("properties") } == true
        }
        val body = op.requestBody?.let { if ("json" in it.contentType) type(it.schema, 0) else ANY_TYPE }
        val ok = op.responses.firstOrNull { it.status.startsWith("2") }
        val returns = when {
            ok?.status == "204" -> null
            ok?.schema == null || ok.contentType?.let { "json" in it || it == "*/*" } != true -> ANY_TYPE
            else -> type(ok.schema, 0)
        }
        return Contract(params, queryOpen, body, op.requestBody?.required == true, true, returns)
    }

    private fun type(element: JsonElement?, depth: Int): String {
        element ?: return ANY_TYPE
        val id = doc.refName(element) ?: element.toString()
        if (id in table) return id
        if (depth > MAX_DEPTH) return ANY_TYPE
        table[id] = TypeShape(TypeShape.Kind.ANY) // reserved for a schema that contains itself
        table[id] = shape(doc.resolve(element) ?: return ANY_TYPE, depth)
        return id
    }

    private fun shape(s: JsonObject, depth: Int): TypeShape {
        val any = TypeShape(TypeShape.Kind.ANY)
        if (listOf("oneOf", "anyOf", "discriminator", "not").any(s::has)) return any
        if (s.arr("allOf").size() > 0) {
            val parts = s.arr("allOf").map { table.getValue(type(it, depth + 1)) } +
                listOfNotNull(s.takeIf { it.has("properties") }?.let { shape(JsonObject().apply { add("properties", it.get("properties")); add("required", it.arr("required")) }, depth) })
            if (parts.any { it.kind != TypeShape.Kind.OBJECT }) return any
            return TypeShape(TypeShape.Kind.OBJECT, fields = parts.flatMap { it.fields.orEmpty() }.asReversed().distinctBy { it.names.first() }.asReversed())
        }
        return when (SchemaSamples.typeOf(s)) {
            "object" -> {
                val properties = s.obj("properties") ?: return if (s.get("additionalProperties") is JsonObject) TypeShape(TypeShape.Kind.MAP) else any
                if (s.get("additionalProperties")?.let { it is JsonObject || it.asBooleanOrNull() == true } == true) return any
                val required = s.arr("required").mapNotNull { it.asStringOrNull() }.toSet()
                TypeShape(TypeShape.Kind.OBJECT, fields = properties.entrySet().map { (name, p) ->
                    val schema = p as? JsonObject
                    FieldShape(
                        listOf(name), type(p, depth + 1), required = name in required, cascades = true,
                        read = schema?.get("readOnly")?.asBooleanOrNull() != true, written = schema?.get("writeOnly")?.asBooleanOrNull() != true,
                    )
                })
            }
            "array" -> TypeShape(TypeShape.Kind.ARRAY, item = type(s.get("items"), depth + 1))
            "string" -> when {
                s.arr("enum").size() > 0 -> TypeShape(TypeShape.Kind.ENUM, constants = s.arr("enum").mapNotNull { it.asStringOrNull() })
                s.str("format") in setOf("date", "date-time", "time", "duration") -> any
                else -> TypeShape(TypeShape.Kind.TEXT)
            }
            "integer" -> TypeShape(TypeShape.Kind.INTEGER)
            "number" -> TypeShape(TypeShape.Kind.DECIMAL)
            "boolean" -> TypeShape(TypeShape.Kind.BOOLEAN)
            else -> any
        }
    }

    private companion object {
        const val MAX_DEPTH = 16
    }
}
