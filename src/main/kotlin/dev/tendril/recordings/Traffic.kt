package dev.tendril.recordings

import com.google.gson.JsonParser
import dev.tendril.calls.Location
import dev.tendril.calls.ProjectSnapshot

internal data class TrafficRow(val cells: List<Any>, val event: Recording? = null,
                              val source: Location? = null, val caller: String? = null)

internal class Traffic(data: Map<RecordingKind, List<Recording>>, private val names: Map<String, String> = emptyMap()) {
    val requests = data[RecordingKind.INCOMING].orEmpty()
    val outgoing = data[RecordingKind.OUTGOING].orEmpty()
    val messages = data[RecordingKind.MESSAGE].orEmpty()
    private val calls = outgoing.groupBy { it.app to it.flow }
    private val spans = requests.filter { it.app != null }.groupBy { it.traceParent() }
    private fun Recording.correlation() = headers.singleOrNull {
        it.first.equals("X-Correlation-ID", true) || it.first.equals("X-Request-ID", true)
    }?.second?.takeIf { it.isNotBlank() && it != "***" }

    fun children(r: Recording) = if (r.flow <= 0) emptyList() else calls[r.app to r.flow].orEmpty()
    fun downstream(call: Recording): Recording? {
        if (call.app == null) return null
        call.traceParent()?.let { return spans[it]?.singleOrNull()?.takeIf { it.app != call.app } }
        val id = call.correlation() ?: return null
        val path = RecordingText.addressOf(call.url).path.substringBefore('?')
        return requests.singleOrNull {
            it.app != null && it.app != call.app && it.method == call.method && it.correlation() == id &&
                RecordingText.addressOf(it.url).path.substringBefore('?') == path &&
                it.time in call.time - 1000..call.time + call.durationMs + 1000
        }
    }

    private fun failed(r: Recording) = r.error != null || (r.status ?: 0) >= 400
    fun insights(snapshot: ProjectSnapshot?): List<TrafficRow> = buildList {
        fun issue(label: String, detail: String, r: Recording) {
            add(TrafficRow(listOf(label, r.routeLabel(), detail), r))
        }
        for (r in requests) {
            for (q in r.sql) {
                if (q.possibleNPlusOne) issue("Possible N+1", "${q.count} executions · ${q.template}", r)
                if (q.durationMicros >= SLOW_MS * 1000) issue("Slow SQL", "${q.durationMicros / 1000} ms total · ${q.template}", r)
            }
            children(r).filter { it.url != null }.groupBy { listOf(it.method, it.url, it.body) }.values
                .filter { it.size > 1 }.forEach {
                    issue("Repeated calls", "${it.size} × ${it.first().method} ${RecordingText.shortUrl(it.first(), RecordingKind.OUTGOING).substringBefore('?')}", r)
                }
            if ((r.responseBytes ?: 0) >= 1_048_576) issue("Large response", "${r.responseBytes} bytes", r)
            val body = r.responseBody
            if (body != null && !r.responseBodyTruncated && body.trimStart().startsWith("[") &&
                !Regex("[?&](page|size|limit|offset|cursor)=", RegexOption.IGNORE_CASE).containsMatchIn(r.url.orEmpty())) {
                val size = runCatching { JsonParser.parseString(body).asJsonArray.size() }.getOrDefault(0)
                if (size >= 100) issue("Check pagination", "$size elements · no paging parameters detected", r)
            }
        }
        requests.groupBy { it.app }.values.forEach { app ->
            val window = app.take(50)
            val errors = window.filter(::failed)
            if (window.size >= 10 && errors.size * 100 >= 30 * window.size)
                add(TrafficRow(listOf("High error rate", names[app.first().app] ?: "Application",
                    "${errors.size} of ${window.size} recent requests failed"), errors.first()))
        }
        if (requests.isNotEmpty()) snapshot?.endpoints?.forEach { endpoint ->
            if (requests.none { (endpoint.httpMethod == "ANY" || it.method == endpoint.httpMethod) &&
                    (it.pattern ?: RecordingText.shortUrl(it, it.kind).substringBefore('?')) == endpoint.path })
                add(TrafficRow(listOf("Not observed", "${endpoint.httpMethod} ${endpoint.path}", endpoint.handler), source = endpoint.location))
        }
    }

    fun sql(): List<TrafficRow> = requests.flatMap { r -> r.sql.map { r to it } }
        .groupBy { it.second.template }.map { (text, rows) ->
            val count = rows.sumOf { it.second.count }
            val total = rows.sumOf { it.second.durationMicros } / 1000.0
            val peak = rows.maxBy { it.second.durationMicros }
            TrafficRow(listOf(text, count, total / count.coerceAtLeast(1), total, rows.count { it.second.possibleNPlusOne }),
                peak.first, caller = peak.second.caller)
        }.sortedByDescending { it.cells[3] as Double }

    fun sqlDelta(before: Map<String, Double>): List<TrafficRow> {
        val previous = before.toMutableMap()
        val result = sql().map { row ->
            val total = row.cells[3] as Double
            val delta = if (before.isEmpty()) 0.0 else total - (previous.remove(row.cells[0]) ?: 0.0)
            row.copy(cells = row.cells + delta)
        }
        return result + previous.map { (template, ms) -> TrafficRow(listOf(template, 0L, 0.0, 0.0, 0, -ms)) }
    }

    fun services(snapshot: ProjectSnapshot?): List<TrafficRow> = buildList {
        outgoing.groupBy { call ->
            val remote = downstream(call)
            (names[call.app] ?: call.app ?: "Application") to
                (names[remote?.app] ?: RecordingText.addressOf(call.url).host.ifBlank { call.client ?: "Unknown" })
        }.forEach { (edge, rows) ->
            add(TrafficRow(listOf(edge.first, edge.second, "Live", rows.size,
                rows.sumOf { it.durationMs } / rows.size, rows.count(::failed)), rows.maxBy { it.durationMs }))
        }
        snapshot?.feign?.distinctBy { it.app to it.service }?.forEach {
            add(TrafficRow(listOf(snapshot.apps.getOrNull(it.app)?.name ?: snapshot.projectName, it.service,
                "Source", "—", "—", "—"), source = it.location))
        }
    }

    fun channels() = messages.groupBy { Triple(it.transport, it.exchange, it.destination) }.map { (key, rows) ->
        TrafficRow(listOf(key.first.orEmpty(), key.second.orEmpty(), key.third.orEmpty(), rows.count { it.sent },
            rows.count { !it.sent }, rows.count(::failed)), rows.first())
    }
}
