package dev.tendril.openapi

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import dev.tendril.config.TendrilSettings
import dev.tendril.endpoints.EndpointRequests
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner
import dev.tendril.http.HttpExecutor
import org.jetbrains.yaml.YAMLLanguage
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLMapping
import org.jetbrains.yaml.psi.YAMLQuotedText
import org.jetbrains.yaml.psi.YAMLScalar
import org.jetbrains.yaml.psi.YAMLSequence
import org.jetbrains.yaml.psi.YAMLValue
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Where an OpenAPI document comes from: the application's own `/v3/api-docs`, the service a Feign client calls,
 * an address the user added, or a spec file in the project. [baseUrl] is where its requests go when the document
 * names no absolute server.
 */
class ApiSource(
    val kind: Kind,
    val label: String,
    val url: String?,
    val file: VirtualFile?,
    val baseUrl: String?,
    /** For a Feign source: the client names that call this address. */
    val clients: List<String> = emptyList(),
) {
    enum class Kind { APPLICATION, FEIGN, URL, FILE }

    val key: String get() = url ?: file?.url ?: label
    override fun toString() = label
}

/** A loaded document, or why it could not be loaded. [cachedAt] is set when the address did not answer and the last copy was used. */
class LoadedDoc(val source: ApiSource, val doc: OpenApiDoc?, val error: String?, val cachedAt: Long? = null)

object OpenApiSources {
    const val DEFAULT_DOCS_PATH = "/v3/api-docs"

