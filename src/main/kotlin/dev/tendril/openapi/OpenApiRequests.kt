package dev.tendril.openapi

import com.google.gson.GsonBuilder
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import dev.tendril.calls.CallMatching
import dev.tendril.endpoints.EndpointRequests
import dev.tendril.endpoints.EndpointScanner
import dev.tendril.feign.FeignRequests
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner

/** An OpenAPI operation as an `.http` request, and the code it belongs to. */
object OpenApiRequests {
    private val pretty = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()

    /**
     * Where the requests go: the document's first server when it is absolute, else that path under the source's
     * address, else `{{baseUrl}}`.
     */
    fun baseUrl(source: ApiSource, doc: OpenApiDoc): String {
        val server = doc.servers.firstOrNull()?.trimEnd('/')
        if (server != null && server.startsWith("http")) return server
        val base = source.baseUrl?.trimEnd('/') ?: "{{baseUrl}}"
        return if (server.isNullOrEmpty()) base else base + "/" + server.trimStart('/')
    }

    /** JetBrains HTTP Client format; path, query and header parameters become `{{name}}` placeholders. */
    fun http(source: ApiSource, doc: OpenApiDoc, op: ApiOperation): String = buildString {
        append("### ${op.title}\n")
        val path = Regex("\\{([^}/]+)}").replace(op.path) { "{{${variable(it.groupValues[1])}}}" }
        val query = op.parameters.filter { it.location == "query" }
            .joinToString("&") { "${it.name}={{${variable(it.name)}}}" }
        append(EndpointRequests.verbOf(op.method)).append(' ').append(baseUrl(source, doc)).append(path)
        if (query.isNotEmpty()) append('?').append(query)
        append('\n')
        for (h in op.parameters.filter { it.location == "header" }) append("${h.name}: {{${variable(h.name)}}}\n")
        val body = op.requestBody
        if (body != null) {
            append("Content-Type: ${body.contentType}\n\n")
            val sample = SchemaSamples.of(doc, body.schema)
            append(if (sample != null && body.contentType.contains("json")) pretty.toJson(sample) else "").append('\n')
        }
    }

    private fun variable(name: String) = name.replace(Regex("[^A-Za-z0-9_]+"), "_")

    /**
     * The code an operation stands for: the controller method serving it (for the application's own document or a
     * spec file), or the Feign methods calling it (for a Feign source). Needs a read action.
     */
    fun targets(project: Project, source: ApiSource, doc: OpenApiDoc, op: ApiOperation): List<PsiElement> {
        if (source.kind == ApiSource.Kind.FEIGN) {
            val selected = FeignResolver.selectedProfile(project)
            val opPath = fullPath(source, doc, op)
            return FeignScanner.cached(project)
                .map { FeignResolver.resolve(project, it, selected) }
                .filter { it.name.ifBlank { it.def.className } in source.clients }
                .flatMap { info -> info.def.calls.filter { matches(op.method, opPath, it.httpMethod, FeignRequests.path(info, it)) } }
                .mapNotNull { it.method.element }
        }
        return EndpointScanner.cached(project)
            .filter { matches(op.method, op.path, it.httpMethod, it.path) }
            .mapNotNull { it.method.element }
            .distinct()
    }

    /** The operation's path with the path part of the server (`/api` of `http://x/api`) in front, as a Feign client would call it. */
    private fun fullPath(source: ApiSource, doc: OpenApiDoc, op: ApiOperation): String {
        val server = baseUrl(source, doc)
        val serverPath = CallMatching.parseUrl(server).path.takeIf { server.startsWith("http") }.orEmpty()
        val clientPath = source.baseUrl?.let { CallMatching.parseUrl(it).path }.orEmpty()
        return CallMatching.join(serverPath.removePrefix(clientPath), op.path)
    }

    private fun matches(opMethod: String, opPath: String, codeMethod: String, codePath: String) =
        CallMatching.methodMatches(codeMethod, opMethod) && CallMatching.pathMatches(codePath, opPath)
}
