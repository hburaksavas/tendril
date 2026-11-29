package dev.tendril

import com.google.gson.JsonObject
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.tendril.recordings.HttpRecordingRenderer
import dev.tendril.recordings.Recording
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterTreeRenderer
import java.awt.image.BufferedImage
import javax.swing.DefaultListModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * Not part of the normal run: times the painting and layout of the windows with large data, on the thread that
 * paints. Run with TENDRIL_BENCH=1; the numbers go to build/ui-benchmark.txt.
 */
class UiPerformanceBenchmark : BasePlatformTestCase() {
    private class Row(val method: String, val path: String, val name: String)

    private val out = StringBuilder()

    override fun runInDispatchThread() = true

    private fun enabled() = System.getenv("TENDRIL_BENCH") == "1"

    /** Median milliseconds of [runs] runs of [block], after [warmup] runs that are not counted. */
    private fun time(label: String, runs: Int = 20, warmup: Int = 5, block: () -> Unit): Double {
        repeat(warmup) { block() }
        val samples = (1..runs).map {
            val start = System.nanoTime()
            block()
            (System.nanoTime() - start) / 1_000_000.0
        }.sorted()
        val median = samples[samples.size / 2]
        out.append(String.format("%-62s median %8.2f ms   max %8.2f ms%n", label, median, samples.last()))
        return median
    }

    private fun tree(groups: Int, perGroup: Int, fit: Boolean = true): Tree {
        val root = DefaultMutableTreeNode()
        repeat(groups) { g ->
            val group = DefaultMutableTreeNode("Controller$g")
            repeat(perGroup) { i ->
                val segments = (0..(i % 6)).joinToString("/") { "segment$it" }
                group.add(DefaultMutableTreeNode(Row(listOf("GET", "POST", "PUT", "DELETE")[i % 4], "/api/v1/$segments/{id$i}", "handlerMethodNumber$i")))
            }
            root.add(group)
        }
        val tree = Tree(DefaultTreeModel(root)).apply { isRootVisible = false; showsRootHandles = true }
        val renderer = PainterTreeRenderer { p, item ->
            when (item) {
                is Row -> {
                    p.badge = item.method
                    p.badgeColor = Palette.method(item.method)
                    p.primary = Palette.path(item.path)
                    p.secondary = listOf(Fragment(item.name, Palette.MUTED))
                }
                is String -> p.primary = listOf(Fragment(item, bold = true))
            }
            if (!fit) p.fitWidth = 0 // the behaviour before: rows take their natural width
        }
        renderer.painter.font = tree.font
        renderer.painter.badgeWidth = renderer.painter.badgeColumn(listOf("DELETE"))
        renderer.painter.primaryColumn = 420
        renderer.install(tree)
        TreeUtil.expandAll(tree)
        return tree
    }

    /** Lays every row out again (what a width change does) and asks for the size that needs every row. */
    private fun relayout(tree: Tree) {
        TreeUtil.invalidateCacheAndRepaint(tree.ui)
        tree.preferredSize
    }

    private fun paint(component: javax.swing.JComponent, width: Int, height: Int) {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        component.paint(g)
        g.dispose()
    }

