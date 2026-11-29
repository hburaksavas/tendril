package dev.tendril.batch

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.tree.TreeUtil
import dev.tendril.descriptorOf
import dev.tendril.endpoints.toolbarOf
import dev.tendril.readInBackground
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterTreeRenderer
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class BatchJobsToolWindowFactory : ToolWindowFactory {
    override suspend fun isApplicableAsync(project: Project): Boolean =
        smartReadAction(project) { BatchJobs.isPresent(project) }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = BatchJobsPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        panel.refresh()
    }
}

/** A row of the tree: a job, a step or a step's component, or the group of steps no job links to. */
private class JobRow(val entry: BatchJobs.Entry?, val title: String, val isJob: Boolean)

internal class BatchJobsPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = true
    }
    private val search = SearchTextField()
    private val renderer = PainterTreeRenderer { p, item ->
        val row = item as? JobRow ?: return@PainterTreeRenderer
        val entry = row.entry
        p.icon = when {
            entry == null -> AllIcons.Nodes.Folder
            row.isJob -> AllIcons.Nodes.Class
            entry.role != null -> AllIcons.Nodes.Method
            else -> AllIcons.Nodes.Interface
        }
        p.primary = listOf(Fragment(row.title, bold = row.isJob || entry == null))
        p.secondary = entry?.role?.let { listOf(Fragment(it, Palette.MUTED)) }.orEmpty()
    }
    private var jobs: List<BatchJobs.Entry> = emptyList()
    private var steps: List<BatchJobs.Entry> = emptyList()
    private var refreshId = 0

    init {
        renderer.install(tree)
        tree.emptyText.text = "Loading batch jobs and steps…"
        search.textEditor.emptyText.text = "Filter by job, step or component"
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = rebuild()
        })
        val refresh = object : DumbAwareAction("Refresh", "Scan the project again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        }
        val navigate = object : DumbAwareAction("Go to Declaration") {
            override fun actionPerformed(e: AnActionEvent) = navigate()
        }
        navigate.registerCustomShortcutSet(com.intellij.openapi.actionSystem.CustomShortcutSet(KeyStroke.getKeyStroke("ENTER")), tree, this)
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1 &&
                    tree.getPathForLocation(e.x, e.y) == tree.selectionPath) navigate()
            }
        })
        // the same top row as the other windows: refresh, then the filter; Go to Declaration is the double click and Enter
        add(JPanel(BorderLayout()).apply {
            border = dev.tendril.ui.Chrome.topRow()
            add(toolbarOf("Tendril.BatchJobs", this@BatchJobsPanel, refresh), BorderLayout.WEST)
            add(search, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
    }

    fun refresh() {
        val id = ++refreshId
        readInBackground(project, this, { BatchJobs.scan(project) }) { (jobs, steps) ->
            if (id == refreshId) show(jobs, steps)
        }
    }

    fun show(jobs: List<BatchJobs.Entry>, steps: List<BatchJobs.Entry>) {
        this.jobs = jobs
        this.steps = steps
        rebuild()
    }

    private fun rebuild() {
        val q = search.text.trim().lowercase()
        root.removeAllChildren()
        jobs.forEach { job -> node(job, q, isJob = true)?.let(root::add) }
        if (steps.isNotEmpty()) {
            val group = DefaultMutableTreeNode(JobRow(null, "Steps without a linked job", false))
            steps.forEach { step -> node(step, q, isJob = false)?.let(group::add) }
            if (group.childCount > 0) root.add(group)
        }
        tree.emptyText.clear()
        if (jobs.isEmpty() && steps.isEmpty()) tree.emptyText.appendText("No Spring Batch job or step beans found")
        else {
            tree.emptyText.appendText("Nothing matches \"${search.text.trim()}\"")
            tree.emptyText.appendLine("Clear the filter", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { search.text = "" }
        }
        model.reload()
        if (q.isNotEmpty()) TreeUtil.expandAll(tree)
        else for (index in 0 until root.childCount) tree.expandPath(TreePath(arrayOf(root, root.getChildAt(index))))
    }

    /** [entry] and what is below it; a matching entry keeps all of it, otherwise only the matching descendants stay. */
    private fun node(entry: BatchJobs.Entry, q: String, isJob: Boolean): DefaultMutableTreeNode? {
        val self = q.isEmpty() || "${entry.label} ${entry.role.orEmpty()}".lowercase().contains(q)
        val kids = entry.children.mapNotNull { node(it, if (self) "" else q, isJob = false) }
        if (!self && kids.isEmpty()) return null
        return DefaultMutableTreeNode(JobRow(entry, entry.label, isJob)).apply { kids.forEach(::add) }
    }

    private fun navigate() {
        val entry = ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? JobRow)?.entry ?: return
        readInBackground(project, this, { descriptorOf(entry.target.element) }) { it?.navigate(true) }
    }

    override fun dispose() {}
}
