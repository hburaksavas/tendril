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

/** A result grid: read-only, horizontal scrolling, NULL shown as such. */
internal class ResultGrid : JBTable() {
    private val model = object : DefaultTableModel() {
        override fun isCellEditable(row: Int, column: Int) = false
    }

    init {
        setModel(model)
        autoResizeMode = JTable.AUTO_RESIZE_OFF
        setShowGrid(true)
        emptyText.text = "No results yet"
        setDefaultRenderer(Any::class.java, object : ColoredTableCellRenderer() {
            override fun customizeCellRenderer(table: JTable, value: Any?, selected: Boolean, hasFocus: Boolean, row: Int, column: Int) {
                if (value == null) append("NULL", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                else append(value.toString().replace('\n', ' ').take(500))
            }
        })
    }

    fun show(table: ResultTable) {
        model.setDataVector(table.rows.map { it.toTypedArray<Any?>() }.toTypedArray(), table.columns.toTypedArray<Any?>())
        val metrics = getFontMetrics(font)
        for ((i, column) in table.columns.withIndex()) {
            val longest = (listOf(column) + table.rows.take(100).map { it.getOrNull(i) ?: "NULL" }).maxOf { metrics.stringWidth(it.take(80)) }
            columnModel.getColumn(i).preferredWidth = (longest + 24).coerceIn(50, 400)
        }
    }

    fun clear() = model.setDataVector(emptyArray(), emptyArray())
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
    internal val grid = ResultGrid()
    private val status = statusLabel()
    internal val statusText: String get() = status.text
    internal var allowWrites = false
    private var running = false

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

        val top = JPanel(BorderLayout()).apply {
            border = Chrome.topRow()
            add(toolbarOf("Tendril.AppData.${kind.name}", this@QueryConsole, run, writes), BorderLayout.WEST)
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
            secondComponent = ScrollPaneFactory.createScrollPane(grid)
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

        running = true
        status.show("Running…")
        val values = parameters.values()
        val write2 = allowWrites
        background(this, {
            if (kind == QueryKind.SQL) AppDataClient.sql(project, text, values, write2, dataSource, MAX_ROWS)
            else AppDataClient.jpql(project, text, values, write2, MAX_ROWS)
        }) { result ->
            running = false
            result.onSuccess {
                grid.show(it)
                status.show(it.summary())
            }.onFailure {
                status.show(it.message ?: it.toString(), error = true)
            }
        }
    }

    override fun dispose() {}

    private companion object {
        const val MAX_ROWS = 500
    }
}

/** The SQL tab: the schema of the application's database on the left, the console on the right. */
internal class SqlPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    val console = QueryConsole(project, QueryKind.SQL)
    internal val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = true
        emptyText.text = "Refresh to read the schema of the running application"
    }
    private val dataSources = ComboBox<String>()
    private val status = statusLabel()
    internal val statusText: String get() = status.text

    private class TableNode(val table: TableRef) : DefaultMutableTreeNode(table) {
        var loaded = false
        override fun isLeaf() = false
        override fun toString() = listOfNotNull(table.schema?.takeIf { it.isNotEmpty() }, table.name).joinToString(".") + if (table.isView) "  (view)" else ""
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
        tree.addTreeWillExpandListener(object : TreeWillExpandListener {
            override fun treeWillExpand(event: TreeExpansionEvent) {
                (event.path.lastPathComponent as? TableNode)?.let { load(it) }
            }
            override fun treeWillCollapse(event: TreeExpansionEvent) {}
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val node = tree.getPathForLocation(e.x, e.y)?.lastPathComponent as? TableNode ?: return
                console.load("select * from ${node}".substringBefore("  (view)"))
            }
        })
        val left = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = Chrome.topRow()
                add(toolbarOf("Tendril.AppData.Schema", this@SqlPanel, refresh), BorderLayout.WEST)
                add(dataSources, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
            add(status, BorderLayout.SOUTH)
        }
        add(OnePixelSplitter(false, 0.25f).apply {
            firstComponent = left
            secondComponent = console
        }, BorderLayout.CENTER)
    }

    fun refresh() {
        status.show("Reading the schema…")
        background(this, { AppDataClient.schema(project, console.dataSource) }) { result ->
            result.onSuccess { schema ->
                root.removeAllChildren()
                schema.tables.forEach { root.add(TableNode(it)) }
                model.reload()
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

    private fun load(node: TableNode) {
        if (node.loaded) return
        node.loaded = true
        background(this, { AppDataClient.table(project, console.dataSource, node.table) }) { result ->
            result.onSuccess { details ->
                details.columns.forEach { c -> node.add(DefaultMutableTreeNode(c.filterNot { it.isNullOrEmpty() }.joinToString("  "))) }
                details.indexes.forEach { i -> node.add(DefaultMutableTreeNode("index ${i[0]} (${i.getOrNull(1)})" + if (i.getOrNull(2) == "unique") " unique" else "")) }
                if (node.childCount == 0) node.add(DefaultMutableTreeNode("(no columns)"))
            }.onFailure { node.add(DefaultMutableTreeNode(it.message ?: "failed")) }
            model.nodeStructureChanged(node)
        }
    }

    override fun dispose() {}
}

/**
 * The Redis tab: keys matching a pattern (found with SCAN), and the value of the selected one. Strings and hash fields
 * can be changed, TTLs set and keys deleted.
 */
internal class RedisPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val pattern = SearchTextField(false).apply { text = "*" }
    private val keyModel = object : DefaultTableModel(arrayOf<Any>("Key", "Type", "TTL"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    internal val keys = JBTable(keyModel).apply { emptyText.text = "Search to list the keys of the running application's Redis" }
    internal val title = JBLabel().apply { border = Chrome.topRow() }
    private val text = Editors.editable(project, PlainTextFileType.INSTANCE)
    internal val members = ResultGrid()
    private val body = JPanel(BorderLayout())
    private val status = statusLabel()
    private var current: RedisValue? = null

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
        keys.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) selected()?.let(::read) }

        val save = action("Save Value", "Save the edited string value (the TTL is kept)", AllIcons.Actions.MenuSaveall, { current?.type == "string" && current?.editable == true }) {
            val key = current?.key ?: return@action
            update({ AppDataClient.redisSet(project, key, text.text) }, "Saved")
        }
        val setField = action("Set Hash Field…", "Add or change a field of the hash", AllIcons.General.Add, { current?.type == "hash" && current?.editable == true }) {
            val key = current?.key ?: return@action
            val selectedField = members.selectedRow.takeIf { it >= 0 }?.let { members.getValueAt(it, 0)?.toString() }
            val field = Messages.showInputDialog(project, "Field:", "Set Hash Field", null, selectedField.orEmpty(), null) ?: return@action
            val old = (0 until members.rowCount).firstOrNull { members.getValueAt(it, 0) == field }?.let { members.getValueAt(it, 1)?.toString() }
            val value = Messages.showMultilineInputDialog(project, "Value of '$field':", "Set Hash Field", old.orEmpty(), null, null) ?: return@action
            update({ AppDataClient.redisHashSet(project, key, field, value) }, "Field '$field' saved")
        }
        val deleteField = action("Delete Hash Field", "Delete the selected field of the hash", AllIcons.General.Remove, { current?.type == "hash" && members.selectedRow >= 0 }) {
            val key = current?.key ?: return@action
            val field = members.getValueAt(members.selectedRow, 0)?.toString() ?: return@action
            if (Messages.showYesNoDialog(project, "Delete field '$field' of '$key'?", "Delete Hash Field", Messages.getWarningIcon()) != Messages.YES) return@action
            update({ AppDataClient.redisHashDelete(project, key, field) }, "Field '$field' deleted")
        }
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
            }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(keys, true), BorderLayout.CENTER)
        }
        val right = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(toolbarOf("Tendril.AppData.RedisValue", this@RedisPanel, save, setField, deleteField, ttl, delete), BorderLayout.WEST)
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

    internal fun scan() {
        status.show("Searching…")
        val text = pattern.text.ifBlank { "*" }
        background(this, { AppDataClient.redisKeys(project, text) }) { result ->
            result.onSuccess { (found, truncated) ->
                keyModel.rowCount = 0
                found.forEach { keyModel.addRow(arrayOf<Any>(it.key, it.type, ttlText(it.ttl))) }
                status.show(if (truncated) "First ${found.size} keys (narrow the pattern to see others)" else "${found.size} keys")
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

    private fun showValue(value: RedisValue?) {
        current = value
        body.removeAll()
        if (value == null) {
            title.text = "Select a key"
        } else {
            val size = value.size?.let { " · $it items" }.orEmpty()
            val decoded = value.decodedBy?.let { " · read with $it, not editable" }.orEmpty()
            title.text = "${value.key} · ${value.type} · ${ttlText(value.ttl)}$size$decoded"
            if (value.table != null) {
                members.show(value.table)
                body.add(ScrollPaneFactory.createScrollPane(members), BorderLayout.CENTER)
            } else {
                Editors.show(text, value.value.orEmpty(), Editors.typeOf(value.value.orEmpty()))
                text.isViewer = !value.editable
                body.add(text, BorderLayout.CENTER)
            }
        }
        body.revalidate()
        body.repaint()
    }

    private fun ttlText(ttl: Long) = when {
        ttl == -1L -> "no expiry"
        ttl < -1L -> "gone"
        else -> "TTL ${ttl}s"
    }

    override fun dispose() {}
}
