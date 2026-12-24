package dev.tendril.recordings

import dev.tendril.ui.choice
import dev.tendril.ui.quickMenu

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
import java.awt.datatransfer.StringSelection
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import javax.swing.DefaultListModel
import javax.swing.JButton
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JOptionPane
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent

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
        textEditor.toolTipText = when (kind) {
            RecordingKind.INCOMING -> "Combine a path with method:GET status:5xx min:250ms handler:Order flow:3 has:sql has:n+1 has:mock"
            RecordingKind.OUTGOING -> "Combine a path or host with method:POST status:404 min:250ms client:Order flow:3 has:mock"
            RecordingKind.MESSAGE -> "Combine a destination with min:250ms or has:error"
        }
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
    private var compactSql = false
    private var byCount = false
    private lateinit var sqlActions: dev.tendril.ui.OverflowRow
    private val pinSql = ActionLink("Set SQL baseline")
    private val clearSql = ActionLink("Clear baseline")
    private var baseline: SqlReport? = null
    private val details = dev.tendril.ui.TabStrip(project, parent)
    private val queryInfo = javax.swing.JLabel()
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
    private val diagnostics = javax.swing.JTextArea().apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        font = com.intellij.util.ui.UIUtil.getLabelFont()
        border = JBUI.Borders.empty(10)
    }
    private val diagnosticView = ScrollPaneFactory.createScrollPane(diagnostics, true)
    private val presets = buildMap {
        put("All", "")
        put("Errors", "has:error")
        if (kind == RecordingKind.MESSAGE) {
            put("Received", "direction:received")
            put("Sent", "direction:sent")
        }
        put("Slow", "min:${SLOW_MS}ms")
        if (kind == RecordingKind.INCOMING) {
            put("N+1?", "has:n+1")
            put("SQL", "has:sql")
        }
        if (kind != RecordingKind.MESSAGE) put("Mocked", "has:mock")
    }
    private val quickLinks = mutableMapOf<String, ActionLink>()
    private val notices = JPanel(BorderLayout(JBUI.scale(8), 0))

    init {
        list.font = list.font.deriveFont(java.awt.Font.PLAIN)
        list.cellRenderer = if (kind == RecordingKind.MESSAGE) renderer else httpRenderer
        updateRowHeight()
        updateEmptyText()
        val editor = pathSearch.textEditor
        editor.inputMap.put(javax.swing.KeyStroke.getKeyStroke("ctrl SPACE"), "completeFilter")
        editor.actionMap.put("completeFilter", object : javax.swing.AbstractAction() {
            override fun actionPerformed(e: java.awt.event.ActionEvent) {
                javax.swing.JPopupMenu().apply {
                    filterMenu(this)
                    show(editor, 0, editor.height)
                }
            }
        })
        pathSearch.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refreshList()
        })
        list.addListSelectionListener { if (!it.valueIsAdjusting && !rebuilding) select() }

        val sections = "tendril.recordings.sections"
        if (kind == RecordingKind.MESSAGE) {
            details.add("Routing", request)
            responseSections = dev.tendril.ui.Sections.stacked("$sections.message", "Headers", responseHeaders, "Payload", response)
            details.add("Message", responseSections)
            details.add("Diagnostics", diagnosticView)
            details.select(diagnosticView)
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
            details.add("Timeline", JPanel(BorderLayout()).apply {
                add(queryInfo, BorderLayout.NORTH)
                add(ScrollPaneFactory.createScrollPane(timeline, true), BorderLayout.CENTER)
            })
            pinSql.addActionListener {
                val r = list.selectedValue ?: return@addActionListener
                baseline = sqlReport(r)
                showSql(r)
            }
            clearSql.addActionListener {
                baseline = null
                showSql(list.selectedValue)
            }
            val compact = ActionLink("Hide templates").apply {
                addActionListener {
                    compactSql = !compactSql
                    text = if (compactSql) "Show templates" else "Hide templates"
                    showSql(list.selectedValue)
                }
            }
            val sort = ActionLink("Sort by count").apply {
                addActionListener {
                    byCount = !byCount
                    text = if (byCount) "Sort by time" else "Sort by count"
                    showSql(list.selectedValue)
                }
            }
            sqlActions = dev.tendril.ui.OverflowRow(listOf(pinSql, clearSql, sort, compact,
                ActionLink("Controller") { navigateToController(parent) })).apply {
                border = JBUI.Borders.empty(4, 8)
                setShown(clearSql, false)
            }
            details.add("SQL", JPanel(BorderLayout()).apply {
                add(sqlActions, BorderLayout.NORTH)
                add(sql, BorderLayout.CENTER)
            })
        }

        replayButton.addActionListener { replaySelected() }
        openButton.addActionListener { openSelected() }
        sourceButton.addActionListener { navigateToController(parent) }
        mockButton.addActionListener { list.selectedValue?.let { dev.tendril.mocks.MockResponseAction.fromRecording(project, it) } }
        testButton.addActionListener { generateTest(parent) }
        val flow = ActionLink("Request Flow") { list.selectedValue?.let { Inspectors.flow(project, parent, it, this) } }
        val compare = ActionLink("Compare previous") { list.selectedValue?.let { Inspectors.compare(project, it, shown) } }
        val json = ActionLink("JSON tree") {
            val item = list.selectedValue ?: return@ActionLink
            Inspectors.json(project, this, if (kind == RecordingKind.MESSAGE) item.body else item.responseBody ?: item.body)
        }
        val compose = ActionLink("New message") {
            val transport = JOptionPane.showInputDialog(this, "Transport", "New message", JOptionPane.PLAIN_MESSAGE,
                null, arrayOf("kafka", "rabbit"), "kafka") as? String ?: return@ActionLink
            writeMessage(transport, null)
        }
        val edit = ActionLink("Edit and send") {
            val item = list.selectedValue ?: return@ActionLink
            if (item.transport !in listOf("kafka", "rabbit") || item.bodyTruncated || item.bodyEncoding == "base64")
                Messages.showInfoMessage(project, "Select a complete Kafka or RabbitMQ text payload.", "Edit Message")
            else writeMessage(item.transport!!, item)
        }
        val actions = dev.tendril.ui.OverflowRow(listOf(replayButton, compose, edit, flow, openButton, sourceButton,
            json, compare, mockButton, testButton))
        actions.setShown(flow, kind == RecordingKind.INCOMING)
        actions.setShown(compare, kind != RecordingKind.MESSAGE)
        actions.setShown(compose, kind == RecordingKind.MESSAGE)
        actions.setShown(edit, kind == RecordingKind.MESSAGE)
        list.registerKeyboardAction({ json.doClick() }, javax.swing.KeyStroke.getKeyStroke("alt J"), WHEN_FOCUSED)
        if (kind == RecordingKind.INCOMING)
            list.registerKeyboardAction({ flow.doClick() }, javax.swing.KeyStroke.getKeyStroke("alt F"), WHEN_FOCUSED)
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
                    add(quickMenu("Filters") { filterMenu(this) }, BorderLayout.WEST)
                    add(pathSearch, BorderLayout.CENTER)
                    add(clear, BorderLayout.EAST)
                }, BorderLayout.NORTH)
                add(dev.tendril.ui.OverflowRow(presets.map { (label, token) ->
                    ActionLink(label) { openFilter(token) }.apply {
                        border = JBUI.Borders.empty(2, 5)
                        isOpaque = true
                        background = JBColor(0xe3eaf4, 0x323b48)
                        toolTipText = if (token.isBlank()) "Clear filters" else token
                        quickLinks[token] = this
                    }
                }), BorderLayout.CENTER)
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

    private fun messageDiagnostics() {
        val apps = RecordingStore.getInstance(project).connectedApps()
        val info = buildString {
            appendLine("Message recording")
            if (apps.isEmpty()) appendLine("No application connected. Start the application with the Tendril recorder.")
            for (app in apps) {
                appendLine()
                appendLine(app.label + if (app.recording == false) " · Paused" else "")
                appendLine(when (app.messageHooks) {
                    null -> "Waiting for adapter details. If this persists, update the recorder and restart the application."
                    "" -> "No supported Spring messaging adapter detected."
                    else -> app.messageHooks
                })
                app.delivery?.let { appendLine(it) }
            }
            appendLine()
            appendLine("Listener and batch indicate instrumented Spring listener factories. Producer indicates a Spring messaging template. Input and output indicate Cloud Stream channels.")
            appendLine()
            append("Only messages handled by this application while recording are shown. Direct broker clients and earlier messages are not captured.")
        }
        if (diagnostics.text != info) {
            diagnostics.text = info
            diagnostics.caretPosition = 0
            updateEmptyText()
        }
    }

    fun show(recordings: List<Recording>) {
        if (kind == RecordingKind.MESSAGE) {
            messageDiagnostics()
            if (recordings.isEmpty() && stored.isNotEmpty()) details.select(diagnosticView)
            if (recordings.isNotEmpty() && stored.isEmpty()) details.select(request)
        }
        // The window refreshes on a timer; rebuilding identical content would reset what the user is reading.
        if (recordings.size == stored.size && recordings.indices.all { recordings[it] === stored[it] }) return
        if (recordings.isEmpty()) baseline = null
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
        presets.forEach { (label, token) ->
            val count = if (token.isEmpty()) shown.size else shown.count(RecordingFilter(token)::matches)
            quickLinks[token]?.text = "$label $count"
        }
        refreshList(arrived = true)
    }

    fun openFilter(filter: String, item: Recording? = null) {
        errorsOnly = false
        pathSearch.text = filter
        setRoute(null)
        if (item != null && item in shown) list.setSelectedValue(item, true)
    }

    private fun filterMenu(menu: javax.swing.JPopupMenu) = with(menu) {
        val props = com.intellij.ide.util.PropertiesComponent.getInstance(project)
        val key = "tendril.filters.$kind"
        val saved = props.getList(key).orEmpty()
        val input = pathSearch.text.trim()
        if (input.isNotEmpty()) {
            if (input in saved) choice("Remove saved filter") { props.setList(key, saved - input) }
            else choice("Save current filter") { props.setList(key, (listOf(input) + saved).take(15)) }
        }
        saved.forEach { choice(it) { openFilter(it) } }
        if (componentCount > 0) addSeparator()
        val tokens = presets.values.filter { it.isNotEmpty() } + when (kind) {
            RecordingKind.MESSAGE -> listOf("min:100ms")
            else -> listOf("method:GET", "method:POST", "status:4xx", "status:5xx", "flow:") +
                if (kind == RecordingKind.INCOMING) listOf("handler:", "has:slow-sql") else listOf("client:")
        }
        val prefix = input.substringAfterLast(' ')
        val matches = tokens.filter { it.startsWith(prefix, true) && it != prefix }
        for (token in matches.ifEmpty { tokens }) choice(token) {
            val base = if (matches.isEmpty()) input else input.removeSuffix(prefix)
            pathSearch.text = (base.trimEnd() + " " + token).trim()
            pathSearch.textEditor.requestFocusInWindow()
            pathSearch.textEditor.caretPosition = pathSearch.text.length
        }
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
        quickLinks.forEach { (token, link) ->
            val active = if (errorsOnly) token == "has:error" else pathSearch.text.trim() == token
            link.background = if (active) JBColor(0xc8ddfa, 0x364e70) else JBColor(0xe9edf3, 0x30353e)
        }
        val filter = RecordingFilter(pathSearch.text)
        val recordings = shown.filter { recording ->
            val matchesError = !errorsOnly || recording.error != null || (recording.status ?: 0) in 400..599
            matchesError && filter.matches(recording) && route?.let { RecordingText.matchesRoute(recording, it) } != false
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
            r.group?.let { add(Fragment("$it   ", Palette.MUTED)) }
            r.partition?.let { add(Fragment("P$it  ", Palette.MUTED)) }
            r.offset?.let { add(Fragment("#$it   ", Palette.MUTED)) }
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
        } else if (kind == RecordingKind.MESSAGE && RecordingStore.getInstance(project).connectedApps().isNotEmpty()) {
            list.emptyText.setText("No messages captured")
                .appendLine("Check diagnostics", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { details.select(diagnosticView) }
        } else {
            list.emptyText.setText("Nothing recorded yet").appendLine(emptyHint())
                .appendLine("Set up recorder", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { onSetup() }
        }
    }

    private fun emptyHint() = when (kind) {
        RecordingKind.INCOMING -> "Send a request to the app."
        RecordingKind.OUTGOING -> "Make a Feign call."
        RecordingKind.MESSAGE -> "Send a message."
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
            showSql(r)
        }
    }

    private fun sqlReport(r: Recording) = SqlReport(
        "${RecordingText.TIME.format(Date(r.time))} ${r.method} ${r.pattern ?: RecordingText.shortUrl(r, kind).substringBefore('?')}", r.sql,
    )

    private fun showSql(r: Recording?) {
        pinSql.isEnabled = !r?.sql.isNullOrEmpty()
        sqlActions.setShown(clearSql, baseline != null)
        val text = when {
            r == null -> ""
            r.sql.isNotEmpty() -> sqlReport(r).render(baseline, compactSql, byCount)
            !RecorderSettings.getInstance().recordSql -> "SQL recording is switched off (Settings | Tools | Tendril | Recorder)."
            else -> "No SQL was recorded for this request."
        }
        Editors.show(sql, text, PlainTextFileType.INSTANCE)
    }

    private fun showTimeline(r: Recording?) {
        if (kind != RecordingKind.INCOMING) return
        val queries = r?.sql.orEmpty()
        val count = queries.sumOf { it.count }
        val suspects = queries.count { it.possibleNPlusOne }
        val store = RecordingStore.getInstance(project)
        val outgoing = store.snapshot(RecordingKind.OUTGOING)
        val calls = if (r == null) emptyList() else outgoing.filter { r.made(it) }
        queryInfo.text = if (r == null) "" else "${r.durationMs} ms · ${calls.size} calls" +
            (calls.maxByOrNull { it.durationMs }?.let { " · longest call ${it.durationMs} ms" } ?: "") +
            if (count == 0L) "" else " · " + "$count SQL executions · ${queries.sumOf { it.durationMicros } / 1000.0} ms" +
            if (suspects > 0) " · Possible N+1 ($suspects templates) — see SQL" else ""
        queryInfo.toolTipText = queryInfo.text
        timeline.show(r?.let {
            Waterfall.build(it, outgoing, store.snapshot(RecordingKind.INCOMING),
                store.connectedApps().associate { app -> app.id to app.name })
        }.orEmpty())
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
            val options = javax.swing.JPanel(java.awt.GridLayout(0, 1))
            val body = javax.swing.JCheckBox("Assert response body", true)
            val fixture = javax.swing.JCheckBox("Extract request body into a local fixture", false)
            val fields = javax.swing.JTextField()
            options.add(body)
            options.add(fixture)
            options.add(javax.swing.JLabel("Ignore JSON object keys at any depth (comma-separated)"))
            options.add(fields)
            if (plan.isSuccess && javax.swing.JOptionPane.showConfirmDialog(this, options, "Generate MockMvc Test",
                    javax.swing.JOptionPane.OK_CANCEL_OPTION) != javax.swing.JOptionPane.OK_OPTION) return@readInBackground
            val written = plan.mapCatching {
                val test = it.test.withOptions(body.isSelected, fixture.isSelected, fields.text)
                dev.tendril.recordings.tests.RecordedTests.write(project,
                    dev.tendril.recordings.tests.RecordedTests.Plan(test, it.module)).getOrThrow()
            }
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

    private fun writeMessage(transport: String, item: Recording?) {
        val kafka = transport == "kafka"
        val target = dev.tendril.messaging.ListenerTarget(transport, "Messages", listOfNotNull(item?.destination),
            item?.exchange, if (kafka) null else item?.routingKey, emptyList(), null, false)
        dev.tendril.messaging.SendTestMessageAction().compose(project, target, item?.body.orEmpty(), true,
            if (kafka) item?.routingKey else null)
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

    /** The replay result next to what was recorded. */
    fun comparison(recorded: Recording, now: HttpResult): String = buildString {
        val sameStatus = recorded.status == now.status
        val binary = recorded.responseBodyEncoding == "base64"
        val before = recorded.responseBody?.let { if (binary) it else HttpExecutor.pretty(it).trim() }
        val after = HttpExecutor.pretty(now.body).trim()
        val diff = if (!binary && !recorded.responseBodyTruncated && recorded.responseBody != null)
            ReplayDiff.compare(recorded.responseBody, now.body) else null
        val sameBody = when {
            diff != null -> diff.same
            before == null -> after.isEmpty()
            // a character cut in half at the end reads as U+FFFD
            recorded.responseBodyTruncated -> now.body.startsWith(recorded.responseBody.trimEnd('\uFFFD'))
            else -> before == after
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
        val delta = now.millis - recorded.durationMs
        appendLine("Recorded ${recorded.durationMs} ms · Replay ${now.millis} ms · Change ${if (delta > 0) "+" else ""}$delta ms")
        if (diff != null && !diff.same) append(diff.summary())
        hidden(recorded)?.let { append(it).append('\n') }
        append('\n')
        now.headers.forEach { append("${it.first}: ${it.second}\n") }
        append("\n").append(if (binary) "Binary body, ${now.bytes} bytes" else after).append('\n')
        if (!sameBody && !binary && before != null) append("\n--- recorded body ---\n").append(before).append('\n')
    }
}
