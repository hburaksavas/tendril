package dev.tendril.json

import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.EditorTextField
import dev.tendril.ui.Editors
import dev.tendril.ui.JsonTabs
import java.awt.datatransfer.StringSelection

/** What the path actions work on: an editor with JSON in it, and what a tab opened from it is called. */
internal class JsonPlace(val project: Project, val editor: Editor, val title: String) {
    val located: JsonPaths.Located? get() = JsonPaths.at(editor.document.immutableCharSequence, editor.caretModel.offset)
}

/** One of Copy JSONPath, Copy JSON Pointer, Copy Value and Open Value in Tab, for the place [place] finds. */
internal class JsonPathAction(
    text: String,
    description: String,
    private val place: (AnActionEvent) -> JsonPlace?,
    private val enabled: (JsonPaths.Located) -> Boolean = { true },
    private val run: (JsonPlace, JsonPaths.Located) -> Unit,
) : DumbAwareAction(text, description, null) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val located = place(e)?.located
        e.presentation.isEnabledAndVisible = located != null && enabled(located)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val at = place(e) ?: return
        run(at, at.located ?: return)
    }

    companion object {
        fun copy(text: String) = CopyPasteManager.getInstance().setContents(StringSelection(text))

        /** The four actions as a "JSON Path and Value" submenu. */
        fun group(place: (AnActionEvent) -> JsonPlace?): DefaultActionGroup =
            object : DefaultActionGroup("JSON Path and Value", true) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabledAndVisible = place(e)?.located != null
                }
            }.apply {
                templatePresentation.icon = AllIcons.Json.Object
                addAll(actions(place))
            }

        fun actions(place: (AnActionEvent) -> JsonPlace?): List<AnAction> = listOf(
            JsonPathAction("Copy JSONPath", "Copy the JSONPath of the value at the caret, such as \$.items[2].price", place) { _, at ->
                copy(at.jsonPath)
            },
            JsonPathAction("Copy JSON Pointer", "Copy the JSON Pointer (RFC 6901) of the value at the caret, such as /items/2/price", place) { _, at ->
                copy(at.pointer)
            },
            JsonPathAction("Copy Value", "Copy the value at the caret: an object or array formatted, a string without quotes", place) { _, at ->
                copy(at.value)
            },
            JsonPathAction("Open Value in Tab", "Open the object or array at the caret in a JSON tab of its own", place, { it.isContainer }) { p, at ->
                JsonTabs.open(p.project, "${p.title} ${at.jsonPath}", at.value)
            },
        )
    }
}

/** The submenu for a body Tendril shows. */
internal fun jsonPathGroupFor(field: EditorTextField): DefaultActionGroup = JsonPathAction.group {
    val project = field.project
    val editor = field.editor
    if (project == null || editor == null || !JsonTabs.looksLikeJson(field.text)) null else JsonPlace(project, editor, Editors.titleOf(field))
}

/** The submenu in the editor of a JSON file (registered in plugin.xml). */
class JsonPathAndValueGroup : DefaultActionGroup() {

    init {
        templatePresentation.text = "JSON Path and Value"
        templatePresentation.icon = AllIcons.Json.Object
        isPopup = true
        addAll(JsonPathAction.actions { e -> placeIn(e) })
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = placeIn(e)?.located != null
    }

    private fun placeIn(e: AnActionEvent): JsonPlace? {
        val project = e.project ?: return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val file: VirtualFile = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return null
        if (file.fileType != Editors.jsonType()) return null
        return JsonPlace(project, editor, file.nameWithoutExtension)
    }
}
