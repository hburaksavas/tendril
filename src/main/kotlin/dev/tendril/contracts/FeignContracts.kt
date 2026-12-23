package dev.tendril.contracts

import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiClass
import dev.tendril.calls.AppInfo
import dev.tendril.calls.CallMatching
import dev.tendril.calls.EndpointNode
import dev.tendril.calls.ServiceMapStore
import dev.tendril.calls.ServiceSnapshots
import dev.tendril.calls.ServiceSource
import dev.tendril.config.TendrilSettings
import dev.tendril.endpoints.EndpointRequests
import dev.tendril.feign.FeignCall
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner
import dev.tendril.openapi.OpenApiSources

/** The endpoints of one project, to be compared with. [contract] is null for a project saved by an older Tendril. */
class ServiceSurface(
    val projectPath: String,
    val state: ServiceSource.State,
    val savedAt: Long?,
    val apps: List<AppInfo>,
    val endpoints: List<EndpointNode>,
    val appByModule: Map<String, Int>,
    val contract: (Int) -> Pair<Contract, TypeTable>?,
)

/** A mapped Feign method as it goes out: [url] is the resolved address, [path] includes the client's `path`. */
class OutgoingCall(val service: String, val url: String?, val httpMethod: String, val path: String)

/** What came out for one mapped Feign method. */
class CheckedCall(val status: Status, val findings: List<Finding> = emptyList(), val target: Target? = null) {
    enum class Status {
        /** Compared with [target], or known to reach nothing. */
        CHECKED,

        /** Neither a linked project nor an OpenAPI document read before is this service. */
        UNKNOWN_SERVICE,

        /** The service is known, but whether it has this endpoint is not. */
        UNSURE,

        /** The service was saved by a Tendril that did not save contracts. */
        OUTDATED,
    }

    class Target(val surface: ServiceSurface, val endpoint: EndpointNode)
}

/** Finds the endpoint a Feign method calls and compares the two. */
object FeignContracts {

    /** This project and the linked ones, without their Feign calls. Needs a read action in smart mode. */
    fun surfaces(project: Project): List<ServiceSurface> {
        val own = ServiceSnapshots.surface(project, ServiceSource.State.CURRENT)
        return listOf(own) + TendrilSettings.getInstance(project).state.linkedProjects.mapNotNull { path ->
            val open = dev.tendril.calls.ServiceSources.openProject(path)
            when {
                open == project -> null
                open != null && !DumbService.isDumb(open) -> ServiceSnapshots.surface(open, ServiceSource.State.OPEN)
                else -> ServiceMapStore.read(path)?.let { s ->
                    ServiceSurface(path, ServiceSource.State.SAVED, s.generatedAt, s.apps, s.endpoints, emptyMap()) { i ->
                        val types = s.types
                        val contract = s.endpoints[i].contract
                        if (types != null && contract != null) contract to types else null
                    }
                }
            }
        }
    }

    /** The mapped methods of the client [cls], each compared with the endpoint it calls. Needs a read action. */
    fun check(project: Project, cls: PsiClass, surfaces: List<ServiceSurface> = surfaces(project)): List<Pair<FeignCall, CheckedCall>> {
        val def = FeignScanner.defOf(cls) ?: return emptyList()
        val info = FeignResolver.resolve(project, def, FeignResolver.selectedProfile(project))
        val ownApp = ModuleUtilCore.findModuleForPsiElement(cls)?.name?.let { surfaces.firstOrNull()?.appByModule?.get(it) }
        val service = info.name.ifBlank { def.name }
        val url = info.resolution.url
        val documented by lazy(LazyThreadSafetyMode.NONE) {
            url?.takeIf { it.startsWith("http") && "\${" !in it }
                ?.let { OpenApiSources.fetchedBefore(project, it.trimEnd('/') + OpenApiSources.DEFAULT_DOCS_PATH) }
                ?.let { OpenApiContracts(it).surface(service) }
        }
        return def.calls.mapNotNull { call ->
            ProgressManager.checkCanceled()
            val method = call.method.element ?: return@mapNotNull null
            val out = OutgoingCall(service, url, EndpointRequests.verbOf(call.httpMethod), CallMatching.join(info.path, call.subPath.substringBefore('?')))
            val reader = ContractReader(project)
            val contract by lazy(LazyThreadSafetyMode.NONE) { reader.client(method, call.subPath) }
            call to check(out, { contract to reader.types }, surfaces, ownApp, { documented })
        }
    }

    /** The first of [surfaces] is the client's own project; [ownApp] is the application there that makes the call. */
    fun check(
        call: OutgoingCall, client: () -> Pair<Contract, TypeTable>, surfaces: List<ServiceSurface>, ownApp: Int?, documented: () -> ServiceSurface?,
    ): CheckedCall {
        val found = appsOf(call, surfaces, ownApp)
        if (found != null) return compare(call, client, found)
        val doc = documented() ?: return CheckedCall(CheckedCall.Status.UNKNOWN_SERVICE)
        return compare(call, client, Service(listOf(doc to 0), exactPath = false, complete = true))
    }

    /**
     * [exactPath]: the call goes straight to the application, so its path has to match in full; else something in
     * between, such as a gateway, may take a prefix off. [complete]: an endpoint that is not listed does not exist.
     */
    private class Service(val apps: List<Pair<ServiceSurface, Int>>, val exactPath: Boolean, val complete: Boolean)

