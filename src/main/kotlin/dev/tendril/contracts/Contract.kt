package dev.tendril.contracts

/**
 * What an endpoint takes and gives, or what a Feign method sends and expects. Plain data: it is saved with the service
 * map, so everything here has to survive Gson. Types are ids into a [TypeTable].
 */
data class Contract(
    val params: List<ContractParam>,
    /** The query may hold more than [params] says (a map, the request itself, an argument Tendril does not know). */
    val queryOpen: Boolean,
    /** Null: no body. */
    val body: String?,
    val bodyRequired: Boolean,
    /** `@Valid` on the body: the constraints on its fields are checked. */
    val bodyValidated: Boolean,
    /** Null: nothing is returned. */
    val returns: String?,
    /** The position of the method parameter that holds the body. */
    val bodyIndex: Int = -1,
)

/** [index] is the position of the method parameter, -1 when the value stands in the mapping itself. */
data class ContractParam(val role: Role, val name: String, val required: Boolean, val index: Int = -1) {
    enum class Role { QUERY, HEADER }
}

typealias TypeTable = Map<String, TypeShape>

/** The JSON a type is written as. [item] is the element of an [Kind.ARRAY]. */
data class TypeShape(
    val kind: Kind,
    val item: String? = null,
    val fields: List<FieldShape>? = null,
    val constants: List<String>? = null,
) {
    /** [ANY] is everything Tendril cannot tell for certain; it is never compared. */
    enum class Kind { TEXT, INTEGER, DECIMAL, BOOLEAN, ENUM, ARRAY, MAP, OBJECT, ANY }
}

/**
 * A JSON property. [names] holds more than one name when the name depends on how accessors are generated
 * (`boolean isActive`). [aliases] are accepted on reading only.
 */
data class FieldShape(
    val names: List<String>,
    val type: String,
    val required: Boolean = false,
    /** `@Valid`: constraints inside the field's own type are checked too. */
    val cascades: Boolean = false,
    val aliases: List<String> = emptyList(),
    val read: Boolean = true,
    val written: Boolean = true,
)

const val ANY_TYPE = "?"

/** One disagreement between a Feign method and the endpoint it calls. */
data class Finding(val place: Place, val message: String, val certain: Boolean = true, val param: Int = -1) {
    enum class Place { MAPPING, PARAMETER, RESPONSE }
}

/**
 * Compares a Feign method with the endpoint it calls, by what happens at runtime: a call that fails, a value that is
 * silently lost or one that never arrives. Differences that work (a response field the client leaves out, an optional
 * parameter it does not send) are not reported.
 */
object ContractCheck {
    private const val MAX_FINDINGS = 20

    fun compare(client: Contract, clientTypes: TypeTable, server: Contract, serverTypes: TypeTable, service: String): List<Finding> {
        val out = LinkedHashSet<Finding>()
        parameters(client, server, service, out)

        when {
            client.body != null && server.body == null ->
                out += Finding(Finding.Place.PARAMETER, "$service does not read a request body here, so this body is ignored", param = client.bodyIndex)
            client.body == null && server.body != null && server.bodyRequired ->
                out += Finding(Finding.Place.MAPPING, "$service requires a request body and this method sends none")
            client.body != null && server.body != null ->
                Walk(clientTypes, serverTypes, service, request = true) { out += Finding(Finding.Place.PARAMETER, it, param = client.bodyIndex) }
                    .types(client.body, server.body, "", server.bodyValidated)
        }

        if (client.returns != null) {
            if (server.returns == null) {
                // a String or an unknown type is simply empty then
                if (clientTypes[client.returns]?.kind in setOf(TypeShape.Kind.OBJECT, TypeShape.Kind.ARRAY)) {
                    out += Finding(Finding.Place.RESPONSE, "$service returns no body here")
                }
            } else {
                Walk(serverTypes, clientTypes, service, request = false) { out += Finding(Finding.Place.RESPONSE, it) }
                    .types(server.returns, client.returns, "", false)
            }
        }
        return out.take(MAX_FINDINGS)
    }

