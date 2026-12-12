package dev.tendril.config

import com.google.gson.JsonParser
import com.intellij.openapi.module.Module
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.OrderEnumerator
import com.intellij.openapi.roots.ProjectRootModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiEnumConstant
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import java.util.TreeSet

data class SpringProperty(
    val name: String,
    val type: String?,
    val description: String?,
    val defaultValue: String?,
)

data class ValueHint(val value: String, val description: String?)

class MetadataIndex(
    val properties: Map<String, SpringProperty>,
    val hints: Map<String, List<ValueHint>>,
    /** False when no Spring Boot metadata is on the classpath; the unknown-key check then stays silent. */
    private val hasLibraryMetadata: Boolean = properties.isNotEmpty(),
) {
    private val byNormalized = properties.values.associateBy { normalize(it.name) }
    private val sorted = TreeSet(byNormalized.keys)

    /** True if [key] is a known property, a parent of one, or a child key of a map/object property. */
    fun isKnown(key: String): Boolean {
        if (!hasLibraryMetadata) return true
        val norm = normalize(key)
        if (norm in sorted) return true
        val dotted = "$norm."
        sorted.ceiling(dotted)?.let { if (it.startsWith(dotted)) return true }
        // key below a property that can hold nested keys (Map, nested object, list of objects)
        var prefix = ""
        for (seg in norm.split('.').dropLast(1)) {
            prefix = if (prefix.isEmpty()) seg else "$prefix.$seg"
            val p = byNormalized[prefix] ?: continue
            if (!isSimple(p.type)) return true
        }
        return false
    }

    fun propertyByKey(key: String): SpringProperty? = properties[key] ?: byNormalized[normalize(key)]

    private fun isSimple(type: String?): Boolean =
        type != null && (type.startsWith("java.lang.") || type in SIMPLE_TYPES)

    companion object {
        private val SIMPLE_TYPES = setOf(
            "int", "long", "boolean", "double", "float", "short", "byte", "char",
            "java.time.Duration", "java.time.Period", "org.springframework.util.unit.DataSize",
            "java.nio.charset.Charset", "java.util.Locale", "java.net.InetAddress", "java.io.File",
        )

        private val LIST_INDEX = Regex("\\[[^\\]]*]")

        /** Spring relaxed binding: ignore case, '-' and '_', and list indexes. Called very often: no regex unless needed. */
        fun normalize(key: String): String {
            val noIndex = if ('[' in key) key.replace(LIST_INDEX, "") else key
            return noIndex.replace("-", "").replace("_", "").lowercase()
        }
    }
}

object ConfigMetadata {
    private const val PATH = "META-INF/spring-configuration-metadata.json"

