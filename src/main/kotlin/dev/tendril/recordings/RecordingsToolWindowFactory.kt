package dev.tendril.recordings

import dev.tendril.TendrilIcons
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.*
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import com.intellij.util.ui.JBUI
import dev.tendril.endpoints.EndpointsToolWindowFactory
import dev.tendril.endpoints.Endpoint
import dev.tendril.endpoints.EndpointScanner
import dev.tendril.descriptorOf
import dev.tendril.readInBackground
import dev.tendril.endpoints.HttpMethodColors
import dev.tendril.endpoints.toolbarOf
import dev.tendril.endpoints.toggleAction
import dev.tendril.http.HttpExecutor
import dev.tendril.http.HttpFileType
import dev.tendril.ui.Editors
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterListRenderer
import dev.tendril.ui.RowPainter
import com.intellij.openapi.fileTypes.PlainTextFileType
import dev.tendril.http.HttpResult
import dev.tendril.http.ParsedRequest
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent

/**
 * What the application did while it ran with the recorder: the requests it served, the calls it made and the
 * messages it received, each with a replay.
 */
class RecordingsToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = RecordingsPanel(project)
        Disposer.register(toolWindow.disposable, panel)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, "", false))
    }

    companion object {
        fun showRoute(project: Project, endpoint: Endpoint) {
            val window = ToolWindowManager.getInstance(project).getToolWindow("Recordings") ?: return
            window.activate {
                (window.contentManager.getContent(0)?.component as? RecordingsPanel)?.showRoute(endpoint)
            }
        }
    }
}

