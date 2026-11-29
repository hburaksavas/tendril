package dev.tendril.openapi

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.util.text.StringUtil
import dev.tendril.ui.Palette

/** The detail page of an operation, as the small HTML Swing renders. */
object OpenApiHtml {
    private val pretty = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
    private const val MAX_SCHEMA_DEPTH = 5

    /** [links]: href to text, shown as a row of links under the title. */
    fun page(doc: OpenApiDoc, op: ApiOperation, links: Map<String, String> = emptyMap()): String = buildString {
        append("<html><body>")
        append("<p><b><font color='${hex(Palette.method(op.method))}'>${op.method}</font></b>&nbsp; <b>${esc(op.path)}</b>")
        if (op.deprecated) append(" &nbsp;<font color='${muted()}'><s>deprecated</s></font>")
        append("</p>")
        if (links.isNotEmpty()) append("<p>${links.entries.joinToString(" &nbsp;&nbsp; ") { "<a href='${it.key}'>${esc(it.value)}</a>" }}</p>")
        op.summary?.takeIf { it.isNotBlank() }?.let { append("<p>${esc(it)}</p>") }
        op.description?.takeIf { it.isNotBlank() && it != op.summary }?.let { append("<p><font color='${muted()}'>${multiline(it)}</font></p>") }
        val meta = listOfNotNull(op.operationId?.let { "operationId <code>${esc(it)}</code>" }, op.tags.takeIf { it.isNotEmpty() }?.let { "tags ${esc(it.joinToString(", "))}" })
        if (meta.isNotEmpty()) append("<p><font color='${muted()}'>${meta.joinToString(" &nbsp;·&nbsp; ")}</font></p>")

        if (op.parameters.isNotEmpty()) {
            heading("Parameters")
            append("<table cellpadding='2' cellspacing='0'>")
            for (p in op.parameters.sortedBy { LOCATIONS.indexOf(it.location) }) {
                append("<tr><td valign='top'><code>${esc(p.name)}</code>${if (p.required) "<font color='${required()}'>&nbsp;*</font>" else ""}</td>")
                append("<td valign='top'><font color='${muted()}'>${p.location}</font></td>")
                append("<td valign='top'>${esc(typeLabel(doc, p.schema))}</td>")
                append("<td valign='top'>${p.description?.let(::esc).orEmpty()}</td></tr>")
            }
            append("</table>")
        }

        op.requestBody?.let { body ->
            heading("Request body")
            append("<p><font color='${muted()}'>${esc(body.contentType)}${if (body.required) ", required" else ""}</font>")
            body.description?.takeIf { it.isNotBlank() }?.let { append("<br>${esc(it)}") }
            append("</p>")
            schema(doc, body.schema)
            sample(doc, body.schema)
        }

        if (op.responses.isNotEmpty()) {
            heading("Responses")
            for (r in op.responses) {
                val color = r.status.toIntOrNull()?.let { hex(Palette.status(it)) } ?: muted()
                append("<p><b><font color='$color'>${esc(r.status)}</font></b>&nbsp; ${r.description?.let(::esc).orEmpty()}")
                if (r.schema != null) append(" &nbsp;<font color='${muted()}'>${esc(typeLabel(doc, r.schema))}</font>")
                append("</p>")
                if (r.schema != null && r.status.startsWith("2")) {
                    schema(doc, r.schema)
                    sample(doc, r.schema)
                }
            }
        }
        append("</body></html>")
    }

    private fun StringBuilder.heading(text: String) = append("<h3>${esc(text)}</h3>")

    private fun StringBuilder.sample(doc: OpenApiDoc, schema: JsonElement?) {
        val sample = SchemaSamples.of(doc, schema) ?: return
        append("<pre>${esc(pretty.toJson(sample))}</pre>")
    }

    /** The properties of an object schema as a nested list: `name  type  *  description`. */
    private fun StringBuilder.schema(doc: OpenApiDoc, schema: JsonElement?) {
        val s = objectSchema(doc, schema) ?: return
        properties(doc, s, 0, mutableSetOf(doc.refName(schema) ?: ""))
    }

    private fun objectSchema(doc: OpenApiDoc, schema: JsonElement?): JsonObject? {
        val s = doc.resolve(schema) ?: return null
        return when (SchemaSamples.typeOf(s)) {
            "object" -> s.takeIf { it.has("properties") || it.has("allOf") }
            "array" -> objectSchema(doc, s.get("items"))
            else -> s.takeIf { it.has("allOf") }
        }
    }

    private fun StringBuilder.properties(doc: OpenApiDoc, s: JsonObject, depth: Int, seen: MutableSet<String>) {
        val props = linkedMapOf<String, JsonElement>()
        val required = mutableSetOf<String>()
        fun collect(o: JsonObject) {
            o.arr("allOf").forEach { part -> doc.resolve(part)?.let(::collect) }
            o.obj("properties")?.entrySet()?.forEach { (k, v) -> props[k] = v }
            o.arr("required").forEach { it.asStringOrNull()?.let(required::add) }
        }
        collect(s)
        if (props.isEmpty()) return
        append("<ul>")
        for ((name, prop) in props) {
            val p = doc.resolve(prop)
            append("<li><code>${esc(name)}</code>${if (name in required) "<font color='${required()}'>&nbsp;*</font>" else ""}")
            append(" &nbsp;<font color='${muted()}'>${esc(typeLabel(doc, prop))}</font>")
            p?.str("description")?.takeIf { it.isNotBlank() }?.let { append(" &nbsp;${esc(it)}") }
            val enum = p?.arr("enum")?.mapNotNull { it.asStringOrNull() }.orEmpty()
            if (enum.isNotEmpty()) append(" &nbsp;<font color='${muted()}'>${esc(enum.joinToString(" | "))}</font>")
            val ref = doc.refName(prop) ?: doc.refName((p?.get("items")))
            val nested = objectSchema(doc, prop)
            if (nested != null && depth < MAX_SCHEMA_DEPTH && (ref == null || ref !in seen)) {
                ref?.let(seen::add)
                properties(doc, nested, depth + 1, seen)
                ref?.let(seen::remove)
            }
            append("</li>")
        }
        append("</ul>")
    }

    /** `Order`, `array<Order>`, `string(date-time)`, `integer(int64)`, `Order | Refund`. */
    fun typeLabel(doc: OpenApiDoc, schema: JsonElement?): String {
        schema ?: return ""
        doc.refName(schema)?.let { return it }
        val s = doc.resolve(schema) ?: return ""
        listOf("oneOf", "anyOf").forEach { key ->
            s.arr(key).takeIf { it.size() > 0 }?.let { alts -> return alts.joinToString(" | ") { typeLabel(doc, it) } }
        }
        s.arr("allOf").takeIf { it.size() > 0 }?.let { parts -> return parts.joinToString(" & ") { typeLabel(doc, it) } }
        return when (val type = SchemaSamples.typeOf(s)) {
            "array" -> "array<${typeLabel(doc, s.get("items"))}>"
            null -> "any"
            else -> s.str("format")?.let { "$type($it)" } ?: type
        }
    }

    private val LOCATIONS = listOf("path", "query", "header", "cookie")

    private fun esc(s: String) = StringUtil.escapeXmlEntities(s)
    private fun multiline(s: String) = esc(s).replace("\n", "<br>")
    private fun hex(c: java.awt.Color) = "#%02x%02x%02x".format(c.red, c.green, c.blue)
    private fun muted() = hex(Palette.MUTED)
    private fun required() = hex(com.intellij.ui.JBColor.RED)
}
