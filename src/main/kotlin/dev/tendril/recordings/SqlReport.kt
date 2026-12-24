package dev.tendril.recordings

import java.math.BigDecimal

/** Keep only the SQL snapshot and a short label, without retaining the request or response. */
internal class SqlReport(val label: String, queries: List<SqlSummary>) {
    private val rows = queries.groupBy { it.template }.mapValues { (template, group) ->
        SqlSummary(template, group.sumOf { it.count }, group.sumOf { it.durationMicros })
    }

    private fun millis(us: Long) = BigDecimal.valueOf(us, 3).stripTrailingZeros().toPlainString()
    private fun executions(count: Long) = when (count) {
        1L, -1L -> "$count execution"
        else -> "$count executions"
    }

    private fun totals(row: SqlSummary) = "${executions(row.count)} · ${millis(row.durationMicros)} ms"
    private fun total() = SqlSummary("", rows.values.sumOf { it.count }, rows.values.sumOf { it.durationMicros })

    fun render(baseline: SqlReport? = null, compact: Boolean = false, byCount: Boolean = false): String = buildString {
        if (baseline != null) {
            appendLine("Baseline  ${baseline.label} · ${totals(baseline.total())}")
            appendLine("Current   $label · ${totals(total())}")
            appendLine(delta(baseline.total(), total()))
            appendLine()
        }
        appendLine("${totals(total())} · ${rows.size} templates · ${rows.values.count { it.count > 1 }} repeated")
        appendLine()
        val previous = baseline?.rows.orEmpty()
        val templates = rows.keys + previous.keys
        val ordered = if (byCount) templates.sortedByDescending { rows[it]?.count ?: 0 }
        else if (baseline == null) templates.sortedByDescending { rows.getValue(it).durationMicros }
        else templates.sortedByDescending { kotlin.math.abs((rows[it]?.durationMicros ?: 0) - (previous[it]?.durationMicros ?: 0)) }
        for (template in ordered) {
            val current = rows[template]
            val old = previous[template]
            if (current?.possibleNPlusOne == true) append("Possible N+1 · ")
            when {
                current == null -> appendLine("Removed · was ${totals(previous.getValue(template))}")
                baseline == null -> appendLine("${totals(current)} total")
                old == null -> appendLine("Added · ${totals(current)}")
                else -> appendLine("${totals(current)}  (${delta(old, current)})")
            }
            appendLine(if (compact) "Template #${templates.indexOf(template) + 1}" else template)
            appendLine()
        }
    }.trimEnd()

    private fun delta(old: SqlSummary, current: SqlSummary): String {
        val count = current.count - old.count
        val time = current.durationMicros - old.durationMicros
        fun sign(n: Long) = if (n > 0) "+" else ""
        return "${sign(count)}${executions(count)} · ${sign(time)}${millis(time)} ms"
    }
}
