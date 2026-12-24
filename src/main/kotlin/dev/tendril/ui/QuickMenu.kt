package dev.tendril.ui

import com.intellij.ui.components.ActionLink
import javax.swing.JMenuItem
import javax.swing.JPopupMenu

internal fun quickMenu(title: String, build: JPopupMenu.() -> Unit) = ActionLink(title).apply {
    setDropDownLinkIcon()
    addActionListener { JPopupMenu().apply(build).show(this, 0, height) }
}

internal fun JPopupMenu.choice(label: String, run: () -> Unit) {
    add(JMenuItem(label).apply { addActionListener { run() } })
}
