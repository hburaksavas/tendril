package dev.tendril.endpoints

import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiType
import dev.tendril.config.ConfigNavigation
import dev.tendril.config.ConfigProfiles
import dev.tendril.config.firstNonBlank

/** Turns an [Endpoint] into something you can send: URL, cURL command, or an `.http` request. Needs a read action. */
object EndpointRequests {
    private const val PKG = "org.springframework.web.bind.annotation."
    private const val REQUEST_BODY = PKG + "RequestBody"
    private const val REQUEST_PARAM = PKG + "RequestParam"
    private const val REQUEST_HEADER = PKG + "RequestHeader"

    fun url(project: Project, e: Endpoint): String = baseUrl(project) + e.path

    fun curl(project: Project, e: Endpoint): String {
        val parts = mutableListOf("curl -g -X ${verb(e)}")
        for ((header, value) in headersOf(e.method.element)) parts += "-H '$header: $value'"
        val body = bodyOf(e.method.element, oneLine = true)
        if (body != null) parts += "-H 'Content-Type: application/json'"
        parts += "'${url(project, e)}${query(e)}'"
        if (body != null) parts += "-d '${body.replace("'", "'\\''")}'"
        return parts.joinToString(" \\\n  ")
    }

    /** JetBrains HTTP Client format; path variables become `{{name}}` placeholders. */
    fun http(project: Project, e: Endpoint): String = buildString {
        val path = Regex("\\{([^}/]+)}").replace(e.path) { "{{${it.groupValues[1].substringBefore(':')}}}" }
        append("### ${e.className}.${e.methodName}\n")
        append("${verb(e)} ${baseUrl(project)}$path${query(e)}\n")
        for ((header, value) in headersOf(e.method.element)) append("$header: $value\n")
        val body = body(e)
        if (body != null) append("Content-Type: application/json\n\n").append(body).append('\n')
    }

    private fun verb(e: Endpoint) = verbOf(e.httpMethod)

    /**
     * `@RequestHeader` parameters as `Name: {{Name}}` placeholders, or the parameter's `defaultValue`. A map or
     * `HttpHeaders` parameter takes every header, so it names none and is left out.
     */
    internal fun headersOf(method: PsiMethod?): List<Pair<String, String>> =
        method?.parameterList?.parameters.orEmpty().mapNotNull { p ->
            val ann = p.getAnnotation(REQUEST_HEADER) ?: return@mapNotNull null
            val cls = (p.type as? PsiClassType)?.resolve()
            if (cls != null && (com.intellij.psi.util.InheritanceUtil.isInheritor(cls, "java.util.Map") ||
                    cls.qualifiedName == "org.springframework.http.HttpHeaders")) return@mapNotNull null
            val name = ann.firstNonBlank("value", "name") ?: p.name
            val default = ann.firstNonBlank("defaultValue")?.takeUnless { it.startsWith("\n\t\t\n") } // ValueConstants.DEFAULT_NONE
            name to (default ?: "{{${name.replace(Regex("[^A-Za-z0-9]+"), "_")}}}")
        }

    internal fun verbOf(httpMethod: String) = if (httpMethod == "ANY") "GET" else httpMethod

    /** `{id}` / `{id:regex}` -> `{{id}}` for the HTTP client. */
    internal fun httpPath(path: String): String =
        Regex("\\{([^}/]+)}").replace(path) { "{{${it.groupValues[1].substringBefore(':')}}}" }

