package dev.tendril.feign

import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.lang.properties.psi.Property
import dev.tendril.config.ConfigNavigation
import dev.tendril.config.ConfigProfiles
import dev.tendril.config.MetadataIndex
import dev.tendril.config.ModuleContext
import dev.tendril.config.SpringFiles
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue
import java.text.Normalizer

/** One client of a [UrlGroup]: its raw `name` and `url` attributes. */
internal class UrlClient(
    val className: String,
    val file: VirtualFile?,
    val rawName: String,
    val rawUrl: String,
    val cls: SmartPsiElementPointer<PsiClass>,
)

/** The section of a config file that applies in [profile] (null: always). */
internal data class ConfigSpot(val file: VirtualFile, val profile: String?)

/**
 * A key that can hold the address of a group. [existing] is the value it has already in a default config, [missing]
 * the default configs that lack it, [overrides] the values that profiles need on top of [address].
 */
internal class UrlKey(
    val key: String,
    val existing: String?,
    val address: String,
    val source: String,
    val certain: Boolean,
    val missing: List<ConfigSpot>,
    val overrides: List<Pair<ConfigSpot, String>>,
)

/** Clients with one service name, which get one address. [blocked] says why nothing can be generated for them. */
internal class UrlGroup(
    val name: String,
    val clients: List<UrlClient>,
    val modules: Set<Module>,
    val keys: List<UrlKey>,
    val warnings: List<String>,
    val blocked: String?,
    val conflictingUrls: List<String> = emptyList(),
) {
    fun blockedBy(reason: String) = UrlGroup(name, clients, modules, keys, warnings, reason)

    /** True when every client reads [key] and every application defines it. */
    fun isDone(key: UrlKey) = key.missing.isEmpty() && clients.all { ClientUrlKeys.placeholderKey(it.rawUrl) == key.key }
}

/** [groups] still need something; [done] share their address already. */
internal class UrlPlan(val groups: List<UrlGroup>, val done: List<UrlGroup>)

/** How the config key of a client's address is named. */
internal object ClientUrlKeys {
    const val PREFIX = "feign.client"
    private val WHOLE_PLACEHOLDER = Regex("""\$\{\s*([^}:\s]+)\s*(?::[^}]*)?}""")
    private val MARKS = Regex("\\p{M}+")
    private val INVALID = Regex("[^a-z0-9-]+")

    /** Older Spring Cloud versions bind these names under `feign.client` themselves. */
    private val RESERVED = setOf("config", "defaultconfig", "defaulttoproperties", "decodeslash", "refreshenabled")

    /** `key` of a text that is exactly `${key}` or `${key:default}`, else null. */
    fun placeholderKey(text: String): String? = WHOLE_PLACEHOLDER.matchEntire(text.trim())?.groupValues?.get(1)

    /** `${a.b.name}` -> `a.b.url`; null for anything else. */
    fun sibling(rawName: String): String? =
        placeholderKey(rawName)?.takeIf { it.endsWith(".name") && it.length > ".name".length }?.let { it.removeSuffix("name") + "url" }

    /** `DOMAIN.SUB_DOMAIN.cash-credit` -> `feign.client.domain.sub-domain.cash-credit.url`; null when nothing is left of [name]. */
    fun ofName(name: String): String? {
        val segments = name.split('.').map(::segment).filter { it.isNotEmpty() }
        return if (segments.isEmpty()) null else "$PREFIX.${segments.joinToString(".")}.url"
    }

    /** Lower case ASCII letters, digits and dashes: the form in which Spring finds a key however the file spells it. */
    private fun segment(text: String): String =
        MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "").replace('ı', 'i').lowercase()
            .replace(INVALID, "-").trim('-')

    fun isReserved(key: String): Boolean {
        val normalized = MetadataIndex.normalize(key)
        return normalized.startsWith("$PREFIX.") && normalized.removePrefix("$PREFIX.").substringBefore('.') in RESERVED
    }
}

/**
 * Works out which clients share a service name, the config key for their address, and where that key is missing.
 * Reads only; needs a read action. [ClientUrlWriter] applies the result.
 */
internal object ClientUrlPlanner {
    /** A client with its name under the default config and under every profile. */
    private class Named(val client: UrlClient, val def: FeignClientDef, val names: List<String>, val modules: Set<Module>)

    private class Section(val spot: ConfigSpot, val module: Module, val ownFile: Boolean)

