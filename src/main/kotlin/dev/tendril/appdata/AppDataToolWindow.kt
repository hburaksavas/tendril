package dev.tendril.appdata

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.EditorTextField
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.table.JBTable
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import dev.tendril.endpoints.toggleAction
import dev.tendril.endpoints.toolbarOf
import dev.tendril.ui.Chrome
import dev.tendril.ui.Editors
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.KeyStroke
import javax.swing.event.TreeExpansionEvent
import javax.swing.event.TreeWillExpandListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableModel
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * "App Data": the running application's database and Redis, reached through the recorder and the application's own
 * beans (`DataSource`, `EntityManagerFactory`, `RedisConnectionFactory`), so no connection settings are needed.
 */
class AppDataToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val factory = ContentFactory.getInstance()
        for (tab in AppDataTab.entries) {
            val panel: JComponent = when (tab) {
                AppDataTab.SQL -> SqlPanel(project)
                AppDataTab.JPQL -> QueryConsole(project, QueryKind.JPQL)
                AppDataTab.REDIS -> RedisPanel(project)
            }
            val content = factory.createContent(panel, tab.title, false)
            (panel as? Disposable)?.let { content.setDisposer(it) }
            toolWindow.contentManager.addContent(content)
        }
        // with several applications of the project running, which one the tabs read from
        toolWindow.setTitleActions(listOf(dev.tendril.recordings.RunningAppChooser(project)))
    }

    companion object {
        const val ID = "App Data"

        /** Shows [tab] with [text] in its editor; runs it at once when it has no parameters to fill in. */
        fun open(project: Project, tab: AppDataTab, text: String) {
            val window = ToolWindowManager.getInstance(project).getToolWindow(ID) ?: return
            window.activate {
                val content = window.contentManager.contents.firstOrNull { it.displayName == tab.title } ?: return@activate
                window.contentManager.setSelectedContent(content)
                val console = when (val c = content.component) {
                    is SqlPanel -> c.console
                    is QueryConsole -> c
                    else -> null
                } ?: return@activate
                console.load(text)
            }
        }
    }
}

enum class AppDataTab(val title: String) { SQL("SQL"), JPQL("JPQL"), REDIS("Redis") }

internal enum class QueryKind { SQL, JPQL }

/** Runs [work] off the EDT and hands its result to [onUi] on the EDT, unless [owner] is gone by then. */
private fun <T> background(owner: Disposable, work: () -> T, onUi: (T) -> Unit) {
    ApplicationManager.getApplication().executeOnPooledThread {
        val result = work()
        ApplicationManager.getApplication().invokeLater({ if (!Disposer.isDisposed(owner)) onUi(result) }, ModalityState.any())
    }
}

private fun statusLabel() = JBLabel().apply {
    foreground = UIUtil.getContextHelpForeground()
    border = Chrome.statusLine()
}

private fun JBLabel.show(text: String, error: Boolean = false) {
    this.text = text
    foreground = if (error) com.intellij.ui.JBColor.RED else UIUtil.getContextHelpForeground()
}

/**
 * A result grid: read-only, sortable by any column (numbers as numbers), filtered by text, NULL shown as such. Cells
 * are selected like a spreadsheet; Ctrl+C copies them, the context menu copies whole rows as CSV, TSV, JSON or SQL
 * INSERT statements, and a double-click shows a value in full (JSON indented).
 */
