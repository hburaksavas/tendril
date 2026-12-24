package dev.tendril.recordings

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import javax.swing.BoxLayout
import javax.swing.JPanel

internal const val SLOW_MS = 500L

internal fun Recording.routeLabel() = "${method ?: "ANY"} ${pattern ?: RecordingText.shortUrl(this, kind).substringBefore('?')}"

internal class RecordingOverview(private val open: (RecordingKind, String, Recording?) -> Unit) : JPanel() {
    private var previous = emptyMap<RecordingKind, List<Recording>>()

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        border = JBUI.Borders.empty(12, 16)
    }

    fun reset() {
        previous = emptyMap()
        removeAll()
    }

    fun update(data: Map<RecordingKind, List<Recording>>) {
        if (previous == data && componentCount > 0) return
        previous = data
        removeAll()
        val incoming = data[RecordingKind.INCOMING].orEmpty()
        fun heading(text: String) {
            add(JBLabel(text).apply {
                font = font.deriveFont(java.awt.Font.BOLD)
                border = JBUI.Borders.empty(10, 0, 6, 0)
            })
        }
        fun link(label: String, filter: String, kind: RecordingKind = RecordingKind.INCOMING, item: Recording? = null) {
            add(ActionLink(label) { open(kind, filter, item) }.apply {
                border = JBUI.Borders.empty(3, 0)
            })
        }
        heading("Recorded traffic · all applications")
        if (incoming.isEmpty()) link("No incoming requests yet · Open Incoming", "")
        else {
            val errors = incoming.count(RecordingFilter("has:error")::matches)
            val avg = incoming.sumOf { it.durationMs } / incoming.size
            link("${incoming.size} requests   ·   $avg ms average", "")
            link("$errors errors   ·   ${errors * 100L / incoming.size}%", "has:error")
            heading("Slowest endpoints · peak duration")
            incoming.sortedByDescending { it.durationMs }.distinctBy { it.routeLabel() }.take(5).forEach {
                link("${it.durationMs} ms    ${it.routeLabel()}", "", item = it)
            }
        }
        heading("Diagnostics")
        fun metric(label: String, filter: String, kind: RecordingKind = RecordingKind.INCOMING) {
            val count = data[kind].orEmpty().count(RecordingFilter(filter)::matches)
            link("$label  ·  $count", filter, kind)
        }
        metric("Requests ≥ $SLOW_MS ms", "min:$SLOW_MS")
        metric("Requests with possible N+1", "has:n+1")
        metric("Requests with ≥ $SLOW_MS ms on one SQL template", "has:slow-sql")
        metric("Failed outgoing calls", "has:error", RecordingKind.OUTGOING)
        metric("Failed messages", "has:error", RecordingKind.MESSAGE)
        revalidate()
        repaint()
    }
}