    /** Opens [text] as a scratch `.http` file. */
    internal fun openHttpScratch(project: Project, fileName: String, text: String) {
        // creating a file is a write action; callers may be in a "modality any" callback, which is not write-safe
        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater({
            val file = com.intellij.ide.scratch.ScratchRootType.getInstance()
                .createScratchFile(project, fileName, null, text) ?: return@invokeLater
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).openFile(file, true)
        }, com.intellij.openapi.application.ModalityState.nonModal(), project.disposed)
    }

    /**
     * http://localhost:<server.port or 8080><server.servlet.context-path>, read from the project's config files for the
     * chosen profile. With [fallback] false only the config of [selected] (null: the default config) is read.
     */
    fun baseUrl(
        project: Project,
        selected: String? = dev.tendril.feign.FeignResolver.selectedProfile(project),
        fallback: Boolean = true,
    ): String {
        val profiles = ConfigProfiles.effectiveProfiles(project, selected)
        fun value(key: String) = dev.tendril.feign.FeignResolver.valueFor(ConfigNavigation.allConfigElements(project, key), profiles, fallback)
        val port = value("server.port")?.takeIf { it.all(Char::isDigit) } ?: "8080"
        val context = value("server.servlet.context-path")?.trim('/')?.takeIf { it.isNotEmpty() }
        return "http://localhost:$port" + (context?.let { "/$it" } ?: "")
    }

    /**
     * Where the actuator answers, from the config files: `management.server.port` when the management endpoints run
     * on their own port, else the server's; `management.endpoints.web.base-path` (default `/actuator`).
     */
    fun actuatorUrl(project: Project): String {
        fun digits(key: String) = configValue(project, key)?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        val managementPort = digits("management.server.port")
        val port = managementPort ?: digits("server.port") ?: "8080"
        val context = if (managementPort != null) configValue(project, "management.server.base-path")
        else configValue(project, "server.servlet.context-path")
        val base = configValue(project, "management.endpoints.web.base-path")?.trim('/')?.takeIf { it.isNotEmpty() } ?: "actuator"
        return "http://localhost:$port" + (context?.trim('/')?.takeIf { it.isNotEmpty() }?.let { "/$it" } ?: "") + "/$base"
    }

    internal fun configValue(project: Project, key: String): String? {
        val profiles = ConfigProfiles.effectiveProfiles(project, dev.tendril.feign.FeignResolver.selectedProfile(project))
        return dev.tendril.feign.FeignResolver.valueFor(ConfigNavigation.allConfigElements(project, key), profiles)
    }

    private fun query(e: Endpoint): String = queryOf(e.method.element, controller = true)

    /**
     * `?a=value&b=value` from the `@RequestParam` parameters, plus the fields of a Feign `@SpringQueryMap` /
     * `@QueryMap` object with sample values; a map there becomes `{{query}}`, since its keys are only known at runtime.
     *
     * With [controller], [method] is a Spring MVC handler, where data binding also fills a DTO, record or data class
     * parameter from the query: one that is unannotated or `@ModelAttribute` gives one parameter per property, nested
     * objects as `address.city`. An unannotated simple parameter is a request parameter, and a `Pageable` gives
     * `page` and `size`.
     */
    internal fun queryOf(method: PsiMethod?, controller: Boolean = false): String {
        method ?: return ""
        val parts = method.parameterList.parameters.flatMap { p ->
            p.getAnnotation(REQUEST_PARAM)?.let { ann -> return@flatMap listOf("${ann.firstNonBlank("value", "name") ?: p.name}=value") }
            when {
                QUERY_MAPS.any { p.getAnnotation(it) != null } -> queryMapOf(p.type, nested = false)
                controller -> boundQueryOf(p)
                else -> emptyList()
            }
        }
        return if (parts.isEmpty()) "" else parts.joinToString("&", prefix = "?")
    }

    private val QUERY_MAPS = listOf("org.springframework.cloud.openfeign.SpringQueryMap", "feign.QueryMap")
    private const val MODEL_ATTRIBUTE = PKG + "ModelAttribute"

    /** Annotations that leave a parameter to data binding. */
    private val BINDING_NEUTRAL = setOf(
        MODEL_ATTRIBUTE, "jakarta.validation.Valid", "javax.validation.Valid", "org.springframework.validation.annotation.Validated",
    )

    /** What Spring MVC binds from the query for a parameter with no `@RequestParam`. */
    private fun boundQueryOf(p: com.intellij.psi.PsiParameter): List<String> {
        if (p.annotations.any { !isNullability(it) && it.qualifiedName !in BINDING_NEUTRAL }) return emptyList()
        val name = (p.type as? PsiClassType)?.resolve()?.qualifiedName
        if (name == "org.springframework.data.domain.Pageable") return listOf("page=0", "size=20")
        if (isSimple(p.type)) {
            return if (p.getAnnotation(MODEL_ATTRIBUTE) == null) listOf("${p.name}=value") else emptyList()
        }
        if (name == null || FRAMEWORK.any { name.startsWith(it) }) return emptyList()
        return queryMapOf(p.type, nested = true)
    }

    /** Packages whose types a handler gets resolved by Spring (request, principal, model, locale …), not bound. */
    private val FRAMEWORK = listOf("java.", "javax.", "jakarta.", "kotlin.", "kotlinx.", "org.springframework.", "reactor.", "feign.")

    private fun isSimple(type: PsiType): Boolean {
        if (type is com.intellij.psi.PsiPrimitiveType) return true
        val cls = (type as? PsiClassType)?.resolve() ?: return false
        if (cls.isEnum) return true
        val name = cls.qualifiedName ?: return false
        return name.startsWith("java.lang.") && name != "java.lang.Object" || name.startsWith("java.time.") ||
            name in setOf("java.util.UUID", "java.util.Date", "java.math.BigDecimal", "java.math.BigInteger")
    }

    /**
     * The query for an object: one parameter per field (superclass fields too), named by the field or its
     * `@feign.Param`, not by Jackson annotations; a list gives one sample. Nested objects are left out, as Feign's
     * encoder does, or with [nested] written as `outer.inner=…`, as Spring's data binding reads them.
     */
    private fun queryMapOf(type: PsiType, nested: Boolean, prefix: String = "", seen: Set<String> = emptySet()): List<String> {
        val cls = (type as? PsiClassType)?.resolve() ?: return emptyList()
        if (com.intellij.psi.util.InheritanceUtil.isInheritor(cls, "java.util.Map")) return if (prefix.isEmpty()) listOf("{{query}}") else emptyList()
        val qualified = cls.qualifiedName ?: return emptyList()
        if (qualified in seen || seen.size > 3) return emptyList()
        val fields: List<Pair<String, PsiType>> = if (cls.isRecord) cls.recordComponents.map { it.name to it.type }
        else generateSequence(cls) { it.superClass }.takeWhile { it.qualifiedName?.startsWith("java.") != true }.toList()
            .asReversed().flatMap { c ->
                c.fields.filter {
                    it !is com.intellij.psi.PsiEnumConstant && !it.hasModifierProperty(com.intellij.psi.PsiModifier.STATIC) &&
                        !it.hasModifierProperty(com.intellij.psi.PsiModifier.TRANSIENT)
                }.map { f -> (f.getAnnotation("feign.Param")?.firstNonBlank("value") ?: f.name) to f.type }
            }
        return fields.flatMap { (name, fieldType) ->
            val sample = dev.tendril.mocks.SampleJson.of(fieldType)
            val scalar = if (sample is com.google.gson.JsonArray) sample.firstOrNull() else sample
            when {
                scalar != null && scalar.isJsonPrimitive ->
                    listOf("$prefix$name=${java.net.URLEncoder.encode(scalar.asString, Charsets.UTF_8)}")
                nested && sample is com.google.gson.JsonObject -> {
                    val fieldName = (fieldType as? PsiClassType)?.resolve()?.qualifiedName
                    if (fieldName == null || FRAMEWORK.any { fieldName.startsWith(it) }) emptyList()
                    else queryMapOf(fieldType, true, "$prefix$name.", seen + qualified)
                }
                else -> emptyList()
            }
        }
    }

    private fun body(e: Endpoint): String? = bodyOf(e.method.element)

    private val pretty = com.google.gson.GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
    private val compact = com.google.gson.GsonBuilder().disableHtmlEscaping().create()

    /**
     * A sample JSON body for the `@RequestBody` parameter of [method], built from its type (fields of DTOs, records
     * and Kotlin data classes with `@JsonProperty` names, one element per collection). With [implicit], as for a
     * Feign method, an unannotated parameter is the body too. Pretty-printed, or on one line with [oneLine].
     */
    internal fun bodyOf(method: PsiMethod?, implicit: Boolean = false, oneLine: Boolean = false): String? {
        val params = method?.parameterList?.parameters ?: return null
        val param = params.firstOrNull { it.getAnnotation(REQUEST_BODY) != null }
            ?: params.takeIf { implicit }?.firstOrNull { p -> p.annotations.all(::isNullability) && !isNotBody(p.type) }
            ?: return null
        val sample = dev.tendril.mocks.SampleJson.of(param.type) ?: return null
        return (if (oneLine) compact else pretty).toJson(sample)
    }

    /** Kotlin light parameters carry these without anyone writing them. */
    private fun isNullability(a: com.intellij.psi.PsiAnnotation) = a.qualifiedName?.startsWith("org.jetbrains.annotations.") == true

    /** Parameters Feign handles itself, never the body. */
    private fun isNotBody(type: PsiType): Boolean {
        val name = (type as? PsiClassType)?.resolve()?.qualifiedName ?: return false
        return name == "java.net.URI" || name.startsWith("feign.") || name.startsWith("org.springframework.data.domain.")
    }
}
