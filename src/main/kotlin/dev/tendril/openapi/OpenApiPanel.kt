package dev.tendril.openapi

import com.intellij.icons.AllIcons
import com.intellij.ide.util.PropertiesComponent
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Disposer
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.PopupHandler
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.tendril.config.TendrilSettings
import dev.tendril.descriptorOf
import dev.tendril.endpoints.toolbarOf
import dev.tendril.http.RequestHost
import dev.tendril.readInBackground
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterTreeRenderer
import dev.tendril.ui.RowPainter
import java.awt.BorderLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.text.DateFormat
import java.util.Date
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/**
 * The API Docs tab: an OpenAPI document (the application's `/v3/api-docs`, a called service's, an added address
 * or a spec file) as a list of operations by tag, with the parameters, schemas and sample bodies of the selected
 * one. Operations send as `.http` requests and lead to the controller method or Feign call they belong to.
 */
internal class OpenApiPanel(
    private val project: Project,
    private val host: RequestHost,
    private val onCount: (Int) -> Unit,
) : JPanel(BorderLayout()), Disposable {
    private val props = PropertiesComponent.getInstance(project)
    /** Covers the operations with a spinner while a document loads; springdoc may take long on its first request. */
    private val loading = com.intellij.ui.components.JBLoadingPanel(BorderLayout(), this, 0)
    private var loadingTicker: javax.swing.Timer? = null
    private val sources = ComboBox<ApiSource>().apply {
        renderer = SimpleListCellRenderer.create { label, value, _ ->
            label.text = value?.label ?: ""
            label.toolTipText = clientsTooltip(value)
            label.icon = when (value?.kind) {
                ApiSource.Kind.APPLICATION -> dev.tendril.TendrilIcons.Incoming
                ApiSource.Kind.FEIGN -> dev.tendril.TendrilIcons.Outgoing
                ApiSource.Kind.URL -> AllIcons.General.Web
                ApiSource.Kind.FILE -> AllIcons.FileTypes.Json
                null -> null
            }
        }
    }
    private val root = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(root)
    private val tree = Tree(treeModel)
    private val renderer = PainterTreeRenderer(::bindRow)
    private val search = SearchTextField()
    private val detail = JEditorPane().apply {
        editorKit = HTMLEditorKitBuilder().withWordWrapViewFactory().build()
        isEditable = false
        border = JBUI.Borders.empty(0, 12, 10, 12)
        background = UIUtil.getListBackground()
    }
    // the operation's title, what it is and what can be done with it, as in a recording's details
    private val title = com.intellij.ui.SimpleColoredComponent().apply {
        val labelFont = UIUtil.getLabelFont()
        font = labelFont.deriveFont(labelFont.size2D + 2f)
        ipad = JBUI.emptyInsets()
        isOpaque = false
    }
    private val facts = com.intellij.ui.SimpleColoredComponent().apply { ipad = JBUI.emptyInsets(); isOpaque = false }
    private val sendButton = com.intellij.ui.components.ActionLink("Send Request") { selected()?.let(::send) }.apply {
        icon = AllIcons.Actions.Execute
        toolTipText = "Open the request in a .http editor tab"
    }
    private val sourceButton = com.intellij.ui.components.ActionLink("Go to Source") { selected()?.let(::goToSource) }.apply {
        icon = AllIcons.Actions.EditSource
        toolTipText = "The controller method or the Feign call of this operation"
    }
    private val generateButton = com.intellij.ui.components.ActionLink("Generate Feign Client") { selected()?.let { generateClient(listOf(it)) } }.apply {
        icon = AllIcons.Nodes.Interface
        toolTipText = "Write a Feign method for this operation, with its request and response classes"
    }
    private val actions = dev.tendril.ui.OverflowRow(listOf(sendButton, sourceButton, generateButton))
    private val detailHeader = JPanel(BorderLayout()).apply {
        isOpaque = false
        border = JBUI.Borders.empty(10, 12, 8, 12)
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            add(title, BorderLayout.NORTH)
            add(facts.apply { border = JBUI.Borders.emptyTop(2) }, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(actions.apply { border = JBUI.Borders.emptyTop(6) }, BorderLayout.CENTER)
    }
    private val status = JBLabel().apply {
        foreground = JBColor.GRAY
        font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
        border = dev.tendril.ui.Chrome.statusLine()
        isVisible = false
    }
    private val detailScroll = JPanel(BorderLayout()).apply {
        background = UIUtil.getListBackground()
        add(detailHeader, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(detail, true), BorderLayout.CENTER)
    }
    /** Tags the user closed, by name; kept across rebuilds of the list. */
    private val collapsedTags = mutableSetOf<String>()
    private var rebuilding = false

    private var loaded: LoadedDoc? = null
    private var updatingSources = false
    private var generation = 0

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        renderer.install(tree)
        tree.addTreeSelectionListener { showDetail() }
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) selected()?.let { goToSource(it) }
            }
        })
        PopupHandler.installPopupMenu(tree, contextMenu(), "TendrilApiDocsPopup")
        search.textEditor.emptyText.text = "Filter by path, method, tag or summary"
        search.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = rebuild()
            override fun removeUpdate(e: DocumentEvent) = rebuild()
            override fun changedUpdate(e: DocumentEvent) = rebuild()
        })
        sources.addActionListener {
            sources.toolTipText = clientsTooltip(sources.selectedItem as? ApiSource)
            if (updatingSources) return@addActionListener
            (sources.selectedItem as? ApiSource)?.let { props.setValue(SOURCE_KEY, it.key); load(it) }
        }

        // one row: reload, the document, the filter, and the rarely used address actions behind a menu
        val addresses = DefaultActionGroup("Addresses", true).apply {
            templatePresentation.icon = AllIcons.Actions.More
            add(object : DumbAwareAction("Add Address…", "Add the address of an OpenAPI document", AllIcons.General.Add) {
                override fun actionPerformed(e: AnActionEvent) = addAddress()
            })
            add(object : DumbAwareAction("Remove Address", "Remove the selected address you added", AllIcons.General.Remove) {
                override fun actionPerformed(e: AnActionEvent) = removeAddress()
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabled = (sources.selectedItem as? ApiSource)?.kind == ApiSource.Kind.URL
                }
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            })
        }
        val top = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = dev.tendril.ui.Chrome.topRow()
            add(
                toolbarOf(
                    "TendrilApiDocs", this@OpenApiPanel,
                    object : DumbAwareAction("Reload", "Fetch the document again", AllIcons.Actions.Refresh) {
                        override fun actionPerformed(e: AnActionEvent) = refresh()
                    },
                    object : DumbAwareAction("Expand All", "Open every tag", AllIcons.Actions.Expandall) {
                        override fun actionPerformed(e: AnActionEvent) = setTagsExpanded(true)
                        override fun update(e: AnActionEvent) { e.presentation.isEnabled = root.childCount > 0 }
                        override fun getActionUpdateThread() = ActionUpdateThread.EDT
                    },
                    object : DumbAwareAction("Collapse All", "Close every tag", AllIcons.Actions.Collapseall) {
                        override fun actionPerformed(e: AnActionEvent) = setTagsExpanded(false)
                        override fun update(e: AnActionEvent) { e.presentation.isEnabled = root.childCount > 0 }
                        override fun getActionUpdateThread() = ActionUpdateThread.EDT
                    },
                ),
                BorderLayout.WEST,
            )
            add(JPanel(java.awt.GridLayout(1, 2, JBUI.scale(6), 0)).apply {
                isOpaque = false
                add(sources)
                add(search)
            }, BorderLayout.CENTER)
            add(toolbarOf("TendrilApiDocsAddresses", this@OpenApiPanel, addresses), BorderLayout.EAST)
        }

        // a tag the user closes stays closed when the list is built again (a new filter, a reload)
        tree.addTreeExpansionListener(object : javax.swing.event.TreeExpansionListener {
            override fun treeExpanded(event: javax.swing.event.TreeExpansionEvent) = remember(event, expanded = true)
            override fun treeCollapsed(event: javax.swing.event.TreeExpansionEvent) = remember(event, expanded = false)
        })

        // side by side when there is room, one above the other in a narrow window
        val splitter = object : JBSplitter(false, "tendril.apiDocs.split", 0.45f) {
            override fun doLayout() {
                val vertical = width < JBUI.scale(NARROW)
                if (orientation != vertical) orientation = vertical
                super.doLayout()
            }
        }.apply {
            firstComponent = ScrollPaneFactory.createScrollPane(tree, true)
            secondComponent = detailScroll
        }
        add(top, BorderLayout.NORTH)
        loading.add(splitter, BorderLayout.CENTER)
        add(loading, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        showEmpty("Loading…")
    }

    override fun dispose() = stopLoading()

    /** Finds the sources again and reloads the selected one. */
    fun refresh() {
        readInBackground(project, this, { OpenApiSources.discover(project) }) { found ->
            updatingSources = true
            try {
                val previous = (sources.selectedItem as? ApiSource)?.key ?: props.getValue(SOURCE_KEY)
                sources.removeAllItems()
                found.forEach(sources::addItem)
                sources.selectedItem = found.firstOrNull { it.key == previous } ?: found.firstOrNull()
            } finally {
                updatingSources = false
            }
            (sources.selectedItem as? ApiSource)?.let(::load)
        }
    }

    private fun load(source: ApiSource) {
        val mine = ++generation
        startLoading("Loading ${source.label.substringBefore("  ")}")
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = OpenApiSources.load(project, source)
            ApplicationManager.getApplication().invokeLater({
                if (mine == generation && !Disposer.isDisposed(this)) { stopLoading(); show(result) }
            }, ModalityState.any())
        }
    }

    private fun startLoading(text: String) {
        loadingTicker?.stop()
        val started = System.currentTimeMillis()
        loading.setLoadingText(text)
        loading.startLoading()
        loadingTicker = javax.swing.Timer(1000) {
            loading.setLoadingText("$text   ${(System.currentTimeMillis() - started) / 1000} s")
        }.apply { start() }
    }

    private fun stopLoading() {
        loadingTicker?.stop()
        loadingTicker = null
        loading.stopLoading()
    }

    internal fun show(result: LoadedDoc) {
        loaded = result
        onCount(result.doc?.operations?.size ?: 0)
        rebuild()
        val doc = result.doc
        // the status line only warns: the document is an old copy, or did not load. It shows the first sentence of
        // the reason; the whole of it (with what to check) is in its tooltip
        val reason = result.error ?: "Nothing loaded"
        status.text = when {
            doc == null -> firstSentence(reason)
            result.cachedAt != null -> "Last copy from " +
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(result.cachedAt)) + ": ${firstSentence(reason)}"
            else -> ""
        }
        status.toolTipText = if (doc == null || result.cachedAt != null) reason else null
        status.foreground = JBColor.ORANGE
        status.isVisible = status.text.isNotEmpty()
        sources.toolTipText = clientsTooltip(result.source) ?: doc?.let {
            "${it.title} ${it.version}, ${it.operations.size} operations, ${result.source.url ?: result.source.file?.presentableUrl.orEmpty()}"
        }
    }

    private fun rebuild() {
        val doc = loaded?.doc
        root.removeAllChildren()
        val empty = tree.emptyText
        empty.clear()
        if (doc == null) {
            // short, so it fits a narrow window; why it failed is in the status line below
            if (loaded == null) empty.appendText("Loading…")
            else {
                empty.appendText("No API document")
                empty.appendLine("Start the application, or add an address", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
                empty.appendLine("Try again", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { refresh() }
                empty.appendText("   ", SimpleTextAttributes.REGULAR_ATTRIBUTES)
                empty.appendText("Add address…", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { addAddress() }
            }
            treeModel.reload()
            showEmpty("")
            detailScroll.isVisible = false // nothing to show details of: the message gets the whole window
            detailScroll.parent?.revalidate()
            return
        }
        if (!detailScroll.isVisible) {
            detailScroll.isVisible = true
            detailScroll.parent?.revalidate()
        }
        val q = search.text.trim().lowercase()
        val shown = doc.operations.filter { op ->
            q.isEmpty() || "${op.method} ${op.path} ${op.tags.joinToString(" ")} ${op.summary.orEmpty()} ${op.operationId.orEmpty()}".lowercase().contains(q)
        }
        if (shown.isEmpty()) {
            empty.appendText(if (doc.operations.isEmpty()) "The document has no operations" else "Nothing matches \"${search.text.trim()}\"")
        }
        renderer.painter.font = tree.font
        renderer.painter.badgeWidth = renderer.painter.badgeColumn(doc.operations.map { it.method } + "DELETE")
        renderer.painter.primaryColumn = minOf(JBUI.scale(360), shown.maxOfOrNull { renderer.painter.measure(Palette.path(it.path)) } ?: 0)

        val byTag = linkedMapOf<String, MutableList<ApiOperation>>()
        for (op in shown) byTag.getOrPut(op.tags.firstOrNull() ?: "default") { mutableListOf() } += op
        for ((tag, ops) in byTag) {
            val node = DefaultMutableTreeNode(TagNode(tag))
            ops.forEach { node.add(DefaultMutableTreeNode(it)) }
            root.add(node)
        }
        rebuilding = true
        try {
            treeModel.reload()
            // while filtering every match is shown; otherwise the tags the user closed stay closed
            for (i in 0 until root.childCount) {
                val tag = root.getChildAt(i) as DefaultMutableTreeNode
                if (q.isNotEmpty() || (tag.userObject as TagNode).name !in collapsedTags) tree.expandPath(TreePath(tag.path))
            }
        } finally {
            rebuilding = false
        }
        showEmpty("Select an operation")
    }

    private fun remember(event: javax.swing.event.TreeExpansionEvent, expanded: Boolean) {
        if (rebuilding || search.text.isNotBlank()) return
        val tag = ((event.path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? TagNode)?.name ?: return
        if (expanded) collapsedTags -= tag else collapsedTags += tag
    }

    /** Expand All / Collapse All: every tag at once. */
    private fun setTagsExpanded(expanded: Boolean) {
        for (i in 0 until root.childCount) {
            val path = TreePath((root.getChildAt(i) as DefaultMutableTreeNode).path)
            if (expanded) tree.expandPath(path) else tree.collapsePath(path)
        }
    }

    private class TagNode(val name: String)

    /** "localhost:8080 refused the connection. Is the application running? …" → its first sentence, at most 100 characters. */
    private fun firstSentence(text: String): String {
        val end = Regex("[.?!](\\s|$)").find(text)?.range?.first
        val sentence = if (end != null) text.substring(0, end) else text
        return if (sentence.length > 100) sentence.take(99).trimEnd() + "…" else sentence
    }

    private fun bindRow(p: RowPainter, item: Any?) {
        when (item) {
            is ApiOperation -> {
                p.badge = item.method
                p.badgeColor = Palette.method(item.method)
                p.primary = Palette.path(item.path).let { if (item.deprecated) it.map { f -> Fragment(f.text, Palette.MUTED) } else it }
                p.secondary = listOf(Fragment(item.summary ?: item.operationId.orEmpty(), Palette.MUTED))
            }
            is TagNode -> {
                p.icon = AllIcons.Nodes.Folder
                p.primary = listOf(Fragment(item.name, bold = true))
            }
        }
    }

    private fun selected(): ApiOperation? =
        (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ApiOperation

    /** The selected operations, a selected tag standing for all of its operations, in the document's order. */
    internal fun selectedOperations(): List<ApiOperation> {
        val chosen = tree.selectionPaths.orEmpty().mapNotNull { it.lastPathComponent as? DefaultMutableTreeNode }.flatMap { node ->
            when (node.userObject) {
                is ApiOperation -> listOf(node.userObject as ApiOperation)
                is TagNode -> (0 until node.childCount).mapNotNull { (node.getChildAt(it) as DefaultMutableTreeNode).userObject as? ApiOperation }
                else -> emptyList()
            }
        }.toSet()
        return loaded?.doc?.operations?.filter { it in chosen }.orEmpty()
    }

    /** Opens the Generate Feign Client dialog for [operations] and writes what it decides. */
    private fun generateClient(operations: List<ApiOperation>) {
        val result = loaded ?: return
        val doc = result.doc ?: return
        if (operations.isEmpty()) return
        val dialog = GenerateFeignClientDialog(project, doc, result.source, operations)
        if (dialog.showAndGet()) dialog.generate()
    }

    private fun showDetail() {
        val op = selected()
        val doc = loaded?.doc
        if (op == null || doc == null) return showEmpty("Select an operation")
        title.clear()
        title.append("${op.method}  ", SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, Palette.method(op.method)))
        title.append(op.path, SimpleTextAttributes(if (op.deprecated) SimpleTextAttributes.STYLE_BOLD or SimpleTextAttributes.STYLE_STRIKEOUT else SimpleTextAttributes.STYLE_BOLD, null))
        if (op.deprecated) title.append("  deprecated", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        facts.clear()
        val summary = op.summary?.takeIf { it.isNotBlank() }
        summary?.let { facts.append(it, SimpleTextAttributes.REGULAR_ATTRIBUTES) }
        val meta = listOfNotNull(op.tags.takeIf { it.isNotEmpty() }?.joinToString(", "), op.operationId)
        if (meta.isNotEmpty()) facts.append((if (summary == null) "" else "   ·   ") + meta.joinToString("   ·   "), SimpleTextAttributes.GRAYED_ATTRIBUTES)
        facts.isVisible = summary != null || meta.isNotEmpty()
        actions.isVisible = true
        detail.text = OpenApiHtml.page(doc, op)
        detail.caretPosition = 0
    }

    private fun showEmpty(text: String) {
        title.clear()
        title.append(text, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        facts.clear()
        facts.isVisible = false
        actions.isVisible = false
        detail.text = "<html><body></body></html>"
    }

    private fun send(op: ApiOperation) {
        val result = loaded ?: return
        val doc = result.doc ?: return
        host.sendRequest(OpenApiRequests.http(result.source, doc, op))
    }

    private fun copyHttp(op: ApiOperation) {
        val result = loaded ?: return
        val doc = result.doc ?: return
        CopyPasteManager.getInstance().setContents(StringSelection(OpenApiRequests.http(result.source, doc, op)))
        notify("Request copied to the clipboard", NotificationType.INFORMATION)
    }

    private fun goToSource(op: ApiOperation) {
        val result = loaded ?: return
        val doc = result.doc ?: return
        readInBackground(project, this, {
            OpenApiRequests.targets(project, result.source, doc, op).map { SmartPointerManager.createPointer(it) to label(it) }
        }) { targets ->
            when (targets.size) {
                0 -> notify(
                    if (result.source.kind == ApiSource.Kind.FEIGN) "No Feign call of ${result.source.clients.joinToString(", ")} calls ${op.method} ${op.path}"
                    else "No controller method in the project serves ${op.method} ${op.path}",
                    NotificationType.INFORMATION,
                )
                1 -> open(targets.single().first)
                else -> JBPopupFactory.getInstance()
                    .createPopupChooserBuilder(targets)
                    .setTitle("${op.method} ${op.path}")
                    .setRenderer(SimpleListCellRenderer.create { label, value, _ -> label.text = value?.second ?: "" })
                    .setItemChosenCallback { open(it.first) }
                    .createPopup().showInFocusCenter()
            }
        }
    }

    /** For a Feign address that several clients call: their names, which the combo's label shortens to `first +N`. */
    private fun clientsTooltip(source: ApiSource?): String? = source?.clients?.takeIf { it.size > 1 }?.let { names ->
        "<html>${names.size} clients call ${com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(source.baseUrl.orEmpty())}:<br>" +
            names.joinToString("<br>") { com.intellij.openapi.util.text.StringUtil.escapeXmlEntities(it) } + "</html>"
    }

    private fun label(element: PsiElement): String {
        val method = element as? com.intellij.psi.PsiMethod ?: return element.toString()
        return "${method.containingClass?.name}.${method.name}"
    }

    private fun open(pointer: SmartPsiElementPointer<PsiElement>) {
        readInBackground(project, this, { descriptorOf(pointer.element) }) { it?.navigate(true) }
    }

    private fun contextMenu(): ActionGroup {
        fun action(text: String, run: (ApiOperation) -> Unit) = object : AnAction(text) {
            override fun actionPerformed(e: AnActionEvent) { selected()?.let(run) }
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = selected() != null }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        val generate = object : AnAction("Generate Feign Client…") {
            override fun actionPerformed(e: AnActionEvent) = generateClient(selectedOperations())
            override fun update(e: AnActionEvent) {
                val count = selectedOperations().size
                e.presentation.isEnabled = count > 0
                e.presentation.text = if (count > 1) "Generate Feign Client for $count Operations…" else "Generate Feign Client…"
            }
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
        }
        return DefaultActionGroup(
            action("Send Request", ::send),
            Separator.create(),
            action("Go to Source", ::goToSource),
            action("Copy as .http Request", ::copyHttp),
            Separator.create(),
            generate,
        )
    }

    private fun addAddress() {
        val url = Messages.showInputDialog(
            project, "Address of an OpenAPI 3 document (JSON or YAML), such as http://localhost:8081/v3/api-docs",
            "Add API Docs Address", null, "http://localhost:8081/v3/api-docs", null,
        )?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return
        val settings = TendrilSettings.getInstance(project)
        if (url !in settings.state.apiDocsUrls) settings.state.apiDocsUrls.add(url)
        props.setValue(SOURCE_KEY, url)
        sources.selectedItem = null
        refresh()
    }

    private fun removeAddress() {
        val source = sources.selectedItem as? ApiSource ?: return
        if (source.kind != ApiSource.Kind.URL) return
        TendrilSettings.getInstance(project).state.apiDocsUrls.remove(source.url)
        props.unsetValue(SOURCE_KEY)
        sources.selectedItem = null
        refresh()
    }

    private fun notify(text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("Tendril")?.createNotification(text, type)?.notify(project)
    }

    private companion object {
        const val SOURCE_KEY = "tendril.apiDocs.source"

        /** Below this width the list and the details stack. */
        const val NARROW = 640
    }
}
