package dev.tendril.http

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.openapi.project.Project
import com.intellij.openapi.application.ApplicationManager
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import kotlin.random.Random

class ParsedRequest(val method: String, val url: String, val headers: List<Pair<String, String>>, val body: String?, val followRedirects: Boolean = true)

class HttpResult(
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: String,
    val millis: Long,
    val bytes: Int,
)

/** A small reader for the `.http` request format Tendril generates (and the common subset people write by hand). */
object HttpRequestText {
    private val VARIABLE = Regex("""\{\{\s*([^{}]+?)\s*}}""")
    private val FILE_VARIABLE = Regex("""^@(\w[\w.-]*)\s*=\s*(.*)$""")
    private val METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH", "HEAD", "OPTIONS", "TRACE")

    /** Names of the `{{variables}}` used in [text]; `{{$uuid}}`-style dynamic ones are not included. */
    fun variables(text: String): List<String> =
        // commented lines (`# Authorization: Bearer {{token}}`) are optional hints, not required variables
        text.lines().filter { l -> l.trim().let { !it.startsWith("#") && !it.startsWith("//") } }
            .flatMap { VARIABLE.findAll(it).map { m -> m.groupValues[1] }.toList() }
            .filter { !it.startsWith("$") }.distinct()

    /** File-level variables: lines of the form `@name = value`. */
    fun fileVariables(text: String): Map<String, String> =
        text.lines().mapNotNull { FILE_VARIABLE.matchEntire(it.trim())?.let { m -> m.groupValues[1] to m.groupValues[2].trim() } }
            .toMap()

    /** The request that contains line [line]; requests are separated by lines starting with `###`. */
    fun block(text: String, line: Int): String {
        val lines = text.lines()
        val separators = lines.indices.filter { lines[it].startsWith("###") }
        if (separators.isEmpty()) return text
        val index = separators.indexOfLast { it <= line }.coerceAtLeast(0)
        val start = separators[index]
        val end = separators.getOrElse(index + 1) { lines.size }
        return lines.subList(start, end).joinToString("\n")
    }

    fun parse(block: String, variables: Map<String, String>): Result<ParsedRequest> = runCatching {
        val lines = block.lines()
        val requestLine = lines.indexOfFirst {
            val t = it.trim()
            t.isNotEmpty() && !t.startsWith("#") && !t.startsWith("//") && !FILE_VARIABLE.matches(t)
        }
        require(requestLine >= 0) { "No request found. Write a line like: GET http://localhost:8080/api" }

        val head = substitute(lines[requestLine].trim(), variables)
        val parts = head.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val first = parts.first().uppercase()
        val (method, url) = if (first in METHODS && parts.size > 1) first to parts[1] else "GET" to parts.first()

        val headers = mutableListOf<Pair<String, String>>()
        var i = requestLine + 1
        while (i < lines.size && lines[i].isNotBlank()) {
            val t = lines[i].trim()
            i++
            if (t.startsWith("#") || t.startsWith("//")) continue
            val colon = t.indexOf(':')
            if (colon > 0) headers += t.substring(0, colon).trim() to substitute(t.substring(colon + 1).trim(), variables)
        }
        val body = lines.drop(i + 1).joinToString("\n").trim().takeIf { it.isNotEmpty() }?.let { substitute(it, variables) }

        val unresolved = (listOf(url) + headers.map { it.second } + listOfNotNull(body))
            .flatMap { s -> VARIABLE.findAll(s).map { it.groupValues[1] } }.distinct()
        require(unresolved.isEmpty()) {
            "Undefined variable(s): ${unresolved.joinToString(", ")}. Define them as '@name = value' lines " +
                "or in http-client.env.json"
        }
        ParsedRequest(method, url, headers, body)
    }

    private fun substitute(text: String, variables: Map<String, String>): String =
        VARIABLE.replace(text) { m ->
            val name = m.groupValues[1]
            variables[name]?.takeIf { it.isNotEmpty() } ?: dynamic(name) ?: m.value
        }

    private fun dynamic(name: String): String? = when (name) {
        "\$uuid" -> UUID.randomUUID().toString()
        "\$timestamp" -> (System.currentTimeMillis() / 1000).toString()
        "\$randomInt" -> Random.nextInt(0, 1000).toString()
        else -> null
    }
}

