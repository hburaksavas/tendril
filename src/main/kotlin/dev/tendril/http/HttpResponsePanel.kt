package dev.tendril.http

import com.intellij.icons.AllIcons
import com.intellij.ide.scratch.ScratchRootType
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.ui.InplaceButton
import com.intellij.ui.JBColor
import com.intellij.openapi.ui.popup.IconButton
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.JBUI
import dev.tendril.ui.Editors
import dev.tendril.ui.Palette
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.JToggleButton

/** Something that can open a request for editing. */
internal interface RequestHost {
    fun sendRequest(text: String)
}

/** Requests are written and run in a real `.http` editor tab; this is where they are opened. */
internal object HttpScratch {
    private const val ENV_KEY = "tendril.http.environment"

    fun selectedEnvironment(project: Project): String? =
        PropertiesComponent.getInstance(project).getValue(ENV_KEY)?.takeIf { it.isNotBlank() }

    fun selectEnvironment(project: Project, name: String?) =
        PropertiesComponent.getInstance(project).setValue(ENV_KEY, name.orEmpty())

    fun variables(project: Project): Map<String, String> =
        selectedEnvironment(project)?.let { HttpEnvironments.load(project)[it] }.orEmpty()

    /** Opens [text] as a scratch `.http` file; variables nobody defines get an empty `@name = ` line to fill in. */
    fun open(project: Project, text: String, fileName: String = "request.http") {
        // Creating a file is a write action; callers may be in a "modality any" callback, which is not write-safe.
        ApplicationManager.getApplication().invokeLater({ create(project, text, fileName) }, ModalityState.nonModal(), project.disposed)
    }

    private fun create(project: Project, text: String, fileName: String) {
        val known = variables(project).keys + HttpRequestText.fileVariables(text).keys
        val missing = HttpRequestText.variables(text).filter { it !in known }
        val content = missing.joinToString("") { "@$it = \n" } + text
        val file = ScratchRootType.getInstance().createScratchFile(project, fileName, null, content) ?: return
        // the caret goes to the first request line, below the variable lines to fill in
        val editors = FileEditorManager.getInstance(project)
            .openTextEditor(OpenFileDescriptor(project, file, missing.size, 0), true)
        editors?.caretModel?.moveToLogicalPosition(LogicalPosition(missing.size, 0))
    }
}

/**
 * The response of the request run from a `.http` editor, shown below it in the same tab: status, body (formatted)
 * and headers. [onClose], when given, is the close button of the header.
 */
internal class HttpResponsePanel(private val project: Project, private val onClose: (() -> Unit)? = null) : JPanel(BorderLayout()), com.intellij.openapi.Disposable {
    /** Covers the response with a spinner while a request waits. */
    private val loading = com.intellij.ui.components.JBLoadingPanel(BorderLayout(), this, 0)
    private val status = SimpleColoredComponent()
    private val body = Editors.viewer(project)
    private val headers = Editors.viewer(project)
    private val headerToggle = JToggleButton("Headers").apply {
        horizontalAlignment = JToggleButton.LEFT
        isContentAreaFilled = false
        border = dev.tendril.ui.Chrome.topRow(3, 8)
        isVisible = false
    }
    private var headerCount = 0

    /** The request in flight, with the timer that counts its seconds. */
    private var inFlight: java.util.concurrent.CompletableFuture<HttpResult>? = null
    private var ticker: javax.swing.Timer? = null
    private val cancel = com.intellij.ui.components.ActionLink("Cancel") { cancelRequest() }.apply { isVisible = false }

