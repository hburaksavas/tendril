package dev.tendril.http

import com.intellij.codeHighlighting.BackgroundEditorHighlighter
import com.intellij.ide.structureView.StructureViewBuilder
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.FileEditorPolicy
import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.JComponent
import javax.swing.JPanel

/** Opens `.http` files in [HttpSplitEditor]: the request text, and its response below it in the same tab. */
class HttpSplitEditorProvider : FileEditorProvider, DumbAware {
    override fun accept(project: Project, file: VirtualFile) = file.fileType == HttpFileType

    override fun createEditor(project: Project, file: VirtualFile): FileEditor =
        HttpSplitEditor(project, TextEditorProvider.getInstance().createEditor(project, file) as TextEditor)

    override fun getEditorTypeId() = "tendril-http-split"

    override fun getPolicy() = FileEditorPolicy.HIDE_DEFAULT_EDITOR
}

/**
 * A `.http` file's editor with the response of its last request below the text. The response part appears with
 * the first request sent from this tab and can be closed again; until then the tab is just the editor.
 */
class HttpSplitEditor internal constructor(
    private val project: Project,
    private val text: TextEditor,
) : TextEditor by text {
    private val response = HttpResponsePanel(project) { hideResponse() }
    private val splitter = JBSplitter(true, "tendril.http.response.split", 0.55f).apply {
        firstComponent = text.component
        secondComponent = response
        dividerWidth = 3
    }
    private val environments = ComboBox<String>()
    private val environmentRow = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 2)).apply {
        add(JBLabel("Env").apply { foreground = JBColor.GRAY; font = font.deriveFont(Font.PLAIN) })
        add(environments)
    }
    private val root = JPanel(BorderLayout()).apply {
        add(environmentRow, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
    }
    private var updatingEnvironments = false

    init {
        response.isVisible = false
        environments.toolTipText = "Variables of this environment fill the {{placeholders}} of a request"
        environments.addActionListener {
            if (!updatingEnvironments) HttpScratch.selectEnvironment(project, (environments.selectedItem as? String)?.takeIf { it != NONE })
        }
        reloadEnvironments()
    }

    override fun getComponent(): JComponent = root

    /** Whether the response part is showing: only after a request was sent from this tab. */
    internal val responseShown: Boolean get() = response.isVisible

    override fun getName() = "HTTP Request"

    override fun selectNotify() {
        text.selectNotify()
        reloadEnvironments()
    }

    // `by text` forwards only abstract methods; the interfaces' default methods are forwarded here
    override fun deselectNotify() = text.deselectNotify()
    override fun getFile(): VirtualFile? = text.file
    override fun getState(level: FileEditorStateLevel): FileEditorState = text.getState(level)
    override fun setState(state: FileEditorState, exactState: Boolean) = text.setState(state, exactState)
    override fun getBackgroundHighlighter(): BackgroundEditorHighlighter? = text.backgroundHighlighter
    override fun getCurrentLocation(): FileEditorLocation? = text.currentLocation
    override fun getStructureViewBuilder(): StructureViewBuilder? = text.structureViewBuilder
    override fun getFilesToRefresh(): List<VirtualFile> = text.filesToRefresh
    override fun getTabActions(): ActionGroup? = text.tabActions
    // isEditorLoaded is internal API (the Plugin Verifier fails on it): not overridden; the platform tracks loading
    // on the Editor itself, which getEditor() forwards

    /** Sends [block], a request of this file ([fileText]), and shows its response below the editor. */
    internal fun run(block: String, fileText: String) {
        reloadEnvironments()
        if (!response.isVisible) {
            response.isVisible = true
            splitter.revalidate()
        }
        response.runBlock(block, fileText)
    }

    private fun hideResponse() {
        response.isVisible = false
        splitter.revalidate()
        text.editor.contentComponent.requestFocusInWindow()
    }

    /** The environment choice shows only when the project has `http-client.env.json` files. */
    private fun reloadEnvironments() {
        val names = HttpEnvironments.load(project).keys.toList()
        environmentRow.isVisible = names.isNotEmpty()
        updatingEnvironments = true
        try {
            environments.removeAllItems()
            environments.addItem(NONE)
            names.forEach { environments.addItem(it) }
            environments.selectedItem = HttpScratch.selectedEnvironment(project)?.takeIf { it in names } ?: NONE
        } finally {
            updatingEnvironments = false
        }
    }

    override fun dispose() {
        Disposer.dispose(response)
        Disposer.dispose(text)
    }

    internal companion object {
        const val NONE = "(none)"

        /** The split editor showing [file], preferably the one of [editor]; opens the file when none does. */
        fun find(project: Project, file: VirtualFile, editor: Editor?): HttpSplitEditor? {
            val manager = FileEditorManager.getInstance(project)
            fun open() = manager.getAllEditors(file).filterIsInstance<HttpSplitEditor>()
            val all = open().ifEmpty { manager.openFile(file, true).filterIsInstance<HttpSplitEditor>() }
            return all.firstOrNull { it.editor == editor } ?: (manager.getSelectedEditor(file) as? HttpSplitEditor) ?: all.firstOrNull()
        }
    }
}
