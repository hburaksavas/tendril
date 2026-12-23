package dev.tendril.contracts

import com.intellij.openapi.project.Project
import com.intellij.psi.CommonClassNames
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiModifierListOwner
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiSubstitutor
import com.intellij.psi.PsiType
import com.intellij.psi.PsiTypeParameter
import com.intellij.psi.PsiTypes
import com.intellij.psi.PsiWildcardType
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiUtil
import com.intellij.psi.util.TypeConversionUtil
import dev.tendril.CodeStructureTracker
import dev.tendril.config.firstNonBlank
import dev.tendril.endpoints.EndpointScanner
import dev.tendril.feign.FeignResolver

/**
 * Reads the [Contract] of controller and Feign methods, with the JSON shape of their DTOs as Jackson sees them. What
 * cannot be told for certain (custom serializers, polymorphic types, unknown annotations) becomes [ANY_TYPE], so that
 * it is never reported as a difference. Needs a read action.
 *
 * [prefix] goes in front of the type ids, to keep the applications of one project apart.
 */
class ContractReader(private val project: Project, private val prefix: String = "") {
    private val table = LinkedHashMap<String, TypeShape>().apply { put(ANY_TYPE, TypeShape(TypeShape.Kind.ANY)) }

    /** The types met so far. */
    val types: TypeTable get() = table

    // ---- the endpoint side ----

    fun endpoint(handler: PsiMethod): Contract {
        val params = mutableListOf<ContractParam>()
        var queryOpen = false
        var body: String? = null
        var bodyRequired = false
        var bodyValidated = false
        for (p in handler.parameterList.parameters) {
            fun ann(name: String) = p.getAnnotation(WEB + name)
            val type = qualifiedName(p.type)
            val requestParam = ann("RequestParam")
            val header = ann("RequestHeader")
            val requestBody = ann("RequestBody")
            when {
                requestParam != null ->
                    if (isMap(p.type)) queryOpen = true
                    else if (type == MULTIPART) body = ANY_TYPE
                    else params += ContractParam(ContractParam.Role.QUERY, nameOf(requestParam, p), required(requestParam, p))
                header != null ->
                    if (!isMap(p.type) && type != HTTP_HEADERS) {
                        params += ContractParam(ContractParam.Role.HEADER, nameOf(header, p), required(header, p))
                    }
                requestBody != null -> {
                    body = typeOf(p.type, p)
                    bodyRequired = requestBody.findDeclaredAttributeValue("required")?.text != "false" && !isNullable(p)
                    bodyValidated = p.annotations.any { it.qualifiedName in VALID }
                }
                ann("RequestPart") != null -> body = ANY_TYPE
                p.annotations.any { it.qualifiedName in NOT_THE_REQUEST } -> Unit
                p.annotations.any { !isNullability(it) && it.qualifiedName !in BINDING_NEUTRAL } -> {
                    // an argument resolver of the application: it may read anything
                    queryOpen = true
                    if (body == null) body = ANY_TYPE
                }
                type in WHOLE_REQUEST -> {
                    queryOpen = true
                    if (body == null) body = ANY_TYPE
                }
                type == PAGEABLE || type == SORT -> listOf("page", "size", "sort").forEach { params += ContractParam(ContractParam.Role.QUERY, it, false) }
                isScalar(p.type) -> params += ContractParam(ContractParam.Role.QUERY, p.name, false)
                else -> {
                    // data binding fills it from the query, or from a form in the body
                    if (body == null) body = ANY_TYPE
                    val fields = bound(p.type)
                    if (fields == null) queryOpen = true
                    else fields.forEach { params += ContractParam(ContractParam.Role.QUERY, it, false) }
                }
            }
        }
        return Contract(params, queryOpen, body, bodyRequired, bodyValidated, response(handler))
    }

    private fun response(handler: PsiMethod): String? {
        val cls = handler.containingClass
        val type = handler.returnType
        // Void handlers may write to the response themselves, and a plain @Controller gives the name of a view
        if (handler.parameterList.parameters.any { qualifiedName(it.type).orEmpty().endsWith(".HttpServletResponse") }) return ANY_TYPE
        val writesBody = cls != null && (cls.hasAnnotation(REST_CONTROLLER) || cls.hasAnnotation(RESPONSE_BODY)) ||
            handler.hasAnnotation(RESPONSE_BODY) || qualifiedName(type) in ENTITIES
        if (!writesBody || customises(RESPONSE_ADVICES)) return ANY_TYPE
        return wire(type, handler)
    }

