package dev.tendril.recordings

/** Compile once per refresh. Unknown tokens remain part of the literal path or destination. */
internal class RecordingFilter(input: String) {
    private val checks = mutableListOf<(Recording) -> Boolean>()
    private val literal = input.trim().split(Regex("\\s+")).filter { token ->
        val check = predicate(token.lowercase())
        if (check != null) checks.add(check)
        check == null
    }.joinToString(" ")

    fun matches(r: Recording): Boolean {
        if (!checks.all { it(r) }) return false
        if (literal.isEmpty()) return true
        val text = if (r.kind == RecordingKind.MESSAGE) {
            listOfNotNull(r.transport, r.destination, r.routingKey, r.exchange, if (r.sent) "sent" else "received").joinToString(" ")
        } else RecordingText.shortUrl(r, r.kind)
        return text.contains(literal, ignoreCase = true)
    }

    private fun predicate(token: String): ((Recording) -> Boolean)? {
        val value = token.substringAfter(':', "")
        if (value.isEmpty()) return null
        return when (token.substringBefore(':')) {
            "direction" -> when (value) {
                "sent" -> { r -> r.kind == RecordingKind.MESSAGE && r.sent }
                "received" -> { r -> r.kind == RecordingKind.MESSAGE && !r.sent }
                else -> null
            }
            "method" -> { r -> r.method.equals(value, ignoreCase = true) }
            "status" -> when {
                value in statusGroups -> { r -> r.status?.div(100) == value.first().digitToInt() }
                else -> value.toIntOrNull()?.let { code -> { r -> r.status == code } }
            }
            "min" -> value.removeSuffix("ms").toLongOrNull()?.takeIf { it >= 0 }?.let { ms -> { r -> r.durationMs >= ms } }
            "handler" -> { r -> r.handler?.contains(value, true) == true }
            "client" -> { r -> r.client?.contains(value, true) == true }
            "flow" -> value.toLongOrNull()?.takeIf { it > 0 }?.let { id -> { r -> r.flow == id } }
            "has" -> when (value) {
                "slow-sql" -> { r -> r.sql.any { it.durationMicros >= SLOW_MS * 1000 } }
                "sql" -> { r -> r.sql.isNotEmpty() }
                "n+1" -> { r -> r.sql.any { it.possibleNPlusOne } }
                "mock" -> { r -> r.mock != null }
                "error" -> { r -> r.error != null || (r.status ?: 0) in 400..599 }
                else -> null
            }
            else -> null
        }
    }

    private companion object {
        val statusGroups = (1..5).map { "${it}xx" }
    }
}