internal class ResultGrid(private val project: Project? = null) : JBTable() {
    private val model = object : DefaultTableModel() {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    private var columns: List<String> = emptyList()
    private var rows: List<List<String?>> = emptyList()
    private var filterText = ""

    /** The table INSERT statements are written for; null hides "Copy as SQL INSERT". */
    var insertTable: () -> String? = { null }

    init {
        setModel(model)
        autoResizeMode = JTable.AUTO_RESIZE_OFF
        setShowGrid(true)
        cellSelectionEnabled = true
        emptyText.text = "No results yet"
        setDefaultRenderer(Any::class.java, object : ColoredTableCellRenderer() {
            override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
                if (value == null) append("NULL", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                else append(value.toString().replace('\n', ' ').take(500))
            }
        })
        actionMap.put("copy", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent?) = copySelection()
        })
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && javax.swing.SwingUtilities.isLeftMouseButton(e)) viewValue()
            }
        })
        val group = com.intellij.openapi.actionSystem.DefaultActionGroup().apply {
            add(gridAction("Copy", AllIcons.Actions.Copy, { selectedRowCount > 0 }) { copySelection() })
            add(gridAction("View Value", AllIcons.Actions.Preview, { selectedRow >= 0 && selectedColumn >= 0 }) { viewValue() })
            addSeparator()
            add(gridAction("Copy Rows as CSV", null, { rows.isNotEmpty() }) { copy(ResultExport.csv(columns, chosenRows())) })
            add(gridAction("Copy Rows as TSV", null, { rows.isNotEmpty() }) { copy(ResultExport.tsv(columns, chosenRows())) })
            add(gridAction("Copy Rows as JSON", null, { rows.isNotEmpty() }) { copy(ResultExport.json(columns, chosenRows())) })
            add(gridAction("Copy Rows as SQL INSERT", null, { rows.isNotEmpty() && insertTable() != null }) {
                insertTable()?.let { copy(ResultExport.inserts(it, columns, chosenRows())) }
            })
        }
        com.intellij.ui.PopupHandler.installPopupMenu(this, group, "Tendril.AppData.Grid")
    }

    private fun gridAction(text: String, icon: javax.swing.Icon?, enabled: () -> Boolean, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, null, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = enabled()
            }
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    fun show(table: ResultTable) {
        columns = table.columns
        rows = table.rows
        model.setDataVector(table.rows.map { it.toTypedArray<Any?>() }.toTypedArray(), table.columns.toTypedArray<Any?>())
        rowSorter = javax.swing.table.TableRowSorter(model).apply {
            for (i in table.columns.indices) setComparator(i, CELL_ORDER)
        }
        applyFilter()
        val metrics = getFontMetrics(font)
        for ((i, column) in table.columns.withIndex()) {
            val longest = (listOf(column) + table.rows.take(100).map { it.getOrNull(i) ?: "NULL" }).maxOf { metrics.stringWidth(it.take(80)) }
            columnModel.getColumn(i).preferredWidth = (longest + 24).coerceIn(50, 400)
        }
    }

    fun clear() {
        columns = emptyList()
        rows = emptyList()
        rowSorter = null
        model.setDataVector(emptyArray(), emptyArray())
    }

    /** Shows only the rows with a value containing [text] (any case). */
    fun filter(text: String) {
        filterText = text.trim()
        applyFilter()
    }

    private fun applyFilter() {
        @Suppress("UNCHECKED_CAST")
        val sorter = rowSorter as? javax.swing.table.TableRowSorter<DefaultTableModel> ?: return
        sorter.rowFilter = if (filterText.isEmpty()) null else object : javax.swing.RowFilter<DefaultTableModel, Int>() {
            override fun include(entry: Entry<out DefaultTableModel, out Int>): Boolean =
                (0 until entry.valueCount).any { entry.getStringValue(it).contains(filterText, ignoreCase = true) }
        }
    }

    /** Rows shown after the filter, in their shown order. */
    internal fun shownRows(): List<List<String?>> = (0 until rowCount).map { rows[convertRowIndexToModel(it)] }

    /** The rows with a selected cell, or every shown row when nothing is selected. */
    internal fun chosenRows(): List<List<String?>> =
        selectedRows.takeIf { it.isNotEmpty() }?.map { rows[convertRowIndexToModel(it)] } ?: shownRows()

    /** The selected cells as tab-separated text (a single cell as it is). */
    internal fun selectionText(): String {
        val r = selectedRows
        val c = selectedColumns
        if (r.isEmpty() || c.isEmpty()) return ""
        if (r.size == 1 && c.size == 1) return getValueAt(r[0], c[0])?.toString() ?: "NULL"
        return ResultExport.tsv(null, r.map { row -> c.map { getValueAt(row, it)?.toString() } })
    }

    private fun copySelection() {
        selectionText().takeIf { it.isNotEmpty() }?.let(::copy)
    }

    private fun copy(text: String) =
        com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(text))

    private fun viewValue() {
        val row = selectedRow.takeIf { it >= 0 } ?: return
        val column = selectedColumn.takeIf { it >= 0 } ?: return
        ValueDialog(project, getColumnName(column), getValueAt(row, column)?.toString()).show()
    }

    companion object {
        private val NUMBER = Regex("""-?\d+(\.\d+)?([eE][+-]?\d+)?""")

        /** NULL first, numbers by value, the rest as text. */
        internal val CELL_ORDER = Comparator<Any?> { a, b ->
            when {
                a == null && b == null -> 0
                a == null -> -1
                b == null -> 1
                else -> {
                    val x = a.toString()
                    val y = b.toString()
                    if (NUMBER.matches(x) && NUMBER.matches(y)) java.math.BigDecimal(x).compareTo(java.math.BigDecimal(y))
                    else x.compareTo(y, ignoreCase = true)
                }
            }
        }
    }
}

/** A value in full: JSON indented, the rest as it is; selectable and searchable, not editable. */
internal class ValueDialog(project: Project?, title: String, private val value: String?) : com.intellij.openapi.ui.DialogWrapper(project) {
    private val field = Editors.viewer(project ?: com.intellij.openapi.project.ProjectManager.getInstance().defaultProject)

    init {
        this.title = title
        val pretty = value?.let { ResultExport.prettyJson(it) }
        Editors.show(field, pretty ?: value ?: "NULL", if (pretty != null) Editors.jsonType() else PlainTextFileType.INSTANCE, title)
        setOKButtonText("Close")
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout()).apply {
        preferredSize = com.intellij.util.ui.JBUI.size(640, 400)
        add(field, BorderLayout.CENTER)
    }

    override fun createActions() = arrayOf(okAction)
}

/** A filter box above a result grid. */
internal fun filterFor(grid: ResultGrid) = SearchTextField(false).apply {
    textEditor.emptyText.text = "Filter rows"
    addDocumentListener(object : DocumentAdapter() {
        override fun textChanged(e: javax.swing.event.DocumentEvent) = grid.filter(text)
    })
}

/** Parameter names with values the user types; values are kept by name while the statement changes. */
private class ParameterModel : AbstractTableModel() {
    var names: List<String> = emptyList()
        private set
    private val values = HashMap<String, String>()

    fun update(newNames: List<String>) {
        if (newNames == names) return
        names = newNames
        fireTableDataChanged()
    }

    fun values(): Map<String, String> = names.associateWith { values[it].orEmpty() }

    fun missing(): List<String> = names.filter { values[it].isNullOrEmpty() }

    override fun getRowCount() = names.size
    override fun getColumnCount() = 2
    override fun getColumnName(column: Int) = if (column == 0) "Parameter" else "Value"
    override fun isCellEditable(row: Int, column: Int) = column == 1
    override fun getValueAt(row: Int, column: Int): Any =
        if (column == 0) QueryParameters.label(names[row]) else values[names[row]].orEmpty()

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        if (column == 1) values[names[row]] = value?.toString().orEmpty()
    }
}

