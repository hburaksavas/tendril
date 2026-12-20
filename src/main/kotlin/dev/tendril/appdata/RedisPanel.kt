package dev.tendril.appdata

import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import dev.tendril.endpoints.toggleAction
import dev.tendril.endpoints.toolbarOf
import dev.tendril.ui.Chrome
import dev.tendril.ui.Editors
import java.awt.BorderLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.table.DefaultTableModel

/**
 * The Redis tab: keys matching a pattern (found with SCAN), and the value of the selected one. New keys of any type can
 * be created; strings, hash fields, list items, set and sorted set members changed; TTLs set; keys deleted one by one
 * or by pattern. JSON strings are shown indented and saved back as they were written.
 */
internal class RedisPanel(private val project: Project) : JPanel(BorderLayout()), Disposable {
    private val pattern = SearchTextField(false).apply { text = "*" }
    private val keyModel = object : DefaultTableModel(arrayOf<Any>("Key", "Type", "TTL"), 0) {
        override fun isCellEditable(row: Int, column: Int) = false
    }
    internal val keys = JBTable(keyModel).apply { emptyText.text = "Search to list the keys of the running application's Redis" }
    internal val title = JBLabel().apply { border = Chrome.topRow() }
    private val text = Editors.editable(project, PlainTextFileType.INSTANCE)
    internal val members = ResultGrid(project)
    private val body = JPanel(BorderLayout())
    private val status = statusLabel()
    internal val statusText: String get() = status.text
    private var current: RedisValue? = null

    /** Show JSON strings indented. */
    internal var formatJson = true

    /** The string shown is the indented form of a value stored on one line: saving writes it back on one line. */
    private var compactOnSave = false

