package dev.tendril.config

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.lang.properties.psi.Property
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiVariable
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.impl.cache.CacheManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLMapping
import java.util.concurrent.ConcurrentHashMap

/** Whether anything in the project reads a configuration key. */
object ConfigUsages {
    /** Files a key may be read from: code, Spring / logback XML, and the values of other config entries. */
    private val READER_EXTENSIONS = setOf("java", "kt", "kts", "groovy", "xml", "yml", "yaml", "properties")
    private val WORD_SEPARATORS = Regex("""[.\-\[\]]""")

    /**
     * True when code reads [key]: `@Value`, `@ConfigurationProperties` (a field, or a key below a map field) and
     * `@FeignClient` through the project scan, or a string anywhere in code, XML or another config value that contains
     * the key (`env.getProperty("app.mode")`, `@ConditionalOnProperty("app.mode")`, `${app.mode}`). Needs a read action.
     */
    fun isRead(project: Project, key: String): Boolean = isReadByScan(project, key) || isInText(project, key)

    /** The project scan: [key] itself, a key below it, or a map / collection field above it. */
    fun isReadByScan(project: Project, key: String): Boolean {
        val scan = ConfigMetadata.ownScan(project)
        val norm = MetadataIndex.normalize(key)
        if (scan.consumes(norm)) return true
        var parent = norm
        while ('.' in parent) {
            parent = parent.substringBeforeLast('.')
            if (scan.byKey[parent].orEmpty().any { isContainer(it) }) return true
        }
        return false
    }

    private fun isContainer(element: PsiElement): Boolean {
        val type = (element as? PsiVariable)?.type ?: return false
        val cls = PsiUtil.resolveClassInClassTypeOnly(type) ?: return false
        return InheritanceUtil.isInheritor(cls, "java.util.Map") || InheritanceUtil.isInheritor(cls, "java.util.Collection")
    }

    private val CONFIG_EXTENSIONS = setOf("yml", "yaml", "properties")
    private val CODE_LANGUAGES = setOf("JAVA", "kotlin", "Groovy", "XML")

    private data class Usage(val revision: Long, val code: Boolean, val readers: Set<VirtualFile>) {
        val read get() = code || readers.isNotEmpty()
    }

    // A key's definition is not a read. Retain only actual readers and update their
    // membership for files edited since the last query, including newly added references.
    private fun isInText(project: Project, key: String): Boolean {
        val stats = ConfigPerformance.get(project)
        val cache = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(
                ConcurrentHashMap<String, Usage>(),
                PsiModificationTracker.getInstance(project).forLanguages { it.id in CODE_LANGUAGES },
                ProjectRootModificationTracker.getInstance(project),
                DumbService.getInstance(project).modificationTracker,
                VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                stats.generation,
            )
        }
        val previous = cache[key]
        if (previous != null) {
            stats.reused.incrementAndGet()
            if (previous.code || previous.revision == stats.revision) return previous.read
        }
        val norm = MetadataIndex.normalize(key)
        val manager = PsiManager.getInstance(project)
        val scope = GlobalSearchScope.projectScope(project)
        fun reads(file: VirtualFile): Boolean {
            ProgressManager.checkCanceled()
            return manager.findFile(file)?.let { norm in configValues(it) } == true
        }
        val usage = if (previous != null) {
            var readers = previous.readers
            for ((file, revision) in stats.changedFiles) {
                if (revision <= previous.revision) continue
                val read = file.isValid && scope.contains(file) && reads(file)
                if (read != (file in readers)) readers = if (read) readers + file else readers - file
            }
            Usage(stats.revision, false, readers)
        } else {
            val words = key.split(WORD_SEPARATORS).filter { it.length >= 2 }.toSet()
            if (words.isEmpty()) return false
            stats.searches.incrementAndGet()
            val configs = mutableListOf<VirtualFile>()
            val code = mutableListOf<VirtualFile>()
            CacheManager.getInstance(project).processVirtualFilesWithAllWords(
                words, UsageSearchContext.ANY, scope, false,
            ) { file ->
                val ext = file.extension?.lowercase()
                if (ext in CONFIG_EXTENSIONS) configs += file
                else if (ext in READER_EXTENSIONS) code += file
                true
            }
            val read = code.any { file ->
                ProgressManager.checkCanceled()
                manager.findFile(file)?.let { codeReads(it, norm) } == true
            }
            Usage(stats.revision, read, if (read) emptySet() else configs.filterTo(mutableSetOf(), ::reads))
        }
        if (cache.size >= 20_000 && previous == null) cache.clear()
        cache[key] = usage
        return usage.read
    }

    private fun codeReads(file: PsiFile, norm: String): Boolean = leaves(file).any { leaf ->
        leaf.textLength >= norm.length && MetadataIndex.normalize(leaf.text).contains(norm)
    }

    /** Everything in a config file but its keys, normalized, one token per line. */
    private fun configValues(file: PsiFile): String = CachedValuesManager.getCachedValue(file) {
        val text = leaves(file).filterNot { isConfigKeyPart(it) }.joinToString("\n") { MetadataIndex.normalize(it.text) }
        CachedValueProvider.Result.create(text, file)
    }

    private fun leaves(file: PsiFile): Sequence<PsiElement> =
        generateSequence(PsiTreeUtil.firstChild(file)) { PsiTreeUtil.nextLeaf(it) }
            .onEach { ProgressManager.checkCanceled() }
            .filter { it !is PsiWhiteSpace }

    /** The key of a config entry (the place that defines the key, not one that reads it). */
    private fun isConfigKeyPart(element: PsiElement): Boolean {
        PsiTreeUtil.getParentOfType(element, Property::class.java, false)?.let { property ->
            val keyNode = property.firstChild ?: return false
            return PsiTreeUtil.isAncestor(keyNode, element, false) || element === property
        }
        val kv = PsiTreeUtil.getParentOfType(element, YAMLKeyValue::class.java, false) ?: return false
        val value = kv.value
        return value == null || !PsiTreeUtil.isAncestor(value, element, false)
    }
}

