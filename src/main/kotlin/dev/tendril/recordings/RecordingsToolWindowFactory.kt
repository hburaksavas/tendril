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
    private val statuses = List(4) { SimpleColoredComponent().apply { isOpaque = false } }
    private val tabs = dev.tendril.ui.TabStrip(project, this)
    private val panes = mapOf(
        RecordingKind.INCOMING to RecordingPane(project, RecordingKind.INCOMING, this, onSetup = ::addToRunConfiguration),
        RecordingKind.OUTGOING to RecordingPane(project, RecordingKind.OUTGOING, this, onSetup = ::addToRunConfiguration),
        RecordingKind.MESSAGE to RecordingPane(project, RecordingKind.MESSAGE, this, onSetup = ::addToRunConfiguration),
    )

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
        add(tabs.component, BorderLayout.CENTER)

        store.addListener(this) { ApplicationManager.getApplication().invokeLater({ update() }, ModalityState.any()) }
        // the connection state fades after the application stops, with no event to tell us
        Timer(5000) { update() }.apply { isRepeats = true; start() }.also { timer -> Disposer.register(this) { timer.stop() } }
        update()
    }

    override fun dispose() {}

    fun showRoute(endpoint: Endpoint) {
        val pane = panes.getValue(RecordingKind.INCOMING)
        pane.showRoute(endpoint)
        tabs.select(pane)
    }

    private fun update() {
        panes.forEach { (kind, pane) ->
            pane.show(store.snapshot(kind))
            tabs.setTooltip(kind.ordinal, "${TITLES.getValue(kind)}: ${store.snapshot(kind).size}")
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
            status.append(word, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            status.toolTipText = when {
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

/** A list of the latest recordings of one kind, and the details of the selected one. */
internal class RecordingPane(
    private val project: Project, private val kind: RecordingKind, parent: com.intellij.openapi.Disposable = project,
    private val sendReplay: (Recording, (String) -> Unit) -> Unit = { recording, complete ->
        replayInBackground(project, recording, complete)
    },
    private val onSetup: () -> Unit = {},
) : JPanel(BorderLayout()) {
    private val model: javax.swing.ListModel<Recording> get() = list.model
    private val list = object : JBList<Recording>(DefaultListModel<Recording>()) {
        override fun getScrollableTracksViewportWidth() = true

        /** Clicking below the last row would otherwise select the last recording. */
        override fun locationToIndex(location: java.awt.Point): Int {
            val index = super.locationToIndex(location)
            if (index < 0) return index
            return if (getCellBounds(index, index)?.contains(location) == true) index else -1
        }
    }
    /** The recordings as the store last had them; [shown] can hold one more, see [show]. */
    private var stored: List<Recording> = emptyList()
    private var shown: List<Recording> = emptyList()
    private var shownRecording: Recording? = null
    private val replayResults = mutableMapOf<Recording, String>()
    private val replaying = mutableSetOf<Recording>()
    private var shownOnce = false
    private var rebuilding = false
    private var route: Endpoint? = null
    private val clearRoute = ActionLink("").apply {
        isVisible = false
        addActionListener { setRoute(null) }
    }
    private val pendingRecordings = mutableSetOf<Recording>()
    private val newRecordings = ActionLink("").apply {
        isVisible = false
        addActionListener {
            list.selectedIndex = 0
            list.ensureIndexIsVisible(0)
            pendingRecordings.clear()
            updateNewRecordings()
        }
    }
    private val pathSearch = SearchTextField(false).apply {
        textEditor.emptyText.text = if (kind == RecordingKind.MESSAGE) "Filter by destination" else "Filter by path"
        textEditor.accessibleContext.accessibleName = "Filter recordings"
    }
    /** Only HTTP 4xx and 5xx responses and failed requests; a toggle button next to the path filter. */
    private var errorsOnly = false
        set(value) {
            if (field == value) return
            field = value
            refreshList()
        }
    private val renderer = PainterListRenderer<Recording>(rightAligned = true, bind = ::bindRow)
    private val httpRenderer = HttpRecordingRenderer().apply { originFirst = kind == RecordingKind.OUTGOING }
    private val summary = SimpleColoredComponent().apply {
        val labelFont = com.intellij.util.ui.UIUtil.getLabelFont()
        font = labelFont.deriveFont(labelFont.size2D + 2f)
    }
    private val facts = SimpleColoredComponent()
    private val request = Editors.viewer(project)
    private val requestHeaders = Editors.viewer(project)
    private val response = Editors.viewer(project)
    private val responseHeaders = Editors.viewer(project)
    private val replay = Editors.viewer(project)
    private val sql = Editors.viewer(project)
    private val details = dev.tendril.ui.TabStrip(project, parent)
    private val timeline = WaterfallPanel()
    private val replayButton = ActionLink(if (kind == RecordingKind.MESSAGE) "Republish" else if (kind == RecordingKind.OUTGOING) "Send again" else "Replay request").apply { icon = AllIcons.Actions.Execute }
    private val openButton = ActionLink("Open as .http").apply { icon = AllIcons.Actions.EditSource }
    private val sourceButton = ActionLink("Go to Controller").apply { icon = AllIcons.Nodes.Class }
    private val testButton = ActionLink("Generate Test").apply {
        icon = AllIcons.RunConfigurations.Junit
        toolTipText = "A MockMvc test that sends this request and expects this response; the Feign calls it made become stubs"
    }
    private val mockButton = ActionLink("Mock This Response").apply {
        icon = AllIcons.FileTypes.Json
        toolTipText = "Create a mock that answers like this, instead of the ${if (kind == RecordingKind.OUTGOING) "service" else "controller"}"
    }
    private val hint = JBLabel(" ")
    private lateinit var actions: dev.tendril.ui.OverflowRow
    private var requestSections: dev.tendril.ui.Sections.Stacked? = null
    private lateinit var responseSections: dev.tendril.ui.Sections.Stacked
    private val notices = JPanel(BorderLayout(JBUI.scale(8), 0))

    init {
        list.font = list.font.deriveFont(java.awt.Font.PLAIN)
        list.cellRenderer = if (kind == RecordingKind.MESSAGE) renderer else httpRenderer
        updateRowHeight()
        updateEmptyText()
        pathSearch.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refreshList()
        })
        list.addListSelectionListener { if (!it.valueIsAdjusting && !rebuilding) select() }

        val sections = "tendril.recordings.sections"
        if (kind == RecordingKind.MESSAGE) {
            details.add("Routing", request)
            responseSections = dev.tendril.ui.Sections.stacked("$sections.message", "Headers", responseHeaders, "Payload", response)
            details.add("Message", responseSections)
        } else {
            requestSections = dev.tendril.ui.Sections.stacked("$sections.request", "Headers", requestHeaders, "Body", request)
            responseSections = dev.tendril.ui.Sections.stacked("$sections.response", "Headers", responseHeaders, "Body", response)
            details.add("Request", requestSections!!)
            details.add("Response", responseSections)
        }
        // only there once something was replayed
        details.add("Replay result", replay)
        details.setHidden(replay, true)
        // where the time of a served request went: the calls made while serving it, on one axis
        if (kind == RecordingKind.INCOMING) {
            details.add("Timeline", ScrollPaneFactory.createScrollPane(timeline, true))
            details.add("SQL", sql)
        }

        replayButton.addActionListener { replaySelected() }
        openButton.addActionListener { openSelected() }
        sourceButton.addActionListener { navigateToController(parent) }
        mockButton.addActionListener { list.selectedValue?.let { dev.tendril.mocks.MockResponseAction.fromRecording(project, it) } }
        testButton.addActionListener { generateTest(parent) }
        val actions = dev.tendril.ui.OverflowRow(listOf(replayButton, openButton, sourceButton, mockButton, testButton))
        actions.setShown(openButton, kind != RecordingKind.MESSAGE)
        actions.setShown(mockButton, kind != RecordingKind.MESSAGE)
        actions.setShown(testButton, kind == RecordingKind.INCOMING)
        actions.setShown(sourceButton, false)
        this.actions = actions
        val titles = JPanel(BorderLayout()).apply {
            isOpaque = false
            add(summary, BorderLayout.NORTH)
            add(facts.apply { border = JBUI.Borders.emptyTop(2) }, BorderLayout.CENTER)
        }
        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.empty(10, 12, 6, 12)
            add(titles, BorderLayout.NORTH)
            add(actions.apply { border = JBUI.Borders.emptyTop(6) }, BorderLayout.CENTER)
            add(hint.apply { foreground = JBColor.GRAY }, BorderLayout.SOUTH)
        }
        val right = JPanel(BorderLayout()).apply {
            minimumSize = java.awt.Dimension(0, 0)
            add(header, BorderLayout.NORTH)
            add(details.component, BorderLayout.CENTER)
        }
        val splitter = OnePixelSplitter(false, "tendril.recordings.$kind", 0.42f)
        // clears this tab only: what the other tabs hold stays
        val clearAction = object : AnAction("Clear ${TITLE.getValue(kind)} Recordings…", "Remove the recordings of this tab", TendrilIcons.ClearRecordings), DumbAware {
            override fun actionPerformed(e: AnActionEvent) = confirmClear()
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = shown.isNotEmpty()
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        val errorsAction = toggleAction("Errors Only", AllIcons.General.Error, { errorsOnly }) { errorsOnly = it }.apply {
            templatePresentation.description = if (kind == RecordingKind.MESSAGE) "Show only messages whose listener or sending failed"
            else "Show only HTTP 4xx and 5xx responses and failed requests"
        }
        val clear = toolbarOf("TendrilRecordings.$kind", this, errorsAction, clearAction)
        splitter.firstComponent = JPanel(BorderLayout()).apply {
            // one row for the filters and the clear button; the route filter and new recordings get a second row only while they apply
            add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
                border = JBUI.Borders.empty(4, 8)
                // the same row in every tab: the filter, Errors Only and the clear button
                add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
                    add(pathSearch, BorderLayout.CENTER)
                    add(clear, BorderLayout.EAST)
                }, BorderLayout.NORTH)
                add(notices.apply {
                    isVisible = false
                    add(clearRoute, BorderLayout.CENTER)
                    add(newRecordings, BorderLayout.EAST)
                }, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            val scroll = ScrollPaneFactory.createScrollPane(list, true)
            scroll.viewport.addChangeListener {
                val width = scroll.viewport.extentSize.width
                if (width > 0 && width != list.fixedCellWidth) list.fixedCellWidth = width
            }
            add(scroll, BorderLayout.CENTER)
        }
        splitter.secondComponent = right
        add(splitter, BorderLayout.CENTER)
        select()
    }

    fun show(recordings: List<Recording>) {
        // The window refreshes on a timer; rebuilding identical content would reset what the user is reading.
        if (recordings.size == stored.size && recordings.indices.all { recordings[it] === stored[it] }) return
        stored = recordings
        val selected = list.selectedValue
        // newer recordings push the oldest out of a full store: the one being read stays until another is selected
        val pushedOut = selected != null && selected !in recordings && recordings.size >= RecordingStore.getInstance(project).max
        val kept = if (pushedOut) recordings + selected!! else recordings
        if (selected != null && selected in kept) {
            val now = recordings.toHashSet()
            val before = shown.toHashSet()
            pendingRecordings.retainAll(now)
            pendingRecordings.addAll(recordings.filterNot { it in before })
        } else {
            pendingRecordings.clear()
        }
        replayResults.keys.retainAll(kept.toSet())
        shown = kept
        refreshList(arrived = true)
    }

    fun showRoute(endpoint: Endpoint) {
        pathSearch.text = ""
        errorsOnly = false
        setRoute(endpoint)
    }

    private fun setRoute(endpoint: Endpoint?) {
        route = endpoint
        clearRoute.text = endpoint?.let { "Clear route filter (${it.httpMethod} ${it.path})" }.orEmpty()
        clearRoute.isVisible = endpoint != null
        notices.isVisible = clearRoute.isVisible || newRecordings.isVisible
        refreshList()
    }

    /** [arrived]: the filters are the same and only recordings came or went, so the list stays where it was scrolled to. */
    private fun refreshList(arrived: Boolean = false) {
        val query = pathSearch.text.trim()
        val recordings = shown.filter { recording ->
            val matchesPath = query.isEmpty() || filterText(recording).contains(query, ignoreCase = true)
            val matchesError = !errorsOnly || recording.error != null || (recording.status ?: 0) in 400..599
            matchesPath && matchesError && route?.let { RecordingText.matchesRoute(recording, it) } != false
        }
        updateEmptyText()
        val selected = list.selectedValue
        val viewport = list.parent as? javax.swing.JViewport
        val top = viewport?.viewPosition?.y ?: 0
        val rowHeight = list.fixedCellHeight.coerceAtLeast(1)
        // scrolled down: the row at the top stays there. At the top: new rows show, and the selection stays in sight if it was
        val anchor = if (arrived && top > 0) (top / rowHeight).takeIf { it < model.size }?.let { model.getElementAt(it) } else null
        val selectionInSight = list.selectedIndex.let { it >= 0 && it * rowHeight < top + (viewport?.extentSize?.height ?: 0) }
        if (kind == RecordingKind.MESSAGE) {
            renderer.painter.font = list.font
            renderer.painter.badgeWidth = renderer.painter.badgeColumn(recordings.map { it.transport.orEmpty().uppercase() })
        } else {
            val metrics = list.getFontMetrics(list.font)
            httpRenderer.originColumn = recordings.maxOfOrNull { metrics.stringWidth(HttpRecordingRenderer.originOf(it)) }
                ?.coerceIn(JBUI.scale(40), JBUI.scale(220)) ?: JBUI.scale(40)
        }
        rebuilding = true
        try {
            updateRowHeight() // the font may have changed with the IDE's zoom or theme
            // one new model instead of one event per row: with a selection, every added row made the list measure them all
            list.model = DefaultListModel<Recording>().apply { addAll(recordings) }
            list.setSelectedValue(selected, !arrived)
            if (list.selectedIndex < 0 && model.size > 0) list.selectedIndex = 0
            if (arrived && viewport != null) {
                val index = anchor?.let { recordings.indexOf(it) } ?: -1
                if (index >= 0) {
                    // the list has not been laid out with its new rows yet, and the viewport does not scroll past its size
                    list.size = java.awt.Dimension(list.width, maxOf(list.preferredSize.height, viewport.extentSize.height))
                    viewport.viewPosition = java.awt.Point(viewport.viewPosition.x, index * list.fixedCellHeight + top % rowHeight)
                } else if (selectionInSight) {
                    list.ensureIndexIsVisible(list.selectedIndex)
                }
            }
        } finally {
            rebuilding = false
        }
        select()
    }

    /** Every row has the same height, so the list never has to ask the renderer for each row's size. */
    private fun updateRowHeight() {
        list.fixedCellHeight = if (kind == RecordingKind.MESSAGE) JBUI.scale(28) else httpRenderer.rowHeight(list.font)
    }

    /** What the filter field searches: the path (with the host for an outgoing call), or a message's destination. */
    private fun filterText(r: Recording): String = if (kind == RecordingKind.MESSAGE) {
        listOfNotNull(r.transport, r.destination, r.routingKey, r.exchange, if (r.sent) "sent" else "received").joinToString(" ")
    } else RecordingText.shortUrl(r, kind)

    private fun updateNewRecordings() {
        val count = (0 until model.size).count { model.getElementAt(it) in pendingRecordings }
        newRecordings.text = if (count == 1) "1 new recording" else "$count new recordings"
        newRecordings.isVisible = count > 0
        notices.isVisible = clearRoute.isVisible || newRecordings.isVisible
    }

    private fun bindRow(p: RowPainter, r: Recording) {
        p.badge = (r.transport ?: "message").uppercase()
        p.badgeColor = Palette.messageTransport(r.transport)
        p.primary = listOfNotNull(
            Fragment(r.destination.orEmpty(), bold = p.selected),
            r.routingKey?.takeIf { it.isNotEmpty() && it != r.destination }?.let { Fragment("  $it", Palette.MUTED) },
        )
        p.secondary = buildList {
            add(Fragment(if (r.sent) "sent   " else "received   ", Palette.MUTED))
            if (r.status != null) add(Fragment("${r.status}", Palette.status(r.status), bold = true))
            else if (r.error != null) add(Fragment("failed", Palette.FAILED, bold = true))
            if (r.durationMs > 0) add(Fragment("   ${r.durationMs} ms", Palette.MUTED))
            add(Fragment("   ${RecordingText.TIME.format(Date(r.time))}", Palette.MUTED))
        }
    }

    private fun updateEmptyText() {
        if (route != null || shown.isNotEmpty() && (errorsOnly || pathSearch.text.isNotBlank())) {
            list.emptyText.setText(if (route == null && pathSearch.text.isBlank()) "No matching errors" else "No matching recordings")
                .appendLine("Clear filters", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    pathSearch.text = ""
                    errorsOnly = false
                    setRoute(null)
                }
        } else {
            list.emptyText.setText("Nothing recorded yet").appendLine(emptyHint())
                .appendLine("Add the recorder to a run configuration", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { onSetup() }
        }
    }

    private fun emptyHint() = when (kind) {
        RecordingKind.INCOMING -> "Requests the application serves appear here, with their responses."
        RecordingKind.OUTGOING -> "Calls made by Feign clients appear here."
        RecordingKind.MESSAGE -> "Messages received by @RabbitListener and @KafkaListener, and sent with RabbitTemplate and KafkaTemplate, appear here."
    }

    private fun select() {
        val r = list.selectedValue
        pendingRecordings.remove(r)
        updateNewRecordings()
        if (shownOnce && r === shownRecording) {
            // same recording: keep the scroll position of the editors; a call it made may have arrived since
            showTimeline(r)
            return
        }
        shownOnce = true
        shownRecording = r
        replayButton.isEnabled = r != null && r !in replaying && canReplay(r)
        openButton.isEnabled = r != null
        actions.setShown(sourceButton, kind == RecordingKind.INCOMING && r?.let { it.handler != null || it.pattern != null } == true)
        mockButton.isEnabled = r != null && r.mock == null && dev.tendril.mocks.MockFactory.fromRecording(r) != null
        testButton.isEnabled = r != null && r.status != null
        hint.text = if (r != null && !canReplay(r)) cannotReplay(r) else " "
        hint.isVisible = hint.text.isNotBlank()
        summary.clear()
        summary.toolTipText = r?.url // the title is cut off in a narrow window
        facts.clear()
        if (r == null) {
            summary.append("Select a recording to see it here", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        } else {
            if (kind == RecordingKind.MESSAGE) {
                summary.append("${(r.transport ?: "message").uppercase()}  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.messageTransport(r.transport)))
                summary.append(if (r.sent) "sent to " else "received from ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                summary.append(r.destination.orEmpty(), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            } else {
                summary.append("${r.method}  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.method(r.method)))
                summary.append(RecordingText.shortUrl(r, kind), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
                r.status?.let {
                    facts.append("$it", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.status(it)))
                    facts.append("  ·  ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
            }
            if (kind != RecordingKind.MESSAGE || r.durationMs > 0) {
                facts.append("${r.durationMs} ms   ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
            }
            // most important first, so a narrow window cuts the least useful part; the handler is in the list row and
            // behind Go to Controller, so it is not repeated here
            val store = RecordingStore.getInstance(project)
            val line = listOfNotNull(
                RecordingText.TIME.format(Date(r.time)),
                // which service it came from, when several have run
                store.appName(r.app)?.takeIf { store.knownAppCount() > 1 }?.let { "from $it" },
                r.mock?.let { "mocked by $it" },
                r.client?.let { "client $it" },
                r.flow.takeIf { it > 0 }?.let { "flow $it" },
            ).joinToString("  ·  ")
            facts.append(line, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        val requestText = r?.let { RecordingText.request(it) }.orEmpty()
        // a message body is JSON as often as a request's; the type only decides the highlighting
        Editors.show(
            request, requestText,
            if (r != null && kind != RecordingKind.MESSAGE) Editors.typeOf(requestText) else PlainTextFileType.INSTANCE,
            r?.let { RecordingText.tabTitle(it, if (kind == RecordingKind.MESSAGE) "message" else "request") },
        )
        Editors.show(requestHeaders, r?.let { RecordingText.requestHeaders(it) }.orEmpty(), PlainTextFileType.INSTANCE)
        val body = r?.let { RecordingText.response(it) }.orEmpty()
        Editors.show(response, body, Editors.typeOf(body), r?.let { RecordingText.tabTitle(it, "response") })
        Editors.show(responseHeaders, r?.let { RecordingText.responseHeaders(it) }.orEmpty(), PlainTextFileType.INSTANCE)
        Editors.show(replay, if (r in replaying) "Sending…" else replayResults[r].orEmpty(), PlainTextFileType.INSTANCE)
        details.setHidden(replay, r == null || (r !in replaying && r !in replayResults))
        requestSections?.setHeadersShown(r == null || r.headers.isNotEmpty())
        responseSections.setHeadersShown(
            r == null || (if (kind == RecordingKind.MESSAGE) r.headers.isNotEmpty() else r.responseHeaders.isNotEmpty()),
        )
        requestSections?.bodyNote = r?.let { RecordingText.bodyNote(it.bodyEncoding, it.bodyTruncated) }
        responseSections.bodyNote = r?.let {
            if (kind == RecordingKind.MESSAGE) RecordingText.bodyNote(it.bodyEncoding, it.bodyTruncated)
            else RecordingText.bodyNote(it.responseBodyEncoding, it.responseBodyTruncated)
        }
        if (kind == RecordingKind.INCOMING) {
            showTimeline(r)
            val queries = r?.sql.orEmpty()
            val count = queries.sumOf { it.count }
            details.setTitle(4, if (count > 0) "SQL ($count)" else "SQL")
            val text = when {
                r == null -> ""
                queries.isEmpty() -> if (RecorderSettings.getInstance().recordSql) "No SQL was run while serving this request."
                else "SQL recording is switched off (Settings | Tools | Tendril | Recorder)."
                else -> queries.sortedByDescending { it.count }.joinToString("\n\n") { query ->
                    val millis = java.math.BigDecimal.valueOf(query.durationMicros, 3).stripTrailingZeros().toPlainString()
                    "${query.count} executions · $millis ms total\n${query.template}"
                }
            }
            Editors.show(sql, text, PlainTextFileType.INSTANCE)
        }
    }

    private fun showTimeline(r: Recording?) {
        if (kind != RecordingKind.INCOMING) return
        timeline.show(r?.let { Waterfall.build(it, RecordingStore.getInstance(project).snapshot(RecordingKind.OUTGOING)) }.orEmpty())
    }

    /** Asks, then removes the recordings of this tab that were there when asked; ones that arrive meanwhile stay. */
    private fun confirmClear() {
        val store = RecordingStore.getInstance(project)
        val snapshot = store.snapshot(kind)
        if (snapshot.isEmpty()) return
        val what = TITLE.getValue(kind).lowercase()
        val choice = Messages.showOkCancelDialog(
            project, if (snapshot.size == 1) "1 $what recording will be removed." else "${snapshot.size} $what recordings will be removed.",
            "Clear ${TITLE.getValue(kind)} Recordings", "Clear", "Cancel", Messages.getWarningIcon(),
        )
        if (choice == Messages.OK) store.clear(mapOf(kind to snapshot))
    }

    private fun generateTest(parent: Disposable) {
        val recording = list.selectedValue ?: return
        val outgoing = RecordingStore.getInstance(project).snapshot(RecordingKind.OUTGOING)
        readInBackground(project, parent, { dev.tendril.recordings.tests.RecordedTests.plan(project, recording, outgoing) }) { plan ->
            val written = plan.mapCatching { dev.tendril.recordings.tests.RecordedTests.write(project, it).getOrThrow() }
            written.onFailure { Messages.showInfoMessage(project, it.message ?: it.javaClass.simpleName, "Generate Test") }
        }
    }

    private fun navigateToController(parent: Disposable) {
        val recording = list.selectedValue ?: return
        readInBackground(project, parent, {
            val candidates = EndpointScanner.cached(project).filter { RecordingText.matchesRoute(recording, it) }
            val matchingHandler = candidates.filter { recording.handler == "${it.className.substringAfterLast('.')}.${it.methodName}" }
            val endpoint = matchingHandler.ifEmpty { candidates }.distinctBy { it.method }.singleOrNull()
            descriptorOf(endpoint?.method?.element)
        }) { source ->
            if (source != null) source.navigate(true)
            else Messages.showInfoMessage(project, "No unique controller was found for this recording.", "Go to Controller")
        }
    }

    private fun canReplay(r: Recording): Boolean = !r.bodyTruncated && when (kind) {
        RecordingKind.MESSAGE -> r.replayable
        else -> r.bodyEncoding != "base64" && !r.url.isNullOrEmpty()
    }

    private fun cannotReplay(r: Recording): String = when {
        r.bodyTruncated -> "Only the first 64 KB of the body were recorded, so it cannot be sent again."
        kind == RecordingKind.MESSAGE -> if (r.sent) "This message was sent as an object and serialized afterwards, so it cannot be republished as it was."
        else "This message was deserialized into an object, so it cannot be republished as it was."
        r.url.isNullOrEmpty() -> "The address was not recorded, so it cannot be sent again."
        else -> "The body is binary and cannot be replayed."
    }

    private fun openSelected() {
        val r = list.selectedValue ?: return
        EndpointsToolWindowFactory.sendRequest(project, RecordingText.httpFile(r), outgoing = kind == RecordingKind.OUTGOING)
    }

    private fun replaySelected() {
        val r = list.selectedValue ?: return
        if (kind != RecordingKind.MESSAGE && !confirmTarget(r)) return
        if (!replaying.add(r)) return
        details.setHidden(replay, false)
        details.select(replay)
        Editors.show(replay, "Sending…", PlainTextFileType.INSTANCE)
        replayButton.isEnabled = false
        sendReplay(r) { text ->
            replaying.remove(r)
            if (r in shown) replayResults[r] = text
            if (list.selectedValue === r) {
                Editors.show(replay, text, PlainTextFileType.INSTANCE)
                replayButton.isEnabled = canReplay(r)
            }
        }
    }

    /** A replay is a real request: ask before it goes to anything but this machine. */
    private fun confirmTarget(r: Recording): Boolean {
        // not URI.host, which knows no host in http://order_service/: that would send without asking
        val host = RecordingText.addressOf(r.url).host
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]") return true
        return Messages.showYesNoDialog(
            project, "This sends a real ${r.method} request to $host. Continue?", "Replay request", Messages.getWarningIcon(),
        ) == Messages.YES
    }

    private companion object {
        val TITLE = mapOf(RecordingKind.INCOMING to "Incoming", RecordingKind.OUTGOING to "Outgoing", RecordingKind.MESSAGE to "Message")
    }
}

private fun replayInBackground(project: Project, recording: Recording, complete: (String) -> Unit) {
    ApplicationManager.getApplication().executeOnPooledThread {
        val text = if (recording.kind == RecordingKind.MESSAGE) {
            RecorderServer.getInstance().republish(project, recording).fold({ it }, { "Failed: ${it.message}" })
        } else {
            val request = RecordingText.asRequest(recording)
            runCatching { HttpExecutor.send(request) }
                .fold({ RecordingText.comparison(recording, it) }, { "The request failed: ${HttpExecutor.describe(it, request.url)}" })
        }
        ApplicationManager.getApplication().invokeLater({ complete(text) }, ModalityState.any(), project.disposed)
    }
}

/** Text for the detail panes, and the conversion of a recording back into a request. */
internal object RecordingText {
    /** `GET /orders/7 response`, `orders.created message`: what a JSON tab opened from a recording is called. */
    fun tabTitle(r: Recording, part: String): String {
        val what = if (r.kind == RecordingKind.MESSAGE) {
            r.destination ?: r.transport ?: "message"
        } else {
            val path = r.url?.let { url -> runCatching { java.net.URI(url).rawPath }.getOrNull()?.takeIf { it.isNotEmpty() } ?: url }
            listOfNotNull(r.method, path).joinToString(" ").ifEmpty { "recording" }
        }
        return if (r.kind == RecordingKind.MESSAGE && part == "message") what else "$what $part"
    }

    val TIME = SimpleDateFormat("HH:mm:ss")

    private val SKIP_ON_REPLAY = setOf("host", "content-length", "connection", "transfer-encoding", "expect", "upgrade", "accept-encoding")

    fun matchesRoute(recording: Recording, endpoint: Endpoint): Boolean {
        if (endpoint.httpMethod != "ANY" && !endpoint.httpMethod.equals(recording.method, ignoreCase = true)) return false
        val pattern = recording.pattern ?: shortUrl(recording, RecordingKind.INCOMING).substringBefore('?')
        return pattern == endpoint.path
    }

    /** The parts of a recorded address: [port] with its colon or empty, [path] with the query. */
    class Address(val host: String, val port: String, val path: String)

    private val ADDRESS = Regex("""^[A-Za-z][A-Za-z0-9+.-]*://(?:[^/?#@]*@)?(\[[^]]*]|[^/?#:]*)(:\d+)?([^#]*)""")

    /**
     * Reads any recorded address, also what [URI] refuses: a host with an underscore (`order_service`, common with
     * Docker), or a query with characters that are not escaped.
     */
    fun addressOf(url: String?): Address {
        val match = ADDRESS.find(url.orEmpty()) ?: return Address("", "", url.orEmpty())
        val (host, port, path) = match.destructured
        return Address(host, port, if (path.startsWith("/")) path else "/$path")
    }

    fun shortUrl(r: Recording, kind: RecordingKind): String {
        val address = addressOf(r.url)
        return if (kind == RecordingKind.OUTGOING) address.host + address.path else address.path
    }

    /** What a body's caption says of it: that it is binary, or cut off. */
    fun bodyNote(encoding: String?, truncated: Boolean): String? =
        listOfNotNull("binary, as Base64".takeIf { encoding == "base64" }, "first 64 KB".takeIf { truncated }).joinToString(", ").ifEmpty { null }

    /** The Request tab: the body, formatted (method and address are in the title); for a message, its routing facts. */
    fun request(r: Recording): String = buildString {
        if (r.kind == RecordingKind.MESSAGE) {
            r.exchange?.takeIf { it.isNotEmpty() }?.let { append("exchange      $it\n") }
            r.routingKey?.takeIf { it.isNotEmpty() }?.let { append("routing key   $it\n") }
            r.contentType?.let { append("content type  $it\n") }
            r.detail?.let { append("$it\n") }
            if (isEmpty()) append("No routing information was recorded.")
            return@buildString
        }
        append(r.body?.let { HttpExecutor.pretty(it) } ?: "No body")
    }

    /** The Response (or Message) tab: the body, formatted. */
    fun response(r: Recording): String = buildString {
        if (r.kind == RecordingKind.MESSAGE) {
            append(r.body?.let { HttpExecutor.pretty(it) } ?: "No body")
            r.error?.let { append(if (r.sent) "\n\nSending failed: $it" else "\n\nThe listener failed: $it") }
            return@buildString
        }
        if (r.status == null) {
            append(r.error ?: "No response was recorded")
            return@buildString
        }
        append(r.responseBody?.let { HttpExecutor.pretty(it) } ?: "No body")
        r.error?.let { append("\n\n$it") }
    }

    private fun headerLines(list: List<Pair<String, String>>, empty: String) =
        if (list.isEmpty()) empty else list.joinToString("\n") { "${it.first}: ${it.second}" }

    /** The Request Headers tab. */
    fun requestHeaders(r: Recording): String = headerLines(r.headers, "No request headers were recorded.")

    /** The Response Headers tab; a message only has the headers it came with. */
    fun responseHeaders(r: Recording): String =
        if (r.kind == RecordingKind.MESSAGE) headerLines(r.headers, "No headers were recorded.")
        else headerLines(r.responseHeaders, "No response headers were recorded.")

    /** The request as a `.http` request; masked headers become a placeholder comment. */
    fun httpFile(r: Recording): String = buildString {
        append("### ${r.handler ?: r.client ?: "Recorded request"}\n")
        if (r.bodyTruncated) append("# Only the first 64 KB of the body were recorded\n")
        if (r.bodyEncoding == "base64") append("# The body is binary and is left out\n")
        append("${r.method} ${r.url}\n")
        r.headers.filter { it.first.lowercase() !in SKIP_ON_REPLAY }.forEach { (name, value) ->
            if (value == "***") append("# $name: {{${name.replace(Regex("[^A-Za-z0-9]+"), "_")}}}\n") else append("$name: $value\n")
        }
        r.body?.takeIf { r.bodyEncoding != "base64" }?.let { append("\n").append(it).append('\n') }
    }

    fun asRequest(r: Recording): ParsedRequest = ParsedRequest(
        method = r.method ?: "GET",
        url = r.url ?: "",
        headers = r.headers.filter { it.first.lowercase() !in SKIP_ON_REPLAY && it.second != "***" },
        body = r.body,
    )

    /** What a replay of [r] could not send as it was, because the recorder hides secrets; null when nothing. */
    private fun hidden(r: Recording): String? {
        val headers = r.headers.filter { it.second == HIDDEN }.map { it.first }.distinct()
        return listOfNotNull(
            headers.takeIf { it.isNotEmpty() }?.let { "Sent without ${it.joinToString()}: the recorder hides secrets" },
            "The body was sent with \"$HIDDEN\" where the recorder hides secrets".takeIf { r.body?.contains("\"$HIDDEN\"") == true },
        ).joinToString("\n").ifEmpty { null }
    }

    private const val HIDDEN = "***"

    /** Whether [now] is the JSON [recorded] was, whatever it holds where the recorder hid a secret. */
    private fun matches(recorded: JsonElement, now: JsonElement): Boolean = when {
        recorded.isJsonPrimitive && recorded.asString == HIDDEN -> true
        recorded.isJsonObject && now.isJsonObject -> recorded.asJsonObject.keySet() == now.asJsonObject.keySet() &&
            recorded.asJsonObject.entrySet().all { (key, value) -> matches(value, now.asJsonObject.get(key)) }
        recorded.isJsonArray && now.isJsonArray -> recorded.asJsonArray.size() == now.asJsonArray.size() &&
            recorded.asJsonArray.zip(now.asJsonArray).all { (a, b) -> matches(a, b) }
        else -> recorded == now
    }

    /** The replay result next to what was recorded. */
    fun comparison(recorded: Recording, now: HttpResult): String = buildString {
        val sameStatus = recorded.status == now.status
        val binary = recorded.responseBodyEncoding == "base64"
        val before = recorded.responseBody?.let { if (binary) it else HttpExecutor.pretty(it).trim() }
        val after = HttpExecutor.pretty(now.body).trim()
        val sameBody = when {
            before == null -> after.isEmpty()
            // a character cut in half at the end reads as U+FFFD
            recorded.responseBodyTruncated -> now.body.startsWith(recorded.responseBody.trimEnd('\uFFFD'))
            else -> before == after || before.contains("\"$HIDDEN\"") &&
                runCatching { matches(JsonParser.parseString(before), JsonParser.parseString(after)) }.getOrDefault(false)
        }
        append(
            when {
                !sameStatus -> "Different: recorded ${recorded.status ?: "no response"}, now ${now.status}\n"
                binary -> "Same status; the binary body is not compared\n"
                sameBody && recorded.responseBodyTruncated -> "Same as recorded, as far as the recording goes (the first 64 KB)\n"
                sameBody -> "Same as recorded\n"
                else -> "Same status, different body\n"
            },
        )
        append("${now.status} ${HttpExecutor.reason(now.status)}   ${now.millis} ms\n")
        hidden(recorded)?.let { append(it).append('\n') }
        append('\n')
        now.headers.forEach { append("${it.first}: ${it.second}\n") }
        append("\n").append(if (binary && sameStatus) "Binary body, ${now.bytes} bytes" else after).append('\n')
        if (!sameBody && !binary && before != null) append("\n--- recorded body ---\n").append(before).append('\n')
    }
}
