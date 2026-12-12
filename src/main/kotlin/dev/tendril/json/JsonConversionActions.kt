package dev.tendril.json

import com.intellij.codeInsight.hint.HintManager
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.ui.EditorTextField
import dev.tendril.ui.Editors
import dev.tendril.ui.JsonTabs

/**
 * What a conversion works on: the selection, or the whole text when nothing is selected. In an editor that can be
 * changed, Format, Minify, Sort Keys, Escape and Unescape replace it; in a body Tendril shows they copy instead.
 */
internal class ConversionPlace(val project: Project, val editor: Editor, val writable: Boolean) {
    val range: TextRange
        get() = editor.selectionModel.takeIf { it.hasSelection() }?.let { TextRange(it.selectionStart, it.selectionEnd) }
            ?: TextRange(0, editor.document.textLength)
}

internal class JsonConversionAction(
    private val replaceText: String,
    private val copyText: String,
    description: String,
    private val replaces: Boolean,
    private val failure: String,
    private val place: (AnActionEvent) -> ConversionPlace?,
    private val convert: (String) -> String?,
) : DumbAwareAction(replaceText, description, null) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val at = place(e)
        e.presentation.isEnabledAndVisible = at != null
        e.presentation.text = if (at != null && replaces && at.writable) replaceText else copyText
    }

    override fun actionPerformed(e: AnActionEvent) {
        val at = place(e) ?: return
        val range = at.range
        val result = convert(range.substring(at.editor.document.text))
        if (result == null) {
            HintManager.getInstance().showErrorHint(at.editor, failure)
            return
        }
        if (replaces && at.writable) {
            WriteCommandAction.runWriteCommandAction(at.project, replaceText, null, {
                at.editor.document.replaceString(range.startOffset, range.endOffset, result)
            })
        } else {
            JsonPathAction.copy(result)
        }
    }

    companion object {
        private const val NOT_JSON = "Not valid JSON"

        fun actions(place: (AnActionEvent) -> ConversionPlace?): List<AnAction> {
            fun replacing(text: String, copy: String, description: String, failure: String = NOT_JSON, convert: (String) -> String?) =
                JsonConversionAction(text, copy, description, true, failure, place, convert)
            fun copying(text: String, description: String, convert: (String) -> String?) =
                JsonConversionAction(text, text, description, false, NOT_JSON, place, convert)
            return listOf(
                replacing("Format", "Copy Formatted", "Format the JSON (the selection, or all of it)", convert = JsonConversions::format),
                replacing("Minify", "Copy Minified", "Put the JSON on one line without spaces", convert = JsonConversions::minify),
                replacing("Sort Keys", "Copy with Sorted Keys", "Format the JSON with the keys of every object in alphabetical order", convert = JsonConversions::sortKeys),
                Separator.getInstance(),
                replacing("Escape", "Copy Escaped", "Turn the JSON into the inside of a JSON string: {\\\"id\\\":1}", convert = JsonConversions::escape),
                replacing("Unescape", "Copy Unescaped", "Turn an escaped JSON string back into JSON", "Not an escaped JSON string", JsonConversions::unescape),
                Separator.getInstance(),
                copying("Copy as Java String", "Copy the JSON as a Java string literal", JsonConversions::javaLiteral),
                copying("Copy as Kotlin String", "Copy the JSON as a Kotlin string literal", JsonConversions::kotlinLiteral),
                copying("Copy as YAML", "Copy the JSON converted to YAML", JsonConversions::yaml),
                copying("Copy as .http Body", "Copy the JSON as the body of a .http request, with its Content-Type header", JsonConversions::httpBody),
                copying("Copy as cURL Data", "Copy the JSON as cURL -H and -d arguments", JsonConversions::curlData),
            )
        }

        fun group(place: (AnActionEvent) -> ConversionPlace?): DefaultActionGroup =
            object : DefaultActionGroup("JSON Conversions", true) {
                override fun getActionUpdateThread() = ActionUpdateThread.EDT
                override fun update(e: AnActionEvent) {
                    e.presentation.isEnabledAndVisible = place(e) != null
                }
            }.apply {
                templatePresentation.icon = AllIcons.Actions.Refresh
                addAll(actions(place))
            }
    }
}

/** The submenu for a body Tendril shows: there when the body is JSON or carries it (as a string, Base64 or hex). */
internal fun jsonConversionsGroupFor(field: EditorTextField): DefaultActionGroup = JsonConversionAction.group {
    val project = field.project
    val editor = field.editor
    if (project == null || editor == null || JsonTabs.openable(field.text) == null) null else ConversionPlace(project, editor, writable = false)
}

/** The submenu in the editor of a JSON file (registered in plugin.xml). */
class JsonConversionsGroup : DefaultActionGroup() {

    init {
        templatePresentation.text = "JSON Conversions"
        templatePresentation.icon = AllIcons.Actions.Refresh
        isPopup = true
        addAll(JsonConversionAction.actions { e -> placeIn(e) })
    }

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = placeIn(e) != null
    }

    private fun placeIn(e: AnActionEvent): ConversionPlace? {
        val project = e.project ?: return null
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return null
        if (file.fileType != Editors.jsonType()) return null
        return ConversionPlace(project, editor, editor.document.isWritable && !editor.isViewer)
    }
}
