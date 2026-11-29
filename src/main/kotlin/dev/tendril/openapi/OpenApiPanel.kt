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
        border = JBUI.Borders.empty(6, 10)
        background = UIUtil.getPanelBackground()
    }
    private val status = JBLabel().apply {
        foreground = JBColor.GRAY
        font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
        border = dev.tendril.ui.Chrome.statusLine()
    }
    private var loaded: LoadedDoc? = null
    private var updatingSources = false
    private var generation = 0

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        tree.cellRenderer = renderer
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

        val top = JPanel(BorderLayout()).apply {
            border = dev.tendril.ui.Chrome.topRow(5, 8)
            add(
                toolbarOf(
                    "TendrilApiDocs", this@OpenApiPanel,
                    object : DumbAwareAction("Reload", "Fetch the document again", AllIcons.Actions.Refresh) {
                        override fun actionPerformed(e: AnActionEvent) = refresh()
                    },
                    object : DumbAwareAction("Add Address…", "Add the address of an OpenAPI document", AllIcons.General.Add) {
                        override fun actionPerformed(e: AnActionEvent) = addAddress()
                    },
                    object : DumbAwareAction("Remove Address", "Remove the selected address you added", AllIcons.General.Remove) {
                        override fun actionPerformed(e: AnActionEvent) = removeAddress()
                        override fun update(e: AnActionEvent) {
                            e.presentation.isEnabled = (sources.selectedItem as? ApiSource)?.kind == ApiSource.Kind.URL
                        }
                        override fun getActionUpdateThread() = ActionUpdateThread.EDT
                    },
                ),
                BorderLayout.WEST,
            )
            add(sources, BorderLayout.CENTER)
            add(search, BorderLayout.SOUTH)
        }

        val detailPanel = JPanel(BorderLayout()).apply {
            add(
                JPanel(BorderLayout()).apply {
                    border = dev.tendril.ui.Chrome.topRow(2, 4)
                    add(
                        toolbarOf(
                            "TendrilApiDocsDetail", this,
                            object : DumbAwareAction("Send Request", "Open the operation as a .http request", AllIcons.Actions.Execute) {
                                override fun actionPerformed(e: AnActionEvent) { selected()?.let(::send) }
                                override fun update(e: AnActionEvent) { e.presentation.isEnabled = selected() != null }
                                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                            },
                            object : DumbAwareAction("Go to Source", "The controller method or Feign call of the operation", AllIcons.Actions.EditSource) {
                                override fun actionPerformed(e: AnActionEvent) { selected()?.let(::goToSource) }
                                override fun update(e: AnActionEvent) { e.presentation.isEnabled = selected() != null }
                                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                            },
                        ),
                        BorderLayout.WEST,
                    )
                },
                BorderLayout.NORTH,
            )
            add(ScrollPaneFactory.createScrollPane(detail, true), BorderLayout.CENTER)
        }

        val splitter = JBSplitter(false, "tendril.apiDocs.split", 0.45f).apply {
            firstComponent = ScrollPaneFactory.createScrollPane(tree, true)
            secondComponent = detailPanel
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
        status.text = "Loading ${source.url ?: source.label}…"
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

    private fun show(result: LoadedDoc) {
        loaded = result
        onCount(result.doc?.operations?.size ?: 0)
        rebuild()
        val doc = result.doc
        status.text = when {
            doc == null -> result.error ?: "Nothing loaded"
            result.cachedAt != null ->
                "${doc.title} ${doc.version}   ${doc.operations.size} operations   Last copy from " +
                    DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(result.cachedAt)) + ": ${result.error}"
            else -> "${doc.title} ${doc.version}   ${doc.operations.size} operations   ${result.source.url ?: result.source.file?.presentableUrl.orEmpty()}"
        }
        status.foreground = if (doc == null || result.cachedAt != null) JBColor.ORANGE else JBColor.GRAY
    }

    private fun rebuild() {
        val doc = loaded?.doc
        root.removeAllChildren()
        val empty = tree.emptyText
        empty.clear()
        if (doc == null) {
            empty.appendText(loaded?.error ?: "Loading…")
            loaded?.let {
                empty.appendLine("Start the application, or add the address of a document", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
                empty.appendLine("Try again", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { refresh() }
            }
            treeModel.reload()
            showEmpty("")
            return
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
            val node = DefaultMutableTreeNode(TagNode(tag, ops.size))
            ops.forEach { node.add(DefaultMutableTreeNode(it)) }
            root.add(node)
        }
        treeModel.reload()
        TreeUtil.expandAll(tree)
        showEmpty("Select an operation")
    }

    private class TagNode(val name: String, val count: Int)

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
                p.secondary = listOf(Fragment("${item.count} operations", Palette.MUTED))
            }
        }
    }

    private fun selected(): ApiOperation? =
        (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ApiOperation

    private fun showDetail() {
        val op = selected()
        val doc = loaded?.doc
        if (op == null || doc == null) return showEmpty("Select an operation")
        detail.text = OpenApiHtml.page(doc, op)
        detail.caretPosition = 0
    }

    private fun showEmpty(text: String) {
        detail.text = "<html><body><p><font color='gray'>$text</font></p></body></html>"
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
        return DefaultActionGroup(
            action("Send Request", ::send),
            Separator.create(),
            action("Go to Source", ::goToSource),
            action("Copy as .http Request", ::copyHttp),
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
    }
}