/** `http-client.env.json` + `http-client.private.env.json` in the project root: environment -> variables. */
object HttpEnvironments {
    fun load(project: Project): Map<String, Map<String, String>> {
        val base = project.basePath?.let { Path.of(it) } ?: return emptyMap()
        val merged = linkedMapOf<String, MutableMap<String, String>>()
        for (file in listOf("http-client.env.json", "http-client.private.env.json")) {
            val path = base.resolve(file)
            if (!Files.isRegularFile(path)) continue
            val root = runCatching { JsonParser.parseString(Files.readString(path)).asJsonObject }.getOrNull() ?: continue
            for ((env, vars) in root.entrySet()) {
                if (!vars.isJsonObject) continue
                val target = merged.getOrPut(env) { linkedMapOf() }
                for ((k, v) in vars.asJsonObject.entrySet()) if (v.isJsonPrimitive) target[k] = v.asString
            }
        }
        return merged
    }
}

object HttpExecutor {
    const val CONNECT_SECONDS = 10L
    const val RESPONSE_SECONDS = 60L

    /**
     * Requests go through `HttpURLConnection`, the stack the IDE itself uses: the IDE's proxy (manual, auto-detect or
     * PAC) and its login, Windows integrated proxy login (NTLM, Kerberos) that `java.net.http` lacks, HTTP/1.1 (no
     * HTTP/2 upgrade that some proxies and gateways never answer) and the IDE's trust store. Loopback addresses go direct.
     */
    fun send(request: ParsedRequest, responseTimeout: Duration = Duration.ofSeconds(RESPONSE_SECONDS)): HttpResult =
        exchange(request, responseTimeout) {}

    /** Sends [request] on a background thread; cancelling the future abandons it. */
    fun sendAsync(request: ParsedRequest, responseTimeout: Duration = Duration.ofSeconds(RESPONSE_SECONDS)): CompletableFuture<HttpResult> {
        val connection = AtomicReference<HttpURLConnection?>()
        val future = object : CompletableFuture<HttpResult>() {
            override fun cancel(mayInterruptIfRunning: Boolean): Boolean =
                super.cancel(mayInterruptIfRunning).also { runCatching { connection.get()?.disconnect() } }
        }
        executor.execute {
            if (future.isDone) return@execute
            try {
                future.complete(exchange(request, responseTimeout) { c -> connection.set(c); if (future.isCancelled) c.disconnect() })
            } catch (e: Throwable) {
                future.completeExceptionally(e)
            }
        }
        return future
    }

    private val executor = Executors.newCachedThreadPool { r -> Thread(r, "Tendril HTTP request").apply { isDaemon = true } }