    private fun parameters(client: Contract, server: Contract, service: String, out: MutableSet<Finding>) {
        fun of(c: Contract, role: ContractParam.Role) = c.params.filter { it.role == role }
        val sent = of(client, ContractParam.Role.QUERY)
        val read = of(server, ContractParam.Role.QUERY)
        // `address.city` and `items[0].id` are bound to the property they start with
        fun root(name: String) = name.substringBefore('.').substringBefore('[')
        if (!client.queryOpen) {
            for (p in read) if (p.required && sent.none { it.name == p.name }) {
                out += Finding(Finding.Place.MAPPING, "$service requires the query parameter '${p.name}' and this method does not send it")
            }
        }
        if (!server.queryOpen) {
            for (p in sent) if (read.none { root(it.name) == root(p.name) }) {
                out += Finding(Finding.Place.PARAMETER, "$service does not read the query parameter '${p.name}'", param = p.index)
            }
        }
        val headers = of(client, ContractParam.Role.HEADER)
        // "*" is a map of headers
        for (p in of(server, ContractParam.Role.HEADER)) if (p.required && headers.none { it.name == "*" || it.name.equals(p.name, ignoreCase = true) }) {
            out += Finding(
                Finding.Place.MAPPING,
                "$service requires the header '${p.name}' and this method does not send it, unless a RequestInterceptor adds it",
                certain = false,
            )
        }
    }

    /** Compares the type one side writes with the type the other side reads. */
    private class Walk(
        val written: TypeTable, val read: TypeTable, val service: String, val request: Boolean, val report: (String) -> Unit,
    ) {
        private val seen = HashSet<Triple<String, String, Boolean>>()
        private val writer = if (request) "this client" else service
        private val reader = if (request) service else "this client"

        fun types(from: String, to: String, path: String, validated: Boolean) {
            if (!seen.add(Triple(from, to, validated))) return
            val w = written[from] ?: return
            val r = read[to] ?: return
            if (w.kind == TypeShape.Kind.ANY || r.kind == TypeShape.Kind.ANY) return
            val what = if (path.isEmpty()) (if (request) "The request body" else "The response") else "'$path'"

            if (mismatch(w.kind, r.kind)) {
                report("$what: $writer sends ${name(w.kind)} and $reader reads ${name(r.kind)}")
                return
            }
            when {
                w.kind == TypeShape.Kind.DECIMAL && r.kind == TypeShape.Kind.INTEGER ->
                    report("$what: $writer sends a decimal number and $reader reads a whole one, so the decimals are lost")
                w.kind == TypeShape.Kind.ENUM && r.kind == TypeShape.Kind.ENUM -> {
                    val unknown = w.constants.orEmpty() - r.constants.orEmpty().toSet()
                    if (unknown.isNotEmpty()) {
                        val more = if (unknown.size > 5) " and ${unknown.size - 5} more" else ""
                        report("$what: $writer can send ${unknown.take(5).joinToString()}$more, which $reader cannot read")
                    }
                }
                w.kind == TypeShape.Kind.ARRAY && r.kind == TypeShape.Kind.ARRAY ->
                    if (w.item != null && r.item != null) types(w.item, r.item, "$path[]", validated)
                w.kind == TypeShape.Kind.OBJECT && r.kind == TypeShape.Kind.OBJECT -> fields(w, r, path, validated)
            }
        }

        private fun fields(w: TypeShape, r: TypeShape, path: String, validated: Boolean) {
            val sent = w.fields.orEmpty().filter { it.written }
            val taken = r.fields.orEmpty().filter { it.read }
            fun at(f: FieldShape) = if (path.isEmpty()) f.names.first() else "$path.${f.names.first()}"
            fun same(from: FieldShape, to: FieldShape) = from.names.any { it in to.names || it in to.aliases }

            for (t in taken) {
                val s = sent.firstOrNull { same(it, t) }
                when {
                    s != null -> types(s.type, t.type, at(t), validated && t.cascades)
                    !request -> report("'${at(t)}' is not in the response of $service, so it is never set")
                    validated && t.required -> report("$service requires '${at(t)}' and this client does not send it")
                }
            }
            if (request) for (s in sent) {
                if (r.fields.orEmpty().none { same(s, it) }) report("$service does not know '${at(s)}', so its value is lost")
            }
        }

        private fun group(k: TypeShape.Kind) = when (k) {
            TypeShape.Kind.ARRAY -> 1
            TypeShape.Kind.OBJECT, TypeShape.Kind.MAP -> 2
            else -> 0
        }

        private fun mismatch(w: TypeShape.Kind, r: TypeShape.Kind): Boolean = group(w) != group(r) ||
            (w == TypeShape.Kind.BOOLEAN && (r == TypeShape.Kind.INTEGER || r == TypeShape.Kind.DECIMAL))

        private fun name(k: TypeShape.Kind) = when (k) {
            TypeShape.Kind.ARRAY -> "a list"
            TypeShape.Kind.OBJECT, TypeShape.Kind.MAP -> "an object"
            TypeShape.Kind.INTEGER, TypeShape.Kind.DECIMAL -> "a number"
            TypeShape.Kind.BOOLEAN -> "true or false"
            else -> "a single value"
        }
    }
}
