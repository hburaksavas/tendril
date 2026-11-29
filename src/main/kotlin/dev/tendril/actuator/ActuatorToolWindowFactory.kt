package dev.tendril.actuator

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.icons.AllIcons
import dev.tendril.endpoints.toolbarOf
import com.intellij.openapi.Disposable
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.ui.PopupHandler
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.pom.Navigatable
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.util.ui.JBUI
import com.intellij.ui.JBColor
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import dev.tendril.ui.Fragment
import dev.tendril.ui.Palette
import dev.tendril.ui.PainterTreeRenderer
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.tree.TreeUtil
import dev.tendril.endpoints.EndpointRequests
import dev.tendril.descriptorOf
import dev.tendril.readInBackground
import java.awt.BorderLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * Reads the Actuator endpoints of a running Spring Boot app: what only the running application knows (health,
 * environment, log levels, auto-configuration). Beans and request mappings are in the project's own windows.
 */
class ActuatorToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ActuatorPanel(project)
        Disposer.register(toolWindow.disposable, panel)
        toolWindow.contentManager.addContent(ContentFactory.getInstance().createContent(panel, "", false))
    }
}

/** A row of an actuator tree. [group] rows only carry children. [fqn] makes the row navigable to a class. */
internal data class ActuatorNode(
    val label: String,
    val detail: String = "",
    val color: SimpleTextAttributes? = null,
    val fqn: String? = null,
    /** Identifier used by context-menu actions (e.g. a logger name). */
    val key: String? = null,
    val children: List<ActuatorNode> = emptyList(),
    /** A short state in a coloured chip before the label: a health status, a log level. */
    val badge: String? = null,
    val badgeColor: java.awt.Color? = null,
)

