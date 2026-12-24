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

/** One client of a [UrlGroup]: its raw `name` and `url` attributes ([rawUrl] is blank in every group). */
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
 * A key that can hold the address of a group. [existing] is the value the config has for it already, [missing] the
 * sections that lack it, [overrides] the values that profiles need on top of [address]. With [dummy] no address is known
 * and [address] is a stand-in for the user to replace.
 */
internal class UrlKey(
    val key: String,
    val existing: String?,
    val address: String,
    val source: String,
    val dummy: Boolean,
    val missing: List<ConfigSpot>,
    val overrides: List<Pair<ConfigSpot, String>>,
)

/**
 * Clients without a `url` that share a service name, and so get one address. [blocked] says why nothing can be generated
 * for them. Without [modules] there is no config file to write to.
 */
internal class UrlGroup(
    val name: String,
    val clients: List<UrlClient>,
    val modules: Set<Module>,
    val keys: List<UrlKey>,
    val warnings: List<String>,
    val blocked: String?,
)

/** [groups] need a `url`; [withUrl] clients have one already and are left alone. */
internal class UrlPlan(val groups: List<UrlGroup>, val withUrl: Int)

/** How the config key of a client's address is named. */
internal object ClientUrlKeys {
    const val PREFIX = "feign.client"
    const val DUMMY_HOST = "replace-with-original-url"
    private val WHOLE_PLACEHOLDER = Regex("""\$\{\s*([^}:\s]+)\s*(?::[^}]*)?}""")
    private val MARKS = Regex("\\p{M}+")
    private val INVALID = Regex("[^a-z0-9-]+")

    /** Older Spring Cloud versions bind these names under `feign.client` themselves. */
    private val RESERVED = setOf("config", "defaultconfig", "defaulttoproperties", "decodeslash", "refreshenabled")

    /** `key` of a text that is exactly `${key}` or `${key:default}`, else null. */
    fun placeholderKey(text: String): String? = WHOLE_PLACEHOLDER.matchEntire(text.trim())?.groupValues?.get(1)

    /** The `url` for [key]. The default is empty: where the key is missing the application starts, and the client goes by its name. */
    fun placeholder(key: String) = "\${$key:}"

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

    /** The key for the raw `name` attribute [rawName], which is [name] in the default config (or still a placeholder). */
    fun forClient(rawName: String, name: String): String? {
        sibling(rawName)?.takeUnless(::isReserved)?.let { return it }
        val key = ofName(name.replace("\${$PREFIX.", "\${")) ?: return null
        if (!isReserved(key)) return key
        val segments = key.removePrefix("$PREFIX.").split('.')
        return (listOf(PREFIX, segments.first() + "-service") + segments.drop(1)).joinToString(".")
    }

    /** A valid address that leads nowhere, for a [key] whose address nobody knows yet. */
    fun dummyAddress(key: String) = "http://$DUMMY_HOST/${key.removeSuffix(".url").substringAfterLast('.')}"

    fun isReserved(key: String): Boolean {
        val normalized = MetadataIndex.normalize(key)
        return normalized.startsWith("$PREFIX.") && normalized.removePrefix("$PREFIX.").substringBefore('.') in RESERVED
    }
}

/**
 * Works out which clients without a `url` share a service name, the config key for their address, and where that key is missing.
 * Reads only; needs a read action. [ClientUrlWriter] applies the result.
 */
internal object ClientUrlPlanner {
    /** A client with its name under the default config and under every profile. */
    private class Named(val client: UrlClient, val def: FeignClientDef, val names: List<String>, val modules: Set<Module>) {
        val key: String? = if (client.rawName.isBlank()) null else ClientUrlKeys.forClient(client.rawName, names.first())
    }

    /** [rank] orders the files by preference: application, bootstrap, imported. */
    private class Section(val spot: ConfigSpot, val module: Module, val rank: Int)

