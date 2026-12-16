package dev.tendril.messages

import com.intellij.lang.properties.PropertiesFileType
import com.intellij.lang.properties.psi.PropertiesFile
import com.intellij.lang.properties.psi.Property
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FileTypeIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import dev.tendril.config.ConfigNavigation
import dev.tendril.config.ConfigProfiles
import org.jetbrains.uast.expressions.UInjectionHost
import org.jetbrains.uast.toUElement

/**
 * Message bundles of the project: the `spring.messages.basename` bundles (`messages` by default, `classpath:` and
 * `i18n.messages` / `i18n/messages` forms understood) and Bean Validation's `ValidationMessages`, each with its locale
 * files (`messages.properties`, `messages_tr.properties`, `messages_pt_BR.properties`) in the project's source and
 * resource roots.
 */
object MessageBundles {
    const val DEFAULT_BASENAME = "messages"
    const val VALIDATION_BASENAME = "ValidationMessages"
    private val LOCALE = Regex("""[a-z]{2,3}(?:_[A-Za-z0-9]+)*""")

    /** One bundle; [files] maps a locale (`""` for the default file) to its file. */
    class Bundle(val basename: String, val files: Map<String, PropertiesFile>) {
        fun localeOf(file: PsiFile): String? = files.entries.firstOrNull { it.value == file }?.key

        /** `messages_tr.properties`, for messages. */
        fun fileName(locale: String) = files[locale]?.name ?: "$basename.properties"
    }

    /** Spring's basenames from the config files, else `messages`. Needs a read action. */
    fun springBasenames(project: Project): List<String> {
        val configured = ConfigNavigation.allConfigElements(project, "spring.messages.basename")
            .flatMap { ConfigProfiles.valuesOf(it) }
            .map { it.removePrefix("classpath*:").removePrefix("classpath:").trim('/').removeSuffix(".properties").replace('.', '/') }
            .filter { it.isNotEmpty() }
            .distinct()
        return configured.ifEmpty { listOf(DEFAULT_BASENAME) }
    }

    /** All bundles that exist, cached until a properties or config file or the file tree changes. Needs a read action. */
    fun bundles(project: Project): List<Bundle> =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            val tracker = PsiModificationTracker.getInstance(project)
            CachedValueProvider.Result.create(
                scan(project),
                tracker.forLanguage(com.intellij.lang.properties.PropertiesLanguage.INSTANCE),
                tracker.forLanguage(org.jetbrains.yaml.YAMLLanguage.INSTANCE),
                ProjectRootModificationTracker.getInstance(project),
                VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
            )
        }

    private fun scan(project: Project): List<Bundle> {
        val basenames = springBasenames(project) + VALIDATION_BASENAME
        val fileIndex = ProjectFileIndex.getInstance(project)
        val psiManager = PsiManager.getInstance(project)
        val found = LinkedHashMap<String, MutableMap<String, PropertiesFile>>()
        for (vf in FileTypeIndex.getFiles(PropertiesFileType.INSTANCE, GlobalSearchScope.projectScope(project))) {
            val root = fileIndex.getSourceRootForFile(vf) ?: continue
            val relative = VfsUtilCore.getRelativePath(vf, root, '/')?.removeSuffix(".properties") ?: continue
            for (basename in basenames) {
                val locale = when {
                    relative == basename -> ""
                    relative.startsWith(basename + "_") -> relative.substring(basename.length + 1).takeIf { LOCALE.matches(it) }
                    else -> null
                } ?: continue
                val psi = psiManager.findFile(vf) as? PropertiesFile ?: continue
                found.getOrPut(basename) { LinkedHashMap() }.putIfAbsent(locale, psi)
            }
        }
        return found.map { (basename, files) -> Bundle(basename, files.toSortedMap()) }
    }

    /** The bundle [file] belongs to. */
    fun bundleOf(file: PsiFile): Bundle? {
        val original = file.originalFile
        return bundles(file.project).firstOrNull { b -> b.files.values.any { it == original } }
    }

    fun hasBundles(project: Project) = bundles(project).isNotEmpty()

    /** The entries for [key] in every bundle and locale, default locale first. */
    fun definitions(project: Project, key: String): List<Property> =
        bundles(project).flatMap { b -> b.files.values.mapNotNull { it.findPropertyByKey(key)?.psiElement as? Property } }

    /** Every key with the text of its default (or first) locale, for completion. */
    fun keysWithText(project: Project): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (bundle in bundles(project)) {
            for (file in bundle.files.values) {
                for (p in file.properties) {
                    val key = p.unescapedKey ?: continue
                    out.putIfAbsent(key, p.unescapedValue.orEmpty())
                }
            }
        }
        return out
    }

    /** Keys Bean Validation and Spring resolve on their own, without code naming them. */
    fun isImplicit(key: String): Boolean {
        if (BUILT_IN_PREFIXES.any { key.startsWith(it) }) return true
        // DefaultMessageCodesResolver codes: NotNull.user.name, Size, typeMismatch.age
        val first = key.substringBefore('.')
        return first.firstOrNull()?.isUpperCase() == true || first in SPRING_CODES
    }

    private val BUILT_IN_PREFIXES = listOf("jakarta.validation.", "javax.validation.", "org.hibernate.validator.")
    private val SPRING_CODES = setOf("typeMismatch", "methodInvocation", "required")
}