internal class RecordingsPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val store = RecordingStore.getInstance(project)
    // the connection state and the setup menu sit in the tab row, so the window has one top bar; each tab needs its own copy
    private val statuses = List(5) { SimpleColoredComponent().apply { isOpaque = false } }
    private val tabs = dev.tendril.ui.TabStrip(project, this)
    private val panes = mapOf(
        RecordingKind.INCOMING to RecordingPane(project, RecordingKind.INCOMING, this, onSetup = ::addToRunConfiguration),
        RecordingKind.OUTGOING to RecordingPane(project, RecordingKind.OUTGOING, this, onSetup = ::addToRunConfiguration),
        RecordingKind.MESSAGE to RecordingPane(project, RecordingKind.MESSAGE, this, onSetup = ::addToRunConfiguration),
    )

    private var compact = false
    private val updateQueued = java.util.concurrent.atomic.AtomicBoolean()
    private val analysis = TrafficPanel(project, this) { event ->
        val pane = panes.getValue(event.kind)
        pane.openFilter("", event)
        tabs.select(pane)
    }
    private val overview = RecordingOverview { kind, filter, item ->
        val pane = panes.getValue(kind)
        pane.openFilter(filter, item)
        tabs.select(pane)
    }

    init {
        // several applications of the project running at once: which one the IDE talks to
        val chooser = RunningAppChooser(project)
        // setting the recorder up is done once, so it waits behind a menu (and in the empty lists)
        val setup = DefaultActionGroup("Set Up the Recorder", true).apply {
            templatePresentation.icon = AllIcons.Actions.More
            ActionManager.getInstance().getAction("Tendril.AddRecorderToRunConfiguration")?.let { add(it) }
            add(object : AnAction("Copy Agent Argument", "Copy the -javaagent argument for any other run configuration", AllIcons.Actions.Copy),
                DumbAware {
                override fun actionPerformed(e: AnActionEvent) = copyArgument()
            })
            add(object : AnAction("Recorder Settings…", "Port, token and how many recordings are kept", AllIcons.General.Settings), DumbAware {
                override fun actionPerformed(e: AnActionEvent) = com.intellij.openapi.options.ShowSettingsUtil.getInstance()
                    .showSettingsDialog(project, dev.tendril.settings.TendrilConfigurable::class.java)
            })
        }
        // each tab clears its own recordings; the tab row only adds whether the application is connected
        fun side(index: Int) = JPanel(BorderLayout(JBUI.scale(4), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyLeft(8)
            add(statuses[index], BorderLayout.CENTER)
            val toggle = ActionManager.getInstance().getAction("Tendril.ToggleRecording")
            val actions = listOfNotNull(toggle, chooser, setup).toTypedArray()
            add(toolbarOf("TendrilRecordingsSetup", this@RecordingsPanel, *actions), BorderLayout.EAST)
        }
        tabs.addIconTab("Incoming", TendrilIcons.Incoming, "Incoming requests", panes.getValue(RecordingKind.INCOMING), side(0))
        tabs.addIconTab("Outgoing", TendrilIcons.Outgoing, "Outgoing calls", panes.getValue(RecordingKind.OUTGOING), side(1))
        tabs.addIconTab("Messages", AllIcons.Toolwindows.ToolWindowMessages, "Messages", panes.getValue(RecordingKind.MESSAGE), side(2))
        tabs.addIconTab(
            "Mocks", AllIcons.FileTypes.Json, "Mocks: responses the recorder gives instead of a Feign call or a controller",
            dev.tendril.mocks.MocksPane(project, this), side(3),
        )
        val dashboard = dev.tendril.ui.TabStrip(project, this)
        dashboard.add("Summary", com.intellij.ui.ScrollPaneFactory.createScrollPane(overview, true))
        dashboard.add("Analysis", analysis)
        tabs.addIconTab("Overview", AllIcons.Toolwindows.Documentation, "Summary, Insights, SQL Explorer, Service Map and Channels",
            dashboard.component, side(4))
        dashboard.onSelect {
            if (dashboard.selectedIndex == 1) analysis.update(store.snapshotAll()) else analysis.reset()
        }
        tabs.onSelect {
            if (tabs.selectedIndex == 4) {
                overview.update(store.snapshotAll())
                if (dashboard.selectedIndex == 1) analysis.update(store.snapshotAll())
            } else {
                overview.reset()
                analysis.reset()
            }
        }
        add(tabs.component, BorderLayout.CENTER)
        // a busy application sends many events at once: one refresh on the EDT shows them all
        store.addListener(this) {
            if (updateQueued.compareAndSet(false, true)) ApplicationManager.getApplication().invokeLater({
                updateQueued.set(false) // before reading the store, so a later event queues a refresh of its own
                update()
            }, ModalityState.any())
        }
        // the connection state fades after the application stops, with no event to tell us; a hidden window catches up when shown
        addHierarchyListener { e ->
            if (e.changeFlags and java.awt.event.HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) update()
        }
        Timer(5000) { if (isShowing) update() }.apply { isRepeats = true; start() }.also { timer -> Disposer.register(this) { timer.stop() } }
        update()
    }

    override fun doLayout() {
        val narrow = width < com.intellij.util.ui.JBUI.scale(750)
        if (narrow != compact) {
            compact = narrow
            update()
        }
        super.doLayout()
    }

    override fun dispose() {}

    fun showRoute(endpoint: Endpoint) {
        val pane = panes.getValue(RecordingKind.INCOMING)
        pane.showRoute(endpoint)
        tabs.select(pane)
    }

    private fun update() {
        val data = store.snapshotAll()
        if (tabs.selectedIndex == 4) {
            overview.update(data)
            if (analysis.isShowing) analysis.update(data)
        }
        panes.forEach { (kind, pane) ->
            val items = data.getValue(kind)
            pane.show(items)
            val errors = items.count(RecordingFilter("has:error")::matches)
            val title = TITLES.getValue(kind)
            val count = if (items.isEmpty()) "" else " (${items.size}" +
                (if (errors > 0) " · $errors errors" else "") + ")"
            tabs.setTitle(kind.ordinal, if (compact) when (kind) {
                RecordingKind.INCOMING -> "In"
                RecordingKind.OUTGOING -> "Out"
                RecordingKind.MESSAGE -> "Msg"
            } else title + count)
            tabs.setTooltip(kind.ordinal, title + count)
        }
        // a dot and a word; the port and what to do are in the tooltip
        val port = RecorderServer.getInstance().port
        val apps = if (port != 0) store.connectedApps() else emptyList()
        val connected = apps.isNotEmpty()
        val switch = RecordingSwitch.getInstance(project)
        val paused = port != 0 && !switch.on
        // a recorder from before the switch keeps recording: say which, as the switch cannot reach it
        val unswitchable = if (paused) switch.unswitchable() else emptyList()
        statuses.forEach { status ->
            status.clear()
            status.icon = dev.tendril.ui.Dot(
                when {
                    port == 0 -> Palette.FAILED
                    paused -> Palette.REDIRECT
                    connected -> Palette.OK
                    else -> Palette.MUTED
                },
            )
            val word = when {
                port == 0 -> "Not listening"
                paused -> "Paused"
                apps.size > 1 -> "${apps.size} connected"
                connected -> "Connected"
                else -> "Waiting"
            }
            status.append(if (compact) "" else word, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            status.toolTipText = "$word · " + when {
                port == 0 -> "The IDE could not open the recorder port; see the recorder settings"
                paused -> buildString {
                    append("Recording is paused")
                    if (connected) append(" in ${apps.joinToString { it.label }}")
                    append(": requests, calls and messages pass straight through and nothing is recorded. Mocks still answer.")
                    if (unswitchable.isNotEmpty()) append(" Restart ${unswitchable.joinToString { it.label }} to pause it: its recorder is older and still records.")
                }
                apps.size > 1 -> "Connected to the recorder on port $port: ${apps.joinToString { it.label }}"
                connected -> "${apps.single().label} is connected to the recorder on port $port"
                else -> "Waiting for an application started with the recorder (port $port)"
            }
        }
    }

    private fun addToRunConfiguration() {
        val action = ActionManager.getInstance().getAction("Tendril.AddRecorderToRunConfiguration") ?: return copyArgument()
        ActionUtil.invokeAction(action, com.intellij.ide.DataManager.getInstance().getDataContext(this), "TendrilRecordings", null, null)
    }

    private fun copyArgument() {
        val argument = runCatching { RecorderAgent.argument(project) }.getOrElse {
            Messages.showErrorDialog(project, it.message ?: "The recorder could not be prepared", "Recorder")
            return
        }
        CopyPasteManager.getInstance().setContents(StringSelection(argument))
        NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
            ?.createNotification("Agent argument copied. Add it to the JVM options of the run configuration.", NotificationType.INFORMATION)
            ?.notify(project)
    }

    private companion object {
        val TITLES = mapOf(RecordingKind.INCOMING to "Incoming", RecordingKind.OUTGOING to "Outgoing", RecordingKind.MESSAGE to "Messages")
    }
}