internal class ActuatorPanel(
    private val project: Project,
    private val request: (String, (Result<JsonObject>) -> Unit) -> Unit = ::requestActuator,
) : JPanel(BorderLayout()), Disposable {
    private val url = SearchTextField(false).apply {
        toolTipText = "Actuator base URL (management.endpoints.web.base-path)"
        textEditor.emptyText.text = "Actuator address, for example http://localhost:8080/actuator"
    }

    init {
        // Port / context path come from the config files: resolve them off the EDT and only replace the
        // placeholder address if the user has not typed their own meanwhile.
        readInBackground(project, this, { EndpointRequests.actuatorUrl(project) }) { resolved ->
            if (url.text.isBlank()) url.text = resolved
        }
    }
    private val tabs = dev.tendril.ui.TabStrip(project, this)
    private val views = listOf(
        ActuatorView("Health", "health", ::parseHealth),
        ActuatorView("Env", "env", ::parseEnv),
        ActuatorView("Loggers", "loggers", ::parseLoggers),
        ActuatorView("Conditions", "conditions", ::parseConditions),
    )
    private val loggersView = views.first { it.path == "loggers" }

    init {
        val top = JPanel(BorderLayout()).apply {
            border = dev.tendril.ui.Chrome.topRow()
            add(
                toolbarOf(
                    "TendrilActuator", this@ActuatorPanel,
                    object : AnAction("Refresh", "Read the application again", AllIcons.Actions.Refresh), DumbAware {
                        override fun actionPerformed(e: AnActionEvent) = refreshAll()
                    },
                ),
                BorderLayout.WEST,
            )
            add(url, BorderLayout.CENTER)
        }
        add(top, BorderLayout.NORTH)
        views.forEach { tabs.add(it.title, it.component) }
        add(tabs.component, BorderLayout.CENTER)
        url.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) {
                views.forEach {
                    it.generation++
                    it.loaded = false
                    it.setMessage("Press Enter to load this address")
                }
            }
        })
        url.textEditor.addActionListener { refreshAll() }
        tabs.onSelect { views[tabs.selectedIndex].let { if (!it.loaded) fetch(it) } }
        views.forEach { it.onNavigate = ::navigateToClass }
        loggersView.actions = { node ->
            val name = node.key
            if (name == null) emptyList() else
                (ActuatorLoggers.LEVELS.map { level -> loggerAction("Set $level", name, level) } +
                    loggerAction("Reset (inherit from parent)", name, null))
        }
        views.forEach { it.retry = ::refreshAll }
        views[0].setMessage("Not loaded yet", canRetry = true)
    }

    private var disposed = false

    override fun dispose() { disposed = true }

    fun refreshAll() {
        views.forEach { it.generation++; it.loaded = false }
        fetch(views[tabs.selectedIndex])
    }

    private fun fetch(view: ActuatorView) {
        val base = url.text.trim().trimEnd('/')
        val generation = ++view.generation
        if (base.isEmpty()) {
            view.setMessage("Address unknown", canRetry = true)
            return
        }
        view.setMessage("Loading…")
        ActuatorLoggers.remember(project, base)
        request("$base/${view.path}") { result ->
            if (view.generation == generation && !disposed) {
                view.loaded = true
                result.fold(
                    { view.show(it) },
                    { view.setMessage(describe(it, base), canRetry = true) },
                )
            }
        }
    }

    private fun loggerAction(text: String, logger: String, level: String?): AnAction =
        object : AnAction(text), DumbAware {
            override fun actionPerformed(e: AnActionEvent) = setLogLevel(logger, level)
            override fun getActionUpdateThread() = ActionUpdateThread.BGT
        }

    /** POST /loggers/{name} {"configuredLevel": level}; a null level resets the logger. */
    private fun setLogLevel(logger: String, level: String?) {
        val base = url.text.trim().trimEnd('/')
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = ActuatorLoggers.setLevel(base, logger, level)
            ApplicationManager.getApplication().invokeLater({
                result.onSuccess { if (base == url.text.trim().trimEnd('/')) fetch(loggersView) }.onFailure {
                    NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
                        ?.createNotification(
                            "Could not change the level of $logger: ${it.message}. " +
                                "The loggers endpoint must be exposed and writable.",
                            NotificationType.WARNING,
                        )?.notify(project)
                }
            }, ModalityState.any())
        }
    }

    private fun describe(error: Throwable, base: String): String = when {
        error is HttpStatus && error.code == 404 -> "Endpoint not exposed"
        error is HttpStatus -> "HTTP ${error.code}"
        error is IllegalArgumentException -> "Invalid address"
        base.isBlank() -> "Address unknown"
        else -> "Application not running"
    }

    private fun navigateToClass(fqn: String) {
        val clean = fqn.substringBefore("$$").replace('$', '.')
        readInBackground(project, this, {
            descriptorOf(JavaPsiFacade.getInstance(project).findClass(clean, GlobalSearchScope.allScope(project)))
        }) { target -> target?.navigate(true) }
    }

}

private class HttpStatus(val code: Int) : RuntimeException("HTTP $code")

private fun requestActuator(address: String, complete: (Result<JsonObject>) -> Unit) {
    ApplicationManager.getApplication().executeOnPooledThread {
        val result = runCatching { getActuator(address) }
        ApplicationManager.getApplication().invokeLater({ complete(result) }, ModalityState.any())
    }
}

private fun getActuator(address: String): JsonObject {
    val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    val request = HttpRequest.newBuilder(URI.create(address))
        .timeout(Duration.ofSeconds(15))
        .header("Accept", "application/vnd.spring-boot.actuator.v3+json, application/json")
        .GET().build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    // /health answers 503 when DOWN but still carries the JSON we want to show
    if (response.statusCode() != 200 && response.statusCode() != 503) throw HttpStatus(response.statusCode())
    return JsonParser.parseString(response.body()).asJsonObject
}

