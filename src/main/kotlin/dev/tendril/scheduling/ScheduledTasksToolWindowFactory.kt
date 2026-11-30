package dev.tendril.scheduling

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.application.smartReadAction
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.tendril.actuator.ActuatorLoggers
import dev.tendril.descriptorOf
import dev.tendril.endpoints.toolbarOf
import dev.tendril.readInBackground
import dev.tendril.recordings.RecorderAgent
import dev.tendril.ui.Chrome
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterTreeRenderer
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.time.Duration
import java.time.LocalDateTime
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

class ScheduledTasksToolWindowFactory : ToolWindowFactory {
    override suspend fun isApplicableAsync(project: Project): Boolean =
        smartReadAction(project) { ScheduledTasks.isPresent(project) }

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ScheduledTasksPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        panel.refresh()
    }
}

/**
 * The text of a task row after its name, in order: the next run, the last run, how often. What changes comes first,
 * so a narrow window that cuts the end of the row still shows it.
 */
internal object TaskRowText {
    enum class Tone { MUTED, NORMAL, OK, FAILED }

    fun parts(task: ScheduledMethod, live: LiveTask?, now: LocalDateTime): List<Pair<String, Tone>> = buildList {
        val first = task.schedules.first()
        val more = if (task.schedules.size > 1) " +${task.schedules.size - 1}" else ""
        if (first.disabled && task.schedules.size == 1) {
            add("disabled" to Tone.MUTED)
            return@buildList
        }
        val next = live?.next?.let { describe(it, now) } ?: first.next
        next?.let { add("next $it" to Tone.NORMAL) }
        live?.lastTime?.let { time ->
            when (live.lastStatus) {
                "ERROR" -> add("failed ${describe(time, now)}" to Tone.FAILED)
                "STARTED" -> add("running since ${describe(time, now)}" to Tone.NORMAL)
                else -> add("last ${describe(time, now)}" to Tone.OK)
            }
        }
        add(first.text + more to Tone.MUTED)
    }

    /** "14:30" today, "tomorrow 02:00" / "yesterday 23:10", a weekday within a week, else the date. */
    fun describe(time: LocalDateTime, now: LocalDateTime): String {
        // seconds only matter for a run within the next minute
        val soon = time.isAfter(now) && Duration.between(now, time).seconds < 60
        val clock = "%02d:%02d".format(time.hour, time.minute) + if (soon) ":%02d".format(time.second) else ""
        val days = ChronoUnit.DAYS.between(now.toLocalDate(), time.toLocalDate())
        return when {
            days == 0L -> clock
            days == 1L -> "tomorrow $clock"
            days == -1L -> "yesterday $clock"
            days in -6..6 -> "${time.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} $clock"
            else -> "${time.dayOfMonth} ${time.month.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)} $clock"
        }
    }
}

/** A row of the tree: a class (task == null) or one of its scheduled methods. */
private class TaskRow(val title: String, val packageName: String, val task: ScheduledMethod?)

