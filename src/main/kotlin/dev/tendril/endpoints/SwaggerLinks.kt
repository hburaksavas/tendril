package dev.tendril.endpoints

import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiMethod
import com.intellij.psi.search.GlobalSearchScope
import dev.tendril.calls.CallMatching
import dev.tendril.config.firstNonBlank
import dev.tendril.feign.FeignCall
import dev.tendril.feign.FeignClientInfo
import dev.tendril.feign.FeignRequests

/**
 * Swagger UI addresses that open on one operation: `<base>/swagger-ui.html#/<tag>/<operationId>`, with the tag and
 * operation id springdoc-openapi (or springfox) gives the mapping. Swagger UI follows the anchor when deep linking is
 * on; otherwise the page opens at the top. Needs a read action.
 */
object SwaggerLinks {
    private const val OPERATION = "io.swagger.v3.oas.annotations.Operation"
    private const val TAG = "io.swagger.v3.oas.annotations.tags.Tag"
    private const val TAGS = "io.swagger.v3.oas.annotations.tags.Tags"
    private const val API = "io.swagger.annotations.Api"
    private const val API_OPERATION = "io.swagger.annotations.ApiOperation"

    enum class Library { SPRINGDOC, SPRINGFOX }

    private val SPRINGDOC_CLASSES = listOf(
        "org.springdoc.core.properties.SwaggerUiConfigProperties",
        "org.springdoc.core.SwaggerUiConfigProperties",
        "org.springdoc.webmvc.ui.SwaggerConfig",
        "org.springdoc.webflux.ui.SwaggerConfig",
    )
    private val SPRINGFOX_CLASSES = listOf(
        "springfox.documentation.swagger2.annotations.EnableSwagger2",
        "springfox.documentation.oas.annotations.EnableOpenApi",
        "springfox.boot.starter.autoconfigure.OpenApiAutoConfiguration",
    )

    /** Which Swagger UI the project serves, or null when neither library is on the class path. */
    fun library(project: Project): Library? {
        val facade = JavaPsiFacade.getInstance(project)
        val scope = GlobalSearchScope.allScope(project)
        return when {
            SPRINGDOC_CLASSES.any { facade.findClass(it, scope) != null } -> Library.SPRINGDOC
            SPRINGFOX_CLASSES.any { facade.findClass(it, scope) != null } -> Library.SPRINGFOX
            else -> null
        }
    }

    /** The project's own Swagger UI on [e]; null when the project has no Swagger UI. */
    fun url(project: Project, e: Endpoint): String? {
        val library = library(project) ?: return null
        return uiUrl(project, EndpointRequests.baseUrl(project), library) + anchor(project, e, library)
    }

    /**
     * The Swagger UI of the service a Feign call goes to. When the called mapping is in this project the link opens
     * on its operation, else on the page. Null when the client has no address.
     */
    fun url(project: Project, info: FeignClientInfo, call: FeignCall?): String? {
        val base = info.resolution.url?.trimEnd('/')?.takeIf { it.startsWith("http") && "\${" !in it } ?: return null
        val library = library(project) ?: Library.SPRINGDOC
        val page = base + DEFAULT_PATHS.getValue(library)
        call ?: return page
        val path = FeignRequests.path(info, call)
        val target = EndpointScanner.cached(project).filter {
            CallMatching.methodMatches(call.httpMethod, it.httpMethod) && CallMatching.pathMatches(path, it.path)
        }.distinctBy { it.method.element }.singleOrNull() ?: return page
        return page + anchor(project, target, library)
    }

    private val DEFAULT_PATHS = mapOf(Library.SPRINGDOC to "/swagger-ui.html", Library.SPRINGFOX to "/swagger-ui/index.html")

