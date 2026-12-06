package dev.tendril.recordings.run

import com.intellij.execution.JavaRunConfigurationBase
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep

/**
 * A kind of run configuration the recorder can be switched on for: Java-based ones (Application, Spring Boot, Kotlin,
 * ...) through their Tendril checkbox, Maven `spring-boot:run` through its JVM arguments property.
 */
interface RecorderRunTarget {
    fun accepts(configuration: RunConfiguration): Boolean

    fun isOn(project: Project, configuration: RunConfiguration): Boolean

    /** Switches the recorder on or off; answers what to tell the user. */
    fun setOn(project: Project, settings: RunnerAndConfigurationSettings, on: Boolean): String

    /** A note for the list, such as "other goals" for a Maven configuration that does not start the application. */
    fun note(configuration: RunConfiguration): String? = null

    /** Configurations that start the application come first. */
    fun startsApplication(configuration: RunConfiguration): Boolean = true

    companion object {
        val EP: ExtensionPointName<RecorderRunTarget> = ExtensionPointName.create("dev.tendril.recorderRunTarget")

        fun of(configuration: RunConfiguration): RecorderRunTarget? = EP.extensionList.firstOrNull { it.accepts(configuration) }
    }
}

/** Application, Spring Boot, Kotlin and other Java run configurations: the checkbox of [RecorderRunConfigurationExtension]. */
class JavaRecorderRunTarget : RecorderRunTarget {
    override fun accepts(configuration: RunConfiguration) = configuration is JavaRunConfigurationBase

    override fun isOn(project: Project, configuration: RunConfiguration) =
        RecorderRunOption.isEnabled(configuration as RunConfigurationBase<*>)

    override fun setOn(project: Project, settings: RunnerAndConfigurationSettings, on: Boolean): String {
        RecorderRunOption.setEnabled(settings.configuration as RunConfigurationBase<*>, on)
        // re-adding an existing configuration marks it changed, so the choice is saved with it
        RunManager.getInstance(project).addConfiguration(settings)
        return if (on) "Recorder added to '${settings.name}'. Run it again to start recording." else "Recorder removed from '${settings.name}'."
    }

    /** Tests and test-like configurations do not start the application. */
    override fun startsApplication(configuration: RunConfiguration) =
        !configuration.type.id.contains("junit", ignoreCase = true) && !configuration.type.id.contains("testng", ignoreCase = true)
}

/** The run configurations the recorder can be switched on for, those that start the application first, then by name. */
internal object RecorderRunTargets {
    data class Choice(val settings: RunnerAndConfigurationSettings, val target: RecorderRunTarget, val on: Boolean) {
        val starts: Boolean get() = target.startsApplication(settings.configuration)
    }

    fun choices(project: Project): List<Choice> =
        RunManager.getInstance(project).allSettings.mapNotNull { settings ->
            val target = RecorderRunTarget.of(settings.configuration) ?: return@mapNotNull null
            Choice(settings, target, target.isOn(project, settings.configuration))
        }.sortedWith(compareBy({ !it.starts }, { it.settings.name.lowercase() }))

    /** `Order Service   Application · recorder on`. */
    fun label(choice: Choice): String {
        val c = choice.settings.configuration
        val details = listOfNotNull(c.type.displayName, choice.target.note(c), "recorder on".takeIf { choice.on })
        return "${choice.settings.name}   ${details.joinToString(" · ")}"
    }

    fun toggle(project: Project, choice: Choice) {
        val message = runCatching { choice.target.setOn(project, choice.settings, !choice.on) }.getOrElse {
            Messages.showErrorDialog(project, it.message ?: "The recorder could not be prepared", "Recorder")
            return
        }
        NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
            ?.createNotification(message, NotificationType.INFORMATION)?.notify(project)
    }
}

/**
 * Recordings | Set Up the Recorder | Add Recorder to Run Configuration: lists the Application, Spring Boot, Maven and
 * other run configurations with whether the recorder is on, and switches it for the one picked.
 */
class AddRecorderToRunConfigurationAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val choices = RecorderRunTargets.choices(project)
        if (choices.isEmpty()) {
            Messages.showInfoMessage(
                project,
                "There is no run configuration for the application yet. Run its main class (or spring-boot:run) once, then add the recorder to that configuration.",
                "Recorder",
            )
            return
        }
        val step = object : BaseListPopupStep<RecorderRunTargets.Choice>("Switch the Recorder On or Off", choices) {
            override fun getTextFor(value: RecorderRunTargets.Choice) = RecorderRunTargets.label(value)
            override fun getIconFor(value: RecorderRunTargets.Choice) = value.settings.configuration.icon
            override fun onChosen(selectedValue: RecorderRunTargets.Choice, finalChoice: Boolean): PopupStep<*>? =
                doFinalStep { RecorderRunTargets.toggle(project, selectedValue) }
            override fun isSpeedSearchEnabled() = true
        }
        JBPopupFactory.getInstance().createListPopup(step).showCenteredInCurrentWindow(project)
    }
}
