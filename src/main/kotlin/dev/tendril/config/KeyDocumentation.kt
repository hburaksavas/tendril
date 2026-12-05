package dev.tendril.config

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction
import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.ModificationTracker
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.PsiPrimitiveType
import com.intellij.psi.PsiVariable
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.jps.model.java.JavaResourceRootType
import org.jetbrains.jps.model.java.JavaSourceRootType
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.UVariable
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.toUElement

/**
 * The project's own `META-INF/additional-spring-configuration-metadata.json` files, read from the sources so that a key
 * documented there counts as known at once (the copy in the build output only appears after a build), and written to
 * by "Document this key".
 */
object ProjectMetadataFiles {
    const val NAME = "additional-spring-configuration-metadata.json"
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    /** The metadata files in the project's own content. Needs a read action. */
    fun files(project: Project): List<VirtualFile> =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(
                FilenameIndex.getVirtualFilesByName(NAME, GlobalSearchScope.projectScope(project))
                    .filter { it.parent?.name == "META-INF" }.sortedBy { it.path },
                VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                ProjectRootModificationTracker.getInstance(project),
            )
        }

    /** Changes when one of the files is edited (saved or not), added or removed. */
    fun tracker(project: Project): ModificationTracker = ModificationTracker {
        files(project).sumOf { f -> FileDocumentManager.getInstance().getCachedDocument(f)?.modificationStamp ?: f.modificationStamp } +
            VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS.modificationCount
    }

    /** Properties the project documents itself. Needs a read action. */
    fun properties(project: Project): List<SpringProperty> =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(files(project).flatMap { parse(text(it)) }, tracker(project))
        }

    fun isDocumented(project: Project, key: String): Boolean {
        val norm = MetadataIndex.normalize(key)
        return properties(project).any { MetadataIndex.normalize(it.name) == norm }
    }

    private fun text(file: VirtualFile): String =
        FileDocumentManager.getInstance().getCachedDocument(file)?.text ?: String(file.contentsToByteArray(), file.charset)

    internal fun parse(text: String): List<SpringProperty> = try {
        JsonParser.parseString(text).asJsonObject.getAsJsonArray("properties")?.mapNotNull { el ->
            val o = el.asJsonObject
            val name = o.get("name")?.asString ?: return@mapNotNull null
            SpringProperty(
                name, o.get("type")?.asString, o.get("description")?.asString,
                o.get("defaultValue")?.let { if (it.isJsonPrimitive) it.asString else it.toString() },
            )
        }.orEmpty()
    } catch (_: Exception) {
        emptyList() // half-typed JSON must not break the config inspections
    }

    /**
     * [text] of a metadata file with [property] added to `properties` (or the entry of the same name replaced). A
     * blank or broken text starts a new document.
     */
    internal fun withProperty(text: String, property: SpringProperty): String {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: JsonObject()
        val properties = root.getAsJsonArray("properties") ?: JsonArray().also { root.add("properties", it) }
        val entry = JsonObject().apply {
            addProperty("name", property.name)
            property.type?.let { addProperty("type", it) }
            property.description?.takeIf { it.isNotBlank() }?.let { addProperty("description", it) }
            property.defaultValue?.let { add("defaultValue", defaultJson(it, property.type)) }
        }
        val existing = properties.indexOfFirst { it.isJsonObject && it.asJsonObject.get("name")?.asString == property.name }
        if (existing >= 0) properties.set(existing, entry) else properties.add(entry)
        return gson.toJson(root) + "\n"
    }

    private fun defaultJson(value: String, type: String?): JsonPrimitive = when (type) {
        "java.lang.Boolean" -> value.toBooleanStrictOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(value)
        "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte" ->
            value.toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(value)
        "java.lang.Double", "java.lang.Float" -> value.toDoubleOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(value)
        else -> JsonPrimitive(value)
    }

    /** The metadata file of [module], created under its main resources (else its sources) when it has none. */
    fun fileFor(module: Module, create: Boolean): VirtualFile? {
        val rm = ModuleRootManager.getInstance(module)
        val roots = rm.getSourceRoots(JavaResourceRootType.RESOURCE) + rm.getSourceRoots(JavaSourceRootType.SOURCE)
        roots.firstNotNullOfOrNull { it.findFileByRelativePath("META-INF/$NAME") }?.let { return it }
        if (!create) return null
        val root = roots.firstOrNull() ?: return null
        val dir = VfsUtil.createDirectoryIfMissing(root, "META-INF") ?: return null
        return dir.createChildData(this, NAME)
    }

    /** Writes [property] into [module]'s metadata file, as one undoable command, and opens it at the entry. */
    fun document(project: Project, module: Module, property: SpringProperty, open: Boolean = true) {
        WriteCommandAction.writeCommandAction(project).withName("Document '${property.name}'").run<RuntimeException> {
            val file = fileFor(module, create = true) ?: return@run
            val document = FileDocumentManager.getInstance().getDocument(file) ?: return@run
            document.setText(withProperty(document.text, property))
            FileDocumentManager.getInstance().saveDocument(document)
            if (open) {
                val offset = document.text.indexOf("\"${property.name}\"").coerceAtLeast(0)
                OpenFileDescriptor(project, file, offset).navigate(true)
            }
        }
        DaemonCodeAnalyzer.getInstance(project).restart("Tendril documented key")
    }

    /** Metadata type of a Java / Kotlin type: primitives become their wrapper, as the annotation processor writes them. */
    fun metadataType(variable: PsiVariable?): String? {
        val type = variable?.type ?: return null
        return (type as? PsiPrimitiveType)?.boxedTypeName ?: type.canonicalText
    }

    /** Guesses the type of a key from a value written in a config file. */
    fun typeOfValue(value: String?): String? {
        val v = value?.trim() ?: return null
        return when {
            v.isEmpty() -> null
            v == "true" || v == "false" -> "java.lang.Boolean"
            v.toIntOrNull() != null -> "java.lang.Integer"
            v.toLongOrNull() != null -> "java.lang.Long"
            else -> "java.lang.String"
        }
    }
}