    fun `test trees`() {
        if (!enabled()) return
        val rows = 3000
        out.append("Tree with $rows rows (Endpoints, Outgoing, API Docs, Actuator, Batch)\n")
        for (width in listOf(300, 1200)) {
            // fitted: in a viewport, as the windows use it now
            val fitted = tree(30, rows / 30)
            val scroll = JBScrollPane(fitted).apply { setSize(width, 800) }
            scroll.doLayout(); scroll.viewport.doLayout()
            time("  fitted to the window, ${width}px: lay out every row") { relayout(fitted) }
            fitted.setSize(fitted.preferredSize.width.coerceAtLeast(width), fitted.preferredSize.height)

            // natural width, in the same kind of viewport (the behaviour before)
            val natural = tree(30, rows / 30, fit = false)
            val naturalScroll = JBScrollPane(natural).apply { setSize(width, 800) }
            naturalScroll.doLayout(); naturalScroll.viewport.doLayout()
            time("  natural width (before), ${width}px: lay out every row") { relayout(natural) }
            natural.setSize(natural.preferredSize.width, natural.preferredSize.height)

            // the two paints take turns, so that warm-up and garbage collection weigh on both alike
            val a = mutableListOf<Double>()
            val b = mutableListOf<Double>()
            repeat(80) { i ->
                for ((tree, samples) in if (i % 2 == 0) listOf(fitted to a, natural to b) else listOf(natural to b, fitted to a)) {
                    val start = System.nanoTime()
                    paint(tree, width, 800)
                    if (i >= 10) samples += (System.nanoTime() - start) / 1_000_000.0
                }
            }
            fun median(s: List<Double>) = s.sorted()[s.size / 2]
            out.append(String.format("  %dpx, paint one screen, taking turns: fitted %.2f ms, natural (before) %.2f ms (medians)%n", width, median(a), median(b)))
        }

        // dragging the window edge: one width change per pixel, each one lays the rows out again
        val dragged = tree(30, rows / 30)
        val scroll = JBScrollPane(dragged)
        time("  drag the window edge across 100 px (100 relayouts)", runs = 5, warmup = 1) {
            for (w in 400 downTo 301) {
                scroll.setSize(w, 800)
                scroll.doLayout(); scroll.viewport.doLayout()
                relayout(dragged)
            }
        }
        write()
    }

    /** The row painter alone, without the tree around it: measure and paint 3000 rows, fitted or at natural width. */
    fun `test row painter`() {
        if (!enabled()) return
        val tree = tree(30, 100)
        val renderer = tree.cellRenderer as PainterTreeRenderer
        val nodes = (0 until tree.rowCount).map { tree.getPathForRow(it).lastPathComponent }
        val image = BufferedImage(1400, 40, BufferedImage.TYPE_INT_RGB)
        out.append("Row painter alone, ${nodes.size} rows measured and painted\n")
        fun pass(fit: Int) {
            val g = image.createGraphics()
            for (node in nodes) {
                val c = renderer.getTreeCellRendererComponent(tree, node, false, true, false, 0, false) as dev.tendril.ui.RowPainter
                c.fitWidth = fit
                val size = c.preferredSize
                c.setSize(size)
                c.paint(g)
            }
            g.dispose()
        }
        time("  natural width (before)", runs = 30) { pass(0) }
        time("  fitted to 1200px (rows fit, nothing cut)", runs = 30) { pass(1200) }
        time("  fitted to 300px (secondary dropped, paths cut)", runs = 30) { pass(300) }
        write()
    }