    // ---- the client side ----

    /** [mappingPath] is the path as written in the mapping, which may carry a query of its own. */
    fun client(method: PsiMethod, mappingPath: String): Contract {
        val params = mutableListOf<ContractParam>()
        var queryOpen = false
        var body: String? = null
        var bodyIndex = -1
        for (pair in mappingPath.substringAfter('?', "").split('&')) {
            pair.substringBefore('=').takeIf { it.isNotBlank() }?.let { params += ContractParam(ContractParam.Role.QUERY, it, true) }
        }
        for (ann in method.annotations.filter { it.qualifiedName.orEmpty().startsWith(WEB) && it.qualifiedName.orEmpty().endsWith("Mapping") }) {
            EndpointScanner.attrValues(ann, "params").forEach { params += ContractParam(ContractParam.Role.QUERY, it.substringBefore('='), true) }
            EndpointScanner.attrValues(ann, "headers").forEach { params += ContractParam(ContractParam.Role.HEADER, it.substringBefore('='), true) }
        }
        method.containingClass?.getAnnotation(WEB + "RequestMapping")?.let { ann ->
            EndpointScanner.attrValues(ann, "headers").forEach { params += ContractParam(ContractParam.Role.HEADER, it.substringBefore('='), true) }
        }
        method.parameterList.parameters.forEachIndexed { i, p ->
            fun ann(name: String) = p.getAnnotation(WEB + name)
            val type = qualifiedName(p.type)
            val requestParam = ann("RequestParam")
            val header = ann("RequestHeader")
            when {
                requestParam != null ->
                    if (isMap(p.type)) queryOpen = true
                    else if (type == MULTIPART) body = ANY_TYPE
                    else params += ContractParam(ContractParam.Role.QUERY, nameOf(requestParam, p), true, i)
                header != null ->
                    // a map can hold any header: nothing can be said to be missing then
                    if (isMap(p.type) || type == HTTP_HEADERS) params += ContractParam(ContractParam.Role.HEADER, "*", true, i)
                    else params += ContractParam(ContractParam.Role.HEADER, nameOf(header, p), true, i)
                QUERY_MAPS.any { p.getAnnotation(it) != null } -> {
                    val fields = bound(p.type)
                    if (fields == null) queryOpen = true
                    else fields.forEach { params += ContractParam(ContractParam.Role.QUERY, it, true, i) }
                }
                ann("RequestPart") != null -> body = ANY_TYPE
                type == PAGEABLE || type == SORT -> listOf("page", "size", "sort").forEach { params += ContractParam(ContractParam.Role.QUERY, it, true, i) }
                ann("RequestBody") != null || p.annotations.all { isNullability(it) || it.qualifiedName in BINDING_NEUTRAL } ->
                    if (type != "java.net.URI" && type?.startsWith("feign.") != true && type != CONTINUATION) {
                        body = typeOf(p.type, p)
                        bodyIndex = i
                    }
                else -> Unit // a path variable, a cookie
            }
        }
        val returns = if (customises(DECODERS)) ANY_TYPE else wire(method.returnType, method)
        return Contract(params, queryOpen, body, body != null, false, returns, bodyIndex)
    }

    // ---- types ----

    /** What is on the wire for a return type: null for nothing. Wrappers of the framework are looked through. */
    private fun wire(type: PsiType?, from: PsiElement): String? {
        if (type == null) return ANY_TYPE
        if (type == PsiTypes.voidType()) return null
        val name = qualifiedName(type)
        val inner = (type as? PsiClassType)?.parameters?.firstOrNull()
        return when {
            name == "java.lang.Void" || name == "kotlin.Unit" -> null
            name in WRAPPERS -> if (inner == null) ANY_TYPE else wire(inner, from)
            name == "reactor.core.publisher.Flux" -> if (inner == null) ANY_TYPE else {
                val item = typeOf(inner, from)
                "$prefix[]$item".also { table[it] = TypeShape(TypeShape.Kind.ARRAY, item = item) }
            }
            else -> typeOf(type, from)
        }
    }

    private fun typeOf(type: PsiType, from: PsiElement): String = shape(type, naming(from), 0)

