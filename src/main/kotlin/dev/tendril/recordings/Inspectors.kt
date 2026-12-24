package dev.tendril.recordings

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.intellij.diff.DiffContentFactory
import com.intellij.diff.DiffManager
import com.intellij.diff.requests.SimpleDiffRequest
import com.intellij.openapi.Disposable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.components.ActionLink
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import dev.tendril.descriptorOf
import dev.tendril.endpoints.EndpointScanner
import dev.tendril.http.HttpExecutor
import dev.tendril.readInBackground
import java.awt.BorderLayout
import javax.swing.*
import javax.swing.tree.DefaultMutableTreeNode as Node

internal object Inspectors {
    fun compare(project: Project, current: Recording, all: List<Recording>) {
        val older = all.dropWhile { it !== current }.drop(1).firstOrNull {
            it.routeLabel() == current.routeLabel() && it.responseBodyEncoding != "base64"
        }
        if (older == null || current.responseBodyEncoding == "base64") {
            Messages.showInfoMessage(project, "Two text responses for this route are needed.", "Compare Responses")
            return
        }
        val factory = DiffContentFactory.getInstance()
        fun body(r: Recording) = factory.create(project, HttpExecutor.pretty(r.responseBody.orEmpty()))
        fun label(r: Recording) = "${r.status} · ${r.durationMs} ms" + if (r.responseBodyTruncated) " · truncated" else ""
        DiffManager.getInstance().showDiff(project, SimpleDiffRequest(current.routeLabel(),
            body(older), body(current), "Previous · ${label(older)}", "Selected · ${label(current)}"))
    }

    fun json(project: Project, owner: JComponent, text: String?) {
        val value = runCatching { JsonParser.parseString(text ?: "") }.getOrNull()
        if (value == null || !(value.isJsonObject || value.isJsonArray)) {
            Messages.showInfoMessage(project, "Select a complete JSON object or array.", "JSON Tree")
            return
        }
        var remaining = 5000
        fun node(name: String, element: JsonElement, depth: Int): Node {
            remaining--
            val label = when {
                element.isJsonArray -> "$name [${element.asJsonArray.size()}]"
                element.isJsonObject -> "$name {${element.asJsonObject.size()}}"
                else -> "$name = $element"
            }
            val n = Node(label)
            if (depth >= 50 || remaining <= 0) n.add(Node("Display limit reached"))
            else if (element.isJsonObject) {
                for ((key, child) in element.asJsonObject.entrySet()) {
                    n.add(node(key, child, depth + 1))
                    if (remaining <= 0) break
                }
            } else if (element.isJsonArray) {
                for ((index, child) in element.asJsonArray.withIndex()) {
                    n.add(node("[$index]", child, depth + 1))
                    if (remaining <= 0) break
                }
            }
            return n
        }
        val tree = Tree(node("JSON", value, 0))
        JOptionPane.showMessageDialog(owner, ScrollPaneFactory.createScrollPane(tree).apply {
            preferredSize = JBUI.size(670, 420)
        }, "JSON Tree", JOptionPane.PLAIN_MESSAGE)
    }

    private class Step(val label: String, val request: Recording? = null, val caller: String? = null) {
        override fun toString() = label
    }

    fun flow(project: Project, parent: Disposable, root: Recording, owner: JComponent) {
        val store = RecordingStore.getInstance(project)
        val traffic = Traffic(store.snapshotAll())
        val visited = mutableSetOf<Recording>()
        fun branch(r: Recording, depth: Int): Node {
            val service = store.appName(r.app)?.let { "$it · " }.orEmpty()
            val top = Node(Step("$service${r.routeLabel()}  ·  ${r.durationMs} ms", r))
            if (!visited.add(r) || depth >= 32) return top
            r.handler?.let { top.add(Node(Step(it, r))) }
            val calls = traffic.children(r)
            val peak = maxOf(calls.maxOfOrNull { it.durationMs * 1000 } ?: 0, r.sql.maxOfOrNull { it.durationMicros } ?: 0)
            fun flag(us: Long) = if (us == peak && peak > 0) "★ " else ""
            r.sql.sortedByDescending { it.durationMicros }.forEach {
                top.add(Node(Step("${flag(it.durationMicros)}SQL ×${it.count} · ${it.durationMicros / 1000.0} ms · ${it.template}", r, it.caller)))
            }
            calls.sortedBy { it.time }.forEach {
                val call = Node(Step("${flag(it.durationMs * 1000)}${it.method} ${RecordingText.shortUrl(it, it.kind).substringBefore('?')} · ${it.durationMs} ms", r))
                traffic.downstream(it)?.let { child -> call.add(branch(child, depth + 1)) }
                top.add(call)
            }
            traffic.messages.filter(r::made).forEach { top.add(Node(Step("${it.transport} → ${it.destination}", r))) }
            return top
        }
        val tree = Tree(branch(root, 0))
        var index = 0
        while (index < tree.rowCount && index < 80) tree.expandRow(index++)
        val panel = JPanel(BorderLayout()).apply {
            preferredSize = JBUI.size(760, 440)
            add(JLabel("★ Longest call or SQL total per request · SQL has no individual timestamps"), BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(tree), BorderLayout.CENTER)
            add(ActionLink("Go to source") {
                val step = (tree.lastSelectedPathComponent as? Node)?.userObject as? Step
                val r = step?.request ?: root
                SwingUtilities.getWindowAncestor(tree)?.dispose()
                if (step?.caller != null) repository(project, parent, step.caller)
                else readInBackground(project, parent, {
                    descriptorOf(EndpointScanner.cached(project).filter { RecordingText.matchesRoute(r, it) &&
                        (r.handler == null || r.handler == it.className.substringAfterLast('.') + "." + it.methodName) }
                        .singleOrNull()?.method?.element)
                }) { if (it != null) it.navigate(true) else Messages.showInfoMessage(project, "No unique local controller.", "Request Flow") }
            }, BorderLayout.SOUTH)
        }
        JOptionPane.showMessageDialog(owner, panel, "Request Flow", JOptionPane.PLAIN_MESSAGE)
    }
}