internal class ScheduledTasksPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = true
    }
    private val search = SearchTextField()
    private val status = JBLabel().apply {
        foreground = UIUtil.getContextHelpForeground()
        border = Chrome.statusLine()
    }
    private var tasks: List<ScheduledMethod> = emptyList()
    private var live: Map<String, LiveTask> = emptyMap()
    private var liveState = "Not loaded the running application's tasks yet"
    private var refreshId = 0
    private var liveId = 0
    private var disposed = false

    private val renderer = PainterTreeRenderer { p, item ->
        val row = item as? TaskRow ?: return@PainterTreeRenderer
        val task = row.task
        if (task == null) {
            p.icon = AllIcons.Nodes.Class
            p.primary = listOf(Fragment(row.title, bold = true))
            p.secondary = listOfNotNull(row.packageName.takeIf { it.isNotEmpty() }?.let { Fragment(it, Palette.MUTED) })
            return@PainterTreeRenderer
        }
        p.icon = AllIcons.Nodes.Method
        p.primary = listOf(Fragment(row.title))
        val parts = TaskRowText.parts(task, live[task.taskName], LocalDateTime.now())
        p.secondary = parts.flatMapIndexed { index, (text, tone) ->
            val color = when (tone) {
                TaskRowText.Tone.MUTED -> Palette.MUTED
                TaskRowText.Tone.OK -> Palette.OK
                TaskRowText.Tone.FAILED -> Palette.FAILED
                TaskRowText.Tone.NORMAL -> null
            }
            listOfNotNull(if (index > 0) Fragment("  ·  ", Palette.MUTED) else null, Fragment(text, color))
        }
    }

    private val runNow = object : DumbAwareAction("Run Now", "Run the selected method now in the running application (needs the recorder)", AllIcons.Actions.Execute) {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
        override fun update(e: AnActionEvent) {
            e.presentation.isEnabled = selectedTask() != null
        }
        override fun actionPerformed(e: AnActionEvent) {
            val task = selectedTask() ?: return
            ScheduledRunner.runNow(project, task) { if (!disposed) refreshLive() }
        }
    }

    // the running application's data moves on by itself: read it again now and then while the window is visible
    private val timer = Timer(15_000) { if (isShowing) refreshLive() }

    init {
        renderer.install(tree)
        tree.emptyText.text = "Looking for @Scheduled methods…"
        search.textEditor.emptyText.text = "Filter by class or method"
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = rebuild()
        })
        val refresh = object : DumbAwareAction("Refresh", "Scan the project and read the running application's tasks again", AllIcons.Actions.Refresh) {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        }
        val navigate = object : DumbAwareAction("Go to Declaration") {
            override fun actionPerformed(e: AnActionEvent) = navigate()
        }
        navigate.registerCustomShortcutSet(CustomShortcutSet(KeyStroke.getKeyStroke("ENTER")), tree, this)
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && e.button == MouseEvent.BUTTON1 &&
                    tree.getPathForLocation(e.x, e.y) == tree.selectionPath) navigate()
            }
        })
        PopupHandler.installPopupMenu(tree, com.intellij.openapi.actionSystem.DefaultActionGroup(runNow, navigate), "Tendril.ScheduledTasks.Popup")
        tree.addTreeSelectionListener { updateStatus() }
        add(JPanel(BorderLayout()).apply {
            border = Chrome.topRow()
            add(toolbarOf("Tendril.ScheduledTasks", this@ScheduledTasksPanel, refresh, runNow), BorderLayout.WEST)
            add(search, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        timer.start()
    }

    fun refresh() {
        val id = ++refreshId
        readInBackground(project, this, { ScheduledTasks.scan(project) }) { found ->
            if (id != refreshId) return@readInBackground
            tasks = found
            rebuild()
        }
        refreshLive()
    }

    /** Shows [tasks] with what the running application said about them (previews and tests). */
    internal fun show(tasks: List<ScheduledMethod>, live: Map<String, LiveTask>, state: String) {
        this.tasks = tasks
        this.live = live
        liveState = state
        rebuild()
    }

    /** Reads `/scheduledtasks` of the application at the Actuator address; a late answer for an older request is dropped. */
    private fun refreshLive() {
        val id = ++liveId
        ApplicationManager.getApplication().executeOnPooledThread {
            val base = runCatching { ReadAction.compute<String, Throwable> { ActuatorLoggers.address(project) } }.getOrNull()
                ?: return@executeOnPooledThread
            val result = ActuatorScheduledTasks.fetch(base)
            ApplicationManager.getApplication().invokeLater {
                if (disposed || id != liveId) return@invokeLater
                live = result.getOrDefault(emptyMap())
                val recorder = if (RecorderAgent.isConnected(project)) "" else " Run Now needs the application started with the recorder."
                liveState = if (result.isSuccess) "Next and last runs from $base/scheduledtasks.$recorder"
                else "No /scheduledtasks at $base: next runs are worked out from the code.$recorder"
                tree.repaint()
                updateStatus()
            }
        }
    }

    private fun rebuild() {
        val q = search.text.trim().lowercase()
        val expanded = TreeUtil.collectExpandedUserObjects(tree).filterIsInstance<TaskRow>().mapTo(hashSetOf()) { it.title }
        val selected = selectedTask()?.taskName
        root.removeAllChildren()
        for (members in tasks.groupBy { it.className }.values) {
            val first = members.first()
            val classMatches = q.isEmpty() || first.classLabel.lowercase().contains(q)
            val shown = if (classMatches) members else members.filter { it.method.lowercase().contains(q) }
            if (shown.isEmpty()) continue
            val group = DefaultMutableTreeNode(TaskRow(first.classLabel, first.packageName, null))
            shown.forEach { group.add(DefaultMutableTreeNode(TaskRow(it.method, it.packageName, it))) }
            root.add(group)
        }
        tree.emptyText.clear()
        if (tasks.isEmpty()) {
            tree.emptyText.appendText("No @Scheduled methods in the project")
        } else {
            tree.emptyText.appendText("Nothing matches \"${search.text.trim()}\"")
            tree.emptyText.appendLine("Clear the filter", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { search.text = "" }
        }
        model.reload()
        for (index in 0 until root.childCount) {
            val group = root.getChildAt(index) as DefaultMutableTreeNode
            // new windows and filtered views show every task; otherwise keep what the user had folded
            if (q.isNotEmpty() || expanded.isEmpty() || (group.userObject as TaskRow).title in expanded) {
                tree.expandPath(TreePath(arrayOf(root, group)))
            }
        }
        if (selected != null) {
            TreeUtil.findNode(root) { ((it.userObject as? TaskRow)?.task?.taskName) == selected }
                ?.let { TreeUtil.selectNode(tree, it) }
        }
        updateStatus()
    }

    private fun updateStatus() {
        val task = selectedTask()
        val state = task?.let { live[it.taskName] }
        status.text = when {
            state?.lastStatus == "ERROR" && state.lastError != null -> "Last run failed: ${state.lastError}"
            task != null && task.schedules.size > 1 -> task.schedules.joinToString("; ") { it.text }
            task?.schedules?.firstOrNull()?.initialDelay != null -> task.schedules.first().run { "$text, $initialDelay" }
            else -> liveState
        }
        status.toolTipText = status.text
    }

    private fun selectedTask(): ScheduledMethod? =
        ((tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? TaskRow)?.task

    private fun navigate() {
        val task = selectedTask() ?: return
        readInBackground(project, this, { descriptorOf(task.target.element) }) { it?.navigate(true) }
    }

    override fun dispose() {
        disposed = true
        timer.stop()
    }
}
