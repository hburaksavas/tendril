package dev.tendril.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.impl.ContextMenuPopupHandler
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.ui.EditorTextField
import com.intellij.util.ui.JBUI

/** Real editors for requests and payloads: the IDE's font and colours, selection, search and syntax highlighting. */
internal object Editors {

    /** JSON when the IDE has JSON support, plain text otherwise. */
    fun jsonType(): FileType {
        val type = FileTypeManager.getInstance().getFileTypeByExtension("json")
        return if (type.name == "UNKNOWN" || type.name == "ObjectFileType") PlainTextFileType.INSTANCE else type
    }

    /** JSON for bodies that look like JSON, plain text for everything else. */
    fun typeOf(body: String): FileType {
        val t = body.trimStart()
        return if (t.startsWith("{") || t.startsWith("[")) jsonType() else PlainTextFileType.INSTANCE
    }

    fun viewer(project: Project): EditorTextField = create(project, PlainTextFileType.INSTANCE, viewer = true)

    fun editable(project: Project, type: FileType): EditorTextField = create(project, type, viewer = false)

    /** What a JSON tab opened from [field] is called; set by [show]. */
    private const val TITLE = "tendril.editor.title"

    /** The title [show] was given for [field], else "JSON". */
    fun titleOf(field: EditorTextField): String = field.getClientProperty(TITLE) as? String ?: "JSON"

    /**
     * Replaces the content and the highlighting of [field]; [title] names the tab "Open as JSON Tab" opens from it
     * (null keeps the one it has).
     */
    fun show(field: EditorTextField, text: String, type: FileType, title: String? = null) {
        if (title != null) field.putClientProperty(TITLE, title)
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        if (field.isViewer && field.fileType == type) {
            // a viewer showing the same kind of content (an editable field keeps a fresh document, so undo cannot bring back
            // what another value held): change the text of the editor on screen instead of building a new editor, which
            // could leave the old one showing
            if (field.document.text != normalized) field.text = normalized
            field.editor?.let { editor ->
                editor.caretModel.moveToOffset(0)
                editor.scrollingModel.scrollVertically(0)
                editor.scrollingModel.scrollHorizontally(0)
            }
        } else {
            field.setNewDocumentAndFileType(type, EditorFactory.getInstance().createDocument(normalized))
        }
        field.revalidate()
        field.repaint()
    }

    private fun create(project: Project, type: FileType, viewer: Boolean): EditorTextField {
        val field = EditorTextField(EditorFactory.getInstance().createDocument(""), project, type, viewer, false)
        field.setFontInheritedFromLAF(false)
        field.border = JBUI.Borders.emptyLeft(6)
        field.addSettingsProvider { editor ->
            // the editor's usual menu (copy, select all, find), with the JSON actions first
            val menu = DefaultActionGroup(
                OpenAsJsonTabAction(field), dev.tendril.json.OpenBodyAsTableAction(field), dev.tendril.json.OpenEmbeddedJsonInBodyAction(field),
                dev.tendril.json.CreateDtoFromBodyAction(field), dev.tendril.json.jsonPathGroupFor(field), dev.tendril.json.jsonConversionsGroupFor(field), Separator.getInstance(),
            )
            ActionManager.getInstance().getAction(IdeActions.GROUP_BASIC_EDITOR_POPUP)?.let { menu.add(it) }
            editor.installPopupHandler(ContextMenuPopupHandler.Simple(menu))
            editor.setBorder(null)
            editor.setVerticalScrollbarVisible(true)
            editor.setHorizontalScrollbarVisible(true)
            editor.settings.apply {
                isLineNumbersShown = false
                isFoldingOutlineShown = false
                isLineMarkerAreaShown = false
                isIndentGuidesShown = false
                additionalLinesCount = 0
                isAdditionalPageAtBottom = false
            }
        }
        return field
    }
}
