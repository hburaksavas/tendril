package dev.tendril.json

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive

/**
 * Turns a JSON sample into DTO source: a Java record, a Java class with Lombok's `@Data`, or Kotlin data classes.
 * Nested objects become nested types named after their field; the elements of an array are merged into one type,
 * a field missing from some of them is nullable. Names that are not valid identifiers are made camelCase and keep
 * their JSON name in `@JsonProperty`. Strings that look like dates, times or UUIDs get the matching type.
 */
object DtoFromJson {

    enum class Style(val label: String, val extension: String) {
        RECORD("Java record", "java"),
        LOMBOK("Java class with Lombok @Data", "java"),
        KOTLIN("Kotlin data class", "kt"),
    }

    /** The source of one file holding the type [rootName] (and its nested types) in [packageName] ("" for none). */
    fun generate(json: JsonElement, rootName: String, style: Style, packageName: String = ""): String {
        val model = Model()
        val root = typeName(rootName).ifEmpty { "Dto" }
        val shape = when {
            json.isJsonObject -> model.objectShape(root, listOf(json.asJsonObject))
            json.isJsonArray -> {
                val objects = json.asJsonArray.filter { it.isJsonObject }.map { it.asJsonObject }
                require(objects.isNotEmpty()) { "The array holds no objects to make a type of" }
                model.objectShape(root, objects)
            }
            else -> throw IllegalArgumentException("A DTO is made from a JSON object or an array of objects")
        }
        return when (style) {
            Style.RECORD, Style.LOMBOK -> JavaWriter(style, packageName, model).write(shape)
            Style.KOTLIN -> KotlinWriter(packageName, model).write(shape)
        }
    }

    // ---- the shape of the JSON -------------------------------------------------------------------------------

    /** What a field holds, merged over every sample of it. */
    internal sealed interface Kind {
        data object Unknown : Kind // only nulls seen
        data object Text : Kind
        data object Bool : Kind
        data object Int32 : Kind
        data object Int64 : Kind
        data object Decimal : Kind
        data object Anything : Kind // mixed kinds that share no type
        data class Special(val java: String, val kotlin: String) : Kind // a date, time or UUID in a string
        data class Many(val element: Kind) : Kind
        data class Shape(val name: String) : Kind
    }

    internal class Field(val jsonName: String, val kind: Kind, val nullable: Boolean)

    internal class ObjectShape(val name: String, val fields: List<Field>)

    internal class Model {
        /** Every nested type, in the order it was found; names are unique. */
        val shapes = LinkedHashMap<String, ObjectShape>()
        private val taken = HashSet<String>()

        fun objectShape(wanted: String, samples: List<JsonObject>): ObjectShape {
            val name = unique(wanted)
            val names = LinkedHashSet<String>()
            samples.forEach { names.addAll(it.keySet()) }
            val fields = names.map { key ->
                val values = samples.map { it.get(key) }
                val present = values.filterNotNull().filterNot { it.isJsonNull }
                val kind = kindOf(key, present)
                Field(key, kind, nullable = present.size < samples.size)
            }
            return ObjectShape(name, fields).also { shapes[name] = it }
        }

        private fun unique(wanted: String): String {
            var name = wanted
            var n = 2
            while (!taken.add(name)) name = wanted + n++
            return name
        }

        private fun kindOf(key: String, values: List<JsonElement>): Kind {
            if (values.isEmpty()) return Kind.Unknown
            if (values.all { it.isJsonObject }) {
                return Kind.Shape(objectShape(typeName(key).ifEmpty { "Item" }, values.map { it.asJsonObject }).name)
            }
            if (values.all { it.isJsonArray }) {
                val elements = values.flatMap { it.asJsonArray.toList() }.filterNot { it.isJsonNull }
                return Kind.Many(kindOf(singular(key), elements))
            }
            if (values.all { it.isJsonPrimitive }) {
                return values.map { primitiveKind(it.asJsonPrimitive) }.reduce(::merge)
            }
            return Kind.Anything
        }

        private fun primitiveKind(p: JsonPrimitive): Kind = when {
            p.isBoolean -> Kind.Bool
            p.isNumber -> numberKind(p.asString)
            else -> specialKind(p.asString) ?: Kind.Text
        }

        private fun merge(a: Kind, b: Kind): Kind = when {
            a == b -> a
            a == Kind.Unknown -> b
            b == Kind.Unknown -> a
            a.isNumber() && b.isNumber() -> listOf(a, b).maxBy { NUMBERS.indexOf(it) }
            // two kinds of string (a date and plain text): plain text holds both
            (a == Kind.Text || a is Kind.Special) && (b == Kind.Text || b is Kind.Special) -> Kind.Text
            else -> Kind.Anything
        }

        private fun Kind.isNumber() = this in NUMBERS
    }

