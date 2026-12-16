package dev.tendril.ui

import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import javax.swing.JTabbedPane

/**
 * The IDE's own tab strip (the one tool windows and editors use), so tabs follow every theme. Plain Swing tabbed
 * panes are drawn by the look and feel and can vanish against a dark tool window.
 */
internal class TabStrip(project: com.intellij.openapi.project.Project, parent: com.intellij.openapi.Disposable) {
    private val tabs = com.intellij.ui.tabs.JBTabsFactory.createTabs(project, parent)
    private val infos = mutableListOf<com.intellij.ui.tabs.TabInfo>()

    /** The tab that was selected before the current one. */
    private var previous: com.intellij.ui.tabs.TabInfo? = null

    val component: javax.swing.JComponent get() = tabs.component

    val selectedIndex: Int get() = infos.indexOf(tabs.selectedInfo).coerceAtLeast(0)

    fun add(title: String, content: javax.swing.JComponent) {
        val info = com.intellij.ui.tabs.TabInfo(content).setText(title)
        infos += info
        tabs.addTab(info)
    }

    /** [side] is drawn in the tab row itself, right of the tabs, while this tab is selected. */
    fun addIconTab(title: String, icon: javax.swing.Icon, tooltip: String, content: javax.swing.JComponent, side: javax.swing.JComponent? = null) {
        val info = com.intellij.ui.tabs.TabInfo(content).setText(title).setIcon(icon).setTooltipText(tooltip)
        if (side != null) {
            info.setSideComponent(side)
            tabs.presentation.setSideComponentOnTabs(true)
        }
        infos += info
        tabs.addTab(info)
    }

    fun setTooltip(index: Int, tooltip: String) {
        infos.getOrNull(index)?.setTooltipText(tooltip)
    }

    fun setTitle(index: Int, title: String) {
        infos.getOrNull(index)?.setText(title)
    }

    /**
     * A hidden tab keeps its place and comes back where it was. Hiding the selected tab first goes back to the tab
     * selected before it (else the first visible one): JBTabs would otherwise leave the hidden tab's content on screen, over the tab it falls back to.
     */
    fun setHidden(content: javax.swing.JComponent, hidden: Boolean) {
        val info = infos.firstOrNull { it.component === content } ?: return
        if (info.isHidden == hidden) return
        if (hidden && tabs.selectedInfo === info) {
            val back = previous?.takeIf { it !== info && !it.isHidden } ?: infos.firstOrNull { it !== info && !it.isHidden }
            back?.let { tabs.select(it, false) }
        }
        info.isHidden = hidden
    }

    fun select(content: javax.swing.JComponent) {
        infos.firstOrNull { it.component === content }?.let { tabs.select(it, true) }
    }

    init {
        tabs.addListener(object : com.intellij.ui.tabs.TabsListener {
            override fun selectionChanged(oldSelection: com.intellij.ui.tabs.TabInfo?, newSelection: com.intellij.ui.tabs.TabInfo?) {
                if (oldSelection != null && oldSelection !== newSelection) previous = oldSelection
            }
        })
    }

    fun onSelect(listener: () -> Unit) {
        tabs.addListener(object : com.intellij.ui.tabs.TabsListener {
            override fun selectionChanged(oldSelection: com.intellij.ui.tabs.TabInfo?, newSelection: com.intellij.ui.tabs.TabInfo?) = listener()
        })
    }
}

/** Shared chrome: a quiet hairline under a panel's top row and above its status line, instead of boxes. */
internal object Chrome {
    fun topRow(vertical: Int = 5, horizontal: Int = 8): javax.swing.border.Border? = JBUI.Borders.compound(
        JBUI.Borders.customLineBottom(com.intellij.ui.JBColor.border()), JBUI.Borders.empty(vertical, horizontal),
    )

    fun statusLine(): javax.swing.border.Border? = JBUI.Borders.compound(
        JBUI.Borders.customLineTop(com.intellij.ui.JBColor.border()), JBUI.Borders.empty(3, 10),
    )
}

/** Headers and body in one view: two captioned sections one above the other, the divider is draggable. */
internal object Sections {
    private fun caption(title: String) = com.intellij.ui.components.JBLabel(title.uppercase()).apply {
        foreground = com.intellij.ui.JBColor.GRAY
        font = com.intellij.util.ui.UIUtil.getLabelFont(com.intellij.util.ui.UIUtil.FontSize.MINI)
        border = Chrome.topRow(3, 8)
    }

    private fun captioned(label: javax.swing.JLabel, content: javax.swing.JComponent) = javax.swing.JPanel(java.awt.BorderLayout()).apply {
        add(label, java.awt.BorderLayout.NORTH)
        add(content, java.awt.BorderLayout.CENTER)
    }

    fun stacked(key: String, headersTitle: String, headers: javax.swing.JComponent, bodyTitle: String, body: javax.swing.JComponent) =
        Stacked(key, headersTitle, headers, bodyTitle, body)

    /** When there are no headers their section goes away and the body's caption says so. */
    class Stacked internal constructor(
        key: String, private val headersTitle: String, headers: javax.swing.JComponent, private val bodyTitle: String,
        body: javax.swing.JComponent,
    ) : com.intellij.ui.OnePixelSplitter(true, key, 0.3f) {
        private val bodyCaption = caption(bodyTitle)
        private var headersShown = true

        /** What the body's caption adds, such as that only a part of it is there. */
        var bodyNote: String? = null
            set(value) {
                field = value
                updateCaption()
            }

        init {
            firstComponent = captioned(caption(headersTitle), headers)
            secondComponent = captioned(bodyCaption, body)
        }

        fun setHeadersShown(shown: Boolean) {
            firstComponent.isVisible = shown
            headersShown = shown
            updateCaption()
            revalidate()
        }

        private fun updateCaption() {
            bodyCaption.text = listOfNotNull(bodyTitle, "no $headersTitle".takeIf { !headersShown }, bodyNote)
                .joinToString("   ·   ") { it.uppercase() }
        }
    }
}