    /** The id of [type] in [types]. [naming] is the application's naming strategy, null when Tendril does not know it. */
    private fun shape(type: PsiType, naming: Naming?, depth: Int): String {
        val t = if (type is PsiWildcardType) type.extendsBound else type
        val simple = when (t) {
            is PsiPrimitiveType -> primitive(t)
            is PsiArrayType -> if (t.componentType == PsiTypes.byteType()) TypeShape.Kind.TEXT else null
            is PsiClassType -> SCALARS[qualifiedName(t)]
            else -> TypeShape.Kind.ANY
        }
        if (simple != null) return simple.name.also { table.putIfAbsent(it, TypeShape(simple)) }
        val id = prefix + t.canonicalText
        if (id in table) return id
        if (depth > MAX_DEPTH || table.size >= MAX_TYPES) return ANY_TYPE
        table[id] = TypeShape(TypeShape.Kind.ANY) // reserved: a type that contains itself refers to it
        table[id] = when (t) {
            is PsiArrayType -> TypeShape(TypeShape.Kind.ARRAY, item = shape(t.componentType, naming, depth + 1))
            is PsiClassType -> ofClass(t, naming, depth)
            else -> TypeShape(TypeShape.Kind.ANY)
        }
        return id
    }

    private fun ofClass(type: PsiClassType, naming: Naming?, depth: Int): TypeShape {
        val any = TypeShape(TypeShape.Kind.ANY)
        val resolved = type.resolveGenerics()
        val cls = resolved.element ?: return any
        val name = cls.qualifiedName ?: return any
        if (cls is PsiTypeParameter) return any
        if (InheritanceUtil.isInheritor(cls, CommonClassNames.JAVA_UTIL_MAP)) return TypeShape(TypeShape.Kind.MAP)
        if (InheritanceUtil.isInheritor(cls, CommonClassNames.JAVA_UTIL_COLLECTION)) {
            val item = PsiUtil.substituteTypeParameter(type, CommonClassNames.JAVA_UTIL_COLLECTION, 0, false) ?: return any
            return TypeShape(TypeShape.Kind.ARRAY, item = shape(item, naming, depth + 1))
        }
        if (name == "java.util.Optional") return type.parameters.firstOrNull()?.let { table[shape(it, naming, depth + 1)] } ?: any
        if (FRAMEWORK.any { name.startsWith(it) }) return any

        // superclasses first, as Jackson writes them
        val chain = generateSequence(cls) { it.superClass }.takeWhile { it.qualifiedName != CommonClassNames.JAVA_LANG_OBJECT }
            .take(MAX_DEPTH).toList().asReversed()
        if (cls.isEnum) return enumOf(cls) ?: any
        if (cls.isInterface || cls.hasModifierProperty(PsiModifier.ABSTRACT)) return any
        if (chain.any { c -> isCustom(c) || FRAMEWORK.any { c.qualifiedName.orEmpty().startsWith(it) && c.qualifiedName != "java.lang.Record" } }) return any

        val strategy = chain.asReversed().firstNotNullOfOrNull { it.getAnnotation(JACKSON_NAMING) }
            ?.let { Naming.of(it.findDeclaredAttributeValue("value")?.text) ?: return any } ?: naming ?: return any
        val ignored = chain.mapNotNull { it.getAnnotation(JSON + "JsonIgnoreProperties") }.flatMap { ann ->
            if (listOf("allowGetters", "allowSetters").any { ann.findDeclaredAttributeValue(it) != null }) return any
            EndpointScanner.attrValues(ann, "value")
        }.toSet()

        val fields = chain.filter { it.qualifiedName != "java.lang.Record" }.flatMap { c ->
            val substitutor = if (c == cls) resolved.substitutor else TypeConversionUtil.getSuperClassSubstitutor(c, cls, resolved.substitutor)
            properties(c, substitutor, strategy, depth)
        }
        // a subclass that declares a property again wins
        val unique = fields.asReversed().distinctBy { it.names.first() }.asReversed()
        return TypeShape(TypeShape.Kind.OBJECT, fields = unique.filter { f -> f.names.none { it in ignored } })
    }