    private fun appsOf(call: OutgoingCall, surfaces: List<ServiceSurface>, ownApp: Int?): Service? {
        val all = surfaces.flatMapIndexed { s, surface ->
            val used = surface.endpoints.mapTo(HashSet()) { it.app }
            surface.apps.indices.filter { it in used && !(s == 0 && it == ownApp) }.map { surface to it }
        }
        fun app(p: Pair<ServiceSurface, Int>) = p.first.apps[p.second]
        val named = all.filter { CallMatching.sameService(call.service, app(it).name) }
        val url = call.url?.let(CallMatching::parseUrl)
        val host = url?.host
        fun service(apps: List<Pair<ServiceSurface, Int>>, exact: Boolean) =
            apps.takeIf { it.isNotEmpty() }?.let { Service(it, exact, exact && it.size == 1 && app(it[0]).partial != true) }

        if (host == null) return service(named, true)
        if (CallMatching.isLocal(host)) {
            val byPort = all.filter { app(it).port == url.port }
            service(byPort.filter { it in named }, true)?.let { return it }
            if (named.isNotEmpty()) return service(named, false)
            // 8080 is also what an application without a port has: that says little about which one it is
            return byPort.singleOrNull()?.takeIf { url.port != "8080" }?.let { service(listOf(it), true) }
        }
        return service(all.filter { CallMatching.sameHost(host, app(it).name) }, true) ?: service(named, false)
    }

    private fun compare(call: OutgoingCall, client: () -> Pair<Contract, TypeTable>, service: Service): CheckedCall {
        val name = service.apps[0].let { (s, a) -> s.apps[a].name }
        val callPath = CallMatching.join(call.url?.let(CallMatching::parseUrl)?.path.orEmpty(), call.path)
        val candidates = service.apps.flatMap { (s, a) -> s.endpoints.indices.filter { s.endpoints[it].app == a }.map { s to it } }
        fun node(c: Pair<ServiceSurface, Int>) = c.first.endpoints[c.second]
        fun full(c: Pair<ServiceSurface, Int>) = CallMatching.join(c.first.apps[node(c).app].contextPath, node(c).path)

        val scored = candidates.mapNotNull { c ->
            val score = if (service.exactPath) distance(callPath, full(c))
            else listOfNotNull(tailDistance(callPath, full(c)), tailDistance(callPath, node(c).path)).minOrNull()
            score?.let { c to it }
        }
        val reached = scored.filter { CallMatching.methodMatches(call.httpMethod, node(it.first).httpMethod) }
        if (reached.isNotEmpty()) {
            val best = reached.minOf { it.second }
            val (contract, types) = client()
            // the same path can be mapped more than once (`params`, `consumes`): the one that fits best is meant
            val compared = reached.filter { it.second == best }.mapNotNull { (c, _) ->
                c.first.contract(c.second)?.let { (server, serverTypes) ->
                    CheckedCall(CheckedCall.Status.CHECKED, ContractCheck.compare(contract, types, server, serverTypes, name), CheckedCall.Target(c.first, node(c)))
                }
            }
            return compared.minByOrNull { it.findings.size } ?: CheckedCall(CheckedCall.Status.OUTDATED)
        }

        val unlisted = service.apps.size > 1 || service.apps.any { (s, a) -> s.apps[a].partial == true }
        if (unlisted || "\${" in callPath || candidates.any { "\${" in full(it) }) return CheckedCall(CheckedCall.Status.UNSURE)
        fun problem(text: String, c: Pair<ServiceSurface, Int>? = null) =
            CheckedCall(CheckedCall.Status.CHECKED, listOf(Finding(Finding.Place.MAPPING, text)), c?.let { CheckedCall.Target(it.first, node(it)) })

        val otherVerb = scored.filter { it.second == 0 }.map { it.first }
        if (otherVerb.isNotEmpty()) {
            val verbs = otherVerb.map { node(it).httpMethod }.distinct().joinToString(" and ")
            return problem("$name maps this path to $verbs, not to ${call.httpMethod}", otherVerb.first())
        }
        if (!service.complete) return CheckedCall(CheckedCall.Status.UNSURE)
        val withoutContext = candidates.firstOrNull { c ->
            CallMatching.methodMatches(call.httpMethod, node(c).httpMethod) && full(c) != node(c).path && distance(callPath, node(c).path) == 0
        }
        if (withoutContext != null) {
            return problem("$name serves this under its context path: ${full(withoutContext)}", withoutContext)
        }
        return problem("$name has no endpoint ${call.httpMethod} $callPath")
    }

    /**
     * How far the mapping [endpoint] is from [call]: the number of segments that are a variable on one side only, or
     * null when it does not match. The lowest is what Spring picks.
     */
    private fun distance(call: String, endpoint: String): Int? {
        fun variable(s: String) = '{' in s || s == "*"
        fun normal(path: String) = CallMatching.segments(path).map { if (it.startsWith("{*")) "**" else if (variable(it)) "*" else it }
        val c = normal(call)
        val e = normal(endpoint).map { if (it == "*") "{x}" else it }
        if (!CallMatching.pathMatches("/" + c.joinToString("/"), "/" + e.joinToString("/"))) return null
        val rest = e.indexOf("**")
        if (rest >= 0) return 100 + c.size - rest
        return c.indices.count { variable(c[it]) != variable(e[it]) }
    }

    /** [distance] for the end of [call] that fits best: whatever stands before it is taken off on the way. */
    private fun tailDistance(call: String, endpoint: String): Int? {
        val segments = CallMatching.segments(call)
        val named = CallMatching.segments(endpoint).any { '{' !in it && '*' !in it }
        return segments.indices.firstNotNullOfOrNull { skip ->
            val tail = segments.drop(skip)
            if (skip > 0 && !named) null else distance("/" + tail.joinToString("/"), endpoint)
        }
    }
}