    /**
     * Library metadata plus properties the project defines itself; re-merged when roots or code declarations change.
     * Modules with the same libraries share one merged index.
     */
    fun index(module: Module): MetadataIndex {
        val project = module.project
        val library = libraryIndex(module)
        val merged = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(
                java.util.concurrent.ConcurrentHashMap<MetadataIndex, MetadataIndex>(), // by identity: no equals
                ProjectMetadataFiles.tracker(project),
                ProjectRootModificationTracker.getInstance(project),
                dev.tendril.CodeStructureTracker.getInstance(project),
                TendrilSettings.getInstance(project).tracker,
            )
        }
        merged[library]?.let { return it }
        val props = LinkedHashMap(library.properties)
        for (p in ProjectMetadataFiles.properties(project)) props.putIfAbsent(p.name, p)
        for (p in ownProperties(project)) props.putIfAbsent(p.name, p)
        val built = MetadataIndex(props, library.hints, library.properties.isNotEmpty())
        return merged.putIfAbsent(library, built) ?: built
    }

    /** Only what libraries on the classpath describe (no project-defined keys). */
    fun libraryIndex(module: Module): MetadataIndex =
        CachedValuesManager.getManager(module.project).getCachedValue(module) {
            CachedValueProvider.Result.create(
                load(module),
                ProjectRootModificationTracker.getInstance(module.project),
            )
        }

    /**
     * Library indexes by the metadata files they were read from, shared by every module and open project with the
     * same libraries (Spring Boot's own metadata alone takes over a megabyte once read). Kept while a module uses it.
     */
    private val shared = com.intellij.util.containers.ContainerUtil.createConcurrentWeakValueMap<String, MetadataIndex>()

    private fun ownProperties(project: Project): List<SpringProperty> = ownScan(project).properties

    /** Properties and code consumers found in the project's own sources. Must be called in a read action. */
    fun ownScan(project: Project): ProjectConfigScan =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(
                ProjectConfigProperties.scan(project),
                dev.tendril.CodeStructureTracker.getInstance(project),
                TendrilSettings.getInstance(project).tracker,
            )
        }

    fun properties(module: Module): Collection<SpringProperty> = index(module).properties.values

    /** Value suggestions: explicit metadata hints first, then booleans and enum constants. Needs a read action. */
    fun valueSuggestions(module: Module, key: String): List<ValueHint> {
        if (MetadataIndex.normalize(key) in ConfigProfiles.PROFILE_KEYS) {
            return ConfigProfiles.knownProfiles(module.project).map { ValueHint(it, "profile") }
        }
        val index = index(module)
        val property = index.propertyByKey(key) ?: return emptyList()
        index.hints[property.name]?.let { if (it.isNotEmpty()) return it }

        val type = property.type ?: return emptyList()
        if (type == "java.lang.Boolean" || type == "boolean") {
            return listOf(ValueHint("true", null), ValueHint("false", null))
        }
        if ('<' in type) return emptyList()
        // Metadata writes nested types with '$' (org.springframework.boot.Banner$Mode); PSI wants '.'.
        val cls = JavaPsiFacade.getInstance(module.project)
            .findClass(type.replace('$', '.'), module.getModuleWithLibrariesScope()) ?: return emptyList()
        if (!cls.isEnum) return emptyList()
        return cls.fields.filterIsInstance<PsiEnumConstant>()
            .map { ValueHint(it.name.lowercase().replace('_', '-'), null) }
    }

    private fun load(module: Module): MetadataIndex {
        val files = OrderEnumerator.orderEntries(module).recursively().classesRoots.mapNotNull { it.findFileByRelativePath(PATH) }
        return shared(files)
    }

    internal fun shared(files: List<VirtualFile>): MetadataIndex {
        val signature = files.joinToString("|") {"${it.url}@${it.timeStamp}:${it.length}" }
        shared[signature]?.let { return it }
        val built = read(files)
        return shared.putIfAbsent(signature, built) ?: built
    }

    private fun read(files: List<VirtualFile>): MetadataIndex {
        val props = LinkedHashMap<String, SpringProperty>()
        val hints = HashMap<String, List<ValueHint>>()
        for (file in files) {
            try {
                val json = JsonParser.parseString(String(file.contentsToByteArray(), Charsets.UTF_8)).asJsonObject
                json.getAsJsonArray("properties")?.forEach { el ->
                    val o = el.asJsonObject
                    val name = o.get("name")?.asString ?: return@forEach
                    props.putIfAbsent(
                        name,
                        SpringProperty(
                            name,
                            o.get("type")?.asString,
                            o.get("description")?.asString,
                            o.get("defaultValue")?.let { if (it.isJsonPrimitive) it.asString else it.toString() },
                        ),
                    )
                }
                json.getAsJsonArray("hints")?.forEach { el ->
                    val o = el.asJsonObject
                    val name = o.get("name")?.asString ?: return@forEach
                    if (name.endsWith(".keys") || name.endsWith(".values")) return@forEach
                    val values = o.getAsJsonArray("values")?.mapNotNull { v ->
                        val vo = v.asJsonObject
                        vo.get("value")?.let { ValueHint(it.asString, vo.get("description")?.asString) }
                    }.orEmpty()
                    if (values.isNotEmpty()) hints.putIfAbsent(name, values)
                }
            } catch (_: Exception) {
                // malformed metadata in a dependency must not break completion
            }
        }
        return MetadataIndex(props, hints)
    }
}