    private fun properties(cls: PsiClass, substitutor: PsiSubstitutor, naming: Naming, depth: Int): List<FieldShape> {
        val out = mutableListOf<FieldShape>()
        val getters = cls.methods.filter { it.parameterList.isEmpty && isAccessor(it) && propertyOf(it) != null }
        val setters = cls.methods.filter { it.parameterList.parametersCount == 1 && isAccessor(it) && it.name.length > 3 && it.name.startsWith("set") }
        val constructorParams = cls.constructors.flatMap { it.parameterList.parameters.toList() }
        val taken = HashSet<PsiMethod>()

        val fields = cls.fields.filter {
            it !is PsiEnumConstant && !it.hasModifierProperty(PsiModifier.STATIC) && !it.hasModifierProperty(PsiModifier.TRANSIENT)
        }
        for (f in fields) {
            // `isActive()` belongs to the field `active` or `isActive`
            val get = getters.filter { propertyOf(it).equals(f.name, true) || it.name.equals(f.name, true) }
            val set = setters.filter { s -> s.name.drop(3).let { it.equals(f.name, true) || "is$it".equals(f.name, true) } }
            taken += get
            taken += set
            val sources: List<PsiModifierListOwner> = listOf(f) + get + set + constructorParams.filter { it.name == f.name } +
                cls.recordComponents.filter { it.name == f.name }
            if (sources.any { it.hasAnnotation(JSON + "JsonIgnore") && it.getAnnotation(JSON + "JsonIgnore")?.findDeclaredAttributeValue("value")?.text != "false" }) continue

            val property = sources.mapNotNull { it.getAnnotation(JSON + "JsonProperty") }
            val explicit = property.firstNotNullOfOrNull { it.firstNonBlank("value") }
            val names = if (explicit != null) listOf(explicit) else {
                // which name Jackson sees depends on the generated accessors: accept each of them
                val plain = mutableListOf(f.name)
                if (f.name.length > 2 && f.name.startsWith("is") && f.name[2].isUpperCase()) plain += f.name.drop(2).replaceFirstChar { it.lowercase() }
                if (f.name.length > 1 && f.name[1].isUpperCase()) plain += mangled(f.name.replaceFirstChar { it.uppercase() })
                plain.map(naming::apply).distinct()
            }
            val access = property.firstNotNullOfOrNull { it.findDeclaredAttributeValue("access")?.text?.substringAfterLast('.') }
            val custom = sources.any { s -> s.annotations.any { it.qualifiedName.orEmpty() in RESHAPING } }
            out += FieldShape(
                names = names,
                type = if (custom) ANY_TYPE else shape(substitutor.substitute(f.type) ?: f.type, naming, depth + 1),
                required = sources.any { s -> s.annotations.any { it.qualifiedName in NOT_NULL && it.findDeclaredAttributeValue("groups") == null } },
                cascades = sources.any { s -> s.annotations.any { it.qualifiedName in VALID } },
                aliases = sources.mapNotNull { it.getAnnotation(JSON + "JsonAlias") }.flatMap { EndpointScanner.attrValues(it, "value") },
                read = access != "READ_ONLY" && sources.none { it.hasAnnotation(JSON + "JsonBackReference") },
                written = access != "WRITE_ONLY" && sources.none { it.hasAnnotation(JSON + "JsonBackReference") },
            )
        }
        if (cls.isRecord) return out
        for (m in getters + setters) {
            if (m in taken || m.hasAnnotation(JSON + "JsonIgnore")) continue
            val getter = m.parameterList.isEmpty
            val name = m.getAnnotation(JSON + "JsonProperty")?.firstNonBlank("value")
                ?: naming.apply(if (getter) propertyOf(m)!! else mangled(m.name.drop(3)))
            val type = (if (getter) m.returnType else m.parameterList.parameters[0].type) ?: continue
            out += FieldShape(listOf(name), shape(substitutor.substitute(type) ?: type, naming, depth + 1), read = !getter, written = getter)
        }
        // a getter and a setter without a field are one property
        return out.groupBy { it.names.first() }.values.map { same ->
            same.first().copy(read = same.any { it.read }, written = same.any { it.written })
        }
    }

    private fun isAccessor(m: PsiMethod) = m.hasModifierProperty(PsiModifier.PUBLIC) && !m.hasModifierProperty(PsiModifier.STATIC) && !m.isConstructor

