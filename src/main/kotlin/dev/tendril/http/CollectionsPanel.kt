package dev.tendril.http

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBList
import com.intellij.util.ui.JBUI
import dev.tendril.ui.OverflowRow
import java.awt.BorderLayout
import java.net.URI
import java.time.LocalTime
import javax.swing.*

internal data class SavedRequest(val name: String, val text: String) {
    override fun toString() = name
}

internal object CollectionsText {
    fun postman(text: String): List<SavedRequest> = buildList {
        fun read(parent: JsonObject, prefix: String, depth: Int) {
            require(depth < 40) { "Too many nested folders" }
            for (item in parent.getAsJsonArray("item")) {
                val obj = item.asJsonObject
                val name = prefix + obj["name"].asString
                if (obj.has("item")) {
                    read(obj, "$name/", depth + 1)
                    continue
                }
                val req = obj.getAsJsonObject("request")
                val url = req["url"].let { if (it.isJsonPrimitive) it.asString else it.asJsonObject["raw"].asString }
                val body = req.getAsJsonObject("body")
                require(body == null || body["mode"]?.asString == "raw") { "Only raw bodies are supported ($name)" }
                val block = buildString {
                    appendLine("${req["method"].asString} $url")
                    req.getAsJsonArray("header")?.forEach {
                        val h = it.asJsonObject
                        if (h["disabled"]?.asBoolean != true) {
                            val key = h["key"].asString
                            when (key.lowercase()) {
                                "authorization" -> appendLine("Authorization: Bearer {{bearer}}")
                                "cookie", "proxy-authorization", "x-api-key" -> appendLine("# $key: {{secret}}")
                                else -> appendLine("$key: ${h["value"].asString}")
                            }
                        }
                    }
                    if (body != null) append("\n").append(body["raw"].asString)
                }
                add(SavedRequest(name, block))
            }
        }
        read(JsonParser.parseString(text).asJsonObject, "", 0)
    }

    fun capture(block: String, body: String, vars: MutableMap<String, String>) {
        val directives = Regex("""(?m)^# @capture ([\w.-]+) (/\S*)\s*$""").findAll(block.substringBefore("\n\n"))
        for (match in directives) {
            var value = JsonParser.parseString(body)
            for (key in match.groupValues[2].drop(1).split('/')) {
                value = if (value.isJsonArray) value.asJsonArray[key.toInt()]
                    else value.asJsonObject[key.replace("~1", "/").replace("~0", "~")]
                        ?: error("Missing $key in response")
            }
            require(value.isJsonPrimitive) { "Capture a scalar JSON value" }
            require(value.asString.none { it == '\r' || it == '\n' }) { "Multiline variable" }
            vars[match.groupValues[1]] = value.asString
        }
    }
}

