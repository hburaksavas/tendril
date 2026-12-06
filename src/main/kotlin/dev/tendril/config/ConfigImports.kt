package dev.tendril.config

import com.intellij.lang.properties.psi.PropertiesFile
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue

/**
 * Files that `spring.config.import` brings in, so that their keys take part in completion, navigation, inspections and
 * the values of a profile like those of `application*.yml`:
 *  - `classpath:extra.yml`: looked up in the source and resource roots of the importing module and its dependencies
 *  - `file:./config/dev.yml`: relative to the module's content root (the usual working directory), else the project
 *  - `extra.yml` with no prefix: relative to the importing file, as Spring resolves it against its parent location
 *  - `configtree:/run/secrets/`: a directory whose file names are keys and whose contents are values
 *
 * `optional:` is accepted, an extension hint (`file:/etc/app/config[.yaml]`) is dropped, and a location with a
 * placeholder or another prefix (`configserver:`, `vault:`) is skipped. An import in a profile's file or document
 * belongs to that profile; Spring also reads the profile variants of an imported file (`extra-dev.yml`). Imports of
 * imported files are followed.
 */
object ConfigImports {
    private const val IMPORT_KEY = "spring.config.import"
    private const val MAX_TREE_FILES = 500
    private val EXTENSION_HINT = Regex("""\[\.[A-Za-z0-9]+]$""")
    private val OTHER_PREFIX = Regex("""^[A-Za-z][A-Za-z0-9+.-]*:""")
    private val CONFIG_EXTENSIONS = setOf("properties", "yml", "yaml")

    /** What the imports of the project bring in: config files and config trees, each with the profile it belongs to. */
    class Imports(
        /** Imported yml / properties files that are not `application*` files themselves -> profile (null: default). */
        val files: Map<VirtualFile, String?>,
        /** Config tree directories -> profile. */
        val trees: Map<VirtualFile, String?>,
    ) {
        /** Profile of an imported file or of a file inside a config tree; [found] tells whether it is imported at all. */
        fun profileOf(file: VirtualFile): Pair<Boolean, String?> {
            if (file in files) return true to files[file]
            var dir: VirtualFile? = file.parent
            while (dir != null) {
                if (dir in trees) return true to trees[dir]
                dir = dir.parent
            }
            return false to null
        }
    }