/** Asks for a description, then writes [key] into the metadata file. Shared by the intention and the quick fix. */
private fun documentInteractively(project: Project, module: Module, key: String, type: String?, default: String?) {
    val description = Messages.showInputDialog(
        project, "Description of '$key' (shown in completion and documentation):", "Document Configuration Key",
        null, "", null,
    ) ?: return
    ProjectMetadataFiles.document(project, module, SpringProperty(key, type, description.trim(), default))
}

/**
 * Alt+Enter on a key inside `@Value("${...}")` that no metadata describes: adds it with its type, its `:default` and a
 * description to `additional-spring-configuration-metadata.json`, so completion and the documentation popup know it.
 */
class DocumentValueKeyIntention : PsiElementBaseIntentionAction() {
    override fun getFamilyName() = "Document configuration key"

    override fun startInWriteAction() = false

    override fun generatePreview(project: Project, editor: Editor, file: com.intellij.psi.PsiFile) = IntentionPreviewInfo.EMPTY

    override fun isAvailable(project: Project, editor: Editor?, element: PsiElement): Boolean {
        val found = placeholderAt(element, editor ?: return false) ?: return false
        val module = ModuleUtilCore.findModuleForPsiElement(element) ?: return false
        if (ConfigMetadata.libraryIndex(module).propertyByKey(found.first) != null) return false
        if (ProjectMetadataFiles.isDocumented(project, found.first)) return false
        text = "Document '${found.first}' in $NAME_SHORT"
        return true
    }

    override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
        val (key, default) = placeholderAt(element, editor ?: return) ?: return
        val module = ModuleUtilCore.findModuleForPsiElement(element) ?: return
        val host = PsiTreeUtil.getParentOfType(element, PsiLanguageInjectionHost::class.java, false)
        val variable = host?.toUElement()?.getParentOfType<UVariable>()?.javaPsi as? PsiVariable
        documentInteractively(project, module, key, ProjectMetadataFiles.metadataType(variable), default)
    }

    private companion object {
        const val NAME_SHORT = "additional metadata"
        val PLACEHOLDER = Regex("""\$\{\s*([^}:\s]+)\s*(?::([^}]*))?}""")

        /** The key and default of the `@Value` placeholder under the caret. */
        fun placeholderAt(element: PsiElement, editor: Editor): Pair<String, String?>? {
            val host = placeholderHost(PsiTreeUtil.getParentOfType(element, PsiLanguageInjectionHost::class.java, false))
                ?: return null
            if (host.toUElement()?.getParentOfType<UAnnotation>()?.qualifiedName != ProjectConfigProperties.VALUE) return null
            val caret = editor.caretModel.offset - host.textRange.startOffset
            val match = PLACEHOLDER.findAll(host.text).firstOrNull { caret in it.range.first..it.range.last + 1 } ?: return null
            val key = match.groupValues[1]
            if ('.' !in key) return null // an environment variable
            return key to match.groups[2]?.value
        }
    }
}

/** Quick fix on an unknown key in a config file: documents it, with a type guessed from its value. */
internal class DocumentConfigKeyFix(private val key: String) : LocalQuickFix {
    override fun getFamilyName() = "Document configuration key"

    override fun getName() = "Document '$key' in additional metadata"

    override fun startInWriteAction() = false

    override fun generatePreview(project: Project, previewDescriptor: ProblemDescriptor) = IntentionPreviewInfo.EMPTY

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val element = descriptor.psiElement ?: return
        val module = ModuleUtilCore.findModuleForPsiElement(element) ?: return
        val value = ConfigProfiles.valuesOf(element.parent ?: return).joinToString(",").takeIf { it.isNotEmpty() }
        documentInteractively(project, module, key, ProjectMetadataFiles.typeOfValue(value), null)
    }
}
