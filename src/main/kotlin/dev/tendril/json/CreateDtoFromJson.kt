package dev.tendril.json

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.intellij.icons.AllIcons
import com.intellij.ide.util.PackageChooserDialog
import com.intellij.ide.util.PackageUtil
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiNameHelper
import com.intellij.ui.EditorTextField
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.AlignY
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import dev.tendril.json.DtoFromJson.Style
import dev.tendril.ui.Editors
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/** Asks for the name, the kind and the package of a DTO made from [json], with the code it will write as a preview. */
internal class CreateDtoDialog(private val project: Project, private val json: JsonElement, suggestedName: String) :
    DialogWrapper(project) {

    private val name = JBTextField(suggestedName, 24)
    private val style = ComboBox(Style.entries.toTypedArray()).apply {
        renderer = SimpleListCellRenderer.create("") { it.label }
        selectedItem = Style.entries.firstOrNull { it.name == PropertiesComponent.getInstance(project).getValue(STYLE_KEY) } ?: Style.RECORD
    }
    private val packageField = TextFieldWithBrowseButton().apply {
        text = PropertiesComponent.getInstance(project).getValue(PACKAGE_KEY).orEmpty()
        addActionListener {
            val chooser = PackageChooserDialog("Package of the DTO", project)
            chooser.selectPackage(text)
            if (chooser.showAndGet()) chooser.selectedPackage?.let { text = it.qualifiedName }
        }
    }
    private val preview: EditorTextField = Editors.viewer(project).apply { preferredSize = JBUI.size(620, 380) }

    init {
        title = "Create DTO from JSON"
        setOKButtonText("Create")
        val refresh = object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = updatePreview()
        }
        name.document.addDocumentListener(refresh)
        packageField.textField.document.addDocumentListener(refresh)
        style.addActionListener { updatePreview() }
        init()
        updatePreview()
    }

    val chosenStyle: Style get() = style.selectedItem as Style
    val chosenName: String get() = name.text.trim()
    val chosenPackage: String get() = packageField.text.trim()

    fun source(): String = DtoFromJson.generate(json, chosenName, chosenStyle, chosenPackage)

    private fun updatePreview() {
        val text = runCatching { source() }.getOrElse { it.message ?: "The DTO cannot be made" }
        Editors.show(preview, text, FileTypeManager.getInstance().getFileTypeByExtension(chosenStyle.extension))
    }

    override fun createCenterPanel(): JComponent = panel {
        row("Name:") { cell(name).align(AlignX.FILL) }
        row("Kind:") { cell(style) }
        row("Package:") { cell(packageField).align(AlignX.FILL).comment("Leave it empty for the default package") }
        row { cell(preview).align(AlignX.FILL).align(AlignY.FILL) }.resizableRow()
    }

    override fun getPreferredFocusedComponent(): JComponent = name

    override fun doValidate(): ValidationInfo? {
        val helper = PsiNameHelper.getInstance(project)
        if (!helper.isIdentifier(chosenName)) return ValidationInfo("Not a valid class name", name)
        if (chosenPackage.isNotEmpty() && !helper.isQualifiedName(chosenPackage)) return ValidationInfo("Not a valid package name", packageField)
        return null
    }

    override fun doOKAction() {
        PropertiesComponent.getInstance(project).setValue(STYLE_KEY, chosenStyle.name)
        PropertiesComponent.getInstance(project).setValue(PACKAGE_KEY, chosenPackage)
        super.doOKAction()
    }

    private companion object {
        const val STYLE_KEY = "tendril.dto.style"
        const val PACKAGE_KEY = "tendril.dto.package"
    }
}

/** Creating the DTO: asks with [CreateDtoDialog], writes the file in the chosen package and opens it. */
internal object CreateDtoFromJson {

    /** Parses [text] (a part of it when that part is selected); null with a message when it is not JSON. */
    fun parse(text: String): JsonElement? = (runCatching { JsonParser.parseString(text) }.getOrNull() ?: CutJson.close(text)?.json)
        ?.takeIf { it.isJsonObject || (it.isJsonArray && it.asJsonArray.any { e -> e.isJsonObject }) }

