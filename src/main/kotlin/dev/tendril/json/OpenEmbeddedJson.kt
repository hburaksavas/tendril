package dev.tendril.json

import com.google.gson.JsonParser
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.RangeMarker
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorManagerListener
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import com.intellij.ui.EditorTextField
import dev.tendril.ui.Editors
import dev.tendril.ui.JsonTabs

/**
 * Opens the JSON held in the string the caret is in (`"payload": "{\"id\":1}"`, or Base64 / hex in a string) in a
 * JSON tab. Where the string can be edited, editing the tab writes the JSON back into it, escaped, on one line.
 */
internal object OpenEmbeddedJson {

    /** What [editor]'s caret is on, if it is a string holding JSON. */
    fun at(editor: Editor): Pair<EmbeddedJson.StringAt, EmbeddedJson.Found>? =
        EmbeddedJson.at(editor.document.immutableCharSequence, editor.caretModel.offset)

    fun open(project: Project, editor: Editor, title: String): VirtualFile? {
        val (string, found) = at(editor) ?: return null
        val tab = JsonTabs.open(project, title, found.pretty)
        val source = editor.document
        if (source.isWritable && !editor.isViewer) {
            link(project, tab, source, source.createRangeMarker(string.start, string.end), found.wrapping)
        }
        return tab
    }

    /**
     * Writes each change of the tab [tab] back into [range] of [source] (when the tab's text is valid JSON), until the
     * tab is closed or the string is gone.
     */
    internal fun link(project: Project, tab: LightVirtualFile, source: Document, range: RangeMarker, wrapping: EmbeddedJson.Wrapping) {
        val document = FileDocumentManager.getInstance().getDocument(tab) ?: return
        range.isGreedyToLeft = true
        range.isGreedyToRight = true
        val link = Disposer.newDisposable("Tendril embedded JSON link")
        Disposer.register(project, link)
        document.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val json = runCatching { JsonParser.parseString(document.text) }.getOrNull()
                    ?.takeIf { it.isJsonObject || it.isJsonArray } ?: return // keep writing until it is valid again
                val text = EmbeddedJson.encode(json, wrapping)
                // the other document changes after this change is done, as its own undoable step
                ApplicationManager.getApplication().invokeLater({
                    if (!range.isValid) return@invokeLater Disposer.dispose(link)
                    if (source.immutableCharSequence.subSequence(range.startOffset, range.endOffset).toString() == text) return@invokeLater
                    WriteCommandAction.runWriteCommandAction(project, "Edit Embedded JSON", null, {
                        source.replaceString(range.startOffset, range.endOffset, text)
                    })
                }, project.disposed)
            }
        }, link)
        project.messageBus.connect(link).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, object : FileEditorManagerListener {
            override fun fileClosed(source: FileEditorManager, file: VirtualFile) {
                if (file == tab) Disposer.dispose(link)
            }
        })
        Disposer.register(link, Disposable { range.dispose() })
    }

    /** A title for the tab: the key of the string in front of it (`payload`), else "embedded JSON". */
    fun title(editor: Editor, string: EmbeddedJson.StringAt, from: String?): String {
        val before = editor.document.immutableCharSequence.subSequence(0, (string.start - 1).coerceAtLeast(0)).toString()
        val key = Regex(""""((?:[^"\\]|\\.)*)"\s*:\s*$""").find(before)?.groupValues?.get(1)
        val what = key ?: "embedded JSON"
        return listOfNotNull(from?.takeIf { it.isNotEmpty() }, what).joinToString(" · ")
    }
}

/** "Open Embedded JSON" in the context menu of every body Tendril shows. */
internal class OpenEmbeddedJsonInBodyAction(private val field: EditorTextField) :
    DumbAwareAction("Open Embedded JSON", "Open the JSON in this string (also Base64 or hex) in a tab; an editable value is updated as the tab changes", AllIcons.Json.Object) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val editor = field.editor
        e.presentation.isEnabledAndVisible = field.project != null && editor != null && OpenEmbeddedJson.at(editor) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = field.project ?: return
        val editor = field.editor ?: return
        val (string, _) = OpenEmbeddedJson.at(editor) ?: return
        OpenEmbeddedJson.open(project, editor, OpenEmbeddedJson.title(editor, string, Editors.titleOf(field).takeIf { it != "JSON" }))
    }
}

/** "Open Embedded JSON" in the editor of a JSON file (a JSON tab included). */
class OpenEmbeddedJsonAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && editor != null && file != null &&
            file.fileType == Editors.jsonType() && OpenEmbeddedJson.at(editor) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val (string, _) = OpenEmbeddedJson.at(editor) ?: return
        OpenEmbeddedJson.open(project, editor, OpenEmbeddedJson.title(editor, string, file.nameWithoutExtension))
    }
}