    private val NUMBERS = listOf(Kind.Int32, Kind.Int64, Kind.Decimal)

    private fun numberKind(text: String): Kind {
        if (text.contains('.') || text.contains('e') || text.contains('E')) return Kind.Decimal
        val value = text.toBigIntegerOrNull() ?: return Kind.Decimal
        return when {
            value.bitLength() < 32 -> Kind.Int32
            value.bitLength() < 64 -> Kind.Int64
            else -> Kind.Decimal
        }
    }

    private val UUID = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
    private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
    private val TIME = """\d{2}:\d{2}(:\d{2}(\.\d{1,9})?)?"""
    private val LOCAL_DATE_TIME = Regex("""\d{4}-\d{2}-\d{2}T$TIME""")
    private val OFFSET_DATE_TIME = Regex("""\d{4}-\d{2}-\d{2}T$TIME(Z|[+-]\d{2}:?\d{2})""")

    private fun specialKind(text: String): Kind? = when {
        UUID.matches(text) -> Kind.Special("java.util.UUID", "java.util.UUID")
        DATE.matches(text) -> Kind.Special("java.time.LocalDate", "java.time.LocalDate")
        LOCAL_DATE_TIME.matches(text) -> Kind.Special("java.time.LocalDateTime", "java.time.LocalDateTime")
        OFFSET_DATE_TIME.matches(text) -> Kind.Special("java.time.OffsetDateTime", "java.time.OffsetDateTime")
        else -> null
    }

    // ---- names -----------------------------------------------------------------------------------------------