/**
 * An editor for one SQL or JPQL statement, the values of its parameters, and the result. Read-only unless "Allow
 * writes" is on; a statement that changes data is confirmed before it runs.
 */
internal class QueryConsole(private val project: Project, private val kind: QueryKind) : JPanel(BorderLayout()), Disposable {
    private val editor: EditorTextField = Editors.editable(project, PlainTextFileType.INSTANCE)
    private val parameters = ParameterModel()
    private val parameterTable = JBTable(parameters).apply { emptyText.text = "No parameters" }
    private val parameterPane = ScrollPaneFactory.createScrollPane(parameterTable)
    internal val grid = ResultGrid(project)
    private val status = statusLabel()
    internal val statusText: String get() = status.text
    internal val editorText: String get() = editor.text
    internal var allowWrites = false
    private var running = false

    /** The last statement run, its parameter values and row limit: Load More runs it again with a higher limit. */
    private var last: Triple<String, Map<String, String>, Boolean>? = null
    internal var maxRows = MAX_ROWS
        private set
    private var truncated = false

    /** The data source to use (SQL); null for the application's only or primary one. */
    var dataSource: String? = null

    init {
        editor.setPlaceholder(if (kind == QueryKind.SQL) "select * from customer where id = :id" else "select c from Customer c where c.email = :email")
        editor.addDocumentListener(object : com.intellij.openapi.editor.event.DocumentListener {
            override fun documentChanged(event: com.intellij.openapi.editor.event.DocumentEvent) = refreshParameters()
        })
        val run = object : DumbAwareAction("Run", "Run the statement in the running application (Ctrl+Enter)", AllIcons.Actions.Execute) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = !running && editor.text.isNotBlank()
            }
            override fun actionPerformed(e: AnActionEvent) = run()
        }
        run.registerCustomShortcutSet(CustomShortcutSet(
            com.intellij.openapi.actionSystem.KeyboardShortcut(KeyStroke.getKeyStroke("control ENTER"), null),
            com.intellij.openapi.actionSystem.KeyboardShortcut(KeyStroke.getKeyStroke("meta ENTER"), null),
        ), this, this)
        val writes = toggleAction("Allow Writes", AllIcons.Actions.Edit, { allowWrites }) { allowWrites = it }
        val more = object : DumbAwareAction("Load More Rows", "Run the query again with a higher row limit", AllIcons.Actions.Download) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = !running && truncated && maxRows < LIMIT
            }
            override fun actionPerformed(e: AnActionEvent) = loadMore()
        }
        if (kind == QueryKind.SQL) grid.insertTable = { last?.first?.let { ResultExport.tableOf(it) } }

        val top = JPanel(BorderLayout()).apply {
            border = Chrome.topRow()
            add(toolbarOf("Tendril.AppData.${kind.name}", this@QueryConsole, run, writes, more), BorderLayout.WEST)
            add(JBLabel(if (kind == QueryKind.SQL) "Through the application's DataSource" else "Through the application's EntityManager").apply {
                foreground = UIUtil.getContextHelpForeground()
            }, BorderLayout.EAST)
        }
        parameterPane.isVisible = false
        val input = JPanel(BorderLayout()).apply {
            add(editor, BorderLayout.CENTER)
            add(parameterPane, BorderLayout.SOUTH)
        }
        val splitter = OnePixelSplitter(true, 0.35f).apply {
            firstComponent = input
            secondComponent = JPanel(BorderLayout()).apply {
                add(JPanel(BorderLayout()).apply {
                    border = Chrome.topRow()
                    add(filterFor(grid), BorderLayout.WEST)
                }, BorderLayout.NORTH)
                add(ScrollPaneFactory.createScrollPane(grid), BorderLayout.CENTER)
            }
        }
        add(top, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        status.show("Read-only: queries run in a transaction that is rolled back. Turn on Allow Writes to change data.")
    }

    private fun refreshParameters() {
        parameters.update(QueryParameters.of(editor.text))
        val visible = parameters.names.isNotEmpty()
        if (parameterPane.isVisible != visible) {
            parameterPane.isVisible = visible
            parameterPane.preferredSize = java.awt.Dimension(0, parameterTable.rowHeight * (parameters.names.size.coerceAtMost(5) + 1) + 6)
            revalidate()
        }
    }

    /** Puts [text] in the editor without running it. */
    fun edit(text: String) {
        editor.text = text.trim()
        refreshParameters()
        status.show(if (parameters.names.isEmpty()) "Press Run (Ctrl+Enter)" else "Fill in ${parameters.names.joinToString { QueryParameters.label(it) }} and press Run")
        editor.requestFocusInWindow()
    }

    /** Puts [text] in the editor; runs it when it needs no parameters. */
    fun load(text: String) {
        editor.text = text.trim()
        refreshParameters()
        if (parameters.names.isEmpty()) run() else {
            status.show("Fill in ${parameters.names.joinToString { QueryParameters.label(it) }} and press Run")
            parameterTable.editCellAt(0, 1)
            parameterTable.requestFocusInWindow()
        }
    }

    fun run() {
        if (running) return
        parameterTable.cellEditor?.stopCellEditing()
        val text = editor.text.trim()
        if (text.isEmpty()) return
        val missing = parameters.missing()
        if (missing.isNotEmpty()) {
            status.show("No value for ${missing.joinToString { QueryParameters.label(it) }} (type null for NULL, 'text' for a string)", error = true)
            return
        }
        val write = QueryParameters.isWrite(text)
        if (write && !allowWrites) {
            status.show("Read-only: turn on Allow Writes to run ${QueryParameters.firstWord(text).uppercase()}", error = true)
            return
        }
        if (write && Messages.showYesNoDialog(
                project, "Run this ${QueryParameters.firstWord(text).uppercase()} in the running application? It changes its data.",
                "Change Application Data", Messages.getWarningIcon(),
            ) != Messages.YES
        ) return

        maxRows = MAX_ROWS
        execute(text, parameters.values(), allowWrites)
    }

    /** Runs the last query again with four times the rows, up to [LIMIT]. */
    fun loadMore() {
        val (text, values, write) = last ?: return
        if (running || !truncated || maxRows >= LIMIT) return
        maxRows = (maxRows * 4).coerceAtMost(LIMIT)
        execute(text, values, write)
    }

    private fun execute(text: String, values: Map<String, String>, write: Boolean) {
        running = true
        last = Triple(text, values, write)
        status.show("Running…")
        val rows = maxRows
        background(this, {
            if (kind == QueryKind.SQL) AppDataClient.sql(project, text, values, write, dataSource, rows)
            else AppDataClient.jpql(project, text, values, write, rows)
        }) { result ->
            running = false
            result.onSuccess {
                truncated = it.truncated
                grid.show(it)
                status.show(it.summary() + if (it.truncated && rows < LIMIT) " · Load More Rows shows up to ${(rows * 4).coerceAtMost(LIMIT)}" else "")
            }.onFailure {
                truncated = false
                status.show(it.message ?: it.toString(), error = true)
            }
        }
    }

    override fun dispose() {}

    private companion object {
        const val MAX_ROWS = 500

        /** The most rows the application sends. */
        const val LIMIT = 10_000
    }
}

