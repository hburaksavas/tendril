package dev.tendril.openapi

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.intellij.openapi.util.text.StringUtil
import dev.tendril.ui.Palette

/** The body of an operation's detail page, as the small HTML Swing renders. */
object OpenApiHtml {
    private val pretty = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
    private const val MAX_SCHEMA_DEPTH = 5

    /**
     * The body of an operation's detail page: its description, then one captioned section each for the parameters,
     * the request body and the responses. The title and the actions are drawn above it by the panel.
     */
    fun page(doc: OpenApiDoc, op: ApiOperation): String = buildString {
        append("<html><head><style>").append(style()).append("</style></head><body>")
        op.description?.takeIf { it.isNotBlank() && it != op.summary }?.let { append("<p class='lead'>${multiline(it)}</p>") }

        if (op.parameters.isNotEmpty()) {
            caption("Parameters")
            append("<table class='grid' cellspacing='0' width='100%'>")
            append("<tr><td class='th'>Name</td><td class='th'>In</td><td class='th'>Type</td><td class='th' width='50%'>Description</td></tr>")
            for (p in op.parameters.sortedBy { LOCATIONS.indexOf(it.location) }) {
                append("<tr><td><code>${esc(p.name)}</code>${star(p.required)}</td>")
                append("<td class='muted'>${p.location}</td>")
                append("<td class='type'>${esc(typeLabel(doc, p.schema))}</td>")
                append("<td>${p.description?.let(::esc).orEmpty()}</td></tr>")
            }
            append("</table>")
        }

        op.requestBody?.let { body ->
            caption("Request body")
            val facts = listOfNotNull(esc(body.contentType), "required".takeIf { body.required }, typeLabel(doc, body.schema).takeIf { it.isNotEmpty() }?.let(::esc))
            append("<p class='muted'>${facts.joinToString(" &nbsp;·&nbsp; ")}</p>")
            body.description?.takeIf { it.isNotBlank() }?.let { append("<p>${esc(it)}</p>") }
            schema(doc, body.schema)
            sample(doc, body.schema)
        }

        if (op.responses.isNotEmpty()) {
            caption("Responses")
            for (r in op.responses) {
                val color = r.status.toIntOrNull()?.let { hex(Palette.status(it)) } ?: muted()
                append("<p class='response'><b><font color='$color'>${esc(r.status)}</font></b>&nbsp;&nbsp;${r.description?.let(::esc).orEmpty()}")
                if (r.schema != null) append("&nbsp;&nbsp;<span class='type'>${esc(typeLabel(doc, r.schema))}</span>")
                append("</p>")
                if (r.schema != null && r.status.startsWith("2")) {
                    schema(doc, r.schema)
                    sample(doc, r.schema)
                }
            }
        }
        append("</body></html>")
    }

    /** The light theme's and the dark theme's colours, worked out each time a page is built. */
    private fun style(): String {
        val font = com.intellij.util.ui.UIUtil.getLabelFont()
        val small = (font.size * 0.85).toInt().coerceAtLeast(9)
        val band = hex(com.intellij.util.ui.UIUtil.getPanelBackground())
        val line = hex(com.intellij.ui.JBColor.border())
        return """
            body { margin: 0; }
            p { margin-top: 4px; margin-bottom: 4px; }
            .lead { color: ${muted()}; margin-bottom: 8px; }
            .muted { color: ${muted()}; }
            .type { color: ${muted()}; font-family: monospace; }
            .req { color: ${required()}; }
            .cap { background-color: $band; color: ${muted()}; font-size: ${small}pt; font-weight: bold; padding: 3px 6px; margin-top: 10px; margin-bottom: 4px; }
            table.grid td { padding: 3px 6px 3px 0; vertical-align: top; border-bottom: 1px solid $line; }
            td.th { color: ${muted()}; font-size: ${small}pt; }
            .response { margin-top: 8px; }
            .label { color: ${muted()}; font-size: ${small}pt; margin-top: 6px; margin-bottom: 2px; }
            pre { background-color: $band; padding: 6px 8px; margin-top: 0; margin-bottom: 4px; }
        """.trimIndent()
    }

    private fun StringBuilder.caption(text: String) = append("<div class='cap'>${esc(text.uppercase())}</div>")

    private fun star(required: Boolean) = if (required) "<span class='req'>&nbsp;*</span>" else ""

    private fun StringBuilder.sample(doc: OpenApiDoc, schema: JsonElement?) {
        val sample = SchemaSamples.of(doc, schema) ?: return
        append("<div class='label'>Example</div>")
        append("<pre>${esc(pretty.toJson(sample))}</pre>")
    }

    /** The properties of an object schema as one table, nested properties indented under their parent. */
    private fun StringBuilder.schema(doc: OpenApiDoc, schema: JsonElement?) {
        val s = objectSchema(doc, schema) ?: return
        val rows = StringBuilder()
        rows.properties(doc, s, 0, mutableSetOf(doc.refName(schema) ?: ""))
        if (rows.isEmpty()) return
        append("<table class='grid' cellspacing='0' width='100%'>")
        append("<tr><td class='th'>Field</td><td class='th'>Type</td><td class='th' width='50%'>Description</td></tr>")
        append(rows)
        append("</table>")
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
        for ((name, prop) in props) {
            val p = doc.resolve(prop)
            val indent = "&nbsp;".repeat(depth * 4)
            append("<tr><td>$indent<code>${esc(name)}</code>${star(name in required)}</td>")
            append("<td class='type'>${esc(typeLabel(doc, prop))}</td><td>")
            p?.str("description")?.takeIf { it.isNotBlank() }?.let { append(esc(it)) }
            val enum = p?.arr("enum")?.mapNotNull { it.asStringOrNull() }.orEmpty()
            if (enum.isNotEmpty()) append(" <span class='muted'>${esc(enum.joinToString(" | "))}</span>")
            append("</td></tr>")
            val ref = doc.refName(prop) ?: doc.refName((p?.get("items")))
            val nested = objectSchema(doc, prop)
            if (nested != null && depth < MAX_SCHEMA_DEPTH && (ref == null || ref !in seen)) {
                ref?.let(seen::add)
                properties(doc, nested, depth + 1, seen)
                ref?.let(seen::remove)
            }
        }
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