    /** Plans the whole project, or with [only] just the group that client belongs to. */
    fun plan(project: Project, only: PsiClass? = null): UrlPlan {
        val profiles = ConfigProfiles.knownProfiles(project).toList()
        val sections = sections(project)
        val withConfig = sections.filter { it.ownFile && it.spot.profile == null }.map { it.module }.toSet()
        val named = FeignScanner.cached(project).mapNotNull { def -> named(project, def, profiles, withConfig) }
        val planned = grouped(named).map { group(project, it, profiles, sections) }

        val clashing = collisions(planned.filter { it.blocked == null }.map { it to it.keys.first().key })
        val all = planned
            .map { if (it in clashing) it.blockedBy("another service name gives the same key ${it.keys.first().key}") else it }
            .filter { g -> only == null || g.clients.any { it.cls.element?.qualifiedName == only.qualifiedName } }
            .sortedBy { it.name.lowercase() }
        val (done, open) = all.partition { it.blocked == null && it.isDone(it.keys.first()) }
        return UrlPlan(open, done)
    }

    /** The groups whose key another group of the same application, with another name, uses too. */
    fun collisions(chosen: List<Pair<UrlGroup, String>>): Set<UrlGroup> =
        chosen.groupBy { MetadataIndex.normalize(it.second) }.values.flatMap { same ->
            same.filter { (g, _) -> same.any { (o, _) -> o !== g && o.modules.any { it in g.modules } } }.map { it.first }
        }.toSet()

    private fun named(project: Project, def: FeignClientDef, profiles: List<String>, withConfig: Set<Module>): Named? {
        val cls = def.cls.element ?: return null
        val source = cls.navigationElement
        val module = ModuleUtilCore.findModuleForPsiElement(source)
        val client = UrlClient(def.className, source.containingFile?.virtualFile, FeignScanner.serviceNameOf(cls), def.url, def.cls)
        val names = (listOf(emptyList<String>()) + profiles.map { listOf(it) }).map { FeignResolver.resolveIn(project, def, it).name }
        val modules = module?.let { ModuleContext.withDependents(it) }.orEmpty().filter { it in withConfig }.toSet()
        return Named(client, def, names, modules)
    }

    /** Clients with the same name in every profile, split where they belong to applications that share no config. */
    private fun grouped(clients: List<Named>): List<List<Named>> =
        clients.groupBy { it.names }.values.flatMap { same ->
            if (same.first().client.rawName.isBlank()) return@flatMap same.map { listOf(it) }
            val parts = mutableListOf<MutableList<Named>>()
            for (client in same) {
                val joined = parts.filter { part -> part.any { o -> o.modules.isEmpty() && client.modules.isEmpty() || o.modules.any { it in client.modules } } }
                parts.removeAll(joined)
                parts += (joined.flatten() + client).toMutableList()
            }
            parts
        }

    private fun group(project: Project, members: List<Named>, profiles: List<String>, sections: List<Section>): UrlGroup {
        val clients = members.map { it.client }
        val modules = members.flatMap { it.modules }.toSet()
        val baseName = members.first().names.first()
        val label = baseName.ifBlank { clients.first().className }
        fun blocked(reason: String, urls: List<String> = emptyList()) =
            UrlGroup(label, clients, modules, emptyList(), emptyList(), reason, urls)

        if (clients.first().rawName.isBlank()) return blocked("the client has no name")
        if (modules.isEmpty()) return blocked("no application.yml or application.properties found for the client")

        val resolvedName = baseName.takeIf { "\${" !in it }
        val candidates = byUse(clients.mapNotNull { ClientUrlKeys.placeholderKey(it.rawUrl) }) +
            byUse(clients.mapNotNull { ClientUrlKeys.sibling(it.rawName) })
        val names = candidates.distinct().ifEmpty { listOfNotNull(resolvedName?.let(ClientUrlKeys::ofName)) }
            .filterNot(ClientUrlKeys::isReserved)
        if (names.isEmpty()) {
            return blocked(
                if (resolvedName == null) "the name $baseName is not in the config files"
                else "the key for this name is reserved by Spring Cloud OpenFeign",
            )
        }

        val withUrl = members.filter { it.client.rawUrl.isNotBlank() }
        val rawUrls = withUrl.map { it.client.rawUrl }.distinct()
        if (rawUrls.size > 1) {
            val addresses = withUrl.map { m ->
                (listOf(emptyList<String>()) + profiles.map { listOf(it) }).map { p ->
                    FeignResolver.resolveIn(project, m.def, p).resolution.takeIf { it.source.startsWith("url attribute") }?.url
                }
            }.distinct()
            if (addresses.size > 1 || addresses.single().any { it == null }) return blocked("clients of this name have different urls", rawUrls)
        }

        val warnings = buildList {
            if (resolvedName == null) add("the name $baseName is not in the default config, so clients that write it differently are not joined")
            else if (resolvedName.any { it.code > 127 }) add("the name has non-ASCII letters: services spelled with and without them are different")
            if (members.first().names.distinct().size > 1) add("the name depends on the profile: ${members.first().names.distinct().joinToString()}")
            for (m in modules) testConfigShadowing(project, m)?.let {
                add("${it.name} in the test resources of ${m.name} replaces the application's own in tests; add the key there too if tests start the application")
            }
        }
        val keys = names.map { key(project, it, members, rawUrls.firstOrNull(), profiles, modules, sections) }
        return UrlGroup(label, clients, modules, keys, warnings, null)
    }

