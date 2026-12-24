package dev.tendril.http

import com.sun.net.httpserver.HttpServer
import junit.framework.TestCase
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** What the response panel says when a request fails: real failures, not a bare "ConnectException". */
class HttpExecutorTest : TestCase() {

    fun testCollectionRedirectAndCapture() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val token = java.util.concurrent.atomic.AtomicReference<String>()
        server.createContext("/first") { exchange ->
            token.set(exchange.requestHeaders.getFirst("Authorization"))
            val body = """{"id":7}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/items/7") { exchange ->
            exchange.responseHeaders.add("Location", "/first")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val variables = mutableMapOf("base" to base)
            val first = HttpExecutor.send(ParsedRequest("GET", "$base/first", listOf("Authorization" to "Bearer local"), null, false))
            CollectionsText.capture("# @capture id /id\nGET {{base}}/first", first.body, variables)
            val next = HttpRequestText.parse("GET {{base}}/items/{{id}}", variables).getOrThrow()
            assertEquals(302, HttpExecutor.send(ParsedRequest(next.method, next.url, next.headers, null, false)).status)
            assertEquals("Bearer local", token.get())
        } finally { server.stop(0) }
    }

    private fun failure(url: String): String {
        val error = runCatching { HttpExecutor.send(ParsedRequest("GET", url, emptyList(), null)) }.exceptionOrNull()
        assertNotNull("$url should fail", error)
        return HttpExecutor.describe(error!!, url)
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    fun `test an unknown host is named as such`() {
        assertEquals(
            "Cannot resolve orders.tendril.invalid. Is it reachable from this machine (VPN, DNS, hosts file)?",
            failure("http://orders.tendril.invalid/v1/orders"),
        )
    }

    fun `test a closed port is a refused connection`() {
        val port = freePort()
        assertEquals("Nothing answers at localhost:$port (connection refused)", failure("http://localhost:$port/x"))
    }

    fun `test https to a plain http server says so`() {
        // like nginx or Tomcat on a plain port: whatever arrives is answered in plain HTTP
        val server = ServerSocket(0)
        val thread = Thread {
            runCatching {
                while (true) server.accept().use { s ->
                    s.getInputStream().read(ByteArray(512))
                    s.getOutputStream().write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val port = server.localPort
            assertEquals("127.0.0.1:$port does not speak HTTPS. Try http:// instead", failure("https://127.0.0.1:$port/"))
            assertEquals(400, HttpExecutor.send(ParsedRequest("GET", "http://127.0.0.1:$port/", emptyList(), null)).status)
        } finally {
            server.close()
            thread.join(1_000)
        }
    }

    fun `test a request can be cancelled while waiting`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { Thread.sleep(5_000); it.sendResponseHeaders(200, -1); it.close() }
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            start()
        }
        try {
            val future = HttpExecutor.sendAsync(ParsedRequest("GET", "http://127.0.0.1:${server.address.port}/", emptyList(), null))
            future.cancel(true)
            assertTrue(runCatching { future.get(1, TimeUnit.SECONDS) }.exceptionOrNull() is CancellationException)
        } finally {
            server.stop(0)
        }
    }

    fun `test methods, bodies and headers reach the server`() {
        val seen = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = ex.requestBody.readAllBytes().toString(Charsets.UTF_8)
                synchronized(seen) { seen += "${ex.requestMethod} ${ex.requestHeaders.getFirst("X-Trace")} $body" }
                val out = "{\"ok\":true}".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(if (ex.requestMethod == "DELETE") 404 else 200, out.size.toLong())
                ex.responseBody.use { it.write(out) }
            }
            start()
        }
        try {
            val url = "http://127.0.0.1:${server.address.port}/orders"
            for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) {
                val body = if (method == "GET" || method == "DELETE") null else "{\"m\":\"$method\"}"
                val result = HttpExecutor.send(ParsedRequest(method, url, listOf("X-Trace" to "t-$method"), body))
                assertEquals(if (method == "DELETE") 404 else 200, result.status)
                assertEquals("{\"ok\":true}", result.body)
                assertTrue(result.headers.any { it.first.equals("Content-Type", true) && it.second == "application/json" })
            }
            assertEquals(
                listOf("GET t-GET ", "POST t-POST {\"m\":\"POST\"}", "PUT t-PUT {\"m\":\"PUT\"}", "PATCH t-PATCH {\"m\":\"PATCH\"}", "DELETE t-DELETE "),
                seen,
            )
        } finally {
            server.stop(0)
        }
    }

    fun `test a silent server is a response timeout that names the route`() {
        val server = ServerSocket(0)
        val thread = Thread { runCatching { server.accept().use { Thread.sleep(3_000) } } }.apply { isDaemon = true; start() }
        try {
            val url = "http://127.0.0.1:${server.localPort}/slow"
            val error = runCatching { HttpExecutor.send(ParsedRequest("GET", url, emptyList(), null), java.time.Duration.ofMillis(300)) }.exceptionOrNull()!!
            val text = HttpExecutor.describe(error, url, 1)
            assertTrue(text, text.startsWith("127.0.0.1:${server.localPort} accepted the request but sent no response within 1 s."))
            assertTrue(text, "without a proxy" in text)
        } finally {
            server.close()
            thread.join(4_000)
        }
    }

    fun `test the no proxy list in its usual spellings`() {
        val list = "*.corp.local; orders-api ,.bank.com.tr  10.20.0.0/16;payments:8443, http://legacy.internal/, <local>"
        fun direct(host: String, port: Int = -1) = HttpExecutor.bypasses(list, host, port)
        assertTrue(direct("customer.corp.local"))
        assertTrue(direct("ORDERS-API"))
        assertTrue(direct("bank.com.tr"))
        assertTrue(direct("api.bank.com.tr"))
        assertTrue(direct("10.20.3.4"))
        assertTrue(direct("payments", 8443))
        assertTrue(direct("legacy.internal"))
        assertTrue(direct("intranet")) // <local>
        assertFalse(direct("payments.corp.com", 8443))
        assertFalse(direct("10.21.3.4"))
        assertFalse(direct("corp.local.evil.com"))
        assertFalse(direct("api.github.com"))
        assertFalse(HttpExecutor.bypasses("payments:8443", "payments", 443))
        assertFalse(HttpExecutor.bypasses("", "anything", -1))
        // a word anywhere in the host, with one or two stars on each side
        for (entry in listOf("*sirket*", "**sirket**")) {
            assertTrue(HttpExecutor.bypasses(entry, "musteri-api.sirket.com.tr", 8080))
            assertTrue(HttpExecutor.bypasses(entry, "sirketgw", -1))
            assertFalse(HttpExecutor.bypasses(entry, "api.github.com", 443))
        }
    }

    fun `test an address that is not a URL`() {
        assertTrue(failure("orders-service/v1").startsWith("Not a valid address: orders-service/v1"))
    }

    fun `test api docs words failures the same way, with its own hints`() {
        val port = freePort()
        val url = "http://localhost:$port/v3/api-docs"
        val refused = runCatching { HttpExecutor.send(ParsedRequest("GET", url, emptyList(), null)) }.exceptionOrNull()!!
        assertEquals("Nothing answers at localhost:$port (connection refused). Is the application running?", dev.tendril.openapi.OpenApiSources.describe(refused, url))
        val remote = "http://orders.tendril.invalid/v3/api-docs"
        val unknown = runCatching { HttpExecutor.send(ParsedRequest("GET", remote, emptyList(), null)) }.exceptionOrNull()!!
        assertTrue(dev.tendril.openapi.OpenApiSources.describe(unknown, remote).startsWith("Cannot resolve orders.tendril.invalid"))
        assertTrue("proxy" in dev.tendril.openapi.OpenApiSources.describe(dev.tendril.openapi.OpenApiSources.HttpStatus(407), remote))
    }
}