    init {
        pattern.textEditor.emptyText.text = "Key pattern, e.g. session:*"
        pattern.addKeyboardListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_ENTER) scan()
            }
        })
        val search = object : DumbAwareAction("Search", "List the keys that match the pattern", AllIcons.Actions.Find) {
            override fun actionPerformed(e: AnActionEvent) = scan()
        }
        val newKey = object : DumbAwareAction("New Key…", "Create a key: a string, hash, list, set or sorted set", AllIcons.General.Add) {
            override fun actionPerformed(e: AnActionEvent) = newKey()
        }
        val deleteMatching = object : DumbAwareAction("Delete Matching Keys…", "Delete every key that matches the pattern (asks first)", AllIcons.Actions.GC) {
            override fun actionPerformed(e: AnActionEvent) = deleteMatching()
        }
        keys.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) selected()?.let(::read) }

        val save = action("Save Value", "Save the edited string value (the TTL is kept)", AllIcons.Actions.MenuSaveall,
            { current?.type == "string" && current?.editable == true }) { save() }
        val format = toggleAction("Format JSON", AllIcons.Json.Object, { formatJson }) {
            formatJson = it
            current?.let(::showValue)
        }
        val addItem = action("Add Item…", "Add a hash field, a list item (at the end), a set member or a sorted set member", AllIcons.General.Add,
            { current?.type in ITEM_TYPES && current?.editable == true }) { addItem() }
        val editItem = action("Edit Item…", "Change the selected hash value, list item or sorted set score", AllIcons.Actions.Edit,
            { current?.type in setOf("hash", "list", "zset") && current?.editable == true && members.selectedRow >= 0 }) { editItem() }
        val removeItem = action("Remove Item", "Remove the selected hash field, list item or member", AllIcons.General.Remove,
            { current?.type in ITEM_TYPES && members.selectedRow >= 0 && (current?.editable == true || current?.type == "list") }) { removeItem() }
        val ttl = action("Set TTL…", "Set how many seconds the key lives; -1 keeps it for ever", AllIcons.Vcs.History, { current != null }) {
            val key = current?.key ?: return@action
            val input = Messages.showInputDialog(project, "Seconds until '$key' expires (-1: never):", "Set TTL", null, current?.ttl?.toString().orEmpty(), null) ?: return@action
            val seconds = input.trim().toLongOrNull() ?: return@action status.show("Not a number: $input", error = true)
            update({ AppDataClient.redisExpire(project, key, seconds) }, "TTL set")
        }
        val delete = action("Delete Key", "Delete the key from Redis", AllIcons.Actions.GC, { current != null }) {
            val key = current?.key ?: return@action
            if (Messages.showYesNoDialog(project, "Delete '$key' from the application's Redis? This cannot be undone.", "Delete Key", Messages.getWarningIcon()) != Messages.YES) return@action
            background(this, { AppDataClient.redisDelete(project, key) }) { result ->
                result.onSuccess {
                    val row = (0 until keyModel.rowCount).firstOrNull { keyModel.getValueAt(it, 0) == key }
                    if (row != null) keyModel.removeRow(row)
                    if (current?.key == key) showValue(null)
                    status.show("Deleted '$key'")
                }.onFailure { status.show(it.message ?: it.toString(), error = true) }
            }
        }

        val left = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                border = Chrome.topRow()
                add(toolbarOf("Tendril.AppData.RedisSearch", this@RedisPanel, search), BorderLayout.WEST)
                add(pattern, BorderLayout.CENTER)
                add(toolbarOf("Tendril.AppData.RedisKeys", this@RedisPanel, newKey, deleteMatching), BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(ScrollPaneFactory.createScrollPane(keys, true), BorderLayout.CENTER)
        }
        val right = JPanel(BorderLayout()).apply {
            add(JPanel(BorderLayout()).apply {
                add(toolbarOf("Tendril.AppData.RedisValue", this@RedisPanel, save, format, addItem, editItem, removeItem, ttl, delete), BorderLayout.WEST)
                add(title, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            add(body, BorderLayout.CENTER)
        }
        add(OnePixelSplitter(false, 0.35f).apply {
            firstComponent = left
            secondComponent = right
        }, BorderLayout.CENTER)
        add(status, BorderLayout.SOUTH)
        showValue(null)
    }

    private fun action(text: String, description: String, icon: javax.swing.Icon, enabled: () -> Boolean, run: () -> Unit): AnAction =
        object : DumbAwareAction(text, description, icon) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) {
                e.presentation.isEnabled = enabled()
            }
            override fun actionPerformed(e: AnActionEvent) = run()
        }

    private fun selected(): String? = keys.selectedRow.takeIf { it >= 0 }?.let { keys.getValueAt(it, 0)?.toString() }

    /** The selected row of the value's items: column values by name. */
    private fun selectedItem(): Map<String, String?>? {
        val row = members.selectedRow.takeIf { it >= 0 } ?: return null
        return (0 until members.columnCount).associate { members.getColumnName(it) to members.getValueAt(row, it)?.toString() }
    }

    /** Lists the keys matching the pattern; [done] (what was just done) leads the status line. */
    internal fun scan(done: String? = null) {
        val ticket = ++searchId
        status.show("Searching…")
        val text = pattern.text.ifBlank { "*" }
        background(this, { AppDataClient.redisKeys(project, text) }) { result ->
            if (ticket != searchId) return@background
            result.onSuccess { found ->
                keyModel.rowCount = 0
                found.keys.forEach { keyModel.addRow(arrayOf<Any>(it.key, it.type, ttlText(it.ttl))) }
                val total = found.total.takeIf { it >= 0 }?.let { " of $it in the database" }.orEmpty()
                val listed = if (found.truncated) "First ${found.keys.size} keys$total (narrow the pattern to see others)" else "${found.keys.size} keys$total"
                status.show(done?.let { "$it · $listed" } ?: listed)
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private var searchId = 0L
    private var readId = 0L

    private fun read(key: String) {
        val ticket = ++readId
        showValue(null)
        background(this, { AppDataClient.redisGet(project, key) }) { result ->
            if (ticket != readId || selected() != key) return@background
            result.onSuccess { showValue(it) }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private fun update(work: () -> Result<RedisValue>, done: String) {
        val ticket = ++readId
        val key = current?.key
        background(this, work) { result ->
            if (ticket != readId || current?.key != key) return@background
            result.onSuccess {
                showValue(it)
                status.show(done)
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    /** Saves the edited string; JSON that was stored on one line is written back on one line. */
    internal fun save() {
        val key = current?.key ?: return
        val typed = text.text
        val value = if (compactOnSave) ResultExport.compactJson(typed) ?: typed else typed
        update({ AppDataClient.redisSet(project, key, value) }, "Saved")
    }

    private fun newKey() {
        val dialog = NewRedisKeyDialog(project, pattern.text.takeIf { it.endsWith("*") && it.length > 1 }?.dropLast(1).orEmpty())
        if (!dialog.showAndGet()) return
        val k = dialog.result()
        background(this, { AppDataClient.redisCreate(project, k.type, k.key, k.value, k.field, k.score, k.ttl) }) { result ->
            result.onSuccess {
                keyModel.addRow(arrayOf<Any>(it.key, it.type, ttlText(it.ttl)))
                keys.selectionModel.clearSelection()
                showValue(it)
                status.show("Created '${it.key}'")
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private fun addItem() {
        val value = current ?: return
        val key = value.key
        when (value.type) {
            "hash" -> {
                val field = Messages.showInputDialog(project, "Field:", "Add Hash Field", null) ?: return
                val text = Messages.showMultilineInputDialog(project, "Value of '$field':", "Add Hash Field", "", null, null) ?: return
                update({ AppDataClient.redisHashSet(project, key, field, text) }, "Field '$field' saved")
            }
            "list" -> {
                val text = Messages.showMultilineInputDialog(project, "Item to add at the end of '$key':", "Add List Item", "", null, null) ?: return
                update({ AppDataClient.redisAdd(project, key, text, null) }, "Item added")
            }
            "set" -> {
                val text = Messages.showInputDialog(project, "Member to add to '$key':", "Add Set Member", null) ?: return
                update({ AppDataClient.redisAdd(project, key, text, null) }, "Member added")
            }
            "zset" -> {
                val member = Messages.showInputDialog(project, "Member to add to '$key':", "Add Sorted Set Member", null) ?: return
                val score = askScore("0") ?: return
                update({ AppDataClient.redisAdd(project, key, member, score) }, "Member added")
            }
        }
    }

    private fun editItem() {
        val value = current ?: return
        val item = selectedItem() ?: return
        val key = value.key
        when (value.type) {
            "hash" -> {
                val field = item["field"] ?: return
                val text = Messages.showMultilineInputDialog(project, "Value of '$field':", "Edit Hash Field", item["value"].orEmpty(), null, null) ?: return
                update({ AppDataClient.redisHashSet(project, key, field, text) }, "Field '$field' saved")
            }
            "list" -> {
                val index = item["index"]?.toLongOrNull() ?: return
                val text = Messages.showMultilineInputDialog(project, "Item $index:", "Edit List Item", item["value"].orEmpty(), null, null) ?: return
                update({ AppDataClient.redisListSet(project, key, index, text) }, "Item $index saved")
            }
            "zset" -> {
                val member = item["member"] ?: return
                val score = askScore(item["score"].orEmpty()) ?: return
                update({ AppDataClient.redisAdd(project, key, member, score) }, "Score of '$member' set")
            }
        }
    }

    private fun askScore(initial: String): String? {
        val score = Messages.showInputDialog(project, "Score:", "Score", null, initial, null) ?: return null
        if (score.trim().toDoubleOrNull() == null) {
            status.show("Not a number: $score", error = true)
            return null
        }
        return score.trim()
    }

    private fun removeItem() {
        val value = current ?: return
        val item = selectedItem() ?: return
        val key = value.key
        val (what, work) = when (value.type) {
            "hash" -> {
                val field = item["field"] ?: return
                "field '$field'" to { AppDataClient.redisHashDelete(project, key, field) }
            }
            "list" -> {
                val index = item["index"]?.toLongOrNull() ?: return
                "item $index" to { AppDataClient.redisRemove(project, key, index, null) }
            }
            else -> {
                val member = item["member"] ?: return
                "member '$member'" to { AppDataClient.redisRemove(project, key, null, member) }
            }
        }
        if (Messages.showYesNoDialog(project, "Remove $what of '$key'?", "Remove Item", Messages.getWarningIcon()) != Messages.YES) return
        update(work, "Removed $what")
    }

    /** Counts the keys matching the pattern, asks, then deletes them. */
    internal fun deleteMatching() {
        val text = pattern.text.trim()
        if (text.isEmpty() || text == "*") {
            status.show("Type a pattern narrower than * to delete matching keys", error = true)
            return
        }
        status.show("Counting keys matching '$text'…")
        background(this, { AppDataClient.redisCount(project, text) }) { counted ->
            counted.onSuccess { (count, capped) ->
                if (count == 0L) return@onSuccess status.show("No keys match '$text'")
                val many = if (capped) "at least $count" else "$count"
                if (Messages.showYesNoDialog(
                        project, "Delete $many keys matching '$text' from the application's Redis? This cannot be undone.",
                        "Delete Matching Keys", Messages.getWarningIcon(),
                    ) != Messages.YES
                ) return@onSuccess status.show("Nothing deleted")
                background(this, { AppDataClient.redisDeleteMatching(project, text) }) { deleted ->
                    deleted.onSuccess { (n, more) ->
                        showValue(null)
                        scan("Deleted $n keys" + if (more) " (more match: run it again)" else "")
                    }.onFailure { status.show(it.message ?: it.toString(), error = true) }
                }
            }.onFailure { status.show(it.message ?: it.toString(), error = true) }
        }
    }

    private fun showValue(value: RedisValue?) {
        current = value
        compactOnSave = false
        body.removeAll()
        if (value == null) {
            title.text = "Select a key"
        } else {
            val size = value.size?.let { " · $it items" }.orEmpty()
            val memory = value.memory?.let { " · " + com.intellij.openapi.util.text.StringUtil.formatFileSize(it) }.orEmpty()
            val decoded = value.decodedBy?.let { " · read with $it, not editable" }.orEmpty()
            title.text = "${value.key} · ${value.type} · ${ttlText(value.ttl)}$size$memory$decoded"
            if (value.table != null) {
                members.show(value.table)
                body.add(ScrollPaneFactory.createScrollPane(members), BorderLayout.CENTER)
            } else {
                val raw = value.value.orEmpty()
                val pretty = if (formatJson) ResultExport.prettyJson(raw) else null
                // saved back on one line only when it was stored on one line
                compactOnSave = pretty != null && ResultExport.compactJson(raw) == raw
                Editors.show(text, pretty ?: raw, if (pretty != null) Editors.jsonType() else Editors.typeOf(raw), value.key)
                text.isViewer = !value.editable
                body.add(text, BorderLayout.CENTER)
            }
        }
        body.revalidate()
        body.repaint()
    }

    /** The text the string editor shows. */
    internal val shownText: String get() = text.text

    private fun ttlText(ttl: Long) = when {
        ttl == -1L -> "no expiry"
        ttl < -1L -> "gone"
        else -> "TTL ${ttl}s"
    }

    override fun dispose() {}

    private companion object {
        val ITEM_TYPES = setOf("hash", "list", "set", "zset")
    }
}

/** A new Redis key: its type, name, first value (with a hash field or a sorted set score) and TTL. */
internal class NewRedisKeyDialog(project: Project, prefix: String) : com.intellij.openapi.ui.DialogWrapper(project) {
    data class NewKey(val type: String, val key: String, val value: String, val field: String?, val score: String?, val ttl: Long)

    private val type = ComboBox(arrayOf("string", "hash", "list", "set", "zset"))
    private val key = com.intellij.ui.components.JBTextField(prefix)
    private val field = com.intellij.ui.components.JBTextField()
    private val score = com.intellij.ui.components.JBTextField("0")
    private val value = com.intellij.ui.components.JBTextArea(6, 40)
    private val ttl = com.intellij.ui.components.JBTextField("-1")

    init {
        title = "New Redis Key"
        type.addActionListener { updateRows() }
        init()
        updateRows()
    }

    override fun createCenterPanel(): JComponent {
        return com.intellij.util.ui.FormBuilder.createFormBuilder()
            .addLabeledComponent("Type:", type)
            .addLabeledComponent("Key:", key)
            .addLabeledComponent("Field:", field)
            .addLabeledComponent("Score:", score)
            .addLabeledComponent("Value:", ScrollPaneFactory.createScrollPane(value), true)
            .addLabeledComponent("TTL (seconds, -1: never):", ttl)
            .panel
    }

    override fun getPreferredFocusedComponent(): JComponent = key

    private fun updateRows() {
        val t = type.selectedItem as String
        field.isEnabled = t == "hash"
        score.isEnabled = t == "zset"
    }

    override fun doValidate(): com.intellij.openapi.ui.ValidationInfo? = when {
        key.text.isBlank() -> com.intellij.openapi.ui.ValidationInfo("Type a key", key)
        type.selectedItem == "hash" && field.text.isEmpty() -> com.intellij.openapi.ui.ValidationInfo("Type the first field", field)
        type.selectedItem == "zset" && score.text.trim().toDoubleOrNull() == null -> com.intellij.openapi.ui.ValidationInfo("Not a number", score)
        ttl.text.trim().toLongOrNull() == null -> com.intellij.openapi.ui.ValidationInfo("Not a number", ttl)
        else -> null
    }

    fun result() = NewKey(
        type = type.selectedItem as String,
        key = key.text.trim(),
        value = value.text,
        field = field.text.takeIf { type.selectedItem == "hash" },
        score = score.text.trim().takeIf { type.selectedItem == "zset" },
        ttl = ttl.text.trim().toLong(),
    )
}
