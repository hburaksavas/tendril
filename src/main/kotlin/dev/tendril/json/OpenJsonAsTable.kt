package dev.tendril.json

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.tendril.appdata.ResultGrid
import dev.tendril.appdata.ResultTable
import dev.tendril.appdata.filterFor
import dev.tendril.ui.Editors
import dev.tendril.ui.JsonTabs
import java.awt.BorderLayout
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel

/** A JSON array in the App Data result grid: sort by a column, filter, view a value, copy rows as CSV, TSV or JSON. */
internal class JsonTableWindow(project: Project, title: String, private val table: ResultTable) : DialogWrapper(project, false) {
    private val grid = ResultGrid(project)

    init {
        this.title = title
        isModal = false
        setCancelButtonText("Close")
        grid.show(table)
        init()
    }

    override fun createCenterPanel(): JComponent = JPanel(BorderLayout(0, JBUI.scale(6))).apply {
        val summary = buildString {
            append(if (table.truncated) "First ${table.rows.size} elements" else "${table.rows.size} element${if (table.rows.size == 1) "" else "s"}")
            append(" · ${table.columns.size} column${if (table.columns.size == 1) "" else "s"}")
            append(" · double-click a cell to see all of it, right-click to copy rows")
        }
        add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(filterFor(grid), BorderLayout.WEST)
            add(JBLabel(summary).apply { foreground = UIUtil.getContextHelpForeground() }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(grid), BorderLayout.CENTER)
        preferredSize = JBUI.size(900, 520)
    }

    override fun createActions(): Array<Action> = arrayOf(cancelAction)

    override fun getDimensionServiceKey() = "Tendril.JsonTable"
}

internal object OpenJsonAsTable {
    /** The table of the array in [text]: the one around [offset] when given, else the whole text (decoded if need be). */
    fun tableOf(text: String, offset: Int? = null): ResultTable? {
        offset?.let { JsonTable.arrayAt(text, it) }?.let { inner -> ofWholeOrCut(inner)?.let { return it } }
        return JsonTabs.openable(text)?.let { ofWholeOrCut(it) }
    }

    /** The table of [text], or of what is there of it when it is cut off (then marked as not all rows). */
    private fun ofWholeOrCut(text: String): ResultTable? =
        JsonTable.of(text) ?: CutJson.close(text)?.let { JsonTable.of(it.json)?.copy(truncated = true) }

    fun show(project: Project, title: String, table: ResultTable) = JsonTableWindow(project, title, table).show()

    fun offsetIn(editor: Editor?): Int? = editor?.caretModel?.offset
}

/** "Open as Table" in the context menu of every body Tendril shows. */
internal class OpenBodyAsTableAction(private val field: com.intellij.ui.EditorTextField) :
    DumbAwareAction("Open as Table", "Show this JSON array as rows and columns: sort, filter, copy as CSV / TSV / JSON", AllIcons.Nodes.DataTables) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = field.project != null && tableOf() != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = field.project ?: return
        OpenJsonAsTable.show(project, Editors.titleOf(field), tableOf() ?: return)
    }

    private fun tableOf(): ResultTable? = OpenJsonAsTable.tableOf(field.text, OpenJsonAsTable.offsetIn(field.editor))
}

/** "Open Array as Table" in the editor of a JSON file: the array the caret is in, else the file when it is one. */
class OpenJsonArrayAsTableAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && editor != null && file != null &&
            file.fileType == Editors.jsonType() && OpenJsonAsTable.tableOf(editor.document.text, editor.caretModel.offset) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val table = OpenJsonAsTable.tableOf(editor.document.text, editor.caretModel.offset) ?: return
        OpenJsonAsTable.show(project, file.nameWithoutExtension, table)
    }
}
