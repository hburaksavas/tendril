package dev.tendril.config

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.InspectionManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.ElementManipulators
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.yaml.YAMLElementGenerator
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLMapping
import org.jetbrains.yaml.psi.YAMLScalar
import org.jetbrains.yaml.psi.YAMLSequence
import org.jetbrains.yaml.psi.YAMLSequenceItem

/** Spring Boot's relaxed binding between configuration keys and environment variables. */
object EnvNames {
    private val INDEX = Regex("""\[(\d+)]""")
    private val OTHER_INDEX = Regex("""\[[^]]*]""")
    val ENV_NAME = Regex("""[A-Za-z_][A-Za-z0-9_]*""")
    private val UPPER_NAME = Regex("""[A-Z][A-Z0-9_]*""")

    /** `spring.datasource.url` -> `SPRING_DATASOURCE_URL`; `my.list[0].name` -> `MY_LIST_0_NAME`. */
    fun envNameOf(key: String): String =
        key.replace(INDEX, ".$1").replace(OTHER_INDEX, "").replace("-", "").replace('.', '_').uppercase()

    /** The form keys and environment variable names are compared in: no separators, no list indexes, lower case. */
    fun flatKey(key: String): String = MetadataIndex.normalize(key).replace(".", "")

    fun flatEnv(name: String): String =
        name.lowercase().split('_').filter { it.isNotEmpty() && !it.all(Char::isDigit) }.joinToString("")

    /** Names that are written for Spring Boot: upper case with underscores, as relaxed binding expects them. */
    fun looksLikeProperty(name: String) = UPPER_NAME.matches(name) && '_' in name
}

/** One environment variable set in a deployment file: its name and where the name is written. */
class EnvEntry(val name: String, val element: PsiElement, val range: TextRange) {
    val file: PsiFile get() = element.containingFile
}

/**
 * Environment variables set for the application in deployment files: `environment` of a `docker-compose.yml` service
 * (map or `NAME=value` list), `env` of a Kubernetes container (`- name: ... value: ...`), and the `env` / `extraEnv`
 * sections of Helm charts (templates and values files).
 */
object DeploymentEnv {
    private val COMPOSE = Regex("""(?:docker-)?compose(?:[.-].*)?\.ya?ml""", RegexOption.IGNORE_CASE)
    private val ENV_KEY = Regex("""env|environment|extraenv|extraenvs|envvars|extraenvvars|.*env""", RegexOption.IGNORE_CASE)

    fun isDeploymentFile(file: PsiFile): Boolean {
        if (file !is YAMLFile || SpringFiles.isConfigFile(file)) return false
        val vf = file.originalFile.virtualFile
        if (COMPOSE.matches(file.name)) return true
        if (vf != null && inHelmChart(vf)) return true
        return file.documents.any { doc ->
            val top = doc.topLevelValue as? YAMLMapping ?: return@any false
            top.getKeyValueByKey("apiVersion") != null && top.getKeyValueByKey("kind") != null
        }
    }

    private fun inHelmChart(file: VirtualFile): Boolean {
        var dir = file.parent
        repeat(4) {
            if (dir == null) return false
            if (dir.findChild("Chart.yaml") != null || dir.findChild("Chart.yml") != null) return true
            dir = dir.parent
        }
        return false
    }

    /** The environment variables [file] sets, cached until it changes. */
    fun entries(file: PsiFile): List<EnvEntry> {
        if (!isDeploymentFile(file)) return emptyList()
        return CachedValuesManager.getCachedValue(file) { CachedValueProvider.Result.create(scan(file), file) }
    }

