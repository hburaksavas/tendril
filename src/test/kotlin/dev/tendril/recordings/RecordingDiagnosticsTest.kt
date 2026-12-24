package dev.tendril.recordings

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class RecordingDiagnosticsTest {
    private val request = Recording.fromJson(JsonParser.parseString(
        """{"kind":"http_in","url":"http://localhost/orders/4?x=1","method":"POST","status":503,
            "durationMs":250,"flow":3,"handler":"OrderController.create","mock":"test",
            "sql":[{"template":"select id from orders","count":5,"durationMicros":1020}]}"""
    ).asJsonObject)!!

    @Test fun overviewAndSqlDiagnostics() {
        assertEquals("POST /orders/4", request.routeLabel())
        assertFalse(RecordingFilter("has:slow-sql").matches(request))
        val slow = Recording.fromJson(JsonParser.parseString(
            """{"kind":"http_in","sql":[{"template":"update item","count":1,"durationMicros":500000}]}"""
        ).asJsonObject)!!
        assertTrue(RecordingFilter("has:slow-sql").matches(slow))
        val report = SqlReport("request", request.sql + slow.sql)
        assertTrue(report.render().indexOf("update item") < report.render().indexOf("select id"))
        assertTrue(report.render(byCount = true).indexOf("select id") < report.render(byCount = true).indexOf("update item"))
        assertFalse(report.render(compact = true).contains("orders"))
    }

    @Test fun combinedFilters() {
        for (query in listOf("", "orders/4?x=1", "method:post /ORDERS status:5xx min:250ms",
            "handler:order flow:3 has:sql has:n+1 has:mock has:error status:503 min:250")) {
            assertTrue(query, RecordingFilter(query).matches(request))
        }
        for (query in listOf("method:get", "status:4xx", "min:251", "flow:2", "client:order", "min:bad", "has:unknown")) {
            assertFalse(query, RecordingFilter(query).matches(request))
        }
    }

    @Test fun messageDestinationAndFailure() {
        val message = Recording.fromJson(JsonParser.parseString(
            """{"kind":"message","transport":"Kafka","destination":"orders","direction":"out","error":"timeout"}"""
        ).asJsonObject)!!
        assertTrue(RecordingFilter("Kafka orders sent has:error").matches(message))
        assertFalse(RecordingFilter("orders status:500").matches(message))
    }

    @Test fun compareSqlByTemplate() {
        val first = SqlReport("first", request.sql + SqlSummary("update inventory", 1, 1))
        val second = SqlReport("second", listOf(SqlSummary("select id from orders", 2, 20), SqlSummary("insert item", 1, 500)))
        assertTrue(first.render().contains("Possible N+1"))
        val report = second.render(first)
        assertTrue(report.contains("-3 executions · -0.501 ms"))
        assertTrue(report.contains("-3 executions · -1 ms"))
        assertTrue(report.contains("Added · 1 execution · 0.5 ms"))
        assertTrue(report.contains("Removed · was 1 execution · 0.001 ms"))
        assertFalse(report.contains("Possible N+1"))
    }

    @Test fun compareObjectsByKeyAndArraysByIndex() {
        val before = """{"secret":"***","a/b~":[1,null],"gone":true}"""
        val after = """{"a/b~":[2,null,3],"secret":"private","added":null}"""
        val summary = ReplayDiff.compare(before, after)!!.summary()
        assertTrue(summary.contains("JSON changes (4)"))
        assertTrue(summary.contains("Changed  /a~1b~0/0"))
        assertTrue(summary.contains("Added  /a~1b~0/2"))
        assertTrue(summary.contains("Removed  /gone"))
        assertTrue(summary.contains("Added  /added"))
        assertFalse(summary.contains("private"))
        assertTrue(ReplayDiff.compare("""{"a":1,"b":2}""", """{"b":2,"a":1}""")!!.same)
        assertFalse(ReplayDiff.compare("[9007199254740992]", "[9007199254740993]")!!.same)
    }

    @Test fun boundSummaryAndFallBackForText() {
        assertNull(ReplayDiff.compare("{}", "{"))
        assertNull(ReplayDiff.compare("abc", "def"))
        val summary = ReplayDiff.compare("[]", (1..25).toList().toString())!!.summary()
        assertTrue(summary.contains("and 5 more"))
    }
}