private class ActuatorView(
    val title: String,
    val path: String,
    private val parse: (JsonObject) -> List<ActuatorNode>,
) {
    var generation = 0L
    var loaded = false
    var onNavigate: (String) -> Unit = {}

    /** Context-menu actions for the selected row; empty means no menu. */
    var actions: (ActuatorNode) -> List<AnAction> = { emptyList() }

    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model)
    private val search = SearchTextField()
    private var nodes: List<ActuatorNode> = emptyList()
    private val renderer = PainterTreeRenderer { p, item ->
        val n = item as? ActuatorNode ?: return@PainterTreeRenderer
        p.badge = n.badge
        p.badgeColor = n.badgeColor ?: Palette.OTHER
        p.primary = listOf(Fragment(n.label, n.color?.fgColor, bold = ((n.color?.style ?: 0) and SimpleTextAttributes.STYLE_BOLD) != 0 || n.children.isNotEmpty() && n.badge == null))
        p.secondary = if (n.detail.isEmpty()) emptyList() else listOf(Fragment(n.detail, Palette.MUTED))
    }
    val component = JPanel(BorderLayout())

    init {
        tree.isRootVisible = false
        tree.showsRootHandles = true
        renderer.install(tree)
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount != 2) return
                val n = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ActuatorNode
                n?.fqn?.let(onNavigate)
            }
        })
        PopupHandler.installPopupMenu(
            tree,
            object : ActionGroup() {
                override fun getChildren(e: AnActionEvent?): Array<AnAction> {
                    val n = (tree.lastSelectedPathComponent as? DefaultMutableTreeNode)?.userObject as? ActuatorNode
                    return if (n == null) AnAction.EMPTY_ARRAY else actions(n).toTypedArray()
                }

                override fun getActionUpdateThread() = ActionUpdateThread.EDT
            },
            "TendrilActuatorPopup",
        )
        search.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent) = rebuild()
            override fun removeUpdate(e: DocumentEvent) = rebuild()
            override fun changedUpdate(e: DocumentEvent) = rebuild()
        })
        if (path != "health") component.add(JPanel(BorderLayout()).apply { border = dev.tendril.ui.Chrome.topRow(); add(search) }, BorderLayout.NORTH)
        component.add(ScrollPaneFactory.createScrollPane(tree, true), BorderLayout.CENTER)
    }

    /** What to do when the user asks to try again from the empty text; set by the panel. */
    var retry: () -> Unit = {}

    fun setMessage(text: String, canRetry: Boolean = false) {
        nodes = emptyList()
        tree.emptyText.clear()
        tree.emptyText.appendText(text)
        if (canRetry) tree.emptyText.appendLine("Try again", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) { retry() }
        rebuild()
    }

    fun show(json: JsonObject) {
        nodes = parse(json)
        measureColumns()
        tree.emptyText.text = "Nothing matches"
        rebuild()
    }

    /** The same columns as the other windows: one chip width and one label width per view, set when the data changes. */
    private fun measureColumns() {
        val all = generateSequence(nodes) { level -> level.flatMap { it.children }.takeIf { it.isNotEmpty() } }.flatten().toList()
        renderer.painter.font = tree.font
        renderer.painter.badgeWidth = all.mapNotNull { it.badge }.takeIf { it.isNotEmpty() }?.let { renderer.painter.badgeColumn(it) } ?: 0
        renderer.painter.primaryColumn = minOf(
            JBUI.scale(320), all.filter { it.detail.isNotEmpty() }.maxOfOrNull { renderer.painter.measure(listOf(Fragment(it.label))) } ?: 0,
        )
    }

    private fun rebuild() {
        val q = search.text.trim().lowercase()
        root.removeAllChildren()
        for (n in nodes) filtered(n, q)?.let { root.add(it) }
        model.reload()
        if (q.isNotEmpty() || path == "health") TreeUtil.expandAll(tree)
    }

    /** Keeps a node when it (or any descendant) matches; a matching group keeps all its children. */
    private fun filtered(n: ActuatorNode, q: String): DefaultMutableTreeNode? {
        val self = q.isEmpty() || "${n.label} ${n.detail}".lowercase().contains(q)
        val node = DefaultMutableTreeNode(n)
        if (n.children.isEmpty()) return if (self) node else null
        val kids = n.children.mapNotNull { filtered(it, if (self) "" else q) }
        if (kids.isEmpty() && !self) return null
        kids.forEach { node.add(it) }
        return node
    }
}

// ---- parsers -------------------------------------------------------------------------------------------------

private val UP = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0x2E7D32, 0x6AAB73))
private val DOWN = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xC62828, 0xF28B82))
private val OTHER = SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, JBColor(0xB26A00, 0xE0A44D))

