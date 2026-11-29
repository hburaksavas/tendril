package dev.tendril.ui

import com.intellij.util.ui.GraphicsUtil
import com.intellij.util.ui.JBUI
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import javax.swing.Icon

/** A small filled circle, for a state shown in one colour (connected, waiting, failed). */
internal class Dot(private val color: Color) : Icon {
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            GraphicsUtil.setupAAPainting(g2)
            g2.color = color
            val d = JBUI.scale(8)
            g2.fillOval(x + (iconWidth - d) / 2, y + (iconHeight - d) / 2, d, d)
        } finally {
            g2.dispose()
        }
    }

    override fun getIconWidth() = JBUI.scale(10)
    override fun getIconHeight() = JBUI.scale(10)
}
