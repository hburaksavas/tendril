package dev.tendril.recordings

import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether the applications of a project record, switched from the IDE while they run. Off, a recorder passes every
 * request, call and message straight through (as while the IDE is away: no copying, no SQL counting); mocks still
 * answer. The choice holds for every running application of the project and for those that start or restart while
 * the IDE is open; a new IDE session starts recording.
 */
@Service(Service.Level.PROJECT)
class RecordingSwitch(private val project: Project) {

    @Volatile
    var on: Boolean = true
        private set

    private val sending = AtomicBoolean()
    private val sendAgain = AtomicBoolean()

    /** Switches recording on or off in every running application of the project. */
    fun set(value: Boolean) {
        on = value
        RecordingStore.getInstance(project).changed()
        send()
    }

    /** [app] announced whether it records: bring it in line with the switch (it may have started before the IDE, or restarted). */
    fun onHello(app: RunningApp) {
        if (app.recording != null && app.recording != on) send()
    }

    /** The connected applications whose recorder predates the switch: they keep recording. */
    fun unswitchable(): List<RunningApp> = RecordingStore.getInstance(project).connectedApps().filter { it.recording == null }

    /** Sends the switch to every application that differs from it; overlapping calls are merged, the last state wins. */
    private fun send() {
        if (!sending.compareAndSet(false, true)) {
            sendAgain.set(true)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                do {
                    sendAgain.set(false)
                    val wanted = on
                    val store = RecordingStore.getInstance(project)
                    val failures = store.connectedApps().filter { it.recording != null && it.recording != wanted }.mapNotNull { app ->
                        runCatching { RecorderServer.getInstance().switchRecording(app.controlPort, wanted) }
                            .onSuccess { store.recordingSwitched(app.id, it) }
                            .exceptionOrNull()?.let { "${app.label}: ${it.message}" }
                    }
                    if (failures.isNotEmpty() && !project.isDisposed) {
                        NotificationGroupManager.getInstance().getNotificationGroup("Tendril")?.createNotification(
                            "Could not switch recording ${if (wanted) "on" else "off"}: ${failures.joinToString("; ")}",
                            NotificationType.WARNING,
                        )?.notify(project)
                    }
                } while (sendAgain.get() && !project.isDisposed)
            } finally {
                sending.set(false)
            }
        }
    }

    companion object {
        fun getInstance(project: Project): RecordingSwitch = project.service()
    }
}

/** Pause Recording / Resume Recording: the recording switch of the project, in the Recordings window and Find Action. */
class ToggleRecordingAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val project = e.project
        e.presentation.isEnabled = project != null
        val on = project == null || RecordingSwitch.getInstance(project).on
        e.presentation.text = if (on) "Pause Recording" else "Resume Recording"
        e.presentation.description = if (on) {
            "Stop recording in the running applications: requests, calls and messages pass straight through, mocks still answer"
        } else {
            "Record again in the running applications"
        }
        e.presentation.icon = if (on) AllIcons.Actions.Pause else AllIcons.Actions.Resume
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val switch = RecordingSwitch.getInstance(project)
        switch.set(!switch.on)
    }
}
