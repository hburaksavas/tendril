package dev.tendril.recordings

import com.intellij.ui.ColorUtil
import com.intellij.util.ui.JBUI
import dev.tendril.ui.Palette
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.net.URI
import java.util.Date
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.ListCellRenderer
import javax.swing.SwingConstants

/**
 * A recording on one line, in columns that line up from row to row. When the viewport is too narrow the columns
 * drop out one by one (by default the handler first, then the time, then the duration) and the route is shortened in
 * the middle, so every row keeps the same height.
 */
internal class HttpRecordingRenderer : JPanel(null), ListCellRenderer<Recording> {
    private val method = JLabel("", SwingConstants.CENTER)
    private val route = JLabel()
    private val result = JLabel("", SwingConstants.RIGHT)
    private val origin = JLabel()
    private val time = JLabel()
    private val duration = JLabel("", SwingConstants.RIGHT)
    private var routeText = ""
    private var available = 0
    private val gap get() = JBUI.scale(8)
    private val methodWidth get() = method.getFontMetrics(method.font).stringWidth("DELETE") + gap * 2

    /** Width of the handler (incoming) or host (outgoing) column; the pane sets it from the rows it shows. */
    var originColumn: Int = JBUI.scale(160)

    /** Keep the host or handler column longer than the duration and the time. */
    var originFirst: Boolean = false

    init {
        method.isOpaque = true
        listOf(method, route, result, origin, time, duration).forEach(::add)
    }

    override fun getListCellRendererComponent(list: JList<out Recording>, value: Recording, index: Int,
                                             isSelected: Boolean, cellHasFocus: Boolean): Component {
        font = list.font
        method.font = font.deriveFont(Font.BOLD, font.size2D - 1)
        route.font = font
        result.font = font.deriveFont(Font.BOLD)
        listOf(origin, time, duration).forEach { it.font = font }
        val uri = value.url?.let { runCatching { URI.create(it) }.getOrNull() }
        routeText = uri?.let { it.rawPath.orEmpty().ifEmpty { "/" } + (it.rawQuery?.let { q -> "?$q" } ?: "") }
            ?: value.url.orEmpty()
        route.text = routeText
        origin.text = originOf(value)
        method.text = value.method ?: "GET"
        result.text = listOfNotNull(value.status?.toString() ?: value.error?.let { "Failed" },
            value.mock?.let { "mocked" }).joinToString(" · ")
        time.text = RecordingText.TIME.format(Date(value.time))
        duration.text = "${value.durationMs} ms"
        background = if (isSelected) list.selectionBackground else list.background
        val foreground = if (isSelected) list.selectionForeground else list.foreground
        val accent = Palette.method(value.method)
        method.foreground = if (isSelected) foreground else accent
        method.background = ColorUtil.mix(background, if (isSelected) foreground else accent, 0.12)
        route.foreground = foreground
        result.foreground = if (isSelected) foreground else Palette.status(value.status)
        origin.foreground = if (isSelected) foreground else Palette.MUTED
        time.foreground = if (isSelected) foreground else Palette.MUTED
        duration.foreground = foreground
        available = list.fixedCellWidth.takeIf { it > 0 } ?: list.width
        toolTipText = listOf(origin.text, time.text, duration.text).filter { it.isNotEmpty() }.joinToString(" · ")
        getAccessibleContext().accessibleName =
            listOf(method.text, routeText, result.text, origin.text, time.text, duration.text).joinToString(" ")
        return this
    }

    override fun getPreferredSize() = Dimension(available.coerceAtLeast(1), rowHeight(font))

    /** The height of every row in a list that uses [font]. */
    fun rowHeight(font: Font): Int = maxOf(JBUI.scale(22), getFontMetrics(font).height + JBUI.scale(4)) + JBUI.scale(4)

    // CellRendererPane can paint a detached renderer without validating its children.
    override fun paintChildren(g: java.awt.Graphics) {
        doLayout()
        super.paintChildren(g)
    }

    override fun doLayout() {
        val chipHeight = method.preferredSize.height + JBUI.scale(2)
        method.setBounds(gap, (height - chipHeight) / 2, methodWidth, chipHeight)
        val routeX = method.x + method.width + gap
        val metrics = route.getFontMetrics(route.font)
        // the same minimum in every row, so that every row keeps the same columns and they line up
        val routeMin = JBUI.scale(140)
        val resultWidth = maxOf(result.preferredSize.width, result.getFontMetrics(result.font).stringWidth("000"))

        // the optional columns, the most useful first; each stays only while the route keeps its minimum width
        val durationWidth = duration.getFontMetrics(duration.font).stringWidth("9999 ms")
        val timeWidth = time.getFontMetrics(time.font).stringWidth("00:00:00")
        // an outgoing call is told apart by its host, an incoming request by its route alone
        val columns = if (originFirst) listOf(origin to originColumn, duration to durationWidth, time to timeWidth)
        else listOf(duration to durationWidth, time to timeWidth, origin to originColumn)
        var right = width - gap
        var routeEnd = right - resultWidth - gap
        val kept = mutableListOf<Pair<JLabel, Int>>()
        for ((label, w) in columns) {
            if (routeEnd - (w + gap) - routeX < routeMin) break
            kept += label to w
            routeEnd -= w + gap
        }
        columns.forEach { (label, _) -> label.isVisible = kept.any { it.first === label } }
        for ((label, w) in kept) {
            right -= w
            label.setBounds(right, 0, w, height)
            right -= gap
        }
        result.setBounds(right - resultWidth, 0, resultWidth, height)
        val routeWidth = (right - resultWidth - gap - routeX).coerceAtLeast(0)
        route.text = middleEllipsis(routeText, metrics, routeWidth)
        route.setBounds(routeX, 0, routeWidth, height)
        origin.text = middleEllipsis(origin.text, origin.getFontMetrics(origin.font), origin.width.coerceAtLeast(0))
    }

    companion object {
        /** The handler of an incoming request, the host of an outgoing call. */
        fun originOf(r: Recording): String = if (r.kind == RecordingKind.OUTGOING) {
            r.url?.let { runCatching { URI.create(it) }.getOrNull() }?.let {
                it.host.orEmpty() + if (it.port >= 0) ":${it.port}" else ""
            }.orEmpty()
        } else r.handler.orEmpty()
    }

    private fun middleEllipsis(text: String, metrics: FontMetrics, width: Int): String {
        if (metrics.stringWidth(text) <= width) return text
        var low = 0
        var high = text.length
        fun shortened(n: Int) = text.take(n / 3) + "…" + text.takeLast(n - n / 3)
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (metrics.stringWidth(shortened(mid)) <= width) low = mid else high = mid - 1
        }
        return shortened(low)
    }
}
