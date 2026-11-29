package dev.tendril.openapi

import com.intellij.ide.util.PackageChooserDialog
import com.intellij.ide.util.TreeClassChooserFactory
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SimpleListCellRenderer
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import dev.tendril.calls.ServiceMapStore
import dev.tendril.calls.clientgen.ClientTargets
import dev.tendril.calls.clientgen.DtoStyle
import dev.tendril.calls.clientgen.TargetClient
import dev.tendril.calls.clientgen.TargetInfo
import dev.tendril.config.TendrilSettings
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.event.DocumentEvent

/**
 * Generate Feign Client from API Docs: the selected operations as methods of an existing interface (a Feign client
 * of the project, or any interface the user picks) or of a new client, with DTOs for the bodies and responses,
 * written as records or classes, in `request` / `response` packages next to the client or in one package.
 */
internal class GenerateFeignClientDialog(
    private val source: Project,
    private val doc: OpenApiDoc,
    private val apiSource: ApiSource,
    private val operations: List<ApiOperation>,
) : DialogWrapper(source) {
    private sealed interface Target {
        data class Existing(val client: TargetClient) : Target
        data object New : Target
    }

    private val projects = ComboBox(targets(source).toTypedArray()).apply {
        renderer = SimpleListCellRenderer.create("") { p -> if (p == source) "${p.name} (this project)" else p.name }
    }
    private val target = ComboBox<Target>().apply {
        renderer = SimpleListCellRenderer.create("") { item ->
            when (item) {
                is Target.Existing -> item.client.name + (if (item.client.callsService) "   calls ${service()}" else "") +
                    "   ${item.client.packageName}"
                Target.New, null -> "New client…"
            }
        }
    }
    private val chooseClass = JButton("Choose…").apply { toolTipText = "Any interface of the project, such as a client you wrote yourself" }
    private val clientName = JBTextField(defaultClientName())
    private val packageField = TextFieldWithBrowseButton().apply {
        addActionListener {
            val project = selectedProject() ?: return@addActionListener
            val chooser = PackageChooserDialog("Package of the New Client", project)
            if (chooser.showAndGet()) chooser.selectedPackage?.qualifiedName?.let { text = it }
        }
    }
    private val withUrl = JBCheckBox()
    private val methodName = JBTextField(operations.singleOrNull()?.let(OpenApiClients::methodName).orEmpty())
    private val splitDtos = JBRadioButton("In request and response packages next to the client", true)
    private val onePackage = JBRadioButton("In one package:")
    private val dtoPackage = JBTextField()
    private val records = JBRadioButton("Records", true)
    private val classes = JBRadioButton("Classes")
    private val requestParams = JBRadioButton("One @RequestParam each", true)
    private val queryObject = JBRadioButton("One object with @SpringQueryMap (operations with 2 or more)")
    private val authorization = JBCheckBox("Authorization header parameter on every method")
    private val reuse = JBCheckBox("Use classes of the same name that the project has already")
    private val summary = JBLabel().apply { foreground = UIUtil.getContextHelpForeground() }
    private val notes = JBLabel().apply { foreground = com.intellij.ui.JBColor.ORANGE }
    private var info: TargetInfo? = null
    private val queryCount = operations.maxOfOrNull { op -> op.parameters.count { it.location == "query" } } ?: 0

    init {
        title = if (operations.size == 1) "Generate Feign Client Method for ${operations.single().method} ${operations.single().path}"
        else "Generate Feign Client for ${operations.size} Operations"
        setOKButtonText("Generate")
        // three or more query parameters read better as one object
        if (queryCount >= 3) {
            requestParams.isSelected = false // a button group keeps the first selected button it is given
            queryObject.isSelected = true
        }
        authorization.isSelected = OpenApiClients.hasSecurity(doc) ||
            operations.any { op -> op.parameters.any { it.location == "header" && it.name.equals("authorization", ignoreCase = true) } }
        projects.addActionListener { analyze() }
        target.addActionListener { refresh() }
        chooseClass.addActionListener { chooseInterface() }
        val listener = object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refresh()
        }
        listOf(clientName, methodName, dtoPackage, packageField.textField).forEach { it.document.addDocumentListener(listener) }
        listOf(withUrl, splitDtos, onePackage, records, classes, requestParams, queryObject, authorization, reuse)
            .forEach { it.addItemListener { refresh() } }
        init()
        analyze()
    }

    private fun service() = OpenApiClients.serviceName(apiSource, doc)

    private fun defaultClientName(): String =
        OpenApiClients.className(service()).let { if (it.endsWith("Client")) it else "${it}Client" }

    override fun createCenterPanel(): JComponent = panel {
        row("Project:") { cell(projects).align(Align.FILL) }
        row("Write to:") {
            cell(target).align(Align.FILL).resizableColumn()
            cell(chooseClass)
        }
        row("New client:") { cell(clientName).align(Align.FILL) }
        row("Package:") { cell(packageField).align(Align.FILL) }
        row("") { cell(withUrl) }
        if (operations.size == 1) row("Method name:") { cell(methodName).align(Align.FILL) }
        // radio buttons belong to a group of the UI DSL, which also makes them exclusive
        group("Request and Response Classes") {
            buttonsGroup {
                row { cell(splitDtos) }
                row {
                    cell(onePackage)
                    cell(dtoPackage).align(Align.FILL).resizableColumn()
                }
            }
            buttonsGroup {
                row("Java classes as:") {
                    cell(records)
                    cell(classes)
                }
            }
            row { cell(reuse) }
        }
        group("Parameters") {
            buttonsGroup {
                row("Query parameters:") {
                    cell(requestParams)
                    cell(queryObject)
                }.enabled(queryCount >= 2)
            }
            row { cell(authorization) }
        }
        row { cell(notes).align(Align.FILL) }
        row { cell(summary).align(Align.FILL) }
    }.apply { preferredSize = JBUI.size(680, preferredSize.height) }

    private fun selectedProject(): Project? = projects.selectedItem as? Project

    private fun options() = OpenApiClients.Options(queryObject = queryCount >= 2 && queryObject.isSelected, authorization = authorization.isSelected)

    private fun built() = OpenApiClients.build(doc, apiSource, operations, options())

    private fun analyze() {
        val project = selectedProject() ?: return
        if (DumbService.isDumb(project)) {
            info = null
            notes.text = "${project.name} is indexing: try again in a moment"
            return
        }
        val analyzed = ClientTargets.analyze(project, built().endpoints.first())
        info = analyzed
        target.removeAllItems()
        analyzed.clients.forEach { target.addItem(Target.Existing(it)) }
        target.addItem(Target.New)
        target.selectedIndex = if (analyzed.clients.firstOrNull()?.callsService == true) 0 else analyzed.clients.size
        packageField.text = analyzed.defaultPackage
        withUrl.isSelected = analyzed.usesUrl || apiSource.baseUrl != null
        refresh()
    }

    /** Any interface of the target project, picked from the class chooser. */
    private fun chooseInterface() {
        val project = selectedProject() ?: return
        val chooser = TreeClassChooserFactory.getInstance(project).createNoInnerClassesScopeChooser(
            "Interface for the Methods", GlobalSearchScope.projectScope(project), { it.isInterface && !it.isAnnotationType }, null,
        )
        chooser.showDialog()
        val cls = chooser.selected ?: return
        val client = ClientTargets.clientOf(project, cls)
        val existing = (0 until target.itemCount).map { target.getItemAt(it) }
            .firstOrNull { it is Target.Existing && it.client.qualifiedName == client.qualifiedName }
        if (existing != null) target.selectedItem = existing
        else Target.Existing(client).let { target.insertItemAt(it, 0); target.selectedItem = it }
    }

    private fun existing(): TargetClient? = (target.selectedItem as? Target.Existing)?.client

    private var refreshing = false

    /** Setting a field below fires its own document event; the guard keeps that from starting another refresh. */
    private fun refresh() {
        if (refreshing) return
        refreshing = true
        try {
            update()
        } finally {
            refreshing = false
        }
    }

    private fun update() {
        val isNew = existing() == null
        clientName.isEnabled = isNew
        packageField.isEnabled = isNew
        withUrl.isEnabled = isNew
        dtoPackage.isEnabled = onePackage.isSelected
        val kotlin = existing()?.kotlin ?: info?.kotlin ?: false
        records.isEnabled = !kotlin
        classes.isEnabled = !kotlin
        classes.text = if (info?.lombok == true) "Classes (Lombok @Data)" else "Classes with getters and setters"
        val base = (apiSource.baseUrl ?: doc.servers.firstOrNull())?.trimEnd('/')?.removeSuffix(OpenApiClients.basePath(doc)) ?: "http://localhost:8080"
        withUrl.text = "Give a url property with the document's address as default (\${${service()}.url:$base})"
        if (!dtoPackage.isEnabled || dtoPackage.text.isBlank()) {
            val pkg = existing()?.packageName ?: packageField.text.trim()
            dtoPackage.text = if (pkg.isEmpty()) "dto" else "$pkg.dto"
        }
        val plan = runCatching { plan() }.getOrNull()
        summary.text = plan?.let { "<html>${it.summary}</html>" }.orEmpty()
        notes.text = plan?.notes?.takeIf { it.isNotEmpty() }?.let { "<html>${it.joinToString("<br>")}</html>" }.orEmpty()
    }

    private fun choice(): ClientTargets.Choice {
        val selected = existing()
        val pkg = selected?.packageName ?: packageField.text.trim()
        return ClientTargets.Choice(
            client = selected, newClientName = clientName.text.trim(), packageName = pkg,
            dtoPackage = dtoPackage.text.trim().ifEmpty { if (pkg.isEmpty()) "dto" else "$pkg.dto" },
            methodName = methodName.text.trim(), withUrl = withUrl.isSelected,
            dtoStyle = if (classes.isSelected) DtoStyle.CLASS else DtoStyle.RECORD,
            splitDtos = splitDtos.isSelected, reuseExisting = reuse.isSelected,
        )
    }

    fun plan(): ClientTargets.Plan? {
        val i = info ?: return null
        val result = built()
        val endpoints = if (operations.size == 1 && methodName.text.isNotBlank()) {
            result.endpoints.map { it.copy(methodName = methodName.text.trim()) }
        } else result.endpoints
        return ClientTargets.planMany(i, endpoints, result.dtos, choice())
    }

    override fun doValidate(): ValidationInfo? {
        val identifier = Regex("[A-Za-z_][A-Za-z0-9_]*")
        val pkg = Regex("([A-Za-z_][A-Za-z0-9_]*)(\\.[A-Za-z_][A-Za-z0-9_]*)*")
        if (info == null) return ValidationInfo("Choose a project that has finished indexing", projects)
        if (operations.size == 1 && !identifier.matches(methodName.text.trim())) return ValidationInfo("Not a method name", methodName)
        if (existing() == null && !identifier.matches(clientName.text.trim())) return ValidationInfo("Not a class name", clientName)
        if (existing() == null && packageField.text.isNotBlank() && !pkg.matches(packageField.text.trim())) {
            return ValidationInfo("Not a package name", packageField.textField)
        }
        if (onePackage.isSelected && !pkg.matches(dtoPackage.text.trim())) return ValidationInfo("Not a package name", dtoPackage)
        return null
    }

    /** Writes what the dialog decided and says what was done. */
    fun generate() {
        val plan = plan() ?: return
        ClientTargets.write(plan).onSuccess { kept ->
            val lines = plan.notes + kept.map { "$it was there already and is kept" }
            NotificationGroupManager.getInstance().getNotificationGroup("Tendril")
                ?.createNotification("${plan.summary} in ${plan.info.project.name}.${lines.joinToString("") { "<br>$it" }}", NotificationType.INFORMATION)
                ?.notify(plan.info.project)
        }.onFailure { Messages.showErrorDialog(source, it.message ?: it.javaClass.simpleName, "Generate Feign Client") }
    }

    private companion object {
        /** Open projects to write to: this one first (a client of its own API is rare, but the docs may be of a called service). */
        fun targets(project: Project): List<Project> {
            val linked = TendrilSettings.getInstance(project).state.linkedProjects.map(ServiceMapStore::normalise).toSet()
            return ProjectManager.getInstance().openProjects.filter { !it.isDisposed }
                .sortedWith(compareBy({ it != project }, { it.basePath?.let(ServiceMapStore::normalise) !in linked }, { it.name }))
        }
    }
}
