package dev.tendril.recordings.maven

import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import dev.tendril.recordings.RecorderAgent
import dev.tendril.recordings.run.RecorderRunTarget
import dev.tendril.recordings.run.RecorderRunTargets
import org.jetbrains.idea.maven.execution.MavenRunConfiguration
import org.jetbrains.idea.maven.execution.MavenRunner

/**
 * Maven run configurations: the agent goes into the `spring-boot.run.jvmArguments` Maven property, which the
 * `spring-boot:run` goal hands to the forked application JVM.
 */
class MavenRecorderRunTarget : RecorderRunTarget {
    override fun accepts(configuration: RunConfiguration) = configuration is MavenRunConfiguration

    override fun isOn(project: Project, configuration: RunConfiguration) =
        RecorderAgent.ARGUMENT_PATTERN.containsMatchIn((configuration as MavenRunConfiguration).runnerSettings?.mavenProperties?.get(PROPERTY).orEmpty())

    override fun startsApplication(configuration: RunConfiguration) = isSpringBootRun(configuration as MavenRunConfiguration)

    override fun note(configuration: RunConfiguration) =
        if (isSpringBootRun(configuration as MavenRunConfiguration)) "spring-boot:run" else "other goals"

    override fun setOn(project: Project, settings: RunnerAndConfigurationSettings, on: Boolean): String {
        val c = settings.configuration as MavenRunConfiguration
        val name = settings.name
        val runner = c.runnerSettings ?: MavenRunner.getInstance(project).settings.clone().also { c.runnerSettings = it }
        val current = runner.mavenProperties[PROPERTY].orEmpty()
        val without = current.replace(RecorderAgent.ARGUMENT_PATTERN, "").trim().replace(Regex("\\s{2,}"), " ")
        if (!on) {
            if (without.isEmpty()) runner.mavenProperties.remove(PROPERTY) else runner.mavenProperties[PROPERTY] = without
            RunManager.getInstance(project).addConfiguration(settings)
            return "Recorder removed from '$name'."
        }
        val argument = RecorderAgent.argument(project)
        runner.mavenProperties[PROPERTY] = listOf(without, argument).filter { it.isNotEmpty() }.joinToString(" ")
        RunManager.getInstance(project).addConfiguration(settings)
        return if (isSpringBootRun(c)) "Recorder added to '$name'. Run it again to start recording."
        else "Recorder added to '$name', but its goals do not include spring-boot:run, so it only applies to that goal."
    }

    private fun isSpringBootRun(c: MavenRunConfiguration) = c.runnerParameters.goals.any { it.contains("spring-boot:run") }

    private companion object {
        const val PROPERTY = "spring-boot.run.jvmArguments"
    }
}

/** Switches the recorder on a Maven run configuration (the general action lists every kind of configuration). */
class AddRecorderToMavenRunAction : AnAction(), DumbAware {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val choices = RecorderRunTargets.choices(project).filter { it.target is MavenRecorderRunTarget }
        if (choices.isEmpty()) {
            Messages.showInfoMessage(
                project,
                "There is no Maven run configuration yet. Create one with the goal spring-boot:run, then add the recorder to it.",
                "Recorder",
            )
            return
        }
        val labels = choices.map(RecorderRunTargets::label)
        JBPopupFactory.getInstance().createPopupChooserBuilder(labels)
            .setTitle("Toggle the recorder on a Maven run configuration")
            .setItemChosenCallback { chosen ->
                val index = labels.indexOf(chosen)
                if (index >= 0) RecorderRunTargets.toggle(project, choices[index])
            }
            .createPopup()
            .showCenteredInCurrentWindow(project)
    }
}