private fun JsonElement?.obj(): JsonObject? = this?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.str(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString

private fun parseHealth(json: JsonObject): List<ActuatorNode> {
    fun node(name: String, o: JsonObject): ActuatorNode {
        val status = o.str("status") ?: "UNKNOWN"
        val color = when (status) { "UP" -> UP; "DOWN", "OUT_OF_SERVICE" -> DOWN; else -> OTHER }
        val kids = mutableListOf<ActuatorNode>()
        o.get("components").obj()?.entrySet()?.forEach { (k, v) -> v.obj()?.let { kids += node(k, it) } }
        o.get("details").obj()?.entrySet()?.forEach { (k, v) ->
            if (v.isJsonObject) v.obj()?.let { kids += node(k, it) }
            else kids += ActuatorNode(k, v.toString().trim('"'))
        }
        return ActuatorNode(name, badge = status, badgeColor = color.fgColor, children = kids)
    }
    return listOf(node("application", json))
}

private fun parseEnv(json: JsonObject): List<ActuatorNode> {
    val out = mutableListOf<ActuatorNode>()
    val profiles = json.get("activeProfiles")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString }.orEmpty()
    out += ActuatorNode("Active profiles", profiles.joinToString(", ").ifEmpty { "(default)" })
    json.get("propertySources")?.takeIf { it.isJsonArray }?.asJsonArray?.forEach { src ->
        val o = src.obj() ?: return@forEach
        val props = o.get("properties").obj()?.entrySet().orEmpty().sortedBy { it.key }.map { (k, v) ->
            val value = v.obj()?.get("value")?.let { if (it.isJsonPrimitive) it.asString else it.toString() }.orEmpty()
            ActuatorNode(k, value)
        }
        out += ActuatorNode(o.str("name").orEmpty(), children = props)
    }
    return out
}


private fun parseLoggers(json: JsonObject): List<ActuatorNode> {
    val loggers = json.get("loggers").obj() ?: return emptyList()
    return loggers.entrySet().sortedWith(compareBy({ it.key != "ROOT" }, { it.key })).map { (name, v) ->
        val o = v.obj()
        val effective = o?.str("effectiveLevel") ?: "?"
        val configured = o?.str("configuredLevel")
        val color = when (effective) {
            "TRACE", "DEBUG" -> OTHER.fgColor
            "ERROR", "OFF" -> DOWN.fgColor
            else -> Palette.OTHER
        }
        ActuatorNode(
            label = name,
            detail = configured?.let { "set to $it" }.orEmpty(),
            badge = effective,
            badgeColor = color,
            fqn = name.takeIf { it.substringAfterLast('.').firstOrNull()?.isUpperCase() == true },
            key = name,
        )
    }
}

private fun parseConditions(json: JsonObject): List<ActuatorNode> {
    val contexts = json.get("contexts").obj() ?: return emptyList()
    val out = mutableListOf<ActuatorNode>()
    for ((ctxName, ctx) in contexts.entrySet()) {
        val c = ctx.obj() ?: continue
        fun messages(arr: JsonElement?): List<ActuatorNode> =
            arr?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { it.obj() }?.map {
                ActuatorNode(it.str("condition").orEmpty().substringAfterLast('.'), it.str("message").orEmpty())
            }.orEmpty()

        val positive = c.get("positiveMatches").obj()?.entrySet().orEmpty().sortedBy { it.key }.map { (name, v) ->
            ActuatorNode(name.substringAfterLast('.'), name.substringBeforeLast('.', ""), UP, name, children = messages(v))
        }
        val negative = c.get("negativeMatches").obj()?.entrySet().orEmpty().sortedBy { it.key }.map { (name, v) ->
            ActuatorNode(
                name.substringAfterLast('.'), name.substringBeforeLast('.', ""), DOWN, name,
                children = messages(v.obj()?.get("notMatched")),
            )
        }
        out += ActuatorNode(
            ctxName,
            children = listOf(
                ActuatorNode("Positive matches", "${positive.size}", children = positive),
                ActuatorNode("Negative matches", "${negative.size}", children = negative),
            ),
        )
    }
    // one application context is the usual case: no level for it
    return out.singleOrNull()?.children ?: out
}