    /** `springdoc.swagger-ui.path` (default `/swagger-ui.html`) under the application's base address. */
    private fun uiUrl(project: Project, base: String, library: Library): String {
        if (library == Library.SPRINGFOX) return base + DEFAULT_PATHS.getValue(library)
        val path = EndpointRequests.configValue(project, "springdoc.swagger-ui.path")?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_PATHS.getValue(library)
        return base + "/" + path.trimStart('/')
    }

    /** `#/tag/operationId`, `#/tag` when the operation id is ambiguous, or nothing when deep linking is turned off. */
    private fun anchor(project: Project, e: Endpoint, library: Library): String {
        val deepLinking = EndpointRequests.configValue(project, "springdoc.swagger-ui.deep-linking")
            ?: EndpointRequests.configValue(project, "springdoc.swagger-ui.deepLinking")
        if (library == Library.SPRINGDOC && deepLinking?.trim() == "false") return ""
        val method = e.method.element ?: return ""
        val tag = tagOf(method, library) ?: return ""
        val operation = operationIdOf(project, method, e, library)
        return "#/" + encode(tag) + (operation?.let { "/" + encode(it) } ?: "")
    }

    internal fun tagOf(method: PsiMethod, library: Library): String? {
        val cls = method.containingClass ?: return null
        if (library == Library.SPRINGFOX) {
            method.getAnnotation(API_OPERATION)?.let { EndpointScanner.attrValues(it, "tags").firstOrNull(String::isNotBlank) }?.let { return it }
            cls.getAnnotation(API)?.let { EndpointScanner.attrValues(it, "tags").firstOrNull(String::isNotBlank) }?.let { return it }
            return kebab(cls.name ?: return null)
        }
        method.getAnnotation(OPERATION)?.let { EndpointScanner.attrValues(it, "tags").firstOrNull(String::isNotBlank) }?.let { return it }
        tagNames(method)?.let { return it }
        tagNames(cls)?.let { return it }
        return kebab(cls.name ?: return null)
    }

    private fun tagNames(owner: com.intellij.psi.PsiModifierListOwner): String? {
        owner.getAnnotation(TAG)?.firstNonBlank("name")?.let { return it }
        val tags = owner.getAnnotation(TAGS)?.findDeclaredAttributeValue("value") ?: return null
        val first = (tags as? com.intellij.psi.PsiArrayInitializerMemberValue)?.initializers?.firstOrNull() ?: tags
        return (first as? com.intellij.psi.PsiAnnotation)?.firstNonBlank("name")
    }

    /**
     * springdoc: `@Operation(operationId)`, else the method name. A name several mappings share gets a `_1` suffix
     * in an order Swagger does not promise, so then there is no operation id and the link opens the tag.
     * springfox: `getOrderUsingGET`.
     */
    private fun operationIdOf(project: Project, method: PsiMethod, e: Endpoint, library: Library): String? {
        if (library == Library.SPRINGFOX) {
            method.getAnnotation(API_OPERATION)?.firstNonBlank("nickname")?.let { return it }
            return method.name + "Using" + EndpointRequests.verbOf(e.httpMethod)
        }
        method.getAnnotation(OPERATION)?.firstNonBlank("operationId")?.let { return it }
        val sameName = EndpointScanner.cached(project).count {
            it.methodName == method.name && it.method.element?.getAnnotation(OPERATION)?.firstNonBlank("operationId") == null
        }
        return method.name.takeIf { sameName <= 1 }
    }

    /** springdoc's default tag: `OrderController` -> `order-controller`, `V2Api` -> `v-2-api`. */
    internal fun kebab(name: String): String =
        name.replace(Regex("(?<=[A-Z])(?=[A-Z][a-z])|(?<=[^A-Z])(?=[A-Z])|(?<=[A-Za-z])(?=[^A-Za-z])"), "-").lowercase()

    /** Swagger UI writes spaces in tags as `%20`. */
    private fun encode(s: String) = java.net.URLEncoder.encode(s.trim(), Charsets.UTF_8).replace("+", "%20")
}
