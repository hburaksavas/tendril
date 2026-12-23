package dev.tendril.recordings

import com.google.gson.JsonParser
import dev.tendril.http.HttpResult
import org.junit.Assert.*
import org.junit.Test

class RecordingTextTest {

    private fun recording(json: String) = Recording.fromJson(JsonParser.parseString(json).asJsonObject)!!

    private val incoming = recording(
        """{"kind":"http_in","time":1000,"durationMs":12,"flow":3,"method":"POST","url":"http://localhost:8081/playground/api/brands?x=1",
        "headers":[["host","localhost:8081"],["authorization","***"],["content-type","application/json"],["content-length","20"],["accept-encoding","gzip"]],
        "body":"{\"name\":\"Acme\"}","bodyEncoding":"text","status":200,
        "responseHeaders":[["Content-Type","application/json"]],"responseBody":"{\"id\":1}","handler":"BrandController.create","pattern":"/api/brands"}""",
    )

    @Test
    fun `reads an incoming http event`() {
        assertEquals(RecordingKind.INCOMING, incoming.kind)
        assertEquals("POST", incoming.method)
        assertEquals(200, incoming.status)
        assertEquals("BrandController.create", incoming.handler)
        assertEquals(5, incoming.headers.size)
        assertEquals(3L, incoming.flow)
    }

    @Test
    fun `reads a message event`() {
        val m = recording(
            """{"kind":"message","transport":"kafka","time":5,"destination":"orders","routingKey":"k1","partition":2,"offset":77,
            "headers":[],"body":"hello","bodyEncoding":"text","replayable":false,"valueType":"com.acme.Order"}""",
        )
        assertEquals(RecordingKind.MESSAGE, m.kind)
        assertEquals("orders", m.destination)
        assertFalse(m.replayable)
        assertTrue(m.detail!!.contains("partition 2"))
        assertTrue(m.detail!!.contains("com.acme.Order"))
        assertFalse(m.sent)
    }

    @Test
    fun `a message the application sent is told apart from one it received`() {
        val m = recording(
            """{"kind":"message","direction":"out","transport":"rabbit","time":5,"destination":"billing","exchange":"billing",
            "routingKey":"invoice.created","headers":[],"body":"{}","replayable":true,"error":"AmqpException: down"}""",
        )
        assertTrue(m.sent)
        assertTrue(RecordingText.response(m).contains("Sending failed: AmqpException: down"))
    }

    @Test
    fun `ignores events of an unknown kind`() {
        assertNull(Recording.fromJson(JsonParser.parseString("""{"kind":"hello","control":5}""").asJsonObject))
    }

    @Test
    fun `a replay drops connection headers and masked values`() {
        val request = RecordingText.asRequest(incoming)
        assertEquals("POST", request.method)
        assertEquals(listOf("content-type" to "application/json"), request.headers)
        assertEquals("{\"name\":\"Acme\"}", request.body)
    }

    @Test
    fun `the request editor text turns masked headers into a placeholder comment`() {
        val text = RecordingText.httpFile(incoming)
        assertTrue(text.contains("POST http://localhost:8081/playground/api/brands?x=1"))
        assertTrue(text.contains("# authorization: {{authorization}}"))
        assertTrue(text.contains("content-type: application/json"))
        assertFalse(text.contains("content-length"))
        assertFalse(text.contains("\nhost:"))
    }

    @Test
    fun `compares a replay with the recording`() {
        val same = RecordingText.comparison(incoming, HttpResult(200, emptyList(), "{\"id\":1}", 5, 8))
        assertTrue(same.startsWith("Same as recorded"))

        val body = RecordingText.comparison(incoming, HttpResult(200, emptyList(), "{\"id\":2}", 5, 8))
        assertTrue(body.startsWith("Same status, different body"))
        assertTrue(body.contains("recorded body"))
        assertTrue(body.contains("Changed  /id"))

        val status = RecordingText.comparison(incoming, HttpResult(500, emptyList(), "", 5, 0))
        assertTrue(status.startsWith("Different: recorded 200, now 500"))
    }

    @Test
    fun `shortens urls for the list`() {
        assertEquals("/playground/api/brands?x=1", RecordingText.shortUrl(incoming, RecordingKind.INCOMING))
        assertEquals("localhost/playground/api/brands?x=1", RecordingText.shortUrl(incoming, RecordingKind.OUTGOING))
    }

    private fun response(extra: String) = recording("""{"kind":"http_in","method":"POST","url":"http://localhost/login","status":200,$extra}""")
    private fun ok(body: String) = HttpResult(200, emptyList(), body, 5, body.length)

    @Test
    fun `a replay is not called different for what the recorder hid or left out`() {
        val secret = response(""""responseBody":"{\"token\":\"***\",\"id\":1}"""")
        assertTrue(RecordingText.comparison(secret, ok("""{"token":"abc","id":1}""")).startsWith("Same as recorded"))
        assertTrue(RecordingText.comparison(secret, ok("""{"token":"abc","id":2}""")).startsWith("Same status, different body"))

        val cut = response(""""responseBody":"{\"a\":[1,2","responseBodyTruncated":true""")
        assertTrue(RecordingText.comparison(cut, ok("""{"a":[1,2,3]}""")).startsWith("Same as recorded, as far as"))
        assertTrue(RecordingText.comparison(cut, ok("""{"a":[9,2,3]}""")).startsWith("Same status, different body"))

        val binary = RecordingText.comparison(response(""""responseBody":"AAEC","responseBodyEncoding":"base64""""), ok("xyz"))
        assertTrue(binary.startsWith("Same status; the binary body is not compared"))
        assertFalse(binary.contains("AAEC"))
    }

    @Test
    fun `a replay result names the headers it was sent without`() {
        val text = RecordingText.comparison(incoming, HttpResult(401, emptyList(), "", 5, 0))
        assertTrue(text.contains("Sent without authorization"))
    }

    @Test
    fun `reads addresses java net URI has no host for`() {
        val a = RecordingText.addressOf("http://order_service:8080/items?q=a|b")
        assertEquals(listOf("order_service", ":8080", "/items?q=a|b"), listOf(a.host, a.port, a.path))
        assertEquals("[::1]", RecordingText.addressOf("http://[::1]:80/x").host)
        assertEquals("/", RecordingText.addressOf("https://u:p@host").path)
        assertEquals("host", RecordingText.addressOf("https://u:p@host").host)
    }

    @Test
    fun `a binary body is not written into a http file as Base64`() {
        val text = RecordingText.httpFile(response(""""body":"AAEC","bodyEncoding":"base64""""))
        assertFalse(text.contains("AAEC"))
        assertTrue(text.contains("binary"))
    }
}
