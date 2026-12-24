package dev.tendril.recordings

import com.intellij.openapi.Disposable
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import dev.tendril.calls.ServiceMapStore
import dev.tendril.descriptorOf
import dev.tendril.readInBackground
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.*
import javax.swing.table.AbstractTableModel

internal fun repository(project: Project, parent: Disposable, caller: String) {
    readInBackground(project, parent, {
        val type = JavaPsiFacade.getInstance(project).findClass(caller.substringBefore('#'), GlobalSearchScope.projectScope(project))
        descriptorOf(type?.findMethodsByName(caller.substringAfter('#'), false)?.singleOrNull() ?: type)
    }) {
        if (it == null) com.intellij.openapi.ui.Messages.showInfoMessage(project, caller, "Repository Source Unavailable")
        else it.navigate(true)
    }
}

internal class TrafficPanel(private val project: Project, private val parent: Disposable,
                           private val open: (Recording) -> Unit) : JPanel(BorderLayout()) {
    private val views = listOf("Insights", "SQL Explorer", "Service Map", "Channels")
    private val columns = listOf(
        listOf("Finding", "Route / app", "Evidence"),
        listOf("Template", "Calls", "Avg ms", "Total ms", "N+1?", "Δ ms"),
        listOf("From", "To", "Origin", "Calls", "Avg ms", "Errors"),
        listOf("Transport", "Exchange", "Topic / queue / binding", "Sent", "Received", "Errors"),
    )
    private val mode = JComboBox(views.toTypedArray())
    private val search = com.intellij.ui.SearchTextField()
    private val detail = JTextArea(4, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        isEditable = false
        border = JBUI.Borders.empty(6)
    }
    private var data = emptyMap<RecordingKind, List<Recording>>()
    private var rows = emptyList<TrafficRow>()
    private var visible = rows
    private var baseline = emptyMap<String, Double>()
    private var revision = 0
    private val model = object : AbstractTableModel() {
        override fun getRowCount() = visible.size
        override fun getColumnCount() = columns[mode.selectedIndex].size
        override fun getColumnName(column: Int) = columns[mode.selectedIndex][column]
        override fun getColumnClass(columnIndex: Int): Class<*> =
            if (mode.selectedIndex == 1 && columnIndex > 0) Number::class.java else Any::class.java
        override fun getValueAt(row: Int, column: Int): Any? = visible[row].cells[column]
    }
    private val table = JBTable(model).apply {
        emptyText.text = "Waiting for recorded traffic"
        rowHeight = JBUI.scale(26)
        setDefaultRenderer(Number::class.java, object : javax.swing.table.DefaultTableCellRenderer() {
            init { horizontalAlignment = SwingConstants.RIGHT }
            override fun setValue(value: Any?) {
                text = if (value is Double) java.text.DecimalFormat("#,##0.###").format(value) else value?.toString().orEmpty()
            }
        })
    }
    private val graph = EdgeChart()
    private val center = JPanel(BorderLayout()).apply {
        add(graph, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(table).apply { setColumnHeaderView(table.tableHeader) }, BorderLayout.CENTER)
    }
    private fun selected() = table.selectedRow.takeIf { it >= 0 }?.let { visible.getOrNull(table.convertRowIndexToModel(it)) }
    private val pin = ActionLink("Set baseline") {
        baseline = if (baseline.isEmpty()) rows.associate { it.cells.first().toString() to it.cells[3] as Double } else emptyMap()
        refresh()
    }
    private val source = ActionLink("Repository") { selected()?.caller?.let { repository(project, parent, it) } }

    init {
        border = JBUI.Borders.empty(6)
        search.textEditor.emptyText.text = "Filter rows"
        add(JPanel(BorderLayout(8, 0)).apply {
            add(mode, BorderLayout.WEST)
            add(search, BorderLayout.CENTER)
            add(ActionLink("Refresh") { refresh() }, BorderLayout.EAST)
        }, BorderLayout.NORTH)
        table.autoCreateRowSorter = true
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        table.selectionModel.addListSelectionListener {
            val row = selected()
            source.isEnabled = row?.caller != null
            detail.text = if (mode.selectedIndex == 1 && row != null) {
                row.cells[0].toString().replace(Regex("""(?i) +(from|where|left join|inner join|group by|order by|having|limit|values) +"""), "\n$1 ") +
                    (row.caller?.let { "\n$it" } ?: "")
            } else row?.cells?.joinToString("  ·  ").orEmpty()
            detail.caretPosition = 0
        }
        table.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) { if (e.clickCount == 2) visit() }
        })
        table.registerKeyboardAction({ visit() }, KeyStroke.getKeyStroke("ENTER"), WHEN_FOCUSED)
        add(center, BorderLayout.CENTER)
        add(JPanel(BorderLayout()).apply {
            add(dev.tendril.ui.OverflowRow(listOf(ActionLink("Open selected") { visit() }, pin, source)).also { bar ->
                fun buttons() {
                    bar.setShown(pin, mode.selectedIndex == 1)
                    bar.setShown(source, mode.selectedIndex == 1)
                }
                buttons()
                mode.addActionListener { buttons() }
            }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(detail), BorderLayout.CENTER)
        }, BorderLayout.SOUTH)
        mode.addActionListener {
            rows = emptyList()
            visible = rows
            model.fireTableStructureChanged()
            refresh()
        }
        search.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) = filter()
        })
    }

    private fun visit() {
        val row = selected() ?: return
        row.event?.let(open)
        row.source?.let { loc ->
            LocalFileSystem.getInstance().findFileByPath(loc.file)?.let { OpenFileDescriptor(project, it, loc.line, 0).navigate(true) }
        }
    }

    fun update(items: Map<RecordingKind, List<Recording>>) {
        if (items == data) return
        data = items
        refresh()
    }

    fun reset() {
        revision++
        data = emptyMap()
        rows = emptyList()
        filter()
    }

    private fun refresh() {
        val id = ++revision
        val snapshot = data
        val index = mode.selectedIndex
        val before = baseline
        pin.text = if (before.isEmpty()) "Set baseline" else "Clear baseline"
        val store = RecordingStore.getInstance(project)
        readInBackground(project, parent, {
            val names = snapshot.values.flatten().mapNotNull { it.app }.distinct().associateWith { store.appName(it) ?: it }
            val traffic = Traffic(snapshot, names)
            val map = if (index == 0 || index == 2) project.basePath?.let(ServiceMapStore::read) else null
            when (index) {
                0 -> traffic.insights(map)
                1 -> traffic.sqlDelta(before)
                2 -> traffic.services(map)
                else -> traffic.channels()
            }
        }) { result ->
            if (id == revision) display(index, result)
        }
    }

    internal fun display(index: Int, result: List<TrafficRow>) {
        if (mode.selectedIndex != index) mode.selectedIndex = index
        revision++
        rows = result
        filter()
    }

    private fun filter() {
        val previous = selected()
        visible = rows.filter { row -> row.cells.any { it.toString().contains(search.text.trim(), true) } }
        table.emptyText.text = if (search.text.isNotBlank()) "No matching rows" else "No ${views[mode.selectedIndex].lowercase()} data in retained recordings"
        table.clearSelection()
        graph.edges = if (mode.selectedIndex == 2) visible.take(5) else emptyList()
        model.fireTableDataChanged()
        if (mode.selectedIndex == 1 && table.columnCount == 6) {
            table.columnModel.getColumn(0).preferredWidth = JBUI.scale(440)
            val sorter = table.rowSorter as? javax.swing.table.TableRowSorter<*>
            for (i in 1..5) sorter?.setComparator(i, Comparator<Number> { a, b -> a.toDouble().compareTo(b.toDouble()) })
        }
        if (visible.isNotEmpty()) {
            val i = table.convertRowIndexToView(visible.indexOf(previous).coerceAtLeast(0))
            table.setRowSelectionInterval(i, i)
        } else detail.text = ""
    }
}

