package dev.tendril.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.EditorTextField

/**
 * Opens JSON that Tendril shows (a recorded body, an HTTP response, a database value, a Redis value) in a tab of the
 * IDE's own JSON editor: folding, structure view, search, JSONPath and formatting come with it. The tab holds a copy:
 * editing it changes nothing where the JSON came from.
 */
internal object JsonTabs {

    /** Whether [text] is worth opening as JSON: an object or an array, even one that is cut off or not valid yet. */
    fun looksLikeJson(text: String?): Boolean {
        val t = text?.trimStart() ?: return false
        return t.startsWith("{") || t.startsWith("[")
    }

    /**
     * What a whole body opens as: itself when it looks like JSON, else the JSON it holds as a JSON string, Base64 or
     * hex (formatted); null when it holds none. Bodies over [MAX_DECODED] characters are only taken as they are.
     */
    fun openable(text: String?): String? {
        if (text == null) return null
        if (looksLikeJson(text)) return text
        if (text.length > MAX_DECODED) return null
        return dev.tendril.json.EmbeddedJson.decode(text)?.pretty
    }

    private const val MAX_DECODED = 2_000_000

    /** Opens [text] in a new JSON tab called [title] (a file name is made of it). */
    fun open(project: Project, title: String, text: String): LightVirtualFile {
        val file = LightVirtualFile(fileName(title), Editors.jsonType(), text.replace("\r\n", "\n").replace('\r', '\n'))
        FileEditorManager.getInstance(project).openFile(file, true)
        return file
    }

    /** `GET /orders/7 · response` → `GET orders_7 · response.json`: no path separators or characters a file name cannot hold. */
    internal fun fileName(title: String): String {
        val name = title.trim()
            .replace(Regex("""[\\/:*?"<>|\p{Cntrl}]+"""), "_")
            .replace(Regex("_+"), "_")
            .trim('_', ' ', '.')
            .take(MAX_NAME)
            .ifEmpty { "JSON" }
        return if (name.endsWith(".json", ignoreCase = true)) name else "$name.json"
    }

    private const val MAX_NAME = 80
}

/** "Open as JSON Tab" in the context menu of every body Tendril shows ([Editors]). */
internal class OpenAsJsonTabAction(private val field: EditorTextField) :
    DumbAwareAction("Open as JSON Tab", "Open this JSON in an editor tab: folding, structure view, search and JSONPath", AllIcons.Json.Object) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = field.project != null && JsonTabs.openable(field.text) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = field.project ?: return
        // the selection when there is one (a part of a larger body), else everything; Base64 and hex decoded
        val selected = field.editor?.selectionModel?.selectedText?.let { JsonTabs.openable(it) }
        val text = selected ?: JsonTabs.openable(field.text) ?: return
        // a body the recorder cut off is closed so it still folds and browses, with a mark where it stops
        val cut = if (runCatching { com.google.gson.JsonParser.parseString(text) }.isSuccess) null else dev.tendril.json.CutJson.close(text, mark = true)
        if (cut == null) JsonTabs.open(project, Editors.titleOf(field), text)
        else JsonTabs.open(project, Editors.titleOf(field) + " (cut off)", dev.tendril.json.JsonConversions.format(cut.text) ?: cut.text)
    }
}