/**
 * A custom key (one you told the unknown-key check to ignore) that no metadata describes and nothing in the project
 * reads any more: left over from removed code, or misspelled. The unknown-key check stays silent about such keys, so this
 * is the warning that says they do nothing.
 */
abstract class UnusedConfigKeyInspection : LocalInspectionTool() {

    protected fun check(holder: ProblemsHolder, entry: PsiElement, at: PsiElement, key: String) {
        val project = entry.project
        if (!TendrilSettings.getInstance(project).isIgnored(key)) return // the unknown-key warning speaks for it
        val module = ModuleUtilCore.findModuleForPsiElement(entry) ?: return
        val library = ConfigMetadata.libraryIndex(module)
        if (library.properties.isEmpty() || library.isKnown(key)) return
        if (ProjectMetadataFiles.isDocumented(project, key)) return
        if (ConfigUsages.isRead(project, key)) return
        holder.registerProblem(
            at,
            "Custom property '$key' is not read by any code",
            ProblemHighlightType.LIKE_UNUSED_SYMBOL,
            RemoveConfigEntryFix(key),
        )
    }
}

class UnusedPropertiesKeyInspection : UnusedConfigKeyInspection() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor =
        if (!ConfigPerformance.get(holder.project).allow(holder.file, isOnTheFly, unknown = false)) PsiElementVisitor.EMPTY_VISITOR
        else object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is Property) return
                check(holder, element, element.firstChild ?: return, element.unescapedKey ?: return)
            }
        }
}

class UnusedYamlKeyInspection : UnusedConfigKeyInspection() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor =
        if (!ConfigPerformance.get(holder.project).allow(holder.file, isOnTheFly, unknown = false)) PsiElementVisitor.EMPTY_VISITOR
        else object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is YAMLKeyValue || element.value is YAMLMapping) return // only the entries that hold a value
                check(holder, element, element.key ?: return, ConfigNavigation.yamlPath(element))
            }
        }
}

/** Deletes the config entry; a YAML parent left without children goes too. */
private class RemoveConfigEntryFix(private val key: String) : LocalQuickFix {
    override fun getFamilyName() = "Remove unused configuration entry"

    override fun getName() = "Remove '$key'"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val element = descriptor.psiElement ?: return
        when (val entry = PsiTreeUtil.getParentOfType(element, Property::class.java, YAMLKeyValue::class.java)) {
            is Property -> entry.delete()
            is YAMLKeyValue -> {
                var target: YAMLKeyValue = entry
                while (true) {
                    val mapping = target.parentMapping ?: break
                    val parent = mapping.parent as? YAMLKeyValue ?: break
                    if (mapping.keyValues.size != 1) break
                    target = parent
                }
                target.delete()
            }
        }
    }
}
