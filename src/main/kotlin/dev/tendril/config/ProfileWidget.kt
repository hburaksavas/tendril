package dev.tendril.config

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import dev.tendril.feign.FeignResolver

/**
 * The one Spring profile the IDE side of Tendril works with: addresses of Feign clients and of the application,
 * inlay hints, API documents and messaging destinations all follow it. Chosen in the status bar.
 */
object SpringProfile {
    fun interface Listener {
        fun profileChanged(profile: String?)
    }

    @Topic.ProjectLevel
    val TOPIC: Topic<Listener> = Topic.create("Tendril Spring profile", Listener::class.java)

    /** The chosen profile; null is the default configuration with its own `spring.profiles.active`. */
    fun get(project: Project): String? = FeignResolver.selectedProfile(project)

    fun set(project: Project, profile: String?) {
        if (get(project) == profile) return
        FeignResolver.selectProfile(project, profile)
        project.messageBus.syncPublisher(TOPIC).profileChanged(profile)
        DaemonCodeAnalyzer.getInstance(project).restart("Tendril profile") // inlay hints show values of the profile
    }
}

class ProfileWidgetFactory : StatusBarWidgetFactory {
    override fun getId() = ProfileWidget.ID
    override fun getDisplayName() = "Spring Profile (Tendril)"
    override fun createWidget(project: Project): StatusBarWidget = ProfileWidget(project)
}

/** "Profile: dev" in the status bar; a click lists the profiles of the config files. Shown only when there are some. */
internal class ProfileWidget(private val project: Project) : StatusBarWidget, StatusBarWidget.MultipleTextValuesPresentation {
    private var statusBar: StatusBar? = null
    private var profiles: Set<String> = emptySet()

    override fun ID() = ID

    override fun getPresentation() = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        project.messageBus.connect(this).subscribe(SpringProfile.TOPIC, SpringProfile.Listener { update() })
        update()
    }

    /** Reads the profile names off the UI thread, then repaints. */
    private fun update() {
        ReadAction.nonBlocking<Set<String>> { ConfigProfiles.knownProfiles(project) }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) {
                profiles = it
                statusBar?.updateWidget(ID)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    /** Null hides the text: a project without profiles has nothing to choose. */
    override fun getSelectedValue(): String? =
        if (profiles.isEmpty()) null else "Profile: ${SpringProfile.get(project) ?: DEFAULT}"

    override fun getTooltipText() =
        "The Spring profile Tendril resolves addresses, inlay hints and API documents with"

    override fun getPopup(): JBPopup? {
        update() // a profile file may have been added since
        val choices = listOf(DEFAULT) + profiles
        return JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
            .setTitle("Spring Profile")
            .setSelectedValue(SpringProfile.get(project) ?: DEFAULT, true)
            .setItemChosenCallback { SpringProfile.set(project, it.takeIf { p -> p != DEFAULT }) }
            .createPopup()
    }

    override fun dispose() {
        statusBar = null
    }

    companion object {
        const val ID = "TendrilSpringProfile"
        const val DEFAULT = "default"
    }
}