    /** Needs a read action in smart mode. */
    fun discover(project: Project): List<ApiSource> {
        val out = mutableListOf<ApiSource>()
        val own = EndpointRequests.baseUrl(project)
        val docsPath = EndpointRequests.configValue(project, "springdoc.api-docs.path")?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_DOCS_PATH
        out += ApiSource(ApiSource.Kind.APPLICATION, "This application  ${own.removePrefix("http://")}", own + "/" + docsPath.trimStart('/'), null, own)

        val selected = FeignResolver.selectedProfile(project)
        FeignScanner.cached(project)
            .mapNotNull { def -> FeignResolver.resolve(project, def, selected).takeIf { usable(it.resolution.url) } }
            .groupBy { it.resolution.url!!.trimEnd('/') }
            .forEach { (base, infos) ->
                val names = infos.map { it.name.ifBlank { it.def.className } }.distinct()
                out += ApiSource(ApiSource.Kind.FEIGN, "${feignLabel(names)}  ${base.removePrefix("http://")}", base + DEFAULT_DOCS_PATH, null, base, names)
            }

        for (url in TendrilSettings.getInstance(project).state.apiDocsUrls) {
            out += ApiSource(ApiSource.Kind.URL, url.removePrefix("http://"), url, null, origin(url))
        }
        for (file in specFiles(project)) {
            out += ApiSource(ApiSource.Kind.FILE, VfsUtilCore.getRelativePath(file, project.guessProjectDir() ?: file.parent) ?: file.name, null, file, null)
        }
        return out.distinctBy { it.key }
    }

    /** `orders-api`, or `orders-api +4` when more clients call the same address; the combo's tooltip names them all. */
    internal fun feignLabel(names: List<String>): String =
        if (names.size <= 1) names.firstOrNull().orEmpty() else "${names.first()} +${names.size - 1}"

    private fun usable(url: String?) = url != null && url.startsWith("http") && "\${" !in url && "{{" !in url

    /** `http://host:8081/x/y` -> `http://host:8081`. */
    internal fun origin(url: String): String? = Regex("^(https?://[^/?#]+)").find(url)?.groupValues?.get(1)

    /** `openapi*.yaml`, `*api-docs*.json`, `swagger*.yml` … in the project whose start says `openapi: 3`. */
    private fun specFiles(project: Project): List<VirtualFile> {
        val scope = GlobalSearchScope.projectScope(project)
        return listOf("yaml", "yml", "json").flatMap { FilenameIndex.getAllFilesByExt(project, it, scope) }
            .filter { f -> f.name.lowercase().let { "openapi" in it || "swagger" in it || "api-docs" in it || "apidocs" in it } }
            .filter { f -> f.length < MAX_FILE && head(f).contains(Regex("[\"']?openapi[\"']?\\s*:\\s*[\"']?3")) }
            .sortedBy { it.path }
            .take(20)
    }

    private fun head(f: VirtualFile): String = try {
        f.inputStream.use { String(it.readNBytes(4096), Charsets.UTF_8) }
    } catch (_: Exception) {
        ""
    }

    /** Fetches or reads [source]. Call on a pooled thread, outside a read action (it may wait on the network). */
    fun load(project: Project, source: ApiSource): LoadedDoc {
        if (source.file != null) {
            return try {
                LoadedDoc(source, ReadAction.compute<OpenApiDoc, Exception> {
                    val psi = PsiManager.getInstance(project).findFile(source.file)
                    if (psi is YAMLFile) OpenApiParser.parse(OpenApiYaml.toJson(psi))
                    else OpenApiParser.parseJson(VfsUtilCore.loadText(source.file))
                }, null)
            } catch (e: Exception) {
                LoadedDoc(source, null, e.message ?: e.toString())
            }
        }
        val url = source.url ?: return LoadedDoc(source, null, "No address")
        val fetched = runCatching { fetch(url) }
        val text = fetched.getOrNull()
        if (text != null) {
            return try {
                val doc = parseText(project, text)
                cacheFile(url).let { Files.createDirectories(it.parent); Files.writeString(it, text) }
                LoadedDoc(source, doc, null)
            } catch (e: Exception) {
                LoadedDoc(source, null, e.message ?: e.toString())
            }
        }
        val reason = fetched.exceptionOrNull()?.let { describe(it, url) } ?: "No answer from $url"
        val cache = cacheFile(url)
        if (Files.isRegularFile(cache)) {
            val doc = runCatching { parseText(project, Files.readString(cache)) }.getOrNull()
            if (doc != null) return LoadedDoc(source, doc, reason, Files.getLastModifiedTime(cache).toMillis())
        }
        return LoadedDoc(source, null, reason)
    }

    /** The document last fetched from [url], without asking the network; null when there is none. */
    internal fun fetchedBefore(project: Project, url: String): OpenApiDoc? {
        val file = cacheFile(url)
        val at = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrNull() ?: return null
        parsed[url]?.takeIf { it.first == at }?.let { return it.second }
        val doc = try {
            parseText(project, Files.readString(file))
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (_: Exception) {
            null
        }
        parsed[url] = at to doc
        return doc
    }

    private val parsed = ConcurrentHashMap<String, Pair<Long, OpenApiDoc?>>()

    /** Why [url] gave no document; network failures are worded as in the `.http` panel. */
    internal fun describe(e: Throwable, url: String): String = when {
        e is HttpStatus && e.code == 404 -> "$url answered 404. Is springdoc-openapi on its class path?"
        e is HttpStatus && e.code == 407 -> "$url: the proxy asks for a login. Set it in Settings | Appearance & Behavior | System Settings | HTTP Proxy"
        e is HttpStatus -> "$url answered ${e.code}"
        else -> HttpExecutor.describe(e, url, READ_TIMEOUT.seconds).let { text ->
            val local = runCatching { java.net.URI.create(url).host }.getOrNull()?.let { it == "localhost" || it == "127.0.0.1" } == true
            if (local && text.endsWith("(connection refused)")) "$text. Is the application running?" else text
        }
    }

    internal class HttpStatus(val code: Int) : Exception("HTTP $code")

    private fun fetch(url: String): String {
        // springdoc builds the document on the first request after startup, which takes long in a large
        // application. The load runs on a pooled thread and a newer load discards its result, so waiting is harmless.
        // HttpExecutor goes through the IDE's proxy and certificates, as a Feign service is often behind a company proxy.
        val accept = "Accept" to "application/json, application/yaml;q=0.9, */*;q=0.5"
        val response = HttpExecutor.send(dev.tendril.http.ParsedRequest("GET", url, listOf(accept), null), READ_TIMEOUT)
        if (response.status !in 200..299) throw HttpStatus(response.status)
        return response.body
    }

    /** JSON, or YAML (an `openapi.yaml` served as is). */
    internal fun parseText(project: Project, text: String): OpenApiDoc {
        if (text.trimStart().startsWith("{")) return OpenApiParser.parseJson(text)
        val json = ReadAction.compute<JsonElement, Exception> {
            val file = PsiFileFactory.getInstance(project).createFileFromText("api-docs.yaml", YAMLLanguage.INSTANCE, text) as YAMLFile
            OpenApiYaml.toJson(file)
        }
        return OpenApiParser.parse(json)
    }

    private fun cacheFile(url: String): Path =
        Path.of(PathManager.getSystemPath(), "tendril", "openapi", Integer.toHexString(url.hashCode()) + ".txt")

    private const val MAX_FILE = 20L * 1024 * 1024
    private val READ_TIMEOUT: Duration = Duration.ofMinutes(3)
}

/** YAML PSI to JSON, with plain scalars typed the way YAML 1.2 reads them (`true`, `12`, `1.5`, `null`). */
object OpenApiYaml {
    fun toJson(file: YAMLFile): JsonElement = value(file.documents.firstOrNull()?.topLevelValue)

    private fun value(v: YAMLValue?): JsonElement = when (v) {
        null -> JsonNull.INSTANCE
        is YAMLMapping -> JsonObject().apply { v.keyValues.forEach { kv -> add(kv.keyText, value(kv.value)) } }
        is YAMLSequence -> JsonArray().apply { v.items.forEach { add(value(it.value)) } }
        is YAMLQuotedText -> JsonPrimitive(v.textValue)
        is YAMLScalar -> if (v.isMultiline) JsonPrimitive(v.textValue) else plain(v.textValue)
        else -> JsonPrimitive(v.text)
    }

    private fun plain(text: String): JsonElement = when {
        text == "true" || text == "false" -> JsonPrimitive(text.toBoolean())
        text == "null" || text == "~" || text.isEmpty() -> JsonNull.INSTANCE
        Regex("-?(0|[1-9]\\d*)").matches(text) -> text.toLongOrNull()?.let { JsonPrimitive(it) } ?: JsonPrimitive(text)
        Regex("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][-+]?\\d+)?").matches(text) -> JsonPrimitive(text.toDouble())
        else -> JsonPrimitive(text)
    }
}
