package dev.tendril.endpoints

import dev.tendril.TendrilIcons
import dev.tendril.ui.choice
import dev.tendril.ui.quickMenu
import dev.tendril.recordings.RecordingKind
import dev.tendril.recordings.RecordingStore
import dev.tendril.recordings.routeLabel
import dev.tendril.recordings.RecordingsToolWindowFactory
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerEvent
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.pom.Navigatable
import com.intellij.ui.*
import com.intellij.ui.components.JBLabel
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.tendril.feign.FeignPanel
import dev.tendril.descriptorOf
import dev.tendril.readInBackground
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterTreeRenderer
import dev.tendril.ui.RowPainter
import dev.tendril.http.HttpScratch
import dev.tendril.http.RequestHost
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * One window for HTTP: the endpoints this application serves (Incoming), the Feign clients it calls (Outgoing),
 * and a request section at the bottom that opens when you send a request from either tab.
 */
class EndpointsToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val root = ApiRootPanel(project)
        Disposer.register(toolWindow.disposable, root)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(root, "", false))
        root.refresh()
    }

    companion object {
        const val ID = "Spring Endpoints"

        /** Opens [text] in a `.http` editor tab. */
        fun sendRequest(project: Project, text: String, @Suppress("UNUSED_PARAMETER") outgoing: Boolean = false) {
            HttpScratch.open(project, text)
        }
    }
}

internal class ApiRootPanel(private val project: Project) : JPanel(BorderLayout()), Disposable, RequestHost {
    private val tabs = dev.tendril.ui.TabStrip(project, this)
    private val incoming = EndpointsPanel(project, this) { tabs.setTooltip(0, "Incoming endpoints: $it") }
    private val outgoing = FeignPanel(project, this) { tabs.setTooltip(1, "Outgoing Feign calls: $it") }
    private val docs = dev.tendril.openapi.OpenApiPanel(project, this) { tabs.setTooltip(2, "OpenAPI documents: $it operations") }

    /** The API Docs tab fetches a document, so it loads when it is first shown. */
    private var docsLoaded = false

    init {
        tabs.addIconTab("Incoming", TendrilIcons.Incoming, "Incoming endpoints", incoming)
        tabs.addIconTab("Outgoing", TendrilIcons.Outgoing, "Outgoing Feign calls", outgoing)
        tabs.addIconTab("API Docs", AllIcons.Toolwindows.Documentation, "OpenAPI documents", docs)
        tabs.addIconTab("Collections", AllIcons.Nodes.Folder, "Saved HTTP requests and sequences",
            dev.tendril.http.CollectionsPanel(project, this))
        tabs.onSelect {
            if (tabs.selectedIndex == 2 && !docsLoaded) {
                docsLoaded = true
                docs.refresh()
            }
        }
        add(tabs.component, BorderLayout.CENTER)
        Disposer.register(this, incoming)
        Disposer.register(this, outgoing)
        Disposer.register(this, docs)
        // the base address and the API documents depend on the profile chosen in the status bar (Outgoing listens itself)
        project.messageBus.connect(this).subscribe(dev.tendril.config.SpringProfile.TOPIC, dev.tendril.config.SpringProfile.Listener {
            incoming.refresh()
            if (docsLoaded) docs.refresh()
        })
    }

    override fun dispose() {}

    fun refresh() {
        incoming.refresh()
        outgoing.refresh()
        if (docsLoaded) docs.refresh()
    }

    override fun sendRequest(text: String) {
        HttpScratch.open(project, text)
    }
}

/** A toolbar for a panel's own actions, laid out in the panel's top row. */
internal fun toolbarOf(place: String, target: JPanel, vararg actions: AnAction): javax.swing.JComponent {
    val toolbar = ActionManager.getInstance().createActionToolbar(place, DefaultActionGroup(*actions), true)
    toolbar.targetComponent = target
    toolbar.component.border = JBUI.Borders.empty()
    return toolbar.component
}

internal fun toggleAction(text: String, icon: Icon, get: () -> Boolean, set: (Boolean) -> Unit): AnAction =
    object : ToggleAction(text, null, icon), DumbAware {
        override fun isSelected(e: AnActionEvent) = get()
        override fun setSelected(e: AnActionEvent, state: Boolean) = set(state)
        override fun getActionUpdateThread() = ActionUpdateThread.EDT
    }

