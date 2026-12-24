package dev.tendril.recordings

import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import javax.swing.BoxLayout
import javax.swing.JPanel
import dev.tendril.ui.Palette
import com.intellij.ui.JBColor
import java.awt.Graphics
import java.awt.GridLayout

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
            val ordered = incoming.map { it.durationMs }.sorted()
            val quantile = ordered[(ordered.size * 95 - 1) / 100]
            add(JPanel(GridLayout(1, 3, JBUI.scale(6), 0)).apply {
                alignmentX = LEFT_ALIGNMENT
                maximumSize = JBUI.size(1600, 64)
                listOf("Requests" to incoming.size.toString(), "P95" to "$quantile ms", "Errors" to errors.toString()).forEach { (title, value) ->
                    add(JPanel(GridLayout(2, 1)).apply {
                        background = JBColor(0xe3eaf4, 0x323b48)
                        border = JBUI.Borders.empty(5, 10)
                        add(JBLabel(title))
                        add(JBLabel(value).apply {
                            font = font.deriveFont(java.awt.Font.BOLD, font.size2D + 3f)
                            if (title == "Errors" && errors > 0) foreground = Palette.FAILED
                        })
                    })
                }
            })
            add(DurationChart(incoming.take(50).reversed()))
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

internal class DurationChart(private val events: List<Recording>) : JPanel() {
    init {
        preferredSize = JBUI.size(360, 68)
        maximumSize = JBUI.size(1600, 68)
        minimumSize = JBUI.size(100, 52)
        alignmentX = LEFT_ALIGNMENT
        toolTipText = "Last 50 requests, oldest first. Red indicates errors, amber indicates slow responses."
    }
    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        if (events.isEmpty()) return
        val peak = events.maxOf { it.durationMs }.coerceAtLeast(1)
        val step = width.toDouble() / events.size
        val h = height - JBUI.scale(24)
        g.color = foreground
        g.drawString("Duration · peak $peak ms", 0, JBUI.scale(15))
        events.forEachIndexed { i, r ->
            g.color = when {
                r.error != null || (r.status ?: 0) >= 400 -> Palette.FAILED
                r.durationMs >= SLOW_MS -> Palette.REDIRECT
                else -> Palette.PUT
            }
            val bar = (r.durationMs.toDouble() * h / peak).toInt().coerceAtLeast(2)
            val barWidth = (step.toInt() * 0.82).toInt().coerceIn(1, JBUI.scale(82))
            g.fillRect((i * step + (step - barWidth) / 2).toInt(), height - bar - 3, barWidth, bar)
        }
    }
}