    private fun exchange(request: ParsedRequest, responseTimeout: Duration, opened: (HttpURLConnection) -> Unit): HttpResult {
        val uri = URI.create(request.url.trim())
        require(uri.isAbsolute && uri.scheme.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()) {
            "an address starts with http:// or https:// and names a host"
        }
        val method = request.method.uppercase()
        // HttpURLConnection refuses PATCH; that one method goes through java.net.http
        if (method == "PATCH") return patch(uri, request, responseTimeout)

        val url = uri.toURL()
        val connection = url.openConnection(proxyFor(uri)) as HttpURLConnection
        opened(connection)
        if (connection is HttpsURLConnection) ideSslContext()?.let { connection.sslSocketFactory = it.socketFactory }
        connection.connectTimeout = Duration.ofSeconds(CONNECT_SECONDS).toMillis().toInt()
        connection.readTimeout = responseTimeout.toMillis().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        connection.instanceFollowRedirects = request.followRedirects
        connection.useCaches = false
        connection.requestMethod = method
        for ((name, value) in request.headers) connection.addRequestProperty(name, value) // the JDK drops restricted ones

        val started = System.nanoTime()
        // a body on GET would turn it into a POST
        if (method !in setOf("GET", "HEAD", "OPTIONS", "TRACE") && (request.body != null || method in setOf("POST", "PUT"))) {
            val bytes = request.body.orEmpty().toByteArray(StandardCharsets.UTF_8)
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream
        else runCatching { connection.inputStream }.getOrElse { connection.errorStream ?: throw it }
        val bytes = stream?.use { it.readAllBytes() } ?: ByteArray(0)
        val millis = (System.nanoTime() - started) / 1_000_000
        val headers = connection.headerFields.entries.filter { it.key != null }.sortedBy { it.key.lowercase() }
            .flatMap { (k, vs) -> vs.map { k to it } }
        return HttpResult(status, headers, String(bytes, StandardCharsets.UTF_8), millis, bytes.size)
    }

    private fun patch(uri: URI, request: ParsedRequest, responseTimeout: Duration): HttpResult {
        val client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(CONNECT_SECONDS))
            .followRedirects(if (request.followRedirects) HttpClient.Redirect.NORMAL else HttpClient.Redirect.NEVER)
            .apply {
                proxy(object : ProxySelector() {
                    override fun select(target: URI) = listOf(proxyFor(target))
                    override fun connectFailed(target: URI?, address: java.net.SocketAddress?, e: java.io.IOException?) {}
                })
                java.net.Authenticator.getDefault()?.let { authenticator(it) }
                ideSslContext()?.let { sslContext(it) }
            }
            .build()
        val builder = HttpRequest.newBuilder(uri).timeout(responseTimeout)
            .method("PATCH", HttpRequest.BodyPublishers.ofString(request.body.orEmpty()))
        for ((name, value) in request.headers) runCatching { builder.header(name, value) }
        val started = System.nanoTime()
        val response = client.use { it.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray()) }
        val bytes = response.body()
        val headers = response.headers().map().entries.sortedBy { it.key }.flatMap { (k, vs) -> vs.map { k to it } }
        return HttpResult(response.statusCode(), headers, String(bytes, StandardCharsets.UTF_8), (System.nanoTime() - started) / 1_000_000, bytes.size)
    }

    private fun ideSslContext(): SSLContext? =
        if (ApplicationManager.getApplication() == null) null
        else runCatching { com.intellij.util.net.ssl.CertificateManager.getInstance().sslContext }.getOrNull()

    private fun loopback(host: String?): Boolean {
        val h = host?.trim('[', ']')?.lowercase() ?: return false
        return h == "localhost" || h.endsWith(".localhost") || h.startsWith("127.") || h == "::1" || h == "0:0:0:0:0:0:0:1"
    }

    /**
     * The proxy for [uri]: none for loopback addresses and for hosts on the IDE's "No proxy for" list, else what the
     * IDE's proxy settings choose. The list is matched here too, as the IDE splits it only at commas while a list
     * copied from Windows uses semicolons, and knows neither `<local>` nor address ranges.
     */
    internal fun proxyFor(uri: URI): Proxy {
        val host = uri.host ?: return Proxy.NO_PROXY
        if (loopback(host)) return Proxy.NO_PROXY
        val exceptions = if (ApplicationManager.getApplication() == null) null else runCatching {
            (com.intellij.util.net.ProxySettings.getInstance().getProxyConfiguration()
                as? com.intellij.util.net.ProxyConfiguration.StaticProxyConfiguration)?.exceptions
        }.getOrNull()
        if (exceptions != null && bypasses(exceptions, host, uri.port)) return Proxy.NO_PROXY
        val chosen = runCatching { ProxySelector.getDefault()?.select(uri)?.firstOrNull() }.getOrNull()
        return if (chosen == null || chosen.type() == Proxy.Type.DIRECT) Proxy.NO_PROXY else chosen
    }

    /**
     * Whether [host] (with [port], -1 for none) is on a "No proxy for" list: entries separated by commas, semicolons or
     * spaces; `*` wildcards, a leading dot for a domain and its hosts, an optional scheme and `:port`, `<local>` for
     * names without a dot, and IPv4 ranges such as `10.0.0.0/8`.
     */
    internal fun bypasses(exceptions: String, host: String, port: Int): Boolean {
        val h = host.trim('[', ']').lowercase()
        return exceptions.split(Regex("""[,;\s]+""")).map { it.trim().lowercase() }.filter { it.isNotEmpty() }.any { raw ->
            val entry = raw.substringAfter("://")
            when {
                entry == "<local>" -> '.' !in h && ':' !in h
                Regex("""\d{1,3}(\.\d{1,3}){3}/\d{1,2}""").matches(entry) -> inRange(h, entry)
                else -> {
                    val target = entry.substringBefore('/')
                    val portPart = target.substringAfterLast(':', "").takeIf { it.isNotEmpty() && it.all(Char::isDigit) && target.count { c -> c == ':' } == 1 }
                    val name = if (portPart != null) target.substringBeforeLast(':') else target
                    val portMatches = portPart == null || portPart.toIntOrNull() == port
                    val pattern = if (name.startsWith(".")) "*$name" else name
                    portMatches && name.isNotEmpty() && (Regex(pattern.split("*").joinToString(".*") { Regex.escape(it) }).matches(h) ||
                        (name.startsWith(".") && h == name.drop(1)))
                }
            }
        }
    }

    private fun inRange(host: String, cidr: String): Boolean {
        fun ip(text: String): Long? = text.split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return null }
            ?.fold(0L) { acc, n -> (acc shl 8) or n.toLong() }
        val address = ip(host) ?: return false
        val base = ip(cidr.substringBefore('/')) ?: return false
        val bits = cidr.substringAfter('/').toInt().coerceIn(0, 32)
        val mask = if (bits == 0) 0L else (0xFFFFFFFFL shl (32 - bits)) and 0xFFFFFFFFL
        return (address and mask) == (base and mask)
    }

    /** How a request to [uri] leaves this machine: `through proxy host:port`, or `direct`. */
    internal fun route(uri: URI?): String {
        if (uri == null) return "direct"
        val proxy = runCatching { proxyFor(uri) }.getOrNull()
        val address = proxy?.address() as? InetSocketAddress
        return if (proxy == null || proxy.type() == Proxy.Type.DIRECT || address == null) "direct"
        else "through proxy ${address.hostString}:${address.port}"
    }

    /**
     * Why a request to [url] failed, in words: the JDK's exceptions are terse (an unknown host is only the host name),
     * so the cause chain is read. Timeouts say whether a proxy was used, the usual question on a company network.
     */
    fun describe(error: Throwable, url: String, responseSeconds: Long = RESPONSE_SECONDS): String {
        val chain = generateSequence(error) { it.cause.takeIf { c -> c !== it } }.take(10).toList()
        val uri = runCatching { URI.create(url.trim()) }.getOrNull()
        val host = uri?.host ?: url
        val https = uri?.scheme.equals("https", ignoreCase = true)
        val address = uri?.let { "$host:${if (it.port > 0) it.port else if (https) 443 else 80}" } ?: url
        fun has(type: Class<*>) = chain.any { type.isInstance(it) }
        val message = chain.firstNotNullOfOrNull { it.message?.takeIf(String::isNotBlank) }
        val messages = chain.mapNotNull { it.message }.joinToString(" ")
        val route = route(uri)
        val proxyHint = if (route == "direct") " It was sent directly, without a proxy: if this network needs one, set it in " +
            "Settings | Appearance & Behavior | System Settings | HTTP Proxy" else " It was sent $route"
        val connectTimeout = has(java.net.http.HttpConnectTimeoutException::class.java) ||
            (has(java.net.SocketTimeoutException::class.java) && messages.contains("connect", ignoreCase = true))
        return when {
            has(java.nio.channels.UnresolvedAddressException::class.java) || has(java.net.UnknownHostException::class.java) ->
                "Cannot resolve $host. Is it reachable from this machine (VPN, DNS, hosts file)?"
            messages.contains("Unable to tunnel through proxy", ignoreCase = true) ->
                "The proxy refused to connect to $address: $message. Check the proxy and its login in " +
                    "Settings | Appearance & Behavior | System Settings | HTTP Proxy"
            connectTimeout ->
                "$address did not accept a connection${if (https) " or finish the TLS handshake" else ""} within $CONNECT_SECONDS s. " +
                    "A firewall, VPN or proxy may be in the way.$proxyHint"
            has(java.net.http.HttpTimeoutException::class.java) || has(java.net.SocketTimeoutException::class.java) ->
                "$address accepted the request but sent no response within $responseSeconds s.$proxyHint"
            has(javax.net.ssl.SSLException::class.java) && (messages.contains("plaintext", ignoreCase = true) ||
                messages.contains("Unsupported or unrecognized SSL message", ignoreCase = true)) ->
                "$address does not speak HTTPS. Try http:// instead"
            has(javax.net.ssl.SSLHandshakeException::class.java) || has(java.security.cert.CertificateException::class.java) ->
                "The TLS handshake with $host failed: ${message ?: "certificate not accepted"}"
            has(java.net.ConnectException::class.java) -> "Nothing answers at $address (connection refused)"
            has(java.io.IOException::class.java) && !https && message?.contains("reset", ignoreCase = true) == true ->
                "$address closed the connection. If it serves HTTPS, use https://"
            has(IllegalArgumentException::class.java) || has(java.net.MalformedURLException::class.java) ->
                "Not a valid address: $url${message?.let { " ($it)" }.orEmpty()}"
            else -> "${chain.last().javaClass.simpleName}${message?.let { ": $it" }.orEmpty()}"
        }
    }

    /** Pretty-prints JSON, returns anything else unchanged. */
    fun pretty(body: String): String {
        val t = body.trim()
        if (!(t.startsWith("{") || t.startsWith("["))) return body
        return runCatching { GsonBuilder().setPrettyPrinting().create().toJson(JsonParser.parseString(t)) }.getOrDefault(body)
    }

    fun reason(status: Int): String = when (status) {
        200 -> "OK"; 201 -> "Created"; 202 -> "Accepted"; 204 -> "No Content"
        301 -> "Moved Permanently"; 302 -> "Found"; 304 -> "Not Modified"
        400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 405 -> "Method Not Allowed"
        407 -> "Proxy Authentication Required"; 409 -> "Conflict"; 415 -> "Unsupported Media Type"; 422 -> "Unprocessable Entity"; 429 -> "Too Many Requests"
        500 -> "Internal Server Error"; 502 -> "Bad Gateway"; 503 -> "Service Unavailable"; 504 -> "Gateway Timeout"
        else -> ""
    }
}