/**
 * The SQL tab: the schema of the application's database on the left (tables and views, their columns with primary and
 * foreign keys, and indexes; filtered by name), the console on the right. Double-click a table to see its rows; its
 * context menu counts rows, writes a SELECT or INSERT for it, or copies its name.
 */
internal class SqlPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    val console = QueryConsole(project, QueryKind.SQL)
    internal val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    internal val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = true
        emptyText.text = "Refresh to read the schema of the running application"
    }
    private val dataSources = ComboBox<String>()
    private val filter = SearchTextField(false)
    private val status = statusLabel()
    internal val statusText: String get() = status.text

    /** Every table of the last refresh, by reference, so filtering keeps what was loaded. */
    private val nodes = LinkedHashMap<TableRef, TableNode>()

    internal class TableNode(val table: TableRef) : DefaultMutableTreeNode(table) {
        var loaded = false
        var details: TableDetails? = null
        override fun isLeaf() = false

        /** `schema.table`, as SQL names it. */
        val qualifiedName: String get() = listOfNotNull(table.schema?.takeIf { it.isNotEmpty() }, table.name).joinToString(".")
        override fun toString() = qualifiedName
    }

    internal class ColumnNode(val column: ColumnInfo) : DefaultMutableTreeNode(column) {
        override fun toString() = column.name
    }

    internal class IndexNode(val index: IndexInfo) : DefaultMutableTreeNode(index) {
        override fun toString() = index.name
    }

    init {
        Disposer.register(this, console)
        val refresh = object : DumbAwareAction("Refresh", "Read the tables of the running application's database", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        }
        dataSources.isVisible = false
        dataSources.addActionListener {
            val chosen = dataSources.selectedItem as? String
            if (chosen != null && chosen != console.dataSource) {
                console.dataSource = chosen
                refresh()
            }
        }
        filter.textEditor.emptyText.text = "Filter tables"
        filter.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: javax.swing.event.DocumentEvent) = showTables()
        })
        tree.cellRenderer = SchemaRenderer()
        com.intellij.ui.TreeUIHelper.getInstance().installTreeSpeedSearch(tree)
        tree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: TreeExpansionEvent) {
                (event.path.lastPathComponent as? TableNode)?.let { load(it) {} }
            }
            override fun treeWillCollapse(event: TreeExpansionEvent) {}
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                // a right click picks the row it is on, as the context menu acts on the selection
                if (javax.swing.SwingUtilities.isRightMouseButton(e)) tree.getPathForLocation(e.x, e.y)?.let { tree.selectionPath = it }
            }

            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2 || !javax.swing.SwingUtilities.isLeftMouseButton(e)) return
                val node = tree.getPathForLocation(e.x, e.y)?.lastPathComponent as? TableNode ?: return
                openRows(node)
            }
        })
        val menu = com.intellij.openapi.actionSystem.DefaultActionGroup().apply {
            add(tableAction("Open Rows", AllIcons.Actions.Execute) { openRows(it) })
            add(tableAction("Count Rows", null) { console.load("select count(*) from ${it.qualifiedName}") })
            addSeparator()
            add(tableAction("Write SELECT", null) { node -> load(node) { console.edit(Statements.select(node.qualifiedName, it.columns)) } })
            add(tableAction("Write INSERT", null) { node -> load(node) { console.edit(Statements.insert(node.qualifiedName, it.columns)) } })
            add(tableAction("Write UPDATE", null) { node -> load(node) { console.edit(Statements.update(node.qualifiedName, it.columns)) } })
            addSeparator()
            add(object : DumbAwareAction("Copy Name", null, AllIcons.Actions.Copy) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = tree.lastSelectedPathComponent.let { it is TableNode || it is ColumnNode || it is IndexNode }
                }
                override fun actionPerformed(e: AnActionEvent) {
                    val name = tree.lastSelectedPathComponent?.toString() ?: return
                    com.intellij.openapi.ide.CopyPasteManager.getInstance().setContents(java.awt.datatransfer.StringSelection(name))
                }
            })
        }
        com.intellij.ui.PopupHandler.installPopupMenu(tree, menu, "Tendril.AppData.SchemaPopup")

        val left = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = Chrome.topRow()
                add(toolbarOf("Tendril.AppData.Schema", this@SqlPanel, refresh), BorderLayout.WEST)
                add(filter, BorderLayout.CENTER)
                add(dataSources, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
            add(status, BorderLayout.SOUTH)
        }
        add(OnePixelSplitter(false, 0.25f).apply {
            firstComponent = left
            secondComponent = console
        }, BorderLayout.CENTER)
    }

    private fun selectedTable() = tree.lastSelectedPathComponent as? TableNode

    private fun tableAction(text: String, icon: javax.swing.Icon?, run: (TableNode) -> Unit): AnAction =
        object : DumbAwareAction(text, null, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedTable() != null
            }
            override fun actionPerformed(e: AnActionEvent) {
                selectedTable()?.let(run)
            }
        }

    internal fun openRows(node: TableNode) = console.load("select * from ${node.qualifiedName}")

    fun refresh() {
        status.show("Reading the schema…")
        background(this, { AppDataClient.schema(project, console.dataSource) }) { result ->
            result.onSuccess { schema ->
                val old = HashMap(nodes)
                nodes.clear()
                schema.tables.forEach { nodes[it] = old[it] ?: TableNode(it) }
                showTables()
                if (schema.dataSources.size > 1) {
                    dataSources.isVisible = true
                    if ((0 until dataSources.itemCount).map { dataSources.getItemAt(it) } != schema.dataSources) {
                        dataSources.removeAllItems()
                        schema.dataSources.forEach { dataSources.addItem(it) }
                    }
                }
                status.show("${schema.tables.size} tables · ${schema.product.orEmpty()}")
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    /** The tables whose name contains the filter text. */
    private fun showTables() {
        val text = filter.text.trim()
        root.removeAllChildren()
        nodes.values.filter { text.isEmpty() || it.table.name.contains(text, ignoreCase = true) }.forEach { root.add(it) }
        model.reload()
    }

    /** Reads the columns and indexes of [node] once, then calls [then] with them. */
    internal fun load(node: TableNode, then: (TableDetails) -> Unit) {
        node.details?.let { return then(it) }
        if (node.loaded) return
        node.loaded = true
        background(this, { AppDataClient.table(project, console.dataSource, node.table) }) { result ->
            result.onSuccess { details ->
                node.details = details
                details.columns.forEach { node.add(ColumnNode(it)) }
                details.indexes.forEach { node.add(IndexNode(it)) }
                if (node.childCount == 0) node.add(DefaultMutableTreeNode("(no columns)"))
                model.nodeStructureChanged(node)
                then(details)
            }.onFailure {
                node.loaded = false
                node.add(DefaultMutableTreeNode(it.message ?: "failed"))
                model.nodeStructureChanged(node)
            }
        }
    }

    override fun dispose() {}
}

/** Tables, views, columns (type, NOT NULL, PK, the table a foreign key points to) and indexes, each with its icon. */
private class SchemaRenderer : com.intellij.ui.ColoredTreeCellRenderer() {
    override fun customizeCellRenderer(
        tree: javax.swing.JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean,
    ) {
        when (value) {
            is SqlPanel.TableNode -> {
                icon = if (value.table.isView) AllIcons.Nodes.DataSchema else AllIcons.Nodes.DataTables
                append(value.table.name)
                value.table.schema?.takeIf { it.isNotEmpty() }?.let { append("  $it", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                if (value.table.isView) append("  view", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
            }
            is SqlPanel.ColumnNode -> {
                val c = value.column
                icon = AllIcons.Nodes.DataColumn
                append(c.name, if (c.primaryKey) SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES else SimpleTextAttributes.REGULAR_ATTRIBUTES)
                c.type?.let { append("  ${it.lowercase()}", SimpleTextAttributes.GRAYED_ATTRIBUTES) }
                if (!c.nullable) append("  not null", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (c.primaryKey) append("  PK", SimpleTextAttributes.GRAYED_BOLD_ATTRIBUTES)
                c.references?.let { append("  → $it", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) }
            }
            is SqlPanel.IndexNode -> {
                val i = value.index
                icon = AllIcons.Nodes.Tag
                append(i.name)
                append("  (${i.columns})", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                if (i.unique) append("  unique", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
            }
            else -> append(value?.toString().orEmpty(), SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
    }
}

/** Statements written for a table, with a `:parameter` per value. */
internal object Statements {
    fun select(table: String, columns: List<ColumnInfo>): String {
        val list = columns.joinToString(",\n       ") { it.name }.ifEmpty { "*" }
        val key = columns.filter { it.primaryKey }
        val where = if (key.isEmpty()) "" else "\nwhere " + key.joinToString(" and ") { "${it.name} = :${parameter(it.name)}" }
        return "select $list\nfrom $table$where"
    }

    fun insert(table: String, columns: List<ColumnInfo>): String =
        "insert into $table (${columns.joinToString(", ") { it.name }})\nvalues (${columns.joinToString(", ") { ":" + parameter(it.name) }})"

    fun update(table: String, columns: List<ColumnInfo>): String {
        val key = columns.filter { it.primaryKey }
        val set = columns.filterNot { it.primaryKey }.joinToString(",\n    ") { "${it.name} = :${parameter(it.name)}" }
        val where = key.joinToString(" and ") { "${it.name} = :${parameter(it.name)}" }.ifEmpty { "<condition>" }
        return "update $table\nset $set\nwhere $where"
    }

    /** A column name as a parameter name: letters, digits and underscores, lower case. */
    fun parameter(column: String) = column.lowercase().replace(Regex("[^a-z0-9_]"), "_").let { if (it.first().isDigit()) "_$it" else it }
}

/**
 * The Redis tab: keys matching a pattern (found with SCAN), and the value of the selected one. New keys of any type can
 * be created; strings, hash fields, list items, set and sorted set members changed; TTLs set; keys deleted one by one
 * or by pattern. JSON strings are shown indented and saved back as they were written.
 */
internal class RedisPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val pattern = SearchTextField(false).apply { text = "*" }
    private val keyModel = object : DefaultTableModel(arrayOf<Any>("Key", "Type", "TTL"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    internal val keys = JBTable(keyModel).apply { emptyText.text = "Search to list the keys of the running application's Redis" }
    internal val title = JBLabel().apply { border = Chrome.topRow() }
    private val text = Editors.editable(project, PlainTextFileType.INSTANCE)
    internal val members = ResultGrid(project)
    private val body = JPanel(BorderLayout())
    private val status = statusLabel()
    internal val statusText: String get() = status.text
    private var current: RedisValue? = null

    /** Show JSON strings indented. */
    internal var formatJson = true

    /** The string shown is the indented form of a value stored on one line: saving writes it back on one line. */
    private var compactOnSave = false

    init {
        pattern.textEditor.emptyText.text = "Key pattern, e.g. session:*"
        pattern.addKeyboardListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER) scan()
            }
        })
        val search = object : DumbAwareAction("Search", "List the keys that match the pattern", AllIcons.Actions.Find) {
            override fun actionPerformed(e: AnActionEvent) = scan()
        }
        val newKey = object : DumbAwareAction("New Key…", "Create a key: a string, hash, list, set or sorted set", AllIcons.General.Add) {
            override fun actionPerformed(e: AnActionEvent) = newKey()
        }
        val deleteMatching = object : DumbAwareAction("Delete Matching Keys…", "Delete every key that matches the pattern (asks first)", AllIcons.Actions.GC) {
            override fun actionPerformed(e: AnActionEvent) = deleteMatching()
        }
        keys.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) selected()?.let(::read) }

        val save = action("Save Value", "Save the edited string value (the TTL is kept)", AllIcons.Actions.MenuSaveall,
            { current?.type == "string" && current?.editable == true }) { save() }
        val format = toggleAction("Format JSON", AllIcons.Json.Object, { formatJson }) {
            formatJson = it
            current?.let(::showValue)
        }
        val addItem = action("Add Item…", "Add a hash field, a list item (at the end), a set member or a sorted set member", AllIcons.General.Add,
            { current?.type in ITEM_TYPES && current?.editable == true }) { addItem() }
        val editItem = action("Edit Item…", "Change the selected hash value, list item or sorted set score", AllIcons.Actions.Edit,
            { current?.type in setOf("hash", "list", "zset") && current?.editable == true && members.selectedRow >= 0 }) { editItem() }
        val removeItem = action("Remove Item", "Remove the selected hash field, list item or member", AllIcons.General.Remove,
            { current?.type in ITEM_TYPES && members.selectedRow >= 0 && (current?.editable == true || current?.type == "list") }) { removeItem() }
        val ttl = action("Set TTL…", "Set how many seconds the key lives; -1 keeps it for ever", AllIcons.Vcs.History, { current != null }) {
            val key = current?.key ?: return@action
            val input = Messages.showInputDialog(project, "Seconds until '$key' expires (-1: never):", "Set TTL", null, current?.ttl?.toString().orEmpty(), null) ?: return@action
            val seconds = input.trim().toLongOrNull() ?: return@action status.show("Not a number: $input", error = true)
            update({ AppDataClient.redisExpire(project, key, seconds) }, "TTL set")
        }
        val delete = action("Delete Key", "Delete the key from Redis", AllIcons.Actions.GC, { current != null }) {
            val key = current?.key ?: return@action
            if (Messages.showYesNoDialog(project, "Delete '$key' from the application's Redis? This cannot be undone.", "Delete Key", Messages.getWarningIcon()) != Messages.YES) return@action
            background(this, { AppDataClient.redisDelete(project, key) }) { result ->
                result.onSuccess {
                    keys.selectedRow.takeIf { it >= 0 }?.let { keyModel.removeRow(keys.convertRowIndexToModel(it)) }
                    showValue(null)
                    status.show("Deleted '$key'")
                }.onFailure { status.show(it.message ?: it.toString(), error = true) }
            }
        }

        val left = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = Chrome.topRow()
                add(toolbarOf("Tendril.AppData.RedisSearch", this@RedisPanel, search), BorderLayout.WEST)
                add(pattern, BorderLayout.CENTER)
                add(toolbarOf("Tendril.AppData.RedisKeys", this@RedisPanel, newKey, deleteMatching), BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(keys, true), BorderLayout.CENTER)
        }
        val right = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(toolbarOf("Tendril.AppData.RedisValue", this@RedisPanel, save, format, addItem, editItem, removeItem, ttl, delete), BorderLayout.WEST)
                add(title, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
        add(OnePixelSplitter(false, 0.35f).apply {
            firstComponent = left
            secondComponent = right
        }, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        showValue(null)
    }

    private fun action(text: String, description: String, icon: javax.swing.Icon, enabled: () -> Boolean, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, description, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = enabled()
            }
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    private fun selected(): String? = keys.selectedRow.takeIf { it >= 0 }?.let { keys.getValueAt(it, 0)?.toString() }

    /** The selected row of the value's items: column values by name. */
    private fun selectedItem(): Map<String, String?>? {
        val row = members.selectedRow.takeIf { it >= 0 } ?: return null
        return (0 until members.columnCount).associate { members.getColumnName(it) to members.getValueAt(row, it)?.toString() }
    }

    /** Lists the keys matching the pattern; [done] (what was just done) leads the status line. */
    internal fun scan(done: String? = null) {
        status.show("Searching…")
        val text = pattern.text.ifBlank { "*" }
        background(this, { AppDataClient.redisKeys(project, text) }) { result ->
            result.onSuccess { found ->
                keyModel.rowCount = 0
                found.keys.forEach { keyModel.addRow(arrayOf<Any>(it.key, it.type, ttlText(it.ttl))) }
                val total = found.total.takeIf { it >= 0 }?.let { " of $it in the database" }.orEmpty()
                val listed = if (found.truncated) "First ${found.keys.size} keys$total (narrow the pattern to see others)" else "${found.keys.size} keys$total"
                status.show(done?.let { "$it · $listed" } ?: listed)
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private fun read(key: String) {
        background(this, { AppDataClient.redisGet(project, key) }) { result ->
            result.onSuccess { showValue(it) }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private fun update(work: () -> Result<RedisValue>, done: String) {
        background(this, work) { result ->
            result.onSuccess {
                showValue(it)
                status.show(done)
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    /** Saves the edited string; JSON that was stored on one line is written back on one line. */
    internal fun save() {
        val key = current?.key ?: return
        val typed = text.text
        val value = if (compactOnSave) ResultExport.compactJson(typed) ?: typed else typed
        update({ AppDataClient.redisSet(project, key, value) }, "Saved")
    }

    private fun newKey() {
        val dialog = NewRedisKeyDialog(project, pattern.text.takeIf { it.endsWith("*") && it.length > 1 }?.dropLast(1).orEmpty())
        if (!dialog.showAndGet()) return
        val k = dialog.result()
        background(this, { AppDataClient.redisCreate(project, k.type, k.key, k.value, k.field, k.score, k.ttl) }) { result ->
            result.onSuccess {
                keyModel.addRow(arrayOf<Any>(it.key, it.type, ttlText(it.ttl)))
                keys.selectionModel.clearSelection()
                showValue(it)
                status.show("Created '${it.key}'")
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private fun addItem() {
        val value = current ?: return
        val key = value.key
        when (value.type) {
            "hash" -> {
                val field = Messages.showInputDialog(project, "Field:", "Add Hash Field", null) ?: return
                val text = Messages.showMultilineInputDialog(project, "Value of '$field':", "Add Hash Field", "", null, null) ?: return
                update({ AppDataClient.redisHashSet(project, key, field, text) }, "Field '$field' saved")
            }
            "list" -> {
                val text = Messages.showMultilineInputDialog(project, "Item to add at the end of '$key':", "Add List Item", "", null, null) ?: return
                update({ AppDataClient.redisAdd(project, key, text, null) }, "Item added")
            }
            "set" -> {
                val text = Messages.showInputDialog(project, "Member to add to '$key':", "Add Set Member", null) ?: return
                update({ AppDataClient.redisAdd(project, key, text, null) }, "Member added")
            }
            "zset" -> {
                val member = Messages.showInputDialog(project, "Member to add to '$key':", "Add Sorted Set Member", null) ?: return
                val score = askScore("0") ?: return
                update({ AppDataClient.redisAdd(project, key, member, score) }, "Member added")
            }
        }
    }

    private fun editItem() {
        val value = current ?: return
        val item = selectedItem() ?: return
        val key = value.key
        when (value.type) {
            "hash" -> {
                val field = item["field"] ?: return
                val text = Messages.showMultilineInputDialog(project, "Value of '$field':", "Edit Hash Field", item["value"].orEmpty(), null, null) ?: return
                update({ AppDataClient.redisHashSet(project, key, field, text) }, "Field '$field' saved")
            }
            "list" -> {
                val index = item["index"]?.toLongOrNull() ?: return
                val text = Messages.showMultilineInputDialog(project, "Item $index:", "Edit List Item", item["value"].orEmpty(), null, null) ?: return
                update({ AppDataClient.redisListSet(project, key, index, text) }, "Item $index saved")
            }
            "zset" -> {
                val member = item["member"] ?: return
                val score = askScore(item["score"].orEmpty()) ?: return
                update({ AppDataClient.redisAdd(project, key, member, score) }, "Score of '$member' set")
            }
        }
    }

    private fun askScore(initial: String): String? {
        val score = Messages.showInputDialog(project, "Score:", "Score", null, initial, null) ?: return null
        if (score.trim().toDoubleOrNull() == null) {
            status.show("Not a number: $score", error = true)
            return null
        }
        return score.trim()
    }

    private fun removeItem() {
        val value = current ?: return
        val item = selectedItem() ?: return
        val key = value.key
        val (what, work) = when (value.type) {
            "hash" -> {
                val field = item["field"] ?: return
                "field '$field'" to { AppDataClient.redisHashDelete(project, key, field) }
            }
            "list" -> {
                val index = item["index"]?.toLongOrNull() ?: return
                "item $index" to { AppDataClient.redisRemove(project, key, index, null) }
            }
            else -> {
                val member = item["member"] ?: return
                "member '$member'" to { AppDataClient.redisRemove(project, key, null, member) }
            }
        }
        if (Messages.showYesNoDialog(project, "Remove $what of '$key'?", "Remove Item", Messages.getWarningIcon()) != Messages.YES) return
        update(work, "Removed $what")
    }

    /** Counts the keys matching the pattern, asks, then deletes them. */
    internal fun deleteMatching() {
        val text = pattern.text.trim()
        if (text.isEmpty() || text == "*") {
            status.show("Type a pattern narrower than * to delete matching keys", error = true)
            return
        }
        status.show("Counting keys matching '$text'…")
        background(this, { AppDataClient.redisCount(project, text) }) { counted ->
            counted.onSuccess { (count, capped) ->
                if (count == 0L) return@onSuccess status.show("No keys match '$text'")
                val many = if (capped) "at least $count" else "$count"
                if (Messages.showYesNoDialog(
                        project, "Delete $many keys matching '$text' from the application's Redis? This cannot be undone.",
                        "Delete Matching Keys", Messages.getWarningIcon(),
                    ) != Messages.YES
                ) return@onSuccess status.show("Nothing deleted")
                background(this, { AppDataClient.redisDeleteMatching(project, text) }) { deleted ->
                    deleted.onSuccess { (n, more) ->
                        showValue(null)
                        scan("Deleted $n keys" + if (more) " (more match: run it again)" else "")
                    }.onFailure { status.show(it.message ?: it.toString(), error = true) }
                }
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private fun showValue(value: RedisValue?) {
        current = value
        compactOnSave = false
        body.removeAll()
        if (value == null) {
            title.text = "Select a key"
        } else {
            val size = value.size?.let { " · $it items" }.orEmpty()
            val memory = value.memory?.let { " · " + com.intellij.openapi.util.text.StringUtil.formatFileSize(it) }.orEmpty()
            val decoded = value.decodedBy?.let { " · read with $it, not editable" }.orEmpty()
            title.text = "${value.key} · ${value.type} · ${ttlText(value.ttl)}$size$memory$decoded"
            if (value.table != null) {
                members.show(value.table)
                body.add(ScrollPaneFactory.createScrollPane(members), BorderLayout.CENTER)
            } else {
                val raw = value.value.orEmpty()
                val pretty = if (formatJson) ResultExport.prettyJson(raw) else null
                // saved back on one line only when it was stored on one line
                compactOnSave = pretty != null && ResultExport.compactJson(raw) == raw
                Editors.show(text, pretty ?: raw, if (pretty != null) Editors.jsonType() else Editors.typeOf(raw), value.key)
                text.isViewer = !value.editable
                body.add(text, BorderLayout.CENTER)
            }
        }
        body.revalidate()
        body.repaint()
    }

    /** The text the string editor shows. */
    internal val shownText: String get() = text.text

    private fun ttlText(ttl: Long) = when {
        ttl == -1L -> "no expiry"
        ttl < -1L -> "gone"
        else -> "TTL ${ttl}s"
    }

    override fun dispose() {}

    private companion object {
        val ITEM_TYPES = setOf("hash", "list", "set", "zset")
    }
}

/** A new Redis key: its type, name, first value (with a hash field or a sorted set score) and TTL. */
internal class NewRedisKeyDialog(project: Project, prefix: String) : com.intellij.openapi.ui.DialogWrapper(project) {
    data class NewKey(val type: String, val key: String, val value: String, val field: String?, val score: String?, val ttl: Long)

    private val type = ComboBox(arrayOf("string", "hash", "list", "set", "zset"))
    private val key = com.intellij.ui.components.JBTextField(prefix)
    private val field = com.intellij.ui.components.JBTextField()
    private val score = com.intellij.ui.components.JBTextField("0")
    private val value = com.intellij.ui.components.JBTextArea(6, 40)
    private val ttl = com.intellij.ui.components.JBTextField("-1")

    init {
        title = "New Redis Key"
        type.addActionListener { updateRows() }
        init()
        updateRows()
    }

    override fun createCenterPanel(): JComponent {
        return com.intellij.util.ui.FormBuilder.createFormBuilder()
            .addLabeledComponent("Type:", type)
            .addLabeledComponent("Key:", key)
            .addLabeledComponent("Field:", field)
            .addLabeledComponent("Score:", score)
            .addLabeledComponent("Value:", ScrollPaneFactory.createScrollPane(value), true)
            .addLabeledComponent("TTL (seconds, -1: never):", ttl)
            .panel
    }

    override fun getPreferredFocusedComponent(): JComponent = key

    private fun updateRows() {
        val t = type.selectedItem as String
        field.isEnabled = t == "hash"
        score.isEnabled = t == "zset"
    }

    override fun doValidate(): com.intellij.openapi.ui.ValidationInfo? = when {
        key.text.isBlank() -> com.intellij.openapi.ui.ValidationInfo("Type a key", key)
        type.selectedItem == "hash" && field.text.isEmpty() -> com.intellij.openapi.ui.ValidationInfo("Type the first field", field)
        type.selectedItem == "zset" && score.text.trim().toDoubleOrNull() == null -> com.intellij.openapi.ui.ValidationInfo("Not a number", score)
        ttl.text.trim().toLongOrNull() == null -> com.intellij.openapi.ui.ValidationInfo("Not a number", ttl)
        else -> null
    }

    fun result() = NewKey(
        type = type.selectedItem as String,
        key = key.text.trim(),
        value = value.text,
        field = field.text.takeIf { type.selectedItem == "hash" },
        score = score.text.trim().takeIf { type.selectedItem == "zset" },
        ttl = ttl.text.trim().toLong(),
    )
}