    /** `getName` -> `name`, `isActive` -> `active`; null when [m] is no getter. */
    private fun propertyOf(m: PsiMethod): String? = when {
        m.returnType == null || m.returnType == PsiTypes.voidType() -> null
        m.name.length > 3 && m.name.startsWith("get") && !m.name[3].isLowerCase() -> mangled(m.name.drop(3))
        m.name.length > 2 && m.name.startsWith("is") && !m.name[2].isLowerCase() && m.returnType == PsiTypes.booleanType() -> mangled(m.name.drop(2))
        else -> null
    }

    /** Jackson lowers every leading capital: `URL` -> `url`, `IBan` -> `iban`. */
    private fun mangled(name: String): String {
        val capitals = name.takeWhile { it.isUpperCase() }
        return capitals.lowercase() + name.drop(capitals.length)
    }

    private fun enumOf(cls: PsiClass): TypeShape? {
        if (isCustom(cls)) return null
        val constants = cls.fields.filterIsInstance<PsiEnumConstant>()
        if (constants.any { c -> c.annotations.any { isUnknownJackson(it) } }) return null
        return TypeShape(TypeShape.Kind.ENUM, constants = constants.map { it.getAnnotation(JSON + "JsonProperty")?.firstNonBlank("value") ?: it.name })
    }

    /** Whether Jackson is told to treat [cls] in a way that its fields do not show. */
    private fun isCustom(cls: PsiClass): Boolean {
        if (cls.annotations.any { isUnknownJackson(it) || it.qualifiedName in RESHAPING }) return true
        if (cls.fields.any { f -> f.annotations.any(::isUnknownJackson) }) return true
        return cls.methods.any { m ->
            m.annotations.any(::isUnknownJackson) || (m.hasAnnotation(JSON + "JsonCreator") &&
                (!m.isConstructor || (m.parameterList.parametersCount == 1 && m.parameterList.parameters[0].getAnnotation(JSON + "JsonProperty") == null)))
        }
    }

    private fun isUnknownJackson(a: PsiAnnotation): Boolean {
        val name = a.qualifiedName ?: return false
        if (name.startsWith("com.google.gson.") || name.startsWith("jakarta.json.bind.")) return true
        if (!name.startsWith("com.fasterxml.jackson.") && !name.startsWith("tools.jackson.")) return false
        return name !in RESHAPING && name.substringAfterLast('.') !in KNOWN
    }

    /** The properties data binding or a query map takes from [type]; null when they cannot be listed. */
    private fun bound(type: PsiType): List<String>? {
        val cls = (type as? PsiClassType)?.resolve() ?: return null
        val name = cls.qualifiedName ?: return null
        if (cls.isInterface || cls.isEnum || FRAMEWORK.any { name.startsWith(it) }) return null
        val setters = cls.allMethods.filter { it.name.startsWith("set") && it.parameterList.parametersCount == 1 }.map { mangled(it.name.drop(3)) }
        val fields = cls.allFields.filter { !it.hasModifierProperty(PsiModifier.STATIC) }
            .map { it.getAnnotation("feign.Param")?.firstNonBlank("value") ?: it.name }
        return (fields + setters).distinct()
    }

    private fun naming(from: PsiElement): Naming? {
        val value = FeignResolver.appValue(project, "spring.jackson.property-naming-strategy", from)?.trim()
        return if (value.isNullOrEmpty()) Naming.PLAIN else Naming.of(value)
    }

    private fun primitive(t: PsiPrimitiveType): TypeShape.Kind = when (t) {
        PsiTypes.booleanType() -> TypeShape.Kind.BOOLEAN
        PsiTypes.doubleType(), PsiTypes.floatType() -> TypeShape.Kind.DECIMAL
        PsiTypes.charType() -> TypeShape.Kind.TEXT
        PsiTypes.voidType(), PsiTypes.nullType() -> TypeShape.Kind.ANY
        else -> TypeShape.Kind.INTEGER
    }

    private fun isScalar(type: PsiType): Boolean {
        if (type is PsiPrimitiveType) return true
        if (type is PsiArrayType) return isScalar(type.componentType)
        val cls = (type as? PsiClassType)?.resolve() ?: return false
        val name = cls.qualifiedName.orEmpty()
        return cls.isEnum || name in SCALARS || name.startsWith("java.time.") || name == "java.util.Date" ||
            (InheritanceUtil.isInheritor(cls, CommonClassNames.JAVA_UTIL_COLLECTION) && type.parameters.all(::isScalar))
    }

