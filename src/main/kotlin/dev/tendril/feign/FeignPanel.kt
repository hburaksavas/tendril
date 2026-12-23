package dev.tendril.feign

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.*
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.pom.Navigatable
import com.intellij.ui.*
import com.intellij.ui.components.JBLabel
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.tendril.descriptorOf
import dev.tendril.readInBackground
import dev.tendril.config.TendrilSettings
import dev.tendril.endpoints.EndpointRequests
import dev.tendril.endpoints.toolbarOf
import dev.tendril.http.RequestHost
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterTreeRenderer
import dev.tendril.ui.RowPainter
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

private class ClientNode(val info: FeignClientInfo)
private class CallNode(val info: FeignClientInfo, val call: FeignCall)

/** Outgoing calls: every `@FeignClient` with the address it resolves to for the chosen profile. */
internal class FeignPanel(
    private val project: Project,
    private val host: RequestHost,
    private val onCount: (Int) -> Unit,
) : JPanel(BorderLayout()), Disposable {
    private val root = DefaultMutableTreeNode()
    private val treeModel = DefaultTreeModel(root)
    private val tree = Tree(treeModel)
    private val search = SearchTextField()
    private val status = JBLabel().apply {
        foreground = JBColor.GRAY
        font = UIUtil.getLabelFont(UIUtil.FontSize.SMALL)
        border = dev.tendril.ui.Chrome.statusLine()
        isVisible = false
    }
    private val renderer = PainterTreeRenderer(::bindRow)
    private var all: List<FeignClientInfo> = emptyList()

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        renderer.install(tree)
        tree.rowHeight = 0
        search.textEditor.emptyText.text = "Filter by client, address or path"
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!javax.swing.SwingUtilities.isLeftMouseButton(e)) return
                val target = addressLinkAt(e.point)
                if (target != null && e.clickCount == 1) setAddress(target)
                else if (target == null && e.clickCount == 2) navigate()
            }
        })
        tree.addMouseMotionListener(object : java.awt.event.MouseMotionAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                tree.cursor = if (addressLinkAt(e.point) != null) java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                    else java.awt.Cursor.getDefaultCursor()
            }
        })
        tree.addKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                val info = (selected() as? ClientNode)?.info ?: return
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER && info.resolution.url == null) {
                    e.consume()
                    setAddress(info)
                }
            }
        })
        PopupHandler.installPopupMenu(tree, contextMenu(), "TendrilFeignPopup")
        search.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = applyFilter()
            override fun removeUpdate(e: DocumentEvent) = applyFilter()
            override fun changedUpdate(e: DocumentEvent) = applyFilter()
        })
        // the profile is chosen in the status bar, for every window at once
        project.messageBus.connect(this).subscribe(dev.tendril.config.SpringProfile.TOPIC, dev.tendril.config.SpringProfile.Listener { refresh() })

        val left = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
            isOpaque = false
            add(
                toolbarOf(
                    "TendrilFeign", this@FeignPanel,
                    object : AnAction("Refresh", "Scan the project again", AllIcons.Actions.Refresh), DumbAware {
                        override fun actionPerformed(e: AnActionEvent) = refresh()
                    },
                ),
            )
        }
        val more = DefaultActionGroup("More", true).apply {
            templatePresentation.icon = AllIcons.Actions.More
            add(object : AnAction(
                "Write http-client.env.json",
                "Write the address of every client, per profile, to an HTTP client environment file",
                AllIcons.Actions.MenuSaveall,
            ), DumbAware {
                override fun actionPerformed(e: AnActionEvent) = generateEnvFile()
            })
        }
        more.add(object : AnAction(
            "Generate Client URLs…",
            "Give the clients of each service name one url, kept under one key in the configuration files",
            null,
        ) {
            override fun actionPerformed(e: AnActionEvent) = GenerateClientUrls.start(project) { refresh() }
        })
        more.add(object : AnAction(
            "Check Contracts",
            "Compare every method with the endpoint it calls: path, parameters and JSON fields",
            null,
        ) {
            override fun actionPerformed(e: AnActionEvent) = dev.tendril.contracts.CheckFeignContracts.start(project)
        })
        val top = JPanel(BorderLayout()).apply {
            border = dev.tendril.ui.Chrome.topRow()
            add(left, BorderLayout.WEST)
            add(search, BorderLayout.CENTER)
            add(toolbarOf("TendrilFeignMore", this@FeignPanel, more), BorderLayout.EAST)
        }
        add(top, BorderLayout.NORTH)
        add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
    }

    override fun dispose() {}

    private var refreshVersion = 0L

    fun refresh() {
        val version = ++refreshVersion
        ReadAction.nonBlocking<List<FeignClientInfo>> {
            val profile = FeignResolver.selectedProfile(project)
            FeignScanner.cached(project).map { FeignResolver.resolve(project, it, profile) }
        }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.any()) { infos -> if (version == refreshVersion) show(infos) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    fun show(infos: List<FeignClientInfo>) {
        all = infos
        onCount(infos.sumOf { it.def.calls.size })
        applyFilter()
    }

    private fun applyFilter() {
        val q = search.text.trim().lowercase()
        val empty = tree.emptyText
        empty.clear()
        if (all.isEmpty()) {
            empty.appendText("No Feign clients found")
            empty.appendLine("Interfaces annotated with @FeignClient are listed here.")
            empty.appendLine("Scan again", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { refresh() }
        } else {
            empty.appendText("Nothing matches \"${search.text.trim()}\"")
            empty.appendLine("Clear the filter", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { search.text = "" }
        }

        val calls = all.flatMap { it.def.calls }
        renderer.painter.font = tree.font
        renderer.painter.badgeWidth = renderer.painter.badgeColumn(calls.map { it.httpMethod } + "DELETE")
        renderer.painter.primaryColumn = minOf(
            JBUI.scale(380),
            all.flatMap { i -> i.def.calls.map { renderer.painter.measure(Palette.path(FeignRequests.path(i, it))) } }.maxOrNull() ?: 0,
        )

        root.removeAllChildren()
        for (info in all) {
            val calls = info.def.calls.filter { c ->
                q.isEmpty() || listOf(info.name, info.def.className, info.resolution.url.orEmpty(), c.subPath, c.methodName, c.httpMethod)
                    .any { it.lowercase().contains(q) }
            }
            if (calls.isEmpty() && q.isNotEmpty()) continue
            val node = DefaultMutableTreeNode(ClientNode(info))
            calls.forEach { node.add(DefaultMutableTreeNode(CallNode(info, it))) }
            root.add(node)
        }
        treeModel.reload()
        TreeUtil.expandAll(tree)

        // the status line only speaks when something needs doing, or while a filter hides calls
        val unresolved = all.count { it.resolution.url == null }
        val shownCalls = (0 until root.childCount).sumOf { root.getChildAt(it).childCount }
        status.text = listOfNotNull(
            "$shownCalls of ${calls.size} calls".takeIf { shownCalls != calls.size },
            (if (unresolved == 1) "1 client without an address" else "$unresolved clients without an address").takeIf { unresolved > 0 },
        ).joinToString("   ")
        status.isVisible = status.text.isNotEmpty()
    }

    private fun bindRow(p: RowPainter, item: Any?) {
        when (item) {
            is ClientNode -> {
                val info = item.info
                p.icon = AllIcons.Nodes.Interface
                val url = info.resolution.url
                val name = info.name.takeIf { it.isNotBlank() && !it.contains("\${") } ?: info.def.className
                p.primary = listOf(Fragment(name, bold = true))
                p.secondaryFirst = url == null // the missing address and its link matter more than the whole name
                p.secondary = if (url != null) listOf(Fragment(displayPath(url))) else listOf(
                    Fragment("No address   ", Palette.FAILED, bold = true),
                    Fragment(SET_ADDRESS, JBColor.namedColor("Link.activeForeground", JBColor.BLUE)),
                )
            }
            is CallNode -> {
                p.badge = item.call.httpMethod
                p.badgeColor = Palette.method(item.call.httpMethod)
                p.primary = Palette.path(displayPath(FeignRequests.path(item.info, item.call)))
                p.secondary = listOf(Fragment(item.call.methodName, Palette.MUTED))
            }
        }
    }

    private fun displayPath(value: String) = PLACEHOLDER.replace(value, "…")

    private fun addressLinkAt(point: java.awt.Point): FeignClientInfo? {
        val path = tree.getPathForLocation(point.x, point.y) ?: return null
        val info = ((path.lastPathComponent as? DefaultMutableTreeNode)?.userObject as? ClientNode)?.info ?: return null
        if (info.resolution.url != null) return null
        val bounds = tree.getPathBounds(path) ?: return null
        val end = bounds.x + bounds.width - JBUI.scale(12)
        val width = tree.getFontMetrics(tree.font).stringWidth(SET_ADDRESS)
        return info.takeIf { point.x in (end - width)..(end + JBUI.scale(4)) }
    }

    private fun selected(): Any? = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject

    private fun navigate() {
        val s = selected()
        readInBackground(project, this, {
            when (s) {
                is CallNode -> descriptorOf(s.call.method.element)
                is ClientNode -> descriptorOf(s.info.def.cls.element)
                else -> null
            }
        }) { target -> target?.navigate(true) }
    }

    private fun contextMenu(): ActionGroup = object : ActionGroup() {
        override fun getActionUpdateThread() = ActionUpdateThread.EDT

        override fun getChildren(e: AnActionEvent?): Array<AnAction> {
            fun action(text: String, run: () -> Unit) = object : AnAction(text) {
                override fun actionPerformed(e: AnActionEvent) = run()
            }
            return when (val s = selected()) {
                is CallNode -> arrayOf(
                    action("Send Request") {
                        readInBackground(project, this@FeignPanel, { FeignRequests.http(s.info, s.call) }) { host.sendRequest(it) }
                    },
                    Separator.create(),
                    action("Go to Source") { navigate() },
                    action("Copy URL") {
                        readInBackground(project, this@FeignPanel, { FeignRequests.url(s.info, s.call) }) { copy("URL", it) }
                    },
                    action("Copy as cURL") {
                        readInBackground(project, this@FeignPanel, { FeignRequests.curl(s.info, s.call) }) { copy("cURL command", it) }
                    },
                    action("Open as .http File") { openHttp(s.info, s.call) },
                    action("Open in Swagger UI of '${s.info.name}'") { openSwagger(s.info, s.call) },
                )
                is ClientNode -> buildList {
                    add(action("Go to Source") { navigate() })
                    s.info.resolution.url?.let { url -> add(action("Copy Address") { copy("Address", url) }) }
                    add(action("Open in Swagger UI of '${s.info.name}'") { openSwagger(s.info, null) })
                    add(Separator.create())
                    add(action("Generate URL for '${s.info.name}'…") {
                        GenerateClientUrls.start(project, s.info.def.cls) { refresh() }
                    })
                    add(action("Check Contract of '${s.info.name}'") {
                        dev.tendril.contracts.CheckFeignContracts.start(project, s.info.def)
                    })
                    add(action("Set Address for '${s.info.name}'…") { setAddress(s.info) })
                    if (TendrilSettings.getInstance(project).state.serviceUrls.containsKey(s.info.name)) {
                        add(action("Clear Address Override") { clearAddress(s.info) })
                    }
                }.toTypedArray()
                else -> AnAction.EMPTY_ARRAY
            }
        }
    }

    private fun openSwagger(info: FeignClientInfo, call: FeignCall?) {
        readInBackground(project, this, { dev.tendril.endpoints.SwaggerLinks.url(project, info, call) }) { url ->
            if (url != null) com.intellij.ide.BrowserUtil.browse(url)
            else notify("'${info.name}' has no address to open. Set one with Set Address.", NotificationType.WARNING)
        }
    }

    private fun setAddress(info: FeignClientInfo) {
        val settings = TendrilSettings.getInstance(project).state
        val value = Messages.showInputDialog(
            project, "Base URL of '${info.name}'. Used when the client has no url of its own.",
            "Set Service Address", null, settings.serviceUrls[info.name] ?: info.resolution.url.orEmpty(), null,
        )?.trim() ?: return
        if (value.isEmpty()) settings.serviceUrls.remove(info.name) else settings.serviceUrls[info.name] = value
        refresh()
    }

    private fun clearAddress(info: FeignClientInfo) {
        TendrilSettings.getInstance(project).state.serviceUrls.remove(info.name)
        refresh()
    }

    private fun copy(what: String, text: String) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
        notify("$what copied to the clipboard", NotificationType.INFORMATION)
    }

    private fun openHttp(info: FeignClientInfo, call: FeignCall) {
        readInBackground(project, this, { FeignRequests.http(info, call) }) {
            EndpointRequests.openHttpScratch(project, FeignRequests.fileName(info, call), it)
        }
    }

    private fun notify(message: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
            ?.createNotification(message, type)?.notify(project)
    }

    /**
     * Profiles that change an address: of a Feign client, or of the application itself (server port or context path).
     * Profiles that only set other keys would show the same addresses as the default, so they are not offered.
     */
    private fun choosableProfiles(defs: List<FeignClientDef>): List<String> {
        val ownDefault = EndpointRequests.baseUrl(project, null, fallback = false)
        return FeignResolver.addressProfiles(project, defs) { EndpointRequests.baseUrl(project, it, fallback = false) != ownDefault }
    }

    /** Writes `http-client.env.json` (address per profile) and, if missing, a private file with token placeholders. */
    private fun generateEnvFile() {
        ReadAction.nonBlocking<Map<String, Map<String, String>>> {
            val defs = FeignScanner.cached(project)
            val result = linkedMapOf<String, Map<String, String>>()
            for (profile in listOf<String?>(null) + choosableProfiles(defs)) {
                val vars = linkedMapOf<String, String>()
                for (def in defs) {
                    val info = FeignResolver.resolve(project, def, profile)
                    info.resolution.url?.let { vars[variableName(info.name.ifBlank { def.className })] = it }
                }
                if (vars.isNotEmpty()) result[profile ?: "default"] = vars
            }
            result
        }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(ModalityState.nonModal()) { environments ->
                if (environments.isEmpty()) {
                    notify("No client address could be resolved, so nothing was written", NotificationType.WARNING)
                    return@finishOnUiThread
                }
                writeEnvFiles(environments)
            }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun writeEnvFiles(environments: Map<String, Map<String, String>>) {
        val base = project.basePath?.let { Path.of(it) } ?: return
        val gson = GsonBuilder().setPrettyPrinting().create()
        val target = base.resolve("http-client.env.json")
        if (Files.exists(target) &&
            Messages.showYesNoDialog(
                project, "http-client.env.json already exists. Replace it?", "Write Environment File", Messages.getQuestionIcon(),
            ) != Messages.YES
        ) return

        val env = JsonObject()
        environments.forEach { (name, vars) -> env.add(name, JsonObject().also { o -> vars.forEach { (k, v) -> o.addProperty(k, v) } }) }
        Files.writeString(target, gson.toJson(env))

        val private = base.resolve("http-client.private.env.json")
        val createdPrivate = !Files.exists(private)
        if (createdPrivate) {
            val tokens = JsonObject()
            environments.keys.forEach { tokens.add(it, JsonObject().also { o -> o.addProperty("token", "") }) }
            Files.writeString(private, gson.toJson(tokens))
        }
        LocalFileSystem.getInstance().refreshNioFiles(listOf(target, private))
        notify(
            "Wrote http-client.env.json" + if (createdPrivate) " and http-client.private.env.json. Add the private file to .gitignore." else "",
            NotificationType.INFORMATION,
        )
    }

    /** `inventory-service` -> `inventoryServiceUrl` */
    private fun variableName(name: String): String =
        name.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }
            .mapIndexed { i, part -> if (i == 0) part.replaceFirstChar { it.lowercase() } else part.replaceFirstChar { it.uppercase() } }
            .joinToString("") + "Url"

    private companion object {
        private const val SET_ADDRESS = "Set address…"
        private val PLACEHOLDER = Regex("""\$\{[^}]*}""")
    }
}