    /** Plans the whole project, or with [only] just the group that client belongs to. */
    fun plan(project: Project, only: PsiClass? = null): UrlPlan {
        val profiles = ConfigProfiles.knownProfiles(project).toList()
        val sections = sections(project)
        val withConfig = sections.filter { it.rank < IMPORTED }.map { it.module }.toSet()
        val named = FeignScanner.cached(project).mapNotNull { def -> named(project, def, profiles, withConfig) }
        val (withUrl, without) = named.partition { it.client.rawUrl.isNotBlank() }
        val groups = grouped(without)
            .filter { g -> only == null || g.any { it.client.cls.element?.qualifiedName == only.qualifiedName } }
            .map { group(project, it, withUrl, profiles, sections) }
            .sortedBy { it.name.lowercase() }
        return UrlPlan(groups, withUrl.size)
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

    /** Clients with the same name, or whose names give the same key, split where they belong to applications that share no config. */
    private fun grouped(clients: List<Named>): List<List<Named>> {
        val (usable, unusable) = clients.partition { it.key != null }
        return usable.groupBy { it.names.first() }.values.flatMap(::byApplication)
            .groupBy { MetadataIndex.normalize(keysOf(it).first()) }.values.flatMap { byApplication(it.flatten()) } +
            unusable.map { listOf(it) }
    }

    private fun byApplication(clients: List<Named>): List<List<Named>> {
        val parts = mutableListOf<List<Named>>()
        for (client in clients) {
            val joined = parts.filter { part -> part.any { shareConfig(it, client) } }
            parts.removeAll(joined)
            parts += joined.flatten() + client
        }
        return parts
    }

    private fun shareConfig(a: Named, b: Named) = a.modules.isEmpty() && b.modules.isEmpty() || a.modules.any { it in b.modules }

    /** The keys the group can use: beside a name that the config holds first, then the one used most. */
    private fun keysOf(members: List<Named>): List<String> {
        val uses = members.mapNotNull { it.key }.groupingBy { it }.eachCount()
        val beside = members.mapNotNull { m -> m.key?.takeIf { it == ClientUrlKeys.sibling(m.client.rawName) } }.toSet()
        return uses.keys.sortedWith(compareBy({ it !in beside }, { -uses.getValue(it) }, { it }))
    }

    private fun group(project: Project, members: List<Named>, withUrl: List<Named>, profiles: List<String>, sections: List<Section>): UrlGroup {
        val clients = members.map { it.client }
        val modules = members.flatMap { it.modules }.toSet()
        val names = members.map { it.names.first() }.distinct()
        val label = names.first().ifBlank { clients.first().className }
        if (members.first().key == null) {
            val reason = if (clients.first().rawName.isBlank()) "the client has no name" else "no key can be made from the name"
            return UrlGroup(label, clients, modules, emptyList(), emptyList(), reason)
        }

        val warnings = buildList {
            if (modules.isEmpty()) add("no application.yml or application.properties found for the client: add the key yourself")
            if (names.size > 1) add("shared by the names ${names.joinToString()}")
            members.map { it.names.distinct() }.firstOrNull { it.size > 1 }?.let { add("the name depends on the profile: ${it.joinToString()}") }
            for (m in modules) testConfigShadowing(project, m)?.let {
                add("${it.name} in the test resources of ${m.name} replaces the application's own in tests; without the key there the client goes by its name")
            }
        }
        // the url that other clients of the name have, when they agree on it
        val sharedUrl = withUrl.filter { o -> o.names.first() in names && members.any { shareConfig(it, o) } }
            .map { it.client.rawUrl }.distinct().singleOrNull()
        val keys = keysOf(members).map { key(project, it, members, sharedUrl, profiles, modules, sections) }
        return UrlGroup(label, clients, modules, keys, warnings, null)
    }

    private fun key(
        project: Project, key: String, members: List<Named>, sharedUrl: String?, profiles: List<String>,
        modules: Set<Module>, sections: List<Section>,
    ): UrlKey {
        fun valuesOf(key: String): Map<Pair<Module?, String?>, String> =
            ConfigNavigation.allConfigElements(project, key).filterNot { isTest(project, it.containingFile?.virtualFile) }
                .mapNotNull { e -> valueOf(e)?.let { (ModuleUtilCore.findModuleForPsiElement(e) to ConfigProfiles.profileOf(e)) to it } }.toMap()

        val present = valuesOf(key)
        val nameKey = key.removeSuffix("url") + "name"
        val nameFiles = ConfigNavigation.allConfigElements(project, nameKey).filter { ConfigProfiles.profileOf(it) == null }
            .mapNotNull { it.containingFile?.virtualFile }.toSet()
        val missing = modules.filter { (it to null) !in present }.flatMap { m ->
            val own = sections.filter { it.module == m && (it.rank < IMPORTED || it.spot.file in nameFiles) }
            val default = own.filter { it.spot.profile == null }.let { d -> d.firstOrNull { it.spot.file in nameFiles } ?: d.firstOrNull() }
            // without a default config every profile needs the key
            if (default != null) listOf(default.spot)
            else own.distinctBy { it.spot.profile }.map { it.spot }.filter { (m to it.profile) !in present }
        }
        val existing = modules.firstNotNullOfOrNull { present[it to null] }
            ?: if (missing.isEmpty()) present.entries.firstOrNull { it.key.first in modules }?.value else null

        // the address that is in use now; a guess is only mentioned, since a wrong address is harder to notice than a dummy
        val shared = sharedUrl?.takeIf { ClientUrlKeys.placeholderKey(it) != key }
        val def = members.first().def
        val base = FeignResolver.resolveIn(project, def, emptyList()).resolution
        val known = existing ?: shared ?: knownAddress(base)
        val source = when {
            existing != null -> "already in the config"
            shared != null -> "url of another client"
            known.isNotEmpty() -> base.source
            base.url != null -> "dummy, replace with the original address; maybe ${base.url} (${base.source})"
            else -> "dummy, replace with the original address"
        }

        val overrides = if (shared != null) emptyList() else profiles.flatMap { profile ->
            val value = knownAddress(FeignResolver.resolveIn(project, def, listOf(profile)).resolution)
            if (value.isEmpty() || value == known) return@flatMap emptyList()
            missing.mapNotNull { spot ->
                val module = ModuleUtilCore.findModuleForFile(spot.file, project)
                if ((module to profile) in present) return@mapNotNull null
                sections.firstOrNull { it.module == module && it.spot.profile == profile }?.let { it.spot to value }
            }.distinct()
        }
        return UrlKey(key, existing, known.ifEmpty { ClientUrlKeys.dummyAddress(key) }, source, known.isEmpty(), missing, overrides)
    }

    private fun knownAddress(r: FeignResolution): String = if (r.certain) copyOf(r) else ""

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

    private const val IMPORTED = 2

    /** Every section of the applications' config files; application.yml comes before application.properties. */
    private fun sections(project: Project): List<Section> =
        SpringFiles.appConfigFiles(project).filterNot { isTest(project, it) }
            .sortedWith(compareBy({ listOf("yml", "yaml", "properties").indexOf(it.extension) }, { it.path }))
            .flatMap { file ->
                val module = ModuleUtilCore.findModuleForFile(file, project) ?: return@flatMap emptyList()
                val psi = PsiManager.getInstance(project).findFile(file) ?: return@flatMap emptyList()
                val profiles = if (psi is YAMLFile) psi.documents.map { ConfigProfiles.profileOf(it) } else listOf(ConfigProfiles.profileOf(psi))
                profiles.distinct().map { Section(ConfigSpot(file, it), module, rankOf(file.name)) }
            }.sortedBy { it.rank }

    private fun rankOf(fileName: String) = when {
        !SpringFiles.isAppConfig(fileName) -> IMPORTED
        fileName.startsWith("application") -> 0
        else -> 1
    }
}