    private fun isMap(type: PsiType) = (type as? PsiClassType)?.resolve()?.let { InheritanceUtil.isInheritor(it, CommonClassNames.JAVA_UTIL_MAP) } == true

    private fun nameOf(a: PsiAnnotation, p: PsiParameter) = a.firstNonBlank("value", "name") ?: p.name

    private fun required(a: PsiAnnotation, p: PsiParameter): Boolean =
        a.findDeclaredAttributeValue("required")?.text != "false" && a.findDeclaredAttributeValue("defaultValue") == null &&
            qualifiedName(p.type) != "java.util.Optional" && !isNullable(p)

    private fun isNullable(p: PsiParameter) = p.annotations.any { it.qualifiedName.orEmpty().endsWith(".Nullable") }

    private fun isNullability(a: PsiAnnotation) = a.qualifiedName.orEmpty().substringAfterLast('.').let {
        it == "Nullable" || it == "NotNull" || it == "NonNull" || it == "Nonnull"
    }

    private fun qualifiedName(type: PsiType?): String? = (type as? PsiClassType)?.resolve()?.qualifiedName

    /** Whether the project has a class of its own that changes every body: a wrapper around all responses, a decoder. */
    private fun customises(bases: List<String>): Boolean = bases.any { it in customisations(project) }

    private enum class Naming(val key: String) {
        PLAIN("LOWER_CAMEL_CASE"), SNAKE("SNAKE_CASE"), UPPER_SNAKE("UPPER_SNAKE_CASE"), KEBAB("KEBAB_CASE"), DOT("LOWER_DOT_CASE"),
        LOWER("LOWER_CASE"), UPPER_CAMEL("UPPER_CAMEL_CASE");