    init {
        val header = JPanel(BorderLayout()).apply {
            border = dev.tendril.ui.Chrome.topRow(4, 8)
            add(status.apply { border = JBUI.Borders.emptyRight(12) }, BorderLayout.CENTER)
            add(JPanel(java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 8, 0)).apply {
                isOpaque = false
                add(cancel)
                onClose?.let { close ->
                    add(InplaceButton(IconButton("Close the response", AllIcons.Actions.Close, AllIcons.Actions.CloseHovered)) {
                        cancelRequest()
                        close()
                    })
                }
            }, BorderLayout.EAST)
        }
        add(header, BorderLayout.NORTH)
        val headerSection = JPanel(BorderLayout()).apply {
            add(headerToggle, BorderLayout.NORTH)
            add(headers, BorderLayout.CENTER)
        }
        headers.isVisible = false
        headerToggle.addActionListener {
            updateHeaderVisibility()
            headerSection.revalidate()
            headerSection.repaint()
        }
        val response = JPanel(BorderLayout()).apply {
            add(headerSection, BorderLayout.NORTH)
            add(JPanel(BorderLayout()).apply {
                add(JBLabel("BODY").apply {
                    foreground = JBColor.GRAY
                    font = com.intellij.util.ui.UIUtil.getLabelFont(com.intellij.util.ui.UIUtil.FontSize.MINI)
                    border = dev.tendril.ui.Chrome.topRow(3, 8)
                }, BorderLayout.NORTH)
                add(body, BorderLayout.CENTER)
            }, BorderLayout.CENTER)
        }
        loading.add(response, BorderLayout.CENTER)
        add(loading, BorderLayout.CENTER)
    }

    override fun dispose() = cancelRequest()

    /** Runs a request taken from an editor file; variables come from the environment and the file's `@name = value` lines. */
    fun runBlock(block: String, fileText: String) {
        val variables = HttpScratch.variables(project) + HttpRequestText.fileVariables(fileText)
        val parsed = HttpRequestText.parse(block, variables).getOrElse {
            showError(it.message ?: "The request could not be read")
            return
        }
        execute(parsed)
    }

    /** Sends [parsed]; the status line counts the seconds until the answer, and Cancel abandons it. */
    private fun execute(parsed: ParsedRequest) {
        cancelRequest()
        var sending = "Sending ${parsed.method} ${parsed.url}"
        showHint(sending)
        // direct or through which proxy: the first question when an answer does not come (a PAC script may take a moment)
        ApplicationManager.getApplication().executeOnPooledThread {
            val route = runCatching { HttpExecutor.route(java.net.URI.create(parsed.url.trim())) }.getOrNull() ?: return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater { sending = "Sending ${parsed.method} ${parsed.url} ($route)" }
        }
        val started = System.currentTimeMillis()
        loading.setLoadingText("Waiting for the response")
        loading.startLoading()
        ticker = javax.swing.Timer(1000) {
            val seconds = (System.currentTimeMillis() - started) / 1000
            status.clear()
            status.append("$sending   $seconds s", SimpleTextAttributes.GRAYED_ATTRIBUTES)
            loading.setLoadingText("Waiting for the response   $seconds s")
        }.apply { start() }
        cancel.isVisible = true
        val future = runCatching { HttpExecutor.sendAsync(parsed) }.getOrElse { java.util.concurrent.CompletableFuture.failedFuture(it) }
        inFlight = future
        future.whenComplete { result, error ->
            ApplicationManager.getApplication().invokeLater({
                if (inFlight !== future) return@invokeLater // cancelled, or a newer request took its place
                stopWaiting()
                if (result != null) show(result) else showError("The request failed: ${HttpExecutor.describe(error, parsed.url)}")
            }, ModalityState.any())
        }
    }

    private fun stopWaiting() {
        inFlight = null
        ticker?.stop()
        ticker = null
        cancel.isVisible = false
        runCatching { loading.stopLoading() } // also on dispose, when the spinner may be gone
    }

    /** Abandons the request in flight, if any; also called when the editor tab closes. */
    internal fun cancelRequest() {
        val future = inFlight ?: return
        stopWaiting()
        future.cancel(true)
        showHint("Cancelled")
    }

    internal fun show(r: HttpResult) {
        val color = when (r.status) {
            in 200..299 -> Palette.OK
            in 300..399 -> Palette.REDIRECT
            else -> Palette.FAILED
        }
        status.clear()
        status.append("${r.status} ${HttpExecutor.reason(r.status)}".trim(), SimpleTextAttributes(SimpleTextAttributes.STYLE_BOLD, color))
        status.append("   ${r.millis} ms", SimpleTextAttributes.REGULAR_ATTRIBUTES)
        status.append("   ${size(r.bytes)}", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        val pretty = HttpExecutor.pretty(r.body).take(MAX_BODY)
        Editors.show(body, pretty, Editors.typeOf(pretty), "${r.status} response")
        Editors.show(headers, r.headers.joinToString("\n") { "${it.first}: ${it.second}" }, PlainTextFileType.INSTANCE)
        headerCount = r.headers.size
        headerToggle.isVisible = headerCount > 0
        headerToggle.isSelected = headerCount in 1..3
        updateHeaderVisibility()
        val lineHeight = headers.editor?.lineHeight ?: headers.getFontMetrics(headers.font).height
        headers.preferredSize = java.awt.Dimension(0, lineHeight * headerCount.coerceAtMost(6) + JBUI.scale(6))
        revalidate()
        repaint()
    }

    private fun updateHeaderVisibility() {
        val expanded = headerToggle.isSelected
        headerToggle.text = if (expanded) "Hide headers ($headerCount)" else "Show headers ($headerCount)"
        headers.isVisible = expanded
    }

    private fun showError(message: String) {
        status.clear()
        status.append(message, SimpleTextAttributes.ERROR_ATTRIBUTES)
        Editors.show(body, "", PlainTextFileType.INSTANCE)
        Editors.show(headers, "", PlainTextFileType.INSTANCE)
        headerToggle.isVisible = false
        headers.isVisible = false
    }

    private fun showHint(message: String) {
        status.clear()
        status.append(message, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        Editors.show(body, "", PlainTextFileType.INSTANCE)
        Editors.show(headers, "", PlainTextFileType.INSTANCE)
        headerToggle.isVisible = false
        headers.isVisible = false
    }

    private fun size(bytes: Int) = if (bytes < 1024) "$bytes B" else "%.1f KB".format(bytes / 1024.0)

    private companion object {
        const val MAX_BODY = 1_000_000
    }
}
