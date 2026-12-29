package dev.tendril.calls

import com.intellij.lang.properties.PropertiesLanguage
import com.intellij.openapi.editor.Document
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiModifier
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.AnnotatedElementsSearch
import com.intellij.psi.search.searches.OverridingMethodsSearch
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.InheritanceUtil
import com.intellij.psi.util.PsiModificationTracker
import dev.tendril.CodeStructureTracker
import dev.tendril.contracts.Contract
import dev.tendril.contracts.ContractReader
import dev.tendril.contracts.ServiceSurface
import dev.tendril.contracts.TypeShape
import dev.tendril.contracts.TypeTable
import dev.tendril.endpoints.EndpointScanner
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UCallableReferenceExpression
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.toUElementOfType
import org.jetbrains.uast.visitor.AbstractUastVisitor
import org.jetbrains.yaml.YAMLLanguage
import java.util.concurrent.ConcurrentHashMap

/** Builds the [ProjectSnapshot] of an open project from its PSI. */
object ServiceSnapshots {
    /** How many calls deep the search from a handler to the Feign calls goes. */
    private const val MAX_DEPTH = 8

    /** At most this many method bodies are read for one snapshot, so a huge project stays bounded. */
    private const val MAX_METHODS = 20_000

    /**
     * The snapshot of [project], cached until any of its code or config changes (the Feign calls a handler makes
     * depend on method bodies). Needs a read action; may take a while the first time, so call it off the EDT.
     */
    fun live(project: Project): ProjectSnapshot =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(
                build(project), CodeStructureTracker.getInstance(project).jvmEdits, *structure(project),
                com.intellij.openapi.vfs.VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
            )
        }

    fun build(project: Project): ProjectSnapshot {
        val apps = Apps(project)

        val feign = mutableListOf<FeignNode>()
        val feignByKey = HashMap<String, MutableList<Int>>()
        val profile = FeignResolver.selectedProfile(project)
        for (def in FeignScanner.cached(project)) {
            ProgressManager.checkCanceled()
            val cls = def.cls.element ?: continue
            val info = FeignResolver.resolve(project, def, profile)
            val app = apps.of(cls)
            for (call in def.calls) {
                val method = call.method.element ?: continue
                feignByKey.getOrPut(keyOf(method)) { mutableListOf() } += feign.size
                feign += FeignNode(
                    app, def.className, info.name.ifBlank { def.name }, info.resolution.url, dev.tendril.endpoints.EndpointRequests.verbOf(call.httpMethod),
                    CallMatching.join(info.path, call.subPath), "${def.className}.${call.methodName}", locationOf(project, method),
                )
            }
        }

        // without Feign clients there is nothing to find in the method bodies: skip reading them
        val reach = Reach(project, feignByKey).takeIf { feignByKey.isNotEmpty() }
        val contracts = contracts(project)
        val endpoints = EndpointScanner.cached(project).mapIndexedNotNull { i, e ->
            ProgressManager.checkCanceled()
            val method = e.method.element ?: return@mapIndexedNotNull null
            EndpointNode(
                apps.of(method), e.httpMethod, e.path, "${e.className}.${e.methodName}", locationOf(project, method),
                reach?.of(method)?.sorted().orEmpty(), contracts.byEndpoint.getOrNull(i),
            )
        }
        return ProjectSnapshot(
            ProjectSnapshot.VERSION, ServiceMapStore.normalise(project.basePath.orEmpty()), project.name,
            System.currentTimeMillis(), apps.list, endpoints, feign, contracts.types,
        )
    }

    /** The applications of a project, one per module, numbered as they are met. */
    private class Apps(private val project: Project) {
        val list = mutableListOf<AppInfo>()
        val byModule = HashMap<String, Int>()
        private val partial = partialModules(project)

        fun of(element: PsiElement?): Int {
            val module = element?.let { ModuleUtilCore.findModuleForPsiElement(it) }
            return byModule.getOrPut(module?.name ?: "") {
                fun value(k: String) = FeignResolver.appValue(project, k, element)?.trim()?.takeIf { it.isNotEmpty() }
                list += AppInfo(
                    name = value("spring.application.name") ?: module?.name ?: project.name,
                    port = value("server.port")?.takeIf { it.all(Char::isDigit) } ?: "8080",
                    contextPath = value("server.servlet.context-path") ?: value("spring.webflux.base-path") ?: "",
                    partial = true.takeIf { partial == null || module?.name in partial },
                )
                list.size - 1
            }
        }
    }

    /**
     * The modules with endpoints that [EndpointScanner] does not list: a controller whose mappings stand on an interface
     * or a base class (or on one that does not resolve, such as generated code), and router functions. Null: any
     * module may have them (Spring Data REST).
     */
    private fun partialModules(project: Project): Set<String>? =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            val facade = JavaPsiFacade.getInstance(project)
            val everywhere = GlobalSearchScope.allScope(project)
            val dataRest = facade.findClass("org.springframework.data.rest.core.annotation.RepositoryRestResource", everywhere) != null
            val found = if (dataRest) null else {
                val controllers = EndpointScanner.controllers(project).filter { cls ->
                    InheritanceUtil.getSuperClasses(cls).any { s -> s.methods.any { EndpointScanner.mappingsOf(it).isNotEmpty() } } ||
                        (cls.extendsListTypes + cls.implementsListTypes).any { it.resolve() == null }
                }
                val routers = facade.findClass("org.springframework.context.annotation.Bean", everywhere)
                    ?.let { AnnotatedElementsSearch.searchPsiMethods(it, GlobalSearchScope.projectScope(project)).findAll() }.orEmpty()
                    .filter { "RouterFunction" in it.returnType?.canonicalText.orEmpty() }
                (controllers + routers).mapNotNull { ModuleUtilCore.findModuleForPsiElement(it)?.name }.toSet()
            }
            CachedValueProvider.Result.create(found, CodeStructureTracker.getInstance(project))
        }

    /** The contracts of [EndpointScanner.cached], in its order. */
    private class Contracts(val byEndpoint: List<Contract?>, val types: TypeTable)

    private fun contracts(project: Project): Contracts =
        CachedValuesManager.getManager(project).getCachedValue(project) {
            // one reader per module: classes of one name may differ between them, and so may the naming strategy
            val readers = HashMap<String, ContractReader>()
            val all = EndpointScanner.cached(project).map { e ->
                ProgressManager.checkCanceled()
                e.method.element?.let { m ->
                    val module = ModuleUtilCore.findModuleForPsiElement(m)?.name.orEmpty()
                    readers.getOrPut(module) { ContractReader(project, "$module|") }.endpoint(m)
                }
            }
            val types = HashMap<String, TypeShape>()
            readers.values.forEach { types += it.types }
            CachedValueProvider.Result.create(Contracts(all, types), *structure(project))
        }

    /** Changes with the declarations in the code and with the config files, not with method bodies. */
    private fun structure(project: Project): Array<Any> = PsiModificationTracker.getInstance(project).let {
        arrayOf(CodeStructureTracker.getInstance(project), it.forLanguage(YAMLLanguage.INSTANCE), it.forLanguage(PropertiesLanguage.INSTANCE))
    }

    /**
     * The endpoints of an open project without the Feign calls they make, which takes reading every method body. A
     * contract is read when it is first asked for. Cheap enough for an inspection. Needs a read action.
     */
    fun surface(project: Project, state: ServiceSource.State): ServiceSurface {
        val nodes = CachedValuesManager.getManager(project).getCachedValue(project) {
            val apps = Apps(project)
            val scanned = EndpointScanner.cached(project).mapNotNull { e ->
                ProgressManager.checkCanceled()
                val method = e.method.element ?: return@mapNotNull null
                EndpointNode(apps.of(method), e.httpMethod, e.path, "${e.className}.${e.methodName}", locationOf(project, method), emptyList()) to e.method
            }
            CachedValueProvider.Result.create(Nodes(apps.list, apps.byModule, scanned.map { it.first }, scanned.map { it.second }), *structure(project))
        }
        return ServiceSurface(project.basePath.orEmpty(), state, null, nodes.apps, nodes.endpoints, nodes.appByModule) { i ->
            nodes.contracts.getOrPut(i) {
                val method = nodes.methods[i].element ?: return@ServiceSurface null
                val reader = ContractReader(project)
                reader.endpoint(method) to reader.types
            }
        }
    }

    private class Nodes(
        val apps: List<AppInfo>, val appByModule: Map<String, Int>, val endpoints: List<EndpointNode>, val methods: List<SmartPsiElementPointer<PsiMethod>>,
    ) {
        val contracts = ConcurrentHashMap<Int, Pair<Contract, TypeTable>>()
    }

    /** The same method seen through Java PSI or a Kotlin light class. */
    internal fun keyOf(m: PsiMethod): String =
        (m.containingClass?.qualifiedName ?: "?") + "#" + m.name + "/" + m.parameterList.parametersCount

    fun locationOf(project: Project, element: PsiElement): Location? {
        val nav = element.navigationElement ?: element
        val file = nav.containingFile ?: return null
        val vf = file.virtualFile ?: return null
        val offset = (nav as? PsiNameIdentifierOwner)?.nameIdentifier?.textOffset ?: nav.textOffset
        val document: Document? = PsiDocumentManager.getInstance(project).getDocument(file)
        val line = document?.takeIf { offset <= it.textLength }?.getLineNumber(offset)
            ?: StringUtil.offsetToLineNumber(file.text, offset)
        return Location(vf.path, line)
    }

    /**
     * Which Feign calls a method makes, directly or through the project's own methods it calls (and the
     * implementations of interface methods it calls). Memoised across the handlers of one snapshot.
     */
    private class Reach(val project: Project, val feign: Map<String, List<Int>>) {
        private val memo = HashMap<String, Set<Int>>()
        private val fileIndex = ProjectFileIndex.getInstance(project)
        private val scope = GlobalSearchScope.projectScope(project)
        private var budget = MAX_METHODS

        fun of(method: PsiMethod): Set<Int> = visit(method, 0, HashSet())

        private fun visit(method: PsiMethod, depth: Int, stack: MutableSet<String>): Set<Int> {
            val key = keyOf(method)
            memo[key]?.let { return it }
            if (!stack.add(key) || budget-- <= 0) return emptySet()
            ProgressManager.checkCanceled()
            val found = HashSet<Int>()
            val body = (method.navigationElement ?: method).toUElementOfType<UMethod>() ?: method.toUElementOfType<UMethod>()
            body?.accept(object : AbstractUastVisitor() {
                override fun visitCallExpression(node: UCallExpression): Boolean {
                    (node.resolve())?.let { found += target(it, depth, stack) }
                    return false
                }

                override fun visitCallableReferenceExpression(node: UCallableReferenceExpression): Boolean {
                    (node.resolve() as? PsiMethod)?.let { found += target(it, depth, stack) }
                    return false
                }
            })
            stack.remove(key)
            memo[key] = found
            return found
        }

        private fun target(m: PsiMethod, depth: Int, stack: MutableSet<String>): Set<Int> {
            feign[keyOf(m)]?.let { return it.toSet() }
            if (depth >= MAX_DEPTH || !isOwnCode(m)) return emptySet()
            val cls = m.containingClass ?: return emptySet()
            if (FeignScanner.isClient(cls)) return emptySet()
            val out = HashSet<Int>()
            if (!m.hasModifierProperty(PsiModifier.ABSTRACT) && !cls.isInterface) out += visit(m, depth + 1, stack)
            else {
                if (m.body != null || (m.navigationElement as? PsiMethod)?.body != null) out += visit(m, depth + 1, stack)
                // a service interface: follow its implementations in the project
                OverridingMethodsSearch.search(m, scope, true).findAll().take(MAX_IMPLEMENTATIONS)
                    .forEach { out += visit(it, depth + 1, stack) }
            }
            return out
        }

        private fun isOwnCode(m: PsiMethod): Boolean {
            val vf = (m.navigationElement ?: m).containingFile?.virtualFile ?: return false
            return fileIndex.isInSourceContent(vf) && !fileIndex.isInTestSourceContent(vf)
        }
    }

    private const val MAX_IMPLEMENTATIONS = 5
}