        fun apply(name: String): String {
            fun split(separator: String) = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])").replace(name, separator).lowercase()
            return when (this) {
                PLAIN -> name
                SNAKE -> split("_")
                UPPER_SNAKE -> split("_").uppercase()
                KEBAB -> split("-")
                DOT -> split(".")
                LOWER -> name.lowercase()
                UPPER_CAMEL -> name.replaceFirstChar { it.uppercase() }
            }
        }

        companion object {
            /** `SNAKE_CASE`, or `PropertyNamingStrategies.SnakeCaseStrategy.class`. */
            fun of(text: String?): Naming? {
                fun plain(s: String) = s.lowercase().filter { it.isLetter() }
                val wanted = plain(text.orEmpty().removeSuffix(".class").removeSuffix("::class").substringAfterLast('.').removeSuffix("Strategy"))
                return entries.firstOrNull { plain(it.key) == wanted }
            }
        }
    }

    companion object {
        private const val WEB = "org.springframework.web.bind.annotation."
        private const val JSON = "com.fasterxml.jackson.annotation."
        private const val JACKSON_NAMING = "com.fasterxml.jackson.databind.annotation.JsonNaming"
        private const val REST_CONTROLLER = WEB + "RestController"
        private const val RESPONSE_BODY = WEB + "ResponseBody"
        private const val MULTIPART = "org.springframework.web.multipart.MultipartFile"
        private const val HTTP_HEADERS = "org.springframework.http.HttpHeaders"
        private const val PAGEABLE = "org.springframework.data.domain.Pageable"
        private const val SORT = "org.springframework.data.domain.Sort"
        private const val CONTINUATION = "kotlin.coroutines.Continuation"
        private const val MAX_DEPTH = 12
        private const val MAX_TYPES = 5_000

        private val QUERY_MAPS = listOf("org.springframework.cloud.openfeign.SpringQueryMap", "feign.QueryMap")
        private val ENTITIES = setOf("org.springframework.http.ResponseEntity", "org.springframework.http.HttpEntity")
        private val WRAPPERS = ENTITIES + setOf(
            "java.util.Optional", "reactor.core.publisher.Mono", "java.util.concurrent.CompletableFuture",
            "java.util.concurrent.CompletionStage", "java.util.concurrent.Callable",
            "org.springframework.web.context.request.async.DeferredResult", "org.springframework.web.context.request.async.WebAsyncTask",
        )
        private val VALID = setOf("jakarta.validation.Valid", "javax.validation.Valid", "org.springframework.validation.annotation.Validated")
        private val NOT_NULL = listOf("NotNull", "NotBlank", "NotEmpty").flatMap { listOf("jakarta.validation.constraints.$it", "javax.validation.constraints.$it") }.toSet()
        private val BINDING_NEUTRAL = VALID + setOf(WEB + "ModelAttribute", WEB + "RequestBody")

        /** Parameters that come from elsewhere than the query and the body. */
        private val NOT_THE_REQUEST = listOf("PathVariable", "CookieValue", "MatrixVariable", "RequestAttribute", "SessionAttribute")
            .map { WEB + it }.toSet() + "org.springframework.security.core.annotation.AuthenticationPrincipal"
        private val WHOLE_REQUEST = setOf(
            "jakarta.servlet.http.HttpServletRequest", "javax.servlet.http.HttpServletRequest", "jakarta.servlet.ServletRequest",
            "org.springframework.web.context.request.WebRequest", "org.springframework.web.context.request.NativeWebRequest",
            "org.springframework.http.HttpEntity", "org.springframework.http.RequestEntity", "java.io.InputStream", "java.io.Reader",
            "org.springframework.web.server.ServerWebExchange", "org.springframework.http.server.reactive.ServerHttpRequest",
        )
        private val FRAMEWORK = listOf(
            "java.", "javax.", "jakarta.", "kotlin.", "kotlinx.", "org.springframework.", "reactor.", "feign.",
            "com.fasterxml.jackson.", "tools.jackson.", "com.google.gson.", "com.google.protobuf.", "org.bson.", "org.joda.",
        )
        private val SCALARS: Map<String?, TypeShape.Kind> = mapOf(
            "java.lang.String" to TypeShape.Kind.TEXT, "java.lang.CharSequence" to TypeShape.Kind.TEXT, "java.lang.Character" to TypeShape.Kind.TEXT,
            "java.util.UUID" to TypeShape.Kind.TEXT, "java.net.URI" to TypeShape.Kind.TEXT, "java.net.URL" to TypeShape.Kind.TEXT,
            "java.util.Currency" to TypeShape.Kind.TEXT, "java.util.Locale" to TypeShape.Kind.TEXT,
            "java.lang.Boolean" to TypeShape.Kind.BOOLEAN,
            "java.lang.Integer" to TypeShape.Kind.INTEGER, "java.lang.Long" to TypeShape.Kind.INTEGER, "java.lang.Short" to TypeShape.Kind.INTEGER,
            "java.lang.Byte" to TypeShape.Kind.INTEGER, "java.math.BigInteger" to TypeShape.Kind.INTEGER,
            "java.lang.Double" to TypeShape.Kind.DECIMAL, "java.lang.Float" to TypeShape.Kind.DECIMAL, "java.math.BigDecimal" to TypeShape.Kind.DECIMAL,
        )

        /** Jackson annotations that are read here or change nothing in the names and kinds of the fields. */
        private val KNOWN = setOf(
            "JsonProperty", "JsonIgnore", "JsonAlias", "JsonInclude", "JsonIgnoreProperties", "JsonPropertyOrder", "JsonNaming",
            "JsonPropertyDescription", "JsonClassDescription", "JsonCreator", "JsonManagedReference", "JsonBackReference", "JsonRootName",
        )

        /** On a field: its JSON may be anything. */
        private val RESHAPING = setOf(
            JSON + "JsonFormat", "com.fasterxml.jackson.databind.annotation.JsonSerialize",
            "com.fasterxml.jackson.databind.annotation.JsonDeserialize", "tools.jackson.databind.annotation.JsonSerialize",
            "tools.jackson.databind.annotation.JsonDeserialize",
        )

        private val RESPONSE_ADVICES = listOf(
            "org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice",
        )
        private val DECODERS = listOf("feign.codec.Decoder")

        private fun customisations(project: Project): Set<String> =
            CachedValuesManager.getManager(project).getCachedValue(project) {
                val facade = JavaPsiFacade.getInstance(project)
                val found = (RESPONSE_ADVICES + DECODERS).filter { base ->
                    facade.findClasses(base, GlobalSearchScope.allScope(project)).any { cls ->
                        ClassInheritorsSearch.search(cls, GlobalSearchScope.projectScope(project), true).findFirst() != null
                    }
                }.toSet()
                CachedValueProvider.Result.create(found, CodeStructureTracker.getInstance(project))
            }
    }
}