    private val JAVA_KEYWORDS = setOf(
        "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
        "default", "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if",
        "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "package", "private",
        "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
        "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null", "var", "record",
        "yield", "sealed", "permits",
    )
    private val KOTLIN_KEYWORDS = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is", "null",
        "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof", "val", "var",
        "when", "while",
    )

    /** The words of a JSON name: `order_id`, `order-id`, `orderId` and `OrderID` all give order, id. */
    private fun words(name: String): List<String> =
        name.split(Regex("[^A-Za-z0-9]+"))
            .flatMap { it.split(Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) }
            .filter { it.isNotEmpty() }

    internal fun typeName(name: String): String {
        val joined = words(name).joinToString("") { it.lowercase().replaceFirstChar(Char::uppercase) }
        return if (joined.firstOrNull()?.isDigit() == true) "_$joined" else joined
    }

    /** A field name valid in Java or Kotlin for [jsonName]: the JSON name itself when it is camelCase already. */
    internal fun fieldName(jsonName: String, kotlin: Boolean): String {
        val parts = words(jsonName)
        var name = parts.mapIndexed { i, w -> if (i == 0) w.lowercase() else w.lowercase().replaceFirstChar(Char::uppercase) }
            .joinToString("")
        // already camelCase (`orderId`, `id`): keep the JSON name as it is
        if (Regex("[a-z][A-Za-z0-9]*").matches(jsonName)) name = jsonName
        if (name.isEmpty()) name = "value"
        if (name.first().isDigit()) name = "_$name"
        val keywords = if (kotlin) KOTLIN_KEYWORDS else JAVA_KEYWORDS
        return if (name in keywords) name + "Value" else name
    }

    /** `items` → `Item`, `categories` → `Category`, `addresses` → `Address`; a name that is not plural is kept. */
    internal fun singular(name: String): String {
        val type = typeName(name)
        return when {
            type.endsWith("ies") && type.length > 3 -> type.dropLast(3) + "y"
            type.endsWith("sses") || type.endsWith("xes") || type.endsWith("ches") || type.endsWith("shes") -> type.dropLast(2)
            type.endsWith("s") && !type.endsWith("ss") && !type.endsWith("us") && type.length > 1 -> type.dropLast(1)
            else -> type + "Item"
        }.ifEmpty { "Item" }
    }

    // ---- writers ---------------------------------------------------------------------------------------------

    private class JavaWriter(private val style: Style, private val packageName: String, private val model: Model) {
        private val imports = sortedSetOf<String>()

        fun write(root: ObjectShape): String {
            val body = StringBuilder()
            type(root, body, indent = "", nested = false)
            return buildString {
                if (packageName.isNotEmpty()) append("package $packageName;\n\n")
                if (imports.isNotEmpty()) {
                    imports.forEach { append("import $it;\n") }
                    append('\n')
                }
                append(body)
            }
        }

        private fun type(shape: ObjectShape, out: StringBuilder, indent: String, nested: Boolean) {
            val children = model.shapes.values.filter { it !== shape && parentOf(it) === shape }
            if (style == Style.RECORD) { // a nested record is static already
                out.append(indent).append("public record ").append(shape.name).append('(')
                if (shape.fields.isEmpty()) {
                    out.append(") {")
                } else {
                    out.append('\n')
                    shape.fields.forEachIndexed { i, field ->
                        out.append(indent).append("        ").append(annotation(field, inline = true))
                            .append(javaType(field.kind)).append(' ').append(fieldName(field.jsonName, false))
                        out.append(if (i < shape.fields.size - 1) ",\n" else "\n")
                    }
                    out.append(indent).append(") {")
                }
                if (children.isEmpty()) {
                    out.append("\n").append(indent).append("}\n")
                } else {
                    out.append('\n')
                    children.forEach { out.append('\n'); type(it, out, "$indent    ", nested = true) }
                    out.append(indent).append("}\n")
                }
            } else {
                imports += "lombok.Data"
                out.append(indent).append("@Data\n").append(indent).append(if (nested) "public static class " else "public class ").append(shape.name).append(" {\n")
                shape.fields.forEach { field ->
                    annotation(field, inline = false).takeIf { it.isNotEmpty() }?.let { out.append(indent).append("    ").append(it.trimEnd()).append('\n') }
                    out.append(indent).append("    private ").append(javaType(field.kind)).append(' ')
                        .append(fieldName(field.jsonName, false)).append(";\n")
                }
                children.forEach { out.append('\n'); type(it, out, "$indent    ", nested = true) }
                out.append(indent).append("}\n")
            }
        }

        private fun annotation(field: Field, inline: Boolean): String {
            val name = fieldName(field.jsonName, false)
            if (name == field.jsonName) return ""
            imports += "com.fasterxml.jackson.annotation.JsonProperty"
            return "@JsonProperty(\"${javaString(field.jsonName)}\")" + if (inline) " " else "\n"
        }

        private fun javaType(kind: Kind): String = when (kind) {
            Kind.Unknown, Kind.Anything -> "Object"
            Kind.Text -> "String"
            Kind.Bool -> "Boolean"
            Kind.Int32 -> "Integer"
            Kind.Int64 -> "Long"
            Kind.Decimal -> "Double"
            is Kind.Special -> { imports += kind.java; kind.java.substringAfterLast('.') }
            is Kind.Many -> { imports += "java.util.List"; "List<${javaType(kind.element)}>" }
            is Kind.Shape -> kind.name
        }

        /** The type a nested type is declared in: the one with a field of it (the first found). */
        private fun parentOf(shape: ObjectShape): ObjectShape? = model.shapes.values.firstOrNull { owner ->
            owner.fields.any { refers(it.kind, shape.name) }
        }

        private fun refers(kind: Kind, name: String): Boolean = when (kind) {
            is Kind.Shape -> kind.name == name
            is Kind.Many -> refers(kind.element, name)
            else -> false
        }
    }

    private class KotlinWriter(private val packageName: String, private val model: Model) {
        private val imports = sortedSetOf<String>()

        fun write(root: ObjectShape): String {
            val body = StringBuilder()
            // the root first, then the types it uses, in the order they were found
            val order = listOf(root) + model.shapes.values.filter { it !== root }
            order.forEachIndexed { i, shape ->
                if (i > 0) body.append('\n')
                type(shape, body)
            }
            return buildString {
                if (packageName.isNotEmpty()) append("package $packageName\n\n")
                if (imports.isNotEmpty()) {
                    imports.forEach { append("import $it\n") }
                    append('\n')
                }
                append(body)
            }
        }

        private fun type(shape: ObjectShape, out: StringBuilder) {
            if (shape.fields.isEmpty()) {
                out.append("class ").append(shape.name).append('\n')
                return
            }
            out.append("data class ").append(shape.name).append("(\n")
            shape.fields.forEach { field ->
                val name = fieldName(field.jsonName, true)
                out.append("    ")
                if (name != field.jsonName) {
                    imports += "com.fasterxml.jackson.annotation.JsonProperty"
                    out.append("@JsonProperty(\"${kotlinString(field.jsonName)}\") ")
                }
                val nullable = field.nullable || field.kind == Kind.Unknown
                out.append("val ").append(name).append(": ").append(kotlinType(field.kind)).append(if (nullable) "? = null" else "")
                out.append(",\n")
            }
            out.append(")\n")
        }

        private fun kotlinType(kind: Kind): String = when (kind) {
            Kind.Unknown, Kind.Anything -> "Any"
            Kind.Text -> "String"
            Kind.Bool -> "Boolean"
            Kind.Int32 -> "Int"
            Kind.Int64 -> "Long"
            Kind.Decimal -> "Double"
            is Kind.Special -> { imports += kind.kotlin; kind.kotlin.substringAfterLast('.') }
            is Kind.Many -> "List<${kotlinType(kind.element)}>"
            is Kind.Shape -> kind.name
        }
    }

    private fun javaString(text: String) = text.replace("\\", "\\\\").replace("\"", "\\\"")

    /** Kotlin also reads `$` in a string as a template. */
    private fun kotlinString(text: String) = javaString(text).replace("$", "\\$")
}