    /** Every environment variable set in the project's deployment files, by name. Needs a read action. */
    fun byName(project: Project): Map<String, List<EnvEntry>> =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            val psiManager = PsiManager.getInstance(project)
            // sorted by path: the index gives files in no fixed order, and navigation lists them in this order
            val all = FileTypeIndex.getFiles(org.jetbrains.yaml.YAMLFileType.YML, GlobalSearchScope.projectScope(project))
                .sortedBy { it.path }
                .mapNotNull { psiManager.findFile(it) }
                .flatMap { entries(it) }
            CachedValueProvider.Result.create(
                all.groupBy { it.name },
                PsiModificationTracker.getInstance(project).forLanguage(org.jetbrains.yaml.YAMLLanguage.INSTANCE),
                VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
            )
        }

    /** The entry whose name [element] is part of. */
    fun entryAt(element: PsiElement): EnvEntry? {
        val file = element.containingFile ?: return null
        val offset = element.textRange.startOffset
        return entries(file).firstOrNull { e ->
            e.range.shiftRight(e.element.textRange.startOffset).containsOffset(offset)
        }
    }

    private fun scan(file: PsiFile): List<EnvEntry> {
        val out = mutableListOf<EnvEntry>()
        for (kv in PsiTreeUtil.findChildrenOfType(file, YAMLKeyValue::class.java)) {
            if (!ENV_KEY.matches(kv.keyText)) continue
            when (val value = kv.value) {
                // environment: { SPRING_X: value }
                is YAMLMapping -> value.keyValues.forEach { child ->
                    val key = child.key ?: return@forEach
                    if (EnvNames.ENV_NAME.matches(child.keyText)) out += EnvEntry(child.keyText, key, TextRange(0, key.textLength))
                }
                is YAMLSequence -> value.items.forEach { item -> itemEntry(item)?.let { out += it } }
                else -> {}
            }
        }
        return out
    }

    /** `- name: SPRING_X` + `value:` (Kubernetes), or `- SPRING_X=value` (compose list form). */
    private fun itemEntry(item: YAMLSequenceItem): EnvEntry? {
        when (val value = item.value) {
            is YAMLMapping -> {
                if (value.getKeyValueByKey("value") == null && value.getKeyValueByKey("valueFrom") == null) return null
                val scalar = value.getKeyValueByKey("name")?.value as? YAMLScalar ?: return null
                val name = scalar.textValue.trim()
                if (!EnvNames.ENV_NAME.matches(name)) return null
                return EnvEntry(name, scalar, ElementManipulators.getValueTextRange(scalar))
            }
            is YAMLScalar -> {
                val name = value.textValue.substringBefore('=').trim()
                if (!EnvNames.ENV_NAME.matches(name)) return null
                val start = ElementManipulators.getValueTextRange(value).startOffset + value.textValue.indexOf(name)
                return EnvEntry(name, value, TextRange(start, start + name.length))
            }
            else -> return null
        }
    }
}

/**
 * Which configuration keys an environment variable binds to: keys of the config files, keys the project's code reads,
 * and the keys Spring Boot's metadata describes (a key below a map property, such as `LOGGING_LEVEL_COM_EXAMPLE`,
 * binds as well).
 */
object EnvKeys {
    private class Index(
        val byFlat: Map<String, List<String>>,
        /** Flat names of map / object properties: an environment variable may add keys below them. */
        val containers: Set<String>,
        val firstSegments: Set<String>,
    )

