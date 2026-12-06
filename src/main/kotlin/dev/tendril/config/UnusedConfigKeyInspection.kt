package dev.tendril.config

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.lang.properties.psi.Property
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiVariable
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.util.PsiUtil
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLMapping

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
        val byKey = ConfigMetadata.ownScan(project).byKey
        val norm = MetadataIndex.normalize(key)
        if (byKey.keys.any { it == norm || it.startsWith("$norm.") }) return true
        var parent = norm
        while ('.' in parent) {
            parent = parent.substringBeforeLast('.')
            if (byKey[parent].orEmpty().any { isContainer(it) }) return true
        }
        return false
    }

    private fun isContainer(element: PsiElement): Boolean {
        val type = (element as? PsiVariable)?.type ?: return false
        val cls = PsiUtil.resolveClassInClassTypeOnly(type) ?: return false
        return InheritanceUtil.isInheritor(cls, "java.util.Map") || InheritanceUtil.isInheritor(cls, "java.util.Collection")
    }

    private fun isInText(project: Project, key: String): Boolean {
        val word = key.split(WORD_SEPARATORS).maxByOrNull { it.length }?.takeIf { it.length >= 2 } ?: return false
        val norm = MetadataIndex.normalize(key)
        var found = false
        PsiSearchHelper.getInstance(project).processElementsWithWord(
            { element, _ ->
                if (readsKey(element, norm)) found = true
                !found
            },
            GlobalSearchScope.projectScope(project), word, UsageSearchContext.ANY, false,
        )
        return found
    }

    private fun readsKey(element: PsiElement, norm: String): Boolean {
        val file = element.containingFile ?: return false
        if (file.virtualFile?.extension?.lowercase() !in READER_EXTENSIONS) return false
        if (element.firstChild != null) return false // the search also walks up the tree: the token itself is enough
        if (!MetadataIndex.normalize(element.text).contains(norm)) return false
        return !isConfigKeyPart(element)
    }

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
        object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is Property || !SpringFiles.isConfigFile(element.containingFile)) return
                check(holder, element, element.firstChild ?: return, element.unescapedKey ?: return)
            }
        }
}

class UnusedYamlKeyInspection : UnusedConfigKeyInspection() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor =
        object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is YAMLKeyValue || element.value is YAMLMapping) return // only the entries that hold a value
                if (!SpringFiles.isConfigFile(element.containingFile)) return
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
