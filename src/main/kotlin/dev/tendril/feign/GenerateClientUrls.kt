package dev.tendril.feign

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.tendril.config.ProjectConfigProperties
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.getContainingUClass
import org.jetbrains.uast.getUastParentOfType
import java.awt.BorderLayout
import javax.swing.DefaultCellEditor
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.table.AbstractTableModel
import javax.swing.table.TableCellEditor

/** Gives Feign clients without a `url` one, kept under a config key made from their name: plan, preview, write, report. */
internal object GenerateClientUrls {
    /** Opens the preview for the whole project, or for [only] and the clients that share its name. Call on the EDT. */
    fun start(project: Project, only: SmartPsiElementPointer<PsiClass>? = null, onDone: () -> Unit = {}) {
        ReadAction.nonBlocking<UrlPlan> { ClientUrlPlanner.plan(project, only?.element) }
            .inSmartMode(project)
            .expireWhen { project.isDisposed || (only != null && only.element == null) }
            .finishOnUiThread(ModalityState.nonModal()) { plan -> preview(project, plan, onDone) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun preview(project: Project, plan: UrlPlan, onDone: () -> Unit) {
        if (plan.groups.isEmpty()) {
            notify(project, if (plan.withUrl == 0) "No Feign clients found" else "Nothing to generate: the Feign clients have a url already")
            return
        }
        val model = ClientUrlTable(plan.groups)
        if (!GenerateClientUrlsDialog(project, model).showAndGet()) return
        val outcomes = ClientUrlWriter.apply(project, model.choices()) ?: return
        val blocked = plan.groups.filter { it.blocked != null }
        val text = ClientUrlReport.text(project.basePath, outcomes, model.skipped(), blocked, plan.withUrl)
        val report = runCatching { ClientUrlReport.write(project, text) }
        val changed = ClientUrlReport.changedClients(outcomes)
        val conflicts = blocked.size + outcomes.count { it.error != null }
        val dummies = outcomes.count { it.error == null && it.isDummy }
        notify(
            project,
            (if (changed == 1) "1 client updated" else "$changed clients updated") +
                (if (conflicts == 0) "" else if (conflicts == 1) ", 1 not possible" else ", $conflicts not possible") +
                (if (dummies == 0) "" else ". Search for ${ClientUrlKeys.DUMMY_HOST} and enter the original address ($dummies)") +
                (report.exceptionOrNull()?.let { ". The report could not be written: ${it.message}" } ?: ""),
            report.getOrNull(), if (conflicts > 0 || report.isFailure) NotificationType.WARNING else NotificationType.INFORMATION,
        )
        onDone()
    }

    private fun notify(project: Project, message: String, report: VirtualFile? = null, type: NotificationType = NotificationType.INFORMATION) {
        val notification = NotificationGroupManager.getInstance().getNotificationGroup("Tendril")?.createNotification(message, type) ?: return
        if (report != null) {
            notification.addAction(NotificationAction.createSimple("Open Report") { OpenFileDescriptor(project, report).navigate(true) })
        }
        notification.notify(project)
    }
}

/** The rows of the preview. Groups that nothing can be done for come last and only say why. */
internal class ClientUrlTable(groups: List<UrlGroup>) : AbstractTableModel() {
    class Row(val group: UrlGroup) {
        var key: UrlKey? = group.keys.firstOrNull()
        var address: String = key?.address.orEmpty()
        var selected: Boolean = group.blocked == null && group.modules.isNotEmpty()

        /** The address is a stand-in that the user has not replaced. */
        val isDummy: Boolean get() = key?.let { it.dummy && it.address == address } == true
    }

    val rows: List<Row> = groups.sortedBy { it.blocked != null }.map(::Row)

    override fun getRowCount() = rows.size
    override fun getColumnCount() = COLUMNS.size
    override fun getColumnName(column: Int) = COLUMNS[column]
    override fun getColumnClass(column: Int): Class<*> = if (column == SELECTED) java.lang.Boolean::class.java else String::class.java

    override fun getValueAt(row: Int, column: Int): Any = with(rows[row]) {
        when (column) {
            SELECTED -> selected
            NAME -> group.name
            CLIENTS -> group.clients.size.toString()
            KEY -> key?.key.orEmpty()
            ADDRESS -> address
            else -> note(this)
        }
    }

    override fun isCellEditable(row: Int, column: Int): Boolean = with(rows[row]) {
        group.blocked == null && when (column) {
            SELECTED -> address.isNotEmpty()
            KEY -> group.keys.size > 1
            ADDRESS -> key?.existing == null // a value that is in the config already is the user's own
            else -> false
        }
    }

    override fun setValueAt(value: Any?, row: Int, column: Int) {
        val r = rows[row]
        when (column) {
            SELECTED -> r.selected = value == true && r.address.isNotEmpty()
            KEY -> r.group.keys.firstOrNull { it.key == value }?.let {
                r.key = it
                r.address = it.address
                r.selected = r.selected && r.address.isNotEmpty()
            }
            ADDRESS -> {
                val address = value?.toString().orEmpty().trim()
                if (address != r.address) r.selected = address.isNotEmpty() // typed by the user, so meant
                r.address = address
            }
        }
        fireTableRowsUpdated(row, row)
    }

    /** Fills the rows without a real address; `{name}` is the service name, `{service}` its part after the last dot. */
    fun fillDummies(template: String) {
        if (template.isBlank()) return
        for ((i, r) in rows.withIndex()) {
            if (r.group.blocked != null || r.address.isNotEmpty() && !r.isDummy || "\${" in r.group.name) continue
            setValueAt(template.replace("{name}", r.group.name).replace("{service}", r.group.name.substringAfterLast('.')), i, ADDRESS)
        }
    }

    fun choices(): List<UrlChoice> = rows.filter { it.selected }.mapNotNull { r -> r.key?.let { UrlChoice(r.group, it, r.address) } }

    fun skipped(): List<UrlGroup> = rows.filter { !it.selected && it.group.blocked == null }.map { it.group }

    /** Why the selection cannot be applied, or null. */
    fun problem(): String? {
        val choices = choices()
        if (choices.isEmpty()) return "Select at least one service with an address"
        choices.firstOrNull { c -> c.address.any { it.isWhitespace() } }?.let { return "The address of ${it.group.name} contains a space" }
        return ClientUrlPlanner.collisions(choices.map { it.group to it.key.key }).firstOrNull()
            ?.let { "${it.name} uses the same key as another service; choose another key" }
    }

    private fun note(row: Row): String {
        row.group.blocked?.let { return "Not possible: $it" }
        val key = row.key ?: return ""
        val profiles = key.overrides.map { it.first.profile }.distinct()
        return (listOf(if (row.address == key.address) key.source else "entered here") +
            listOfNotNull(profiles.takeIf { it.isNotEmpty() }?.let { "own address in ${it.joinToString()}" }) +
            row.group.warnings).joinToString("; ")
    }

    companion object {
        const val SELECTED = 0
        const val NAME = 1
        const val CLIENTS = 2
        const val KEY = 3
        const val ADDRESS = 4
        const val NOTE = 5
        private val COLUMNS = listOf("", "Service name", "Clients", "Config key", "Address", "Notes")
    }
}

private class GenerateClientUrlsDialog(project: Project, private val urls: ClientUrlTable) : DialogWrapper(project) {
    private val table = object : JBTable(urls) {
        override fun getCellEditor(row: Int, column: Int): TableCellEditor =
            if (column == ClientUrlTable.KEY) DefaultCellEditor(JComboBox(urls.rows[row].group.keys.map { it.key }.toTypedArray()))
            else super.getCellEditor(row, column)

        override fun getToolTipText(event: java.awt.event.MouseEvent): String? {
            val row = rowAtPoint(event.point)
            val column = columnAtPoint(event.point)
            return if (row < 0 || column < 0) null else getValueAt(row, column).toString().takeIf { column != ClientUrlTable.SELECTED && it.isNotEmpty() }
        }
    }
    private val template = JBTextField().apply { emptyText.text = "http://gateway/{name}" }

    init {
        title = "Generate Client URLs"
        setOKButtonText("Apply")
        table.autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
        table.columnModel.getColumn(ClientUrlTable.SELECTED).maxWidth = JBUI.scale(32)
        listOf(ClientUrlTable.NAME to 260, ClientUrlTable.CLIENTS to 55, ClientUrlTable.KEY to 300, ClientUrlTable.ADDRESS to 240, ClientUrlTable.NOTE to 260)
            .forEach { (column, width) -> table.columnModel.getColumn(column).preferredWidth = JBUI.scale(width) }
        table.putClientProperty("terminateEditOnFocusLost", true)
        init()
        initValidation()
    }

    override fun createCenterPanel(): JComponent {
        val fill = JButton("Fill Dummy Addresses").apply { addActionListener { urls.fillDummies(template.text.trim()) } }
        val top = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            add(JBLabel("Address pattern:"), BorderLayout.WEST)
            add(template, BorderLayout.CENTER)
            add(fill, BorderLayout.EAST)
        }
        val hint = JBLabel(
            "<html>{name} is the service name, {service} its part after the last dot. " +
                "A client with a url calls that address directly, without service discovery.</html>",
        ).apply { foreground = UIUtil.getContextHelpForeground() }
        return JPanel(BorderLayout(0, JBUI.scale(8))).apply {
            add(top, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(table), BorderLayout.CENTER)
            add(hint, BorderLayout.SOUTH)
            preferredSize = JBUI.size(1100, 380)
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = table

    override fun doValidate(): ValidationInfo? = urls.problem()?.let { ValidationInfo(it) }

    override fun doOKAction() {
        if (table.isEditing && !table.cellEditor.stopCellEditing()) return
        if (urls.problem() == null) super.doOKAction()
    }
}

/** Find Action, and the More menu of the Feign clients. */
class GenerateClientUrlsAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        GenerateClientUrls.start(e.project ?: return)
    }
}

/** Alt+Enter on a `@FeignClient` without a `url`. */
class GenerateClientUrlIntention : PsiElementBaseIntentionAction() {
    override fun getFamilyName() = "Generate shared URL"

    override fun getText() = familyName

    override fun startInWriteAction() = false

    override fun generatePreview(project: Project, editor: Editor, file: PsiFile): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor?, element: PsiElement): Boolean {
        val cls = clientAt(element) ?: return false
        return FeignScanner.defOf(cls)?.url?.isBlank() == true
    }

    override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
        val cls = clientAt(element) ?: return
        GenerateClientUrls.start(project, SmartPointerManager.getInstance(project).createSmartPsiElementPointer(cls))
    }

    private fun clientAt(element: PsiElement): PsiClass? {
        val annotation = element.getUastParentOfType<UAnnotation>() ?: return null
        if (annotation.qualifiedName !in ProjectConfigProperties.FEIGN_CLIENT) return null
        return annotation.getContainingUClass()?.javaPsi
    }
}
