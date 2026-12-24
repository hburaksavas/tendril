package dev.tendril.recordings

import com.google.gson.JsonParser
import dev.tendril.http.CollectionsText
import dev.tendril.http.HttpRequestText
import org.junit.Assert.*
import org.junit.Test

class TrafficTest {
    private fun event(json: String) = Recording.fromJson(JsonParser.parseString(json).asJsonObject)!!

    @Test fun flowInsightsAndMap() {
        val request = event("""{"kind":"http_in","app":"a","flow":7,"method":"GET","url":"/orders","responseBytes":1500000,
            "sql":[{"template":"select id from orders","count":5,"durationMicros":600000,"caller":"app.OrderDao#orders"}]}""")
        val call = event("""{"kind":"http_out","app":"a","flow":7,"url":"http://stock/items","method":"GET","headers":[["X-Correlation-ID","r1"]]}""")
        val child = event("""{"kind":"http_in","app":"b","flow":7,"method":"GET","url":"/items","headers":[["X-Correlation-ID","r1"]]}""")
        fun traffic(children: List<Recording>) = Traffic(mapOf(RecordingKind.INCOMING to listOf(request) + children,
            RecordingKind.OUTGOING to listOf(call, call)), mapOf("a" to "Orders", "b" to "Stock"))
        val data = traffic(listOf(child))
        assertSame(child, data.downstream(call))
        assertNull(traffic(listOf(child, child)).downstream(call))
        assertTrue(data.children(child).isEmpty())
        assertEquals(setOf("Possible N+1", "Slow SQL", "Large response", "Repeated calls"),
            data.insights(null).map { it.cells.first() }.toSet())
        assertEquals(listOf("Orders", "Stock", "Live", 2, 0L, 0), data.services(null).single().cells)
        assertEquals("app.OrderDao#orders", data.sql().single().caller)
        assertEquals(120.0, data.sql().single().cells[2])
        val delta = data.sqlDelta(mapOf("select id from orders" to 50.0, "select id from stock" to 20.0))
        assertEquals(listOf(550.0, -20.0), delta.map { it.cells.last() })
    }

    @Test fun importAndChain() {
        val item = CollectionsText.postman("""{"item":[{"name":"Store","item":[{"name":"Orders","request":{
            "method":"GET","url":{"raw":"{{baseUrl}}/orders/{{id}}"},"header":[{"key":"Authorization","value":"Bearer secret"}]}}]}]}""").single()
        assertEquals("Store/Orders", item.name)
        assertFalse(item.text.contains("secret"))
        val vars = mutableMapOf("baseUrl" to "http://localhost", "bearer" to "test")
        CollectionsText.capture("# @capture id /data/0/id\nGET http://localhost", """{"data":[{"id":42}]}""", vars)
        assertEquals("http://localhost/orders/42", HttpRequestText.parse(item.text, vars).getOrThrow().url)
    }

    @Test fun messaging() {
        val r = event("""{"kind":"message","transport":"kafka","destination":"orders","consumerGroup":"demo","partition":3,"offset":123}""")
        assertEquals("demo", r.group)
        assertEquals(3L, r.partition)
        assertEquals(123L, r.offset)
        assertEquals(listOf("kafka", "", "orders", 0, 1, 0),
            Traffic(mapOf(RecordingKind.MESSAGE to listOf(r))).channels().single().cells)
    }
}