    private fun index(project: Project): Index =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            val byFlat = HashMap<String, MutableList<String>>()
            val containers = HashSet<String>()
            fun add(key: String) {
                byFlat.getOrPut(EnvNames.flatKey(key)) { mutableListOf() }.let { if (key !in it) it += key }
            }
            for (key in ConfigNavigation.allEntries(project).keys) add(key)
            for (source in ConfigMetadata.ownScan(project).sources) add(source.key)
            for (module in ModuleManager.getInstance(project).modules) {
                for (p in ConfigMetadata.libraryIndex(module).properties.values) {
                    add(p.name)
                    val type = p.type ?: continue
                    if (type.startsWith("java.util.Map") || type.startsWith("java.util.List") || !type.startsWith("java.")) {
                        containers += EnvNames.flatKey(p.name)
                    }
                }
            }
            val firstSegments = byFlat.values.flatten().mapTo(HashSet()) { MetadataIndex.normalize(it).substringBefore('.') }
            CachedValueProvider.Result.create(
                Index(byFlat, containers, firstSegments),
                PsiModificationTracker.getInstance(project).forLanguage(org.jetbrains.yaml.YAMLLanguage.INSTANCE),
                PsiModificationTracker.getInstance(project).forLanguage(com.intellij.lang.properties.PropertiesLanguage.INSTANCE),
                dev.tendril.CodeStructureTracker.getInstance(project),
                ProjectRootModificationTracker.getInstance(project),
            )
        }

    /** The keys [envName] sets, as written in config, code or metadata; empty when it binds to none. */
    fun keysOf(project: Project, envName: String): List<String> =
        index(project).byFlat[EnvNames.flatEnv(envName)].orEmpty()

    /** True when [envName] binds to a known key, or to a key below a map property. */
    fun binds(project: Project, envName: String): Boolean {
        val index = index(project)
        val flat = EnvNames.flatEnv(envName)
        if (flat in index.byFlat) return true
        return index.containers.any { flat.length > it.length && flat.startsWith(it) }
    }

    /**
     * True when [envName] is meant for Spring Boot: its first word is the first segment of some key (`SPRING_`,
     * `SERVER_`, `APP_`). Variables for other programs (`JAVA_OPTS`, `POSTGRES_PASSWORD`) are left alone.
     */
    fun isForSpring(project: Project, envName: String): Boolean =
        envName.substringBefore('_').lowercase() in index(project).firstSegments

    /** The closest known environment variable name, for a misspelled one. */
    fun suggestion(project: Project, envName: String): String? {
        val flat = EnvNames.flatEnv(envName)
        val best = index(project).byFlat.entries
            .filter { kotlin.math.abs(it.key.length - flat.length) <= 2 }
            .map { it to distance(it.key, flat) }
            .filter { it.second in 1..2 }
            .minByOrNull { it.second } ?: return null
        return EnvNames.envNameOf(best.first.value.first())
    }

    private fun distance(a: String, b: String): Int {
        var previous = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val current = IntArray(b.length + 1)
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            previous = current
        }
        return previous[b.length]
    }

    /** Config entries and code for the keys [envName] sets, for Ctrl+Click. Needs a read action. */
    fun targets(project: Project, envName: String): List<PsiElement> {
        val keys = keysOf(project, envName)
        val config = keys.flatMap { ConfigNavigation.allConfigElements(project, it) }
        val code = keys.flatMap { ConfigMetadata.ownScan(project).byKey[MetadataIndex.normalize(it)].orEmpty() }
        return (config + code).distinct()
    }
}

/** Ctrl+Click on an environment variable in a deployment file opens the configuration key (or the code) it sets. */
class EnvVariableGotoDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(sourceElement: PsiElement?, offset: Int, editor: Editor?): Array<PsiElement>? {
        val element = sourceElement ?: return null
        if (element.containingFile !is YAMLFile) return null
        val entry = DeploymentEnv.entryAt(element) ?: return null
        return EnvKeys.targets(element.project, entry.name).toTypedArray().takeIf { it.isNotEmpty() }
    }
}

/** An environment variable in a deployment file that looks meant for Spring Boot but sets no configuration key. */
class UnknownEnvVariableInspection : LocalInspectionTool() {
    override fun checkFile(file: PsiFile, manager: InspectionManager, isOnTheFly: Boolean): Array<ProblemDescriptor>? {
        if (!DeploymentEnv.isDeploymentFile(file)) return null
        val project = file.project
        return DeploymentEnv.entries(file).mapNotNull { entry ->
            if (!EnvNames.looksLikeProperty(entry.name)) return@mapNotNull null
            if (!EnvKeys.isForSpring(project, entry.name) || EnvKeys.binds(project, entry.name)) return@mapNotNull null
            val fix = EnvKeys.suggestion(project, entry.name)
            manager.createProblemDescriptor(
                entry.element, entry.range,
                "Environment variable '${entry.name}' sets no Spring Boot configuration key" +
                    (fix?.let { " (did you mean $it?)" } ?: ""),
                ProblemHighlightType.WEAK_WARNING, isOnTheFly,
                *listOfNotNull(fix?.let { RenameEnvFix(entry.name, it) }).toTypedArray(),
            )
        }.toTypedArray()
    }
}

private class RenameEnvFix(private val from: String, private val to: String) : LocalQuickFix {
    override fun getFamilyName() = "Rename environment variable"

    override fun getName() = "Rename to $to"

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        val element = descriptor.psiElement ?: return
        val range = descriptor.textRangeInElement ?: return
        if (element is YAMLScalar) {
            ElementManipulators.handleContentChange(element, range, to)
            return
        }
        // a mapping key (`SPRING_X: value`): replace the key token with one of a generated pair
        if (element.text != from) return
        YAMLElementGenerator.getInstance(project).createYamlKeyValue(to, "x").key?.let { element.replace(it) }
    }
}