    fun `test recordings list`() {
        if (!enabled()) return
        val model = DefaultListModel<Recording>()
        repeat(1000) { i ->
            model.addElement(Recording.fromJson(JsonObject().apply {
                addProperty("kind", if (i % 2 == 0) "http_in" else "http_out")
                addProperty("url", "http://inventory-$i.test.local:8080/api/warehouse/catalog/availability/stock/sku-$i?expand=true")
                addProperty("method", "GET")
                addProperty("status", if (i % 7 == 0) 500 else 200)
                addProperty("durationMs", i)
                addProperty("handler", "WarehouseController.availability$i")
            })!!)
        }
        out.append("Recordings list with 1000 recordings (the most the store keeps per tab)\n")
        for (width in listOf(260, 700)) {
            val list = JBList(model)
            val renderer = HttpRecordingRenderer()
            list.cellRenderer = renderer
            list.fixedCellHeight = renderer.rowHeight(list.font) // as the pane sets it
            list.fixedCellWidth = width
            val scroll = JBScrollPane(list).apply { setSize(width, 800) }
            scroll.doLayout()
            time("  ${width}px: measure every row (after new recordings arrive)") {
                list.fixedCellWidth = width - 1
                list.fixedCellWidth = width
                list.preferredSize
            }
            list.setSize(width, list.preferredSize.height)
            time("  ${width}px: paint one screen") { paint(list, width, 800) }
        }

        // the real pane: new recordings arrive (the store hands over a new list), the list is rebuilt and laid out
        val all = (0 until model.size()).map { model.getElementAt(it) }.filter { it.kind == dev.tendril.recordings.RecordingKind.INCOMING }
        val pane = dev.tendril.recordings.RecordingPane(project, dev.tendril.recordings.RecordingKind.INCOMING, testRootDisposable)
        pane.setSize(900, 800)
        var flip = false
        pane.show(all)
        val paneList = UIUtil.findComponentOfType(pane, javax.swing.JList::class.java)!!
        paneList.selectedIndex = 5 // a recording that stays in the list, as when the user reads one while new ones arrive
        var row = 5
        time("  Incoming pane: click another recording", runs = 20) {
            row = if (row == 5) 6 else 5
            paneList.selectedIndex = row
        }
        time("  Incoming pane, ${all.size} recordings: a new recording arrives (show)", runs = 20) {
            flip = !flip
            pane.show(if (flip) all else all.drop(1))
        }
        time("  Incoming pane, ${all.size} recordings: a new recording arrives (show + layout)", runs = 20) {
            flip = !flip
            pane.show(if (flip) all else all.drop(1))
            UiSnapshot.layoutForBenchmark(pane)
        }
        time("  Incoming pane: layout alone", runs = 20) { UiSnapshot.layoutForBenchmark(pane) }

        // the selected recording leaves the list (the store dropped the oldest): the next one is selected and shown
        time("  Incoming pane: the selected recording leaves the list", runs = 10, warmup = 2) {
            pane.show(all); paneList.selectedIndex = 0
            pane.show(all.drop(1))
        }
        if (System.getenv("TENDRIL_PROFILE") == "1") {
            val edt = Thread.currentThread()
            val frames = java.util.concurrent.ConcurrentHashMap<String, Int>()
            val sampler = Thread {
                while (!Thread.currentThread().isInterrupted) {
                    edt.stackTrace.take(25).map { "${it.className}.${it.methodName}" }.distinct()
                        .forEach { frames.merge(it, 1, Int::plus) }
                    try { Thread.sleep(1) } catch (e: InterruptedException) { break }
                }
            }.apply { start() }
            repeat(10) {
                pane.show(all); paneList.selectedIndex = 0
                pane.show(all.drop(1))
            }
            sampler.interrupt(); sampler.join()
            out.append("  profile (samples per frame):\n")
            frames.entries.sortedByDescending { it.value }.filter { "tendril" in it.key || it.value > 50 }.take(30)
                .forEach { out.append("    ${it.value}  ${it.key}\n") }
        }
        write()
    }

    fun `test actuator tree with many nodes`() {
        if (!enabled()) return
        val components = JsonObject()
        repeat(100) { c ->
            components.add("component$c", JsonObject().apply {
                addProperty("status", if (c % 10 == 0) "DOWN" else "UP")
                add("details", JsonObject().apply { repeat(50) { d -> addProperty("detail$d", "value of detail $d of component $c") } })
            })
        }
        val health = JsonObject().apply { addProperty("status", "UP"); add("components", components) }
        val panel = dev.tendril.actuator.ActuatorPanel(project) { _, done -> done(Result.success(health)) }
        com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        UIUtil.findComponentOfType(panel, com.intellij.ui.SearchTextField::class.java)!!.text = "http://localhost/actuator"
        out.append("Actuator tree with 5100 nodes\n")
        time("  load, build and expand the tree", runs = 10, warmup = 2) { panel.refreshAll() }
        write()
    }

    private fun write() {
        val file = java.io.File("build/ui-benchmark.txt")
        file.appendText(out.toString() + "\n")
        out.clear()
    }
}