private class EdgeChart : JPanel() {
    var edges = emptyList<TrafficRow>()
        set(value) {
            field = value
            preferredSize = JBUI.size(100, value.size * 30)
            revalidate()
            repaint()
        }

    init { preferredSize = JBUI.size(100, 0) }
    override fun paintComponent(g: java.awt.Graphics) {
        super.paintComponent(g)
        val step = JBUI.scale(30)
        val mid = width / 2
        val length = width / 4
        val metrics = g.fontMetrics
        edges.forEachIndexed { index, row ->
            val y = index * step + step / 2
            val c = row.cells
            val caption = if (c[2] == "Live") "${c[3]} calls · ${c[4]} ms" else "Feign"
            val w = metrics.stringWidth(caption) / 2 + 6
            g.color = if ((c[5] as? Int ?: 0) > 0) dev.tendril.ui.Palette.FAILED else dev.tendril.ui.Palette.PUT
            g.drawLine(length, y, mid - w, y)
            g.drawLine(mid + w, y, width - length, y)
            g.drawLine(width - length - 5, y - 4, width - length, y)
            g.drawLine(width - length - 5, y + 4, width - length, y)
            g.drawString(caption, mid - w + 6, y + metrics.ascent / 2)
            g.color = foreground
            for (i in 0..1) {
                val text = javax.swing.SwingUtilities.layoutCompoundLabel(metrics, c[i].toString(), null,
                    SwingConstants.CENTER, SwingConstants.LEFT, SwingConstants.CENTER, SwingConstants.RIGHT,
                    java.awt.Rectangle(0, 0, (length - 10).coerceAtLeast(1), step), java.awt.Rectangle(), java.awt.Rectangle(), 0)
                g.drawString(text, if (i == 0) 2 else width - length + 6, y + metrics.ascent / 2)
            }
        }
    }
}