    /** Cached until a config file, the project structure or the file tree changes. Needs a read action. */
    fun of(project: Project): Imports =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            val tracker = PsiModificationTracker.getInstance(project)
            CachedValueProvider.Result.create(
                compute(project),
                tracker.forLanguage(org.jetbrains.yaml.YAMLLanguage.INSTANCE),
                tracker.forLanguage(com.intellij.lang.properties.PropertiesLanguage.INSTANCE),
                ProjectRootModificationTracker.getInstance(project),
                VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
            )
        }

    /** True when [file] is a yml / properties file brought in by `spring.config.import`. */
    fun isImported(file: PsiFile): Boolean {
        val vf = file.originalFile.virtualFile ?: return false
        return vf in of(file.project).files
    }

    /**
     * Keys of the config trees, relaxed-normalized, with the file that holds each value: `db/password` in the tree is
     * `db.password`. Hidden entries (the `..data` links Kubernetes mounts) are skipped.
     */
    fun treeEntries(project: Project): List<Pair<String, PsiFile>> {
        val psiManager = PsiManager.getInstance(project)
        val out = mutableListOf<Pair<String, PsiFile>>()
        for (dir in of(project).trees.keys) {
            VfsUtilCore.iterateChildrenRecursively(dir, { !it.name.startsWith(".") }) { file ->
                if (!file.isDirectory) {
                    val relative = VfsUtilCore.getRelativePath(file, dir, '.') ?: return@iterateChildrenRecursively true
                    psiManager.findFile(file)?.let { out += relative to it }
                }
                out.size < MAX_TREE_FILES
            }
        }
        return out
    }

    private fun compute(project: Project): Imports {
        val psiManager = PsiManager.getInstance(project)
        val files = LinkedHashMap<VirtualFile, String?>()
        val trees = LinkedHashMap<VirtualFile, String?>()
        val named = SpringFiles.nameMatchedConfigFiles(project).toSet()
        val inherited = HashMap<VirtualFile, String?>() // profile an imported file got from its importer
        val queue = ArrayDeque(named)
        val seen = HashSet<VirtualFile>()

        while (queue.isNotEmpty()) {
            val file = queue.removeFirst()
            if (!seen.add(file)) continue
            val psi = psiManager.findFile(file) ?: continue
            for (entry in importEntries(psi)) {
                val profile = ConfigProfiles.ownProfileOf(entry) ?: inherited[file]
                for (location in ConfigProfiles.valuesOf(entry)) {
                    for ((target, isTree) in resolve(project, location, file)) {
                        if (isTree) {
                            if (target !in trees || trees[target] != null && profile == null) trees[target] = profile
                            continue
                        }
                        val variants = listOf(target to profile) + profileVariants(target)
                        for ((variant, variantProfile) in variants) {
                            if (variant in named) continue
                            if (variant !in files || files[variant] != null && variantProfile == null) {
                                files[variant] = variantProfile
                                inherited[variant] = variantProfile
                            }
                            queue += variant
                        }
                    }
                }
            }
        }
        return Imports(files, trees)
    }

    /** The `spring.config.import` entries of a yml or properties file. */
    private fun importEntries(psi: PsiFile): List<PsiElement> = when (psi) {
        is YAMLFile -> PsiTreeUtil.findChildrenOfType(psi, YAMLKeyValue::class.java)
            .filter { MetadataIndex.normalize(ConfigNavigation.yamlPath(it)) == IMPORT_KEY }
        is PropertiesFile -> psi.properties.filter { p -> p.unescapedKey?.let { MetadataIndex.normalize(it) } == IMPORT_KEY }
            .map { it.psiElement }
        else -> emptyList()
    }

    /** `extra.yml` -> `extra-dev.yml` and the other profile variants next to it. */
    private fun profileVariants(file: VirtualFile): List<Pair<VirtualFile, String>> {
        val base = file.nameWithoutExtension
        val ext = file.extension ?: return emptyList()
        return file.parent?.children.orEmpty().mapNotNull { sibling ->
            if (sibling.isDirectory || sibling.extension != ext) return@mapNotNull null
            val name = sibling.nameWithoutExtension
            if (!name.startsWith("$base-") || name.length == base.length + 1) return@mapNotNull null
            sibling to name.substring(base.length + 1)
        }
    }

    /** The files (or config tree directories, flagged true) one import location stands for. */
    internal fun resolve(project: Project, rawLocation: String, importer: VirtualFile): List<Pair<VirtualFile, Boolean>> {
        var location = rawLocation.trim().removePrefix("optional:").trim()
        if (location.isEmpty() || "\${" in location) return emptyList()
        val isTree = location.startsWith("configtree:")
        location = location.removePrefix("configtree:").replace(EXTENSION_HINT, "")
        val module = ModuleUtilCore.findModuleForFile(importer, project)

        val found: List<VirtualFile> = when {
            location.startsWith("classpath*:") -> classpath(module, location.removePrefix("classpath*:"))
            location.startsWith("classpath:") -> classpath(module, location.removePrefix("classpath:"))
            location.startsWith("file:") -> filePath(project, module, location.removePrefix("file:"))
            isTree -> filePath(project, module, location)
            OTHER_PREFIX.containsMatchIn(location) && !isWindowsPath(location) -> emptyList()
            // no prefix: relative to the importing file, as Spring resolves it against the parent location
            else -> listOfNotNull(importer.parent?.findFileByRelativePath(location.trimStart('/')))
                .ifEmpty { classpath(module, location) }
        }
        return found.filter { if (isTree) it.isDirectory else !it.isDirectory && it.extension?.lowercase() in CONFIG_EXTENSIONS }
            .map { it to isTree }
    }

    private fun isWindowsPath(location: String) = location.length > 2 && location[1] == ':' && location[0].isLetter()

    private fun classpath(module: Module?, path: String): List<VirtualFile> {
        val relative = path.trim().trimStart('/')
        if (relative.isEmpty() || module == null) return emptyList()
        return ModuleContext.withDependencies(module)
            .flatMap { ModuleRootManager.getInstance(it).sourceRoots.toList() }
            .mapNotNull { it.findFileByRelativePath(relative) }
            .distinct()
    }

    private fun filePath(project: Project, module: Module?, path: String): List<VirtualFile> {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return emptyList()
        val local = LocalFileSystem.getInstance()
        if (trimmed.startsWith("/") || isWindowsPath(trimmed)) return listOfNotNull(local.findFileByPath(trimmed.trimEnd('/')))
        val relative = trimmed.removePrefix("./").trimEnd('/')
        val bases = module?.let { ModuleRootManager.getInstance(it).contentRoots.toList() }.orEmpty() +
            listOfNotNull(project.guessProjectDir())
        return bases.firstNotNullOfOrNull { it.findFileByRelativePath(relative) }?.let { listOf(it) }.orEmpty()
    }
}