    private fun byUse(keys: List<String>): List<String> =
        keys.groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value }, { it.key })).map { it.key }

    private fun key(
        project: Project, key: String, members: List<Named>, rawUrl: String?, profiles: List<String>,
        modules: Set<Module>, sections: List<Section>,
    ): UrlKey {
        fun valuesOf(key: String): Map<Pair<Module?, String?>, String> =
            ConfigNavigation.allConfigElements(project, key).filterNot { isTest(project, it.containingFile?.virtualFile) }
                .mapNotNull { e -> valueOf(e)?.let { (ModuleUtilCore.findModuleForPsiElement(e) to ConfigProfiles.profileOf(e)) to it } }.toMap()

        val present = valuesOf(key)
        val existing = modules.firstNotNullOfOrNull { present[it to null] }
        val nameKey = key.removeSuffix("url") + "name"
        val nameFiles = ConfigNavigation.allConfigElements(project, nameKey).filter { ConfigProfiles.profileOf(it) == null }
            .mapNotNull { it.containingFile?.virtualFile }.toSet()
        val missing = modules.filter { (it to null) !in present }.mapNotNull { m ->
            val own = sections.filter { it.module == m && it.spot.profile == null }
            (own.firstOrNull { it.spot.file in nameFiles } ?: own.firstOrNull { it.ownFile })?.spot
        }

        // the address that is in use now: the clients' own url, else what the service name leads to
        val refersToItself = rawUrl != null && ClientUrlKeys.placeholderKey(rawUrl) == key
        val def = (members.firstOrNull { it.client.rawUrl.isNotBlank() } ?: members.first()).def
        val base = FeignResolver.resolveIn(project, def, emptyList()).resolution
        val address = existing ?: if (rawUrl != null && !refersToItself) rawUrl else copyOf(base)
        val source = when {
            existing != null -> "already in the config"
            address.isEmpty() -> "no address known"
            else -> base.source
        }

        val overrides = if (rawUrl != null || missing.isEmpty()) emptyList() else profiles.flatMap { profile ->
            val value = copyOf(FeignResolver.resolveIn(project, def, listOf(profile)).resolution)
            if (value.isEmpty() || value == copyOf(base)) return@flatMap emptyList()
            missing.mapNotNull { spot ->
                val module = ModuleUtilCore.findModuleForFile(spot.file, project)
                if ((module to profile) in present) return@mapNotNull null
                sections.firstOrNull { it.module == module && it.spot.profile == profile }?.let { it.spot to value }
            }
        }
        return UrlKey(key, existing, address, source, existing != null || rawUrl != null || base.certain, missing, overrides)
    }

    /** The address to write down: with its placeholders when the config has any, so environment variables keep working. */
    private fun copyOf(r: FeignResolution): String = r.raw?.takeIf { "\${" in it && ',' !in it } ?: r.url.orEmpty()

    private fun valueOf(e: PsiElement): String? = when (e) {
        is YAMLKeyValue -> e.valueText.takeIf { it.isNotBlank() }
        is Property -> e.unescapedValue?.takeIf { it.isNotBlank() }
        else -> null
    }

    private fun isTest(project: Project, file: VirtualFile?) = file != null && ProjectFileIndex.getInstance(project).isInTestSourceContent(file)

    private fun testConfigShadowing(project: Project, module: Module): VirtualFile? =
        SpringFiles.nameMatchedConfigFiles(project).firstOrNull {
            it.nameWithoutExtension == "application" && isTest(project, it) && ModuleUtilCore.findModuleForFile(it, project) == module
        }

    /** Every section of the applications' config files; application.yml comes before application.properties. */
    private fun sections(project: Project): List<Section> =
        SpringFiles.appConfigFiles(project).filterNot { isTest(project, it) }
            .sortedWith(compareBy({ listOf("yml", "yaml", "properties").indexOf(it.extension) }, { it.path }))
            .flatMap { file ->
                val module = ModuleUtilCore.findModuleForFile(file, project) ?: return@flatMap emptyList()
                val psi = PsiManager.getInstance(project).findFile(file) ?: return@flatMap emptyList()
                val profiles = if (psi is YAMLFile) psi.documents.map { ConfigProfiles.profileOf(it) } else listOf(ConfigProfiles.profileOf(psi))
                profiles.distinct().map { Section(ConfigSpot(file, it), module, file.name.startsWith("application")) }
            }
}