internal class EndpointsPanel(
    private val project: Project,
    private val host: RequestHost,
    private val onCount: (String) -> Unit,
) : JPanel(BorderLayout()), Disposable {
    private val root = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(root)
    private val tree = Tree(treeModel)
    private val search = SearchTextField()
    private var all: List<Endpoint> = emptyList()
    private var baseUrl: String? = null
    private val props = PropertiesComponent.getInstance(project)
    private val favoritesKey = "tendril.endpoint.favorites"
    private val recentKey = "tendril.endpoint.recent"
    private val favorites = props.getList(favoritesKey).orEmpty().toMutableSet()
    private val recent = props.getList(recentKey).orEmpty().toMutableList()
    private var scope = "All"
    private val scopeMenu = quickMenu("All") {
        for (name in listOf("All", "Favorites", "Recent")) choice(name) { changeScope(name) }
    }
    private val store = RecordingStore.getInstance(project)
    private var latest = emptyMap<String, dev.tendril.recordings.Recording>()
    private val hover = JPanel(java.awt.GridLayout(1, 0))
    private var target: Endpoint? = null

    private fun changeScope(name: String) {
        scope = name
        scopeMenu.text = name
        applyFilter()
    }

    private fun Endpoint.key() = "$className#$methodName $httpMethod $path"

    private fun remember(e: Endpoint) {
        recent.remove(e.key())
        recent.add(0, e.key())
        while (recent.size > 20) recent.removeLast()
        props.setList(recentKey, recent)
    }

    private fun favorite(e: Endpoint) {
        if (!favorites.add(e.key())) favorites.remove(e.key())
        props.setList(favoritesKey, favorites.toList())
        applyFilter()
    }

    private fun send(e: Endpoint) {
        remember(e)
        readInBackground(project, this, { EndpointRequests.http(project, e) }) { text -> host.sendRequest(text) }
    }

    private fun copyUrl(e: Endpoint) {
        remember(e)
        readInBackground(project, this, { EndpointRequests.url(project, e) }) { copy("URL", it) }
    }

    private fun recordings(e: Endpoint) {
        remember(e)
        RecordingsToolWindowFactory.showRoute(project, e)
    }

    private fun updateMetrics() {
        latest = buildMap {
            for (r in store.snapshot(RecordingKind.INCOMING)) {
                val label = r.routeLabel()
                putIfAbsent(label, r)
                putIfAbsent("ANY " + label.substringAfter(' '), r)
            }
        }
        tree.treeDidChange()
    }

    private fun installHover() {
        fun button(title: String, image: Icon, run: (Endpoint) -> Unit) {
            hover.add(javax.swing.JButton(image).apply {
                toolTipText = title
                accessibleContext.accessibleName = title
                isFocusable = false
                margin = java.awt.Insets(0, 0, 0, 0)
                addActionListener { target?.let(run) }
            })
        }
        button("Send Request", AllIcons.Actions.Execute, ::send)
        button("Copy URL", AllIcons.Actions.Copy, ::copyUrl)
        button("Show Route Recordings", TendrilIcons.Incoming, ::recordings)
        button("Toggle Favorite", AllIcons.Nodes.Favorite, ::favorite)
        hover.isVisible = false
        tree.add(hover)
        tree.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val row = tree.getClosestRowForLocation(e.x, e.y)
                val bounds = tree.getRowBounds(row)
                val node = tree.getPathForRow(row)?.lastPathComponent as? DefaultMutableTreeNode
                target = node?.userObject as? Endpoint
                if (bounds == null || e.y !in bounds.y until bounds.y + bounds.height || target == null) {
                    hover.isVisible = false
                    return
                }
                val rect = tree.visibleRect
                val width = JBUI.scale(96)
                hover.setBounds(rect.x + rect.width - width, bounds.y, width, bounds.height)
                hover.isVisible = rect.width > JBUI.scale(210)
            }
        })
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseExited(e: MouseEvent) {
                if (!hover.bounds.contains(e.point)) hover.isVisible = false
            }
        })
        tree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            override fun treeExpanded(e: javax.swing.event.TreeExpansionEvent) { hover.isVisible = false }
            override fun treeCollapsed(e: javax.swing.event.TreeExpansionEvent) { hover.isVisible = false }
        })
    }

    private val status = JBLabel().apply {
        foreground = JBColor.GRAY
        font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
        border = dev.tendril.ui.Chrome.statusLine()
        isVisible = false
    }
    private val renderer = PainterTreeRenderer(::bindRow)

    /** Endpoints are always listed under their controller. */
    private val grouped = true

    /** Focus mode: only the endpoints declared in the file open in the active editor. */
    var focusMode: Boolean
        get() = props.getBoolean(FOCUS_KEY, false)
        set(value) {
            props.setValue(FOCUS_KEY, value, false)
            applyFilter()
        }

    init {
        installHover()
        updateMetrics()
        store.addListener(this) {
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater({
                if (!Disposer.isDisposed(this)) updateMetrics()
            }, ModalityState.any())
        }
        tree.isRootVisible = false
        tree.showsRootHandles = true
        renderer.install(tree)
        search.textEditor.emptyText.text = "Filter by path, method or controller"
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) navigate()
            }
        })
        PopupHandler.installPopupMenu(tree, contextMenu(), "TendrilEndpointsPopup")
        search.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = applyFilter()
            override fun removeUpdate(e: DocumentEvent) = applyFilter()
            override fun changedUpdate(e: DocumentEvent) = applyFilter()
        })

        val top = JPanel(BorderLayout()).apply {
            border = dev.tendril.ui.Chrome.topRow()
            add(
                toolbarOf(
                    "TendrilEndpoints", this@EndpointsPanel,
                    object : AnAction("Refresh", "Scan the project again", AllIcons.Actions.Refresh), DumbAware {
                        override fun actionPerformed(e: AnActionEvent) = refresh()
                    },
                    toggleAction("Only the Active Editor's Endpoints", AllIcons.General.Locate, { focusMode }) { focusMode = it },
                ),
                BorderLayout.WEST,
            )
            add(search, BorderLayout.CENTER)
            scopeMenu.border = JBUI.Borders.emptyLeft(6)
            add(scopeMenu, BorderLayout.EAST)
        }
        add(top, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)

        project.messageBus.connect(this).subscribe(
            FileEditorManagerListener.FILE_EDITOR_MANAGER,
            object : FileEditorManagerListener {
                override fun selectionChanged(event: FileEditorManagerEvent) {
                    if (focusMode) refresh() // also picks up endpoints added since the last scan
                }
            },
        )
    }

    override fun dispose() {}

    fun refresh() {
        ReadAction.nonBlocking<Pair<List<Endpoint>, String>> { EndpointScanner.cached(project) to EndpointRequests.baseUrl(project) }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { (endpoints, base) -> show(endpoints, base) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    fun show(endpoints: List<Endpoint>, baseUrl: String? = null) {
        all = endpoints
        this.baseUrl = baseUrl
        applyFilter()
    }

    private fun applyFilter() {
        val q = search.text.trim().lowercase()
        val activeFile = if (focusMode) FileEditorManager.getInstance(project).selectedEditor?.file else null

        hover.isVisible = false
        val shown = all.filter { e ->
            (scope == "All" || e.key() in (if (scope == "Favorites") favorites else recent)) &&
                (q.isEmpty() || "${e.httpMethod} ${e.path} ${e.className}".lowercase().contains(q)) &&
                (!focusMode || (activeFile != null && e.method.virtualFile == activeFile))
        }

        val empty = tree.emptyText
        empty.clear()
        when {
            all.isEmpty() -> {
                empty.appendText("No endpoints found")
                empty.appendLine("Classes annotated with @RestController or @Controller are listed here.")
                empty.appendLine("Scan again", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { refresh() }
            }
            scope != "All" && shown.isEmpty() -> {
                empty.appendText("No matching endpoints in $scope")
                empty.appendLine("Show all endpoints", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    search.text = ""
                    changeScope("All")
                }
            }
            focusMode && activeFile == null -> {
                empty.appendText("No editor is open")
                empty.appendLine("Open a controller to see its endpoints.")
                empty.appendLine("Show all endpoints", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { focusMode = false }
            }
            focusMode && shown.isEmpty() -> {
                empty.appendText("No endpoints in ${activeFile?.name}")
                empty.appendLine("Switch to another file, or")
                empty.appendLine("show all endpoints", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { focusMode = false }
            }
            else -> {
                empty.appendText("Nothing matches \"${search.text.trim()}\"")
                empty.appendLine("Clear the filter", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { search.text = "" }
            }
        }

        // columns: one badge width for the verbs in use, one path width so the controller column lines up
        renderer.painter.font = tree.font
        renderer.painter.badgeWidth = renderer.painter.badgeColumn(all.map { it.httpMethod } + "DELETE")
        renderer.painter.primaryColumn = minOf(
            JBUI.scale(420), shown.maxOfOrNull { renderer.painter.measure(Palette.path(it.path)) } ?: 0,
        )
        val profile = dev.tendril.config.SpringProfile.get(project) ?: "Default"
        status.text = listOfNotNull(profile, baseUrl, "${shown.size} of ${all.size} endpoints").joinToString(" · ")
        status.toolTipText = status.text
        status.isVisible = all.isNotEmpty()
        onCount(listOfNotNull("${all.size}", baseUrl?.let { "base address $it" }).joinToString(", "))

        root.removeAllChildren()
        if (scope == "Recent") {
            shown.sortedBy { recent.indexOf(it.key()) }.forEach { root.add(DefaultMutableTreeNode(it)) }
        } else if (grouped) {
            shown.groupBy { it.className }.toSortedMap().forEach { (controller, endpoints) ->
                val node = DefaultMutableTreeNode(controller)
                endpoints.forEach { node.add(DefaultMutableTreeNode(it)) }
                root.add(node)
            }
        } else {
            shown.forEach { root.add(DefaultMutableTreeNode(it)) }
        }
        treeModel.reload()
        if (grouped) TreeUtil.expandAll(tree)
    }

    private fun bindRow(p: RowPainter, item: Any?) {
        when (item) {
            is Endpoint -> {
                p.badge = item.httpMethod
                p.badgeColor = Palette.method(item.httpMethod)
                p.primary = Palette.path(item.path)
                p.secondary = buildList {
                    if (item.key() in favorites) add(Fragment("★ ", Palette.REDIRECT))
                    latest["${item.httpMethod} ${item.path}"]?.let {
                        add(Fragment("${it.status ?: "Failed"} · ${it.durationMs} ms   ", Palette.status(it.status)))
                    }
                    add(Fragment(item.methodName, Palette.MUTED))
                }
            }
            is String -> {
                p.icon = AllIcons.Nodes.Class
                p.primary = listOf(Fragment(item, bold = true))
            }
        }
    }

    private fun selectedEndpoint(): Endpoint? =
        (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? Endpoint

    private fun navigate() {
        val endpoint = selectedEndpoint() ?: return
        remember(endpoint)
        readInBackground(project, this, { descriptorOf(endpoint.method.element) }) { it?.navigate(true) }
    }

    private fun contextMenu(): ActionGroup {
        fun action(text: String, run: (Endpoint) -> Unit) = object : AnAction(text) {
            override fun actionPerformed(e: AnActionEvent) {
                selectedEndpoint()?.let(run)
            }

            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = selectedEndpoint() != null
            }

            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        return DefaultActionGroup(
            action("Send Request", ::send),
            action("Toggle Favorite", ::favorite),
            Separator.create(),
            action("Go to Source") { navigate() },
            action("Show Route Recordings", ::recordings),
            action("Copy URL", ::copyUrl),
            action("Copy as cURL") {
                readInBackground(project, this, { EndpointRequests.curl(project, it) }) { copy("cURL command", it) }
            },
            action("Open as .http File") { openHttpScratch(it) },
            action("Open in Swagger UI") { openSwagger(it) },
        )
    }

    private fun openSwagger(endpoint: Endpoint) {
        readInBackground(project, this, { SwaggerLinks.url(project, endpoint) }) { url ->
            if (url != null) com.intellij.ide.BrowserUtil.browse(url)
            else NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
                ?.createNotification("No Swagger UI in the project: springdoc-openapi is not on the class path", NotificationType.WARNING)
                ?.notify(project)
        }
    }

    private fun copy(what: String, text: String) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
        NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
            ?.createNotification("$what copied to the clipboard", NotificationType.INFORMATION)?.notify(project)
    }

    private fun openHttpScratch(endpoint: Endpoint) {
        val fileName = "${endpoint.httpMethod}_${endpoint.path.trim('/').replace(Regex("[^A-Za-z0-9]+"), "_")}.http"
        readInBackground(project, this, { EndpointRequests.http(project, endpoint) }) {
            EndpointRequests.openHttpScratch(project, fileName, it)
        }
    }

    private companion object {
        const val FOCUS_KEY = "tendril.endpoints.focusMode"
    }
}

internal object HttpMethodColors {
    fun color(method: String): java.awt.Color = Palette.method(method)

    fun attributes(method: String): SimpleTextAttributes =
        SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.method(method))
}
