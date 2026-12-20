package dev.tendril.recordings

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ex.ComboBoxAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareToggleAction
import com.intellij.openapi.project.Project
import javax.swing.JComponent

/**
 * Which of the project's running applications replays of messages, App Data, Run Now and new messages go to. Shown
 * for multiple applications or delivery statistics; mocks go to all of them.
 */
class RunningAppChooser(private val project: Project) : ComboBoxAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val store = RecordingStore.getInstance(project)
        val apps = store.connectedApps()
        e.presentation.isVisible = apps.size > 1 || apps.singleOrNull()?.delivery != null
        e.presentation.text = store.chosenApp()?.let { app -> app.label + app.delivery?.let { "  $it" }.orEmpty() } ?: "No application"
        e.presentation.description = "The application that App Data, Run Now, new messages and message replays go to"
        e.presentation.icon = AllIcons.Nodes.Services
    }

    override fun createPopupActionGroup(button: JComponent, context: DataContext): DefaultActionGroup {
        val store = RecordingStore.getInstance(project)
        val chosen = store.chosenApp()?.id
        return DefaultActionGroup().apply {
            for (app in store.connectedApps()) {
                add(object : DumbAwareToggleAction(app.label + (app.pid?.let { "  (pid $it)" } ?: "") + app.delivery?.let { "  $it" }.orEmpty()) {
                    override fun getActionUpdateThread() = ActionUpdateThread.EDT
                    override fun isSelected(e: AnActionEvent) = app.id == chosen
                    override fun setSelected(e: AnActionEvent, state: Boolean) {
                        store.selectedApp = app.id
                    }
                })
            }
        }
    }
}
