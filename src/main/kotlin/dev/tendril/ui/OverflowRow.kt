package dev.tendril.ui

import com.intellij.ui.components.ActionLink
import com.intellij.util.ui.JBUI
import java.awt.Dimension
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu

/**
 * Links on one line that never wrap: the ones that do not fit, from the end, go into a "More" menu. [links] are
 * in order of importance. Whether a link belongs in the row at all is set with [setShown], not with `isVisible`,
 * which the row uses for its own layout.
 */
internal class OverflowRow(private val links: List<ActionLink>) : JPanel(null) {
    private val shown = links.associateWith { true }.toMutableMap()
    private var hidden: List<ActionLink> = emptyList()
    private val more = ActionLink("More") { showMenu() }.apply { setDropDownLinkIcon() }
    private val gap get() = JBUI.scale(12)

    init {
        isOpaque = false
        links.forEach(::add)
        add(more)
    }

    fun setShown(link: ActionLink, value: Boolean) {
        if (shown[link] == value) return
        shown[link] = value
        revalidate()
        repaint()
    }

    private fun wanted() = links.filter { shown[it] == true }

    private fun widthOf(row: List<ActionLink>, withMore: Boolean): Int =
        row.sumOf { it.preferredSize.width } + (row.size - 1).coerceAtLeast(0) * gap +
            if (withMore) gap + more.preferredSize.width else 0

    override fun doLayout() {
        val wanted = wanted()
        val room = width - insets.left - insets.right
        var count = wanted.size
        if (widthOf(wanted, false) > room) {
            count--
            while (count > 0 && widthOf(wanted.take(count), true) > room) count--
        }
        val row = wanted.take(count)
        hidden = wanted.drop(count)
        links.forEach { it.isVisible = it in row }
        more.isVisible = hidden.isNotEmpty()
        var x = insets.left
        for (link in row + listOfNotNull(more.takeIf { it.isVisible })) {
            val size = link.preferredSize
            link.setBounds(x, insets.top + (height - insets.top - insets.bottom - size.height) / 2, size.width, size.height)
            x += size.width + gap
        }
    }

    override fun getPreferredSize(): Dimension {
        val height = (links + more).maxOf { it.preferredSize.height }
        return Dimension(widthOf(wanted(), false) + insets.left + insets.right, height + insets.top + insets.bottom)
    }

    override fun getMinimumSize() = Dimension(0, preferredSize.height)

    private fun showMenu() {
        val menu = JPopupMenu()
        hidden.forEach { link ->
            menu.add(JMenuItem(link.text, link.icon).apply {
                isEnabled = link.isEnabled
                toolTipText = link.toolTipText
                addActionListener { link.doClick() }
            })
        }
        menu.show(more, 0, more.height)
    }
}