internal class CollectionsPanel(private val project: Project, parent: Disposable) : JPanel(BorderLayout()) {
    private val props = PropertiesComponent.getInstance(project)
    private val key = "tendril.http.collections"
    private val gson = Gson()
    private val model = DefaultListModel<SavedRequest>()
    private val list = JBList(model)
    private val requestName = JTextField("Folder/Request")
    private val editor = JTextArea("GET {{baseUrl}}/orders\n").apply {
        tabSize = 2
        border = JBUI.Borders.empty(8)
        font = java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, font.size)
    }
    private val response = HttpResponsePanel(project)
    private val history = DefaultListModel<String>()
    private val environments = JComboBox((listOf("Local", "Dev", "Test") + HttpEnvironments.load(project).keys).distinct().toTypedArray())
    private val token = JPasswordField(12)
    private val run = ActionLink("Run") { execute(false) }
    private val folder = ActionLink("Run folder") { execute(true) }
    private var running = false
    private var closed = false
    private var active: java.util.concurrent.CompletableFuture<HttpResult>? = null

    init {
        Disposer.register(parent, response)
        Disposer.register(parent) { closed = true; active?.cancel(true); token.text = "" }
        props.getList(key).orEmpty().forEach { runCatching { gson.fromJson(it, SavedRequest::class.java) }.getOrNull()?.let(model::addElement) }
        list.addListSelectionListener {
            list.selectedValue?.let { requestName.text = it.name; editor.text = it.text }
        }
        val save = ActionLink("Save") {
            val label = requestName.text.trim()
            if (label.isNotEmpty()) {
                val index = (0 until model.size).firstOrNull { model[it].name == label }
                val value = SavedRequest(label, editor.text)
                if (index == null) model.addElement(value) else model[index] = value
                persist()
                list.setSelectedValue(value, true)
            }
        }
        val remove = ActionLink("Delete") {
            val i = list.selectedIndex
            if (i >= 0 && confirm("Delete ${model[i].name}?")) {
                model.remove(i)
                persist()
            }
        }
        val fresh = ActionLink("New") { list.clearSelection(); requestName.text = "Folder/Request"; editor.text = "GET {{baseUrl}}/" }
        val importAction = ActionLink("Import Postman") { importFile() }
        val help = ActionLink("Help") {
            JOptionPane.showMessageDialog(this, "Use Folder/Name to group requests. Save before running a folder in list order.\n" +
                "Variables come from http-client.env.json and http-client.private.env.json.\n" +
                "Use Authorization: Bearer {{bearer}} for the session token.\n" +
                "Place # @capture id /data/id before the request line and use {{id}} in the next request.\n" +
                "Saved text is plain project workspace data. Keep secrets in variables.")
        }
        val actions = OverflowRow(listOf(run, save, fresh, folder, importAction, remove, help)).apply { border = JBUI.Borders.empty(6) }
        add(actions, BorderLayout.NORTH)
        editor.registerKeyboardAction({ run.doClick() }, KeyStroke.getKeyStroke("ctrl ENTER"), WHEN_FOCUSED)
        editor.registerKeyboardAction({ save.doClick() }, KeyStroke.getKeyStroke("ctrl S"), WHEN_FOCUSED)
        val side = OnePixelSplitter(true, "tendril.collection.history", 0.65f).apply {
            firstComponent = JPanel(BorderLayout()).apply {
                add(JLabel("Saved requests").apply { border = JBUI.Borders.empty(5) }, BorderLayout.NORTH)
                add(ScrollPaneFactory.createScrollPane(list), BorderLayout.CENTER)
            }
            secondComponent = JPanel(BorderLayout()).apply {
                add(JLabel("Session history").apply { border = JBUI.Borders.empty(5) }, BorderLayout.NORTH)
                add(ScrollPaneFactory.createScrollPane(JBList(history)), BorderLayout.CENTER)
            }
        }
        val input = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout(6, 0)).apply {
                border = JBUI.Borders.empty(4, 6)
                add(JLabel("Folder / Name"), BorderLayout.WEST)
                add(requestName, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(editor), BorderLayout.CENTER)
            add(JPanel(BorderLayout(6, 0)).apply {
                border = JBUI.Borders.empty(4, 6)
                add(environments, BorderLayout.WEST)
                add(JLabel("Bearer"), BorderLayout.CENTER)
                add(token, BorderLayout.EAST)
            }, BorderLayout.SOUTH)
        }
        environments.addActionListener { token.text = "" }
        val right = OnePixelSplitter(true, "tendril.collection.result", 0.48f).apply {
            firstComponent = input
            secondComponent = response
        }
        add(OnePixelSplitter(false, "tendril.collection", 0.27f).apply {
            firstComponent = side
            secondComponent = right
        }, BorderLayout.CENTER)
        list.emptyText.text = "Save or import requests"
        if (!model.isEmpty) list.selectedIndex = 0
    }

    private fun persist() = props.setList(key, (0 until model.size).map { gson.toJson(model[it]) })
    private fun confirm(text: String) = JOptionPane.showConfirmDialog(this, text, "Collections", JOptionPane.OK_CANCEL_OPTION) == JOptionPane.OK_OPTION

    private fun importFile() {
        val chooser = JFileChooser()
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return
        runCatching {
            require(chooser.selectedFile.length() <= 5_000_000) { "Maximum collection size is 5 MB" }
            val items = CollectionsText.postman(chooser.selectedFile.readText())
            if (confirm("Save ${items.size} requests locally? URLs, raw bodies and custom headers may contain secrets.\nScripts and authentication settings are not imported.")) {
                val names = (0 until model.size).map { model[it].name }.toMutableSet()
                for (entry in items) {
                    var label = entry.name
                    var i = 1
                    while (!names.add(label)) label = "${entry.name} (${++i})"
                    model.addElement(entry.copy(name = label))
                }
                persist()
            }
        }.onFailure { JOptionPane.showMessageDialog(this, it.message ?: "Invalid collection") }
    }

    private fun execute(batch: Boolean) {
        if (running) return
        val prefix = requestName.text.substringBeforeLast('/', "")
        val items = if (batch) (0 until model.size).map { model[it] }.filter { it.name.substringBeforeLast('/', "") == prefix }
            else listOf(SavedRequest(requestName.text, editor.text))
        if (items.isEmpty()) return
        val vars = HttpEnvironments.load(project)[environments.selectedItem].orEmpty().toMutableMap()
        val bearer = String(token.password)
        var origin: String? = null
        fun finish() { running = false; run.isEnabled = true; folder.isEnabled = true }
        fun next(index: Int) {
            if (closed || project.isDisposed || index >= items.size) return finish()
            val item = items[index]
            try {
                val text = item.text
                val variables = vars + HttpRequestText.fileVariables(text)
                val parsed = HttpRequestText.parse(text, variables + ("bearer" to "TENDRIL_SESSION_TOKEN")).getOrThrow()
                val uri = URI.create(parsed.url)
                require(uri.scheme in listOf("http", "https") && uri.host != null && uri.userInfo == null) { "Invalid HTTP address" }
                val target = "${uri.scheme}://${uri.rawAuthority}"
                require(origin == null || origin == target) { "Folder stopped at a different origin: $target" }
                origin = target
                val headers = parsed.headers.map { (key, value) ->
                    if (value == "Bearer TENDRIL_SESSION_TOKEN" && key.equals("Authorization", true)) {
                        require(bearer.isNotBlank()) { "Enter a Bearer token" }
                        key to "Bearer $bearer"
                    } else key to value
                }
                if (index == 0 && !confirm("Send ${items.size} request(s) to $target?\n" +
                        items.take(20).joinToString("\n") { it.name + " · " + it.text.lines().firstOrNull { line -> line.isNotBlank() && !line.startsWith("#") }?.substringBefore(' ') }))
                    return finish()
                running = true
                run.isEnabled = false
                folder.isEnabled = false
                active = HttpExecutor.sendAsync(ParsedRequest(parsed.method, parsed.url, headers, parsed.body, followRedirects = false))
                active!!.whenComplete { result, error ->
                    SwingUtilities.invokeLater {
                        if (closed || project.isDisposed) return@invokeLater
                        history.add(0, "${LocalTime.now().withNano(0)}  ${result?.status ?: "Failed"}  ${item.name}")
                        if (history.size > 100) history.remove(100)
                        if (error != null) {
                            finish()
                            JOptionPane.showMessageDialog(this, "Request failed: ${error.javaClass.simpleName}")
                        } else {
                            response.show(result)
                            if (result.status !in 200..299) finish()
                            else runCatching { CollectionsText.capture(text, result.body, vars) }
                                .onSuccess { next(index + 1) }
                                .onFailure { finish(); JOptionPane.showMessageDialog(this, it.message) }
                        }
                    }
                }
            } catch (e: Exception) {
                finish()
                JOptionPane.showMessageDialog(this, e.message)
            }
        }
        next(0)
    }
}
