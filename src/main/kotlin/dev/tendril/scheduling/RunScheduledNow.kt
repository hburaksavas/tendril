package dev.tendril.scheduling

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiWhiteSpace
import dev.tendril.recordings.RecorderServer
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.getUastParentOfType

/** Runs a `@Scheduled` method now through the recorder in the running application, and says how it went. */
object ScheduledRunner {
    fun runNow(project: Project, task: ScheduledMethod, onDone: (() -> Unit)? = null) {
        object : Task.Backgroundable(project, "Running ${task.label}", false) {
            override fun run(indicator: ProgressIndicator) {
                val result = RecorderServer.getInstance().runScheduled(project, task.className, task.method)
                val failure = result.exceptionOrNull()
                val text = if (failure == null) "${task.label}: ${result.getOrThrow()}" else "${task.label}: ${failure.message}"
                NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
                    ?.createNotification(text, if (failure == null) NotificationType.INFORMATION else NotificationType.ERROR)
                    ?.notify(project)
                onDone?.let { ApplicationManager.getApplication().invokeLater(it) }
            }
        }.queue()
    }

    /** The `@Scheduled` method around [offset], or null. Needs a read action. */
    fun methodAt(file: PsiFile, offset: Int): PsiMethod? {
        val element = file.findElementAt(offset)?.takeIf { it !is PsiWhiteSpace }
            ?: file.findElementAt(maxOf(0, offset - 1)) ?: return null
        val method = element.getUastParentOfType<UMethod>()?.javaPsi ?: return null
        return method.takeIf { ScheduledTasks.annotations(it).isNotEmpty() }
    }
}

/** Right-click | Run Scheduled Task Now inside a `@Scheduled` method. */
class RunScheduledNowAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val file = e.getData(CommonDataKeys.PSI_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && editor != null && file != null &&
            ScheduledRunner.methodAt(file, editor.caretModel.offset) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return
        val method = ScheduledRunner.methodAt(file, editor.caretModel.offset) ?: return
        val task = ScheduledTasks.of(method, project) ?: return
        ScheduledRunner.runNow(project, task)
    }
}