/** Where message keys are used: code literals, `{key}` constraint messages and Thymeleaf `#{key}` in templates. */
object MessageUsages {
    private val TEMPLATE_EXTENSIONS = setOf("html", "htm", "xhtml")
    private val USER_EXTENSIONS = setOf("java", "kt", "kts", "groovy") + TEMPLATE_EXTENSIONS
    /** The languages of [USER_EXTENSIONS]. */
    private val USER_LANGUAGES = setOf("JAVA", "kotlin", "Groovy", "HTML", "XHTML", "XML")
    private val KEY_CHAR = Regex("""[A-Za-z0-9_.\-]""")

    /**
     * What [find] gives, one search per key until code or a template changes: shared by the gutter icons and the
     * inspection, and by the locale files. Editing the bundle itself does not search for every key in it again.
     */
    fun cached(project: Project, key: String): List<PsiElement> {
        val cache = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(
                java.util.concurrent.ConcurrentHashMap<String, List<PsiElement>>(),
                // named, not "all but properties": every edit also counts for Language.ANY
                PsiModificationTracker.getInstance(project).forLanguages { it.id in USER_LANGUAGES },
                ProjectRootModificationTracker.getInstance(project),
                VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
            )
        }
        return cache[key] ?: find(project, key).let { cache.putIfAbsent(key, it) ?: it }
    }

    /** Places that use [key]: a literal naming it, or a literal ending with one of its parents (`"status." + code`). */
    fun find(project: Project, key: String, limit: Int = 50): List<PsiElement> {
        val out = LinkedHashSet<PsiElement>()
        val words = key.split('.', '-').filter { it.length >= 2 }
        val word = words.maxByOrNull { it.length } ?: return emptyList()
        search(project, word) { leaf -> if (mentions(leaf.text, key)) out += leaf; out.size < limit }
        if (out.isEmpty()) {
            // built from a prefix in code: "status." + status.name().toLowerCase()
            val prefixes = key.split('.').dropLast(1).runningReduce { a, b -> "$a.$b" }.map { "$it." }
            for (prefix in prefixes.asReversed()) {
                val prefixWord = prefix.split('.', '-').filter { it.length >= 2 }.maxByOrNull { it.length } ?: continue
                search(project, prefixWord) { leaf ->
                    if (endsWithPrefix(leaf.text, prefix)) out += leaf
                    out.isEmpty()
                }
                if (out.isNotEmpty()) break
            }
        }
        return out.toList()
    }

    private fun search(project: Project, word: String, onLeaf: (PsiElement) -> Boolean) {
        PsiSearchHelper.getInstance(project).processElementsWithWord(
            { element, _ ->
                if (element.firstChild != null) return@processElementsWithWord true // walking up: the token is enough
                val ext = element.containingFile?.virtualFile?.extension?.lowercase()
                if (ext !in USER_EXTENSIONS || !canNameKey(element, ext!!)) true else onLeaf(element)
            },
            GlobalSearchScope.projectScope(project), word, UsageSearchContext.ANY, true,
        )
    }

    /**
     * Only text that can name a key counts: a `#{...}` expression in a template, a string literal in code. Not a number
     * (`sleep(1000)` for a key `1000`), an identifier or a comment.
     */
    private fun canNameKey(leaf: PsiElement, ext: String): Boolean {
        if (ext in TEMPLATE_EXTENSIONS) return "#{" in leaf.text
        var e: PsiElement? = leaf
        repeat(3) {
            val current = e ?: return false
            if (current is PsiLanguageInjectionHost) {
                val u = current.toUElement() as? UInjectionHost ?: return current.text.let { it.startsWith('"') || it.startsWith('\'') }
                return u.isString
            }
            e = current.parent
        }
        return false
    }

    /** [text] contains [key] as a whole (not as part of a longer key). */
    internal fun mentions(text: String, key: String): Boolean {
        var from = 0
        while (true) {
            val at = text.indexOf(key, from)
            if (at < 0) return false
            val before = text.getOrNull(at - 1)
            val after = text.getOrNull(at + key.length)
            val boundedBefore = before == null || !KEY_CHAR.matches(before.toString())
            val boundedAfter = after == null || !KEY_CHAR.matches(after.toString()) || (after == '.' && text.getOrNull(at + key.length + 1)?.let { !KEY_CHAR.matches(it.toString()) } != false)
            if (boundedBefore && boundedAfter) return true
            from = at + 1
        }
    }

    /** `"status."` (a string literal ending with the prefix, to which code appends the rest). */
    internal fun endsWithPrefix(text: String, prefix: String): Boolean {
        val content = text.trim().trim('"', '\'')
        if (!content.endsWith(prefix)) return false
        val before = content.getOrNull(content.length - prefix.length - 1)
        return before == null || !KEY_CHAR.matches(before.toString())
    }

    /** Ranges of the `#{key}` expressions in Thymeleaf text, with their keys. */
    fun thymeleafKeys(text: String): List<Pair<String, TextRange>> =
        THYMELEAF.findAll(text).mapNotNull { m ->
            val g = m.groups[1] ?: return@mapNotNull null
            g.value to TextRange(g.range.first, g.range.last + 1)
        }.toList()

    private val THYMELEAF = Regex("""#\{\s*([A-Za-z0-9_.\-]+)""")
}