    fun run(project: Project, text: String, suggestedName: String) {
        val json = parse(text) ?: run {
            Messages.showErrorDialog(project, "A DTO is made from a JSON object, or an array of objects, that parses.", "Create DTO from JSON")
            return
        }
        val dialog = CreateDtoDialog(project, json, suggestedName)
        if (!dialog.showAndGet()) return
        val style = dialog.chosenStyle
        val source = runCatching { dialog.source() }.getOrElse {
            Messages.showErrorDialog(project, it.message, "Create DTO from JSON")
            return
        }
        // the folder of the package, created when it is missing; several source roots: the IDE asks which
        val directory = PackageUtil.findOrCreateDirectoryForPackage(project, dialog.chosenPackage, null, true) ?: return
        val fileName = "${dialog.chosenName}.${style.extension}"
        if (directory.findFile(fileName) != null) {
            Messages.showErrorDialog(project, "$fileName already exists in ${directory.virtualFile.presentableUrl}.", "Create DTO from JSON")
            return
        }
        write(directory, fileName, style, source)?.virtualFile?.let { FileEditorManager.getInstance(project).openFile(it, true) }
    }

    /** Adds the file [fileName] holding [source] to [directory], as one undoable command. */
    internal fun write(directory: com.intellij.psi.PsiDirectory, fileName: String, style: Style, source: String): com.intellij.psi.PsiFile? =
        WriteCommandAction.writeCommandAction(directory.project).withName("Create DTO from JSON").compute<com.intellij.psi.PsiElement, RuntimeException> {
            val type = FileTypeManager.getInstance().getFileTypeByExtension(style.extension)
            directory.add(PsiFileFactory.getInstance(directory.project).createFileFromText(fileName, type, source))
        } as? com.intellij.psi.PsiFile

    /**
     * A class name for a body: `POST /orders/{id} response` → `OrderResponse`, `orders.created` → `OrdersCreated`,
     * a file `customer-list.json` → `CustomerList`.
     */
    fun suggestName(title: String): String {
        val tokens = title.trim().removeSuffix(".json").split(' ').filter { it.isNotEmpty() }
        val part = tokens.lastOrNull()?.takeIf { tokens.size > 1 && (it == "request" || it == "response") }
        val path = tokens.firstOrNull { it.startsWith("/") }
        val subject = if (path != null) {
            // the last segment that names something: not `{id}`, not `7`
            path.split('/').lastOrNull { it.isNotEmpty() && !it.startsWith("{") && !it.all(Char::isDigit) }
                ?.let { DtoFromJson.singular(it).removeSuffix("Item") }
        } else {
            DtoFromJson.typeName(tokens.filterNot { it == part || it in HTTP_METHODS || it.all(Char::isDigit) }.joinToString(" "))
        }
        return subject.orEmpty().ifEmpty { "Dto" } + part?.replaceFirstChar(Char::uppercase).orEmpty()
    }

    private val HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
}

/** "Create DTO from JSON…" in the context menu of every body Tendril shows. */
internal class CreateDtoFromBodyAction(private val field: EditorTextField) :
    DumbAwareAction("Create DTO from JSON…", "Write a Java record, Lombok class or Kotlin data class that fits this JSON", AllIcons.Nodes.Record) {

    override fun getActionUpdateThread() = ActionUpdateThread.EDT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = field.project != null && dev.tendril.ui.JsonTabs.openable(field.text) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = field.project ?: return
        val selected = field.editor?.selectionModel?.selectedText?.takeIf { CreateDtoFromJson.parse(it) != null }
        val text = selected ?: dev.tendril.ui.JsonTabs.openable(field.text) ?: return
        CreateDtoFromJson.run(project, text, CreateDtoFromJson.suggestName(Editors.titleOf(field)))
    }
}

/** "Create DTO from JSON…" in the editor of a JSON file (a JSON tab included). */
class CreateDtoFromJsonFileAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && e.getData(CommonDataKeys.EDITOR) != null &&
            file != null && file.fileType == Editors.jsonType() && file.fileType != com.intellij.openapi.fileTypes.PlainTextFileType.INSTANCE
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val selected = editor.selectionModel.selectedText?.takeIf { CreateDtoFromJson.parse(it) != null }
        CreateDtoFromJson.run(project, selected ?: editor.document.text, CreateDtoFromJson.suggestName(file.name))
    }
}
