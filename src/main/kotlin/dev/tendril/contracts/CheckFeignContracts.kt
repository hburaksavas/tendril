package dev.tendril.contracts

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import dev.tendril.calls.ChainNode
import dev.tendril.calls.ServiceCallsPopup
import dev.tendril.calls.ServiceSnapshots
import dev.tendril.calls.ServiceSource
import dev.tendril.endpoints.EndpointRequests
import dev.tendril.feign.FeignClientDef
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner
import dev.tendril.openapi.ApiSource
import dev.tendril.openapi.OpenApiSources

/** Find Action | Check Feign Contracts. */
class CheckFeignContractsAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = e.project != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        CheckFeignContracts.start(e.project ?: return)
    }
}

/** Checks all clients, or one, and lists what does not fit. */
object CheckFeignContracts {
    class Result(val client: String, val service: String, val handler: String, val route: String, val location: dev.tendril.calls.Location?, val checked: CheckedCall)

    fun start(project: Project, only: FeignClientDef? = null) {
        object : Task.Backgroundable(project, "Checking Feign contracts", true) {
            private var tree: Pair<String, ChainNode>? = null

            override fun run(indicator: ProgressIndicator) {
                fun results() = ReadAction.nonBlocking<List<Result>> { check(project, only) }
                    .inSmartMode(project).wrapProgress(indicator).expireWith(project).executeSynchronously()

                var results = results()
                // the services that are not linked may be running and describe themselves
                val missing = results.filter { it.checked.status == CheckedCall.Status.UNKNOWN_SERVICE }.map { it.service }.toSet()
                if (missing.isNotEmpty()) {
                    val sources = ReadAction.nonBlocking<List<ApiSource>> { documents(project, missing) }
                        .inSmartMode(project).wrapProgress(indicator).expireWith(project).executeSynchronously()
                    for ((i, source) in sources.withIndex()) {
                        indicator.checkCanceled()
                        indicator.text = "Reading ${source.url}"
                        indicator.fraction = i.toDouble() / sources.size
                        OpenApiSources.load(project, source)
                    }
                    if (sources.isNotEmpty()) results = results()
                }
                tree = tree(results)
            }

            override fun onSuccess() {
                val (title, root) = tree ?: return
                ServiceCallsPopup.popup(project, title, root, null, "Double-click or Enter opens the code; link the called projects under Settings | Tools | Tendril")
            }
        }.queue()
    }

    private fun documents(project: Project, services: Set<String>): List<ApiSource> =
        FeignScanner.cached(project).mapNotNull { def ->
            val info = FeignResolver.resolve(project, def, FeignResolver.selectedProfile(project))
            val url = info.resolution.url?.trimEnd('/')?.takeIf { it.startsWith("http") && "\${" !in it }
            if (url == null || info.name.ifBlank { def.name } !in services) null
            else ApiSource(ApiSource.Kind.FEIGN, info.name, url + OpenApiSources.DEFAULT_DOCS_PATH, null, url)
        }.distinctBy { it.key }

    /** Needs a read action in smart mode. */
    internal fun check(project: Project, only: FeignClientDef?): List<Result> {
        val surfaces = FeignContracts.surfaces(project)
        val profile = FeignResolver.selectedProfile(project)
        return (only?.let(::listOf) ?: FeignScanner.cached(project)).flatMap { def ->
            val cls = def.cls.element ?: return@flatMap emptyList()
            val info = FeignResolver.resolve(project, def, profile)
            FeignContracts.check(project, cls, surfaces).map { (call, checked) ->
                Result(
                    def.className, info.name.ifBlank { def.name }, "${def.className}.${call.methodName}",
                    "${EndpointRequests.verbOf(call.httpMethod)} ${dev.tendril.calls.CallMatching.join(info.path, call.subPath)}",
                    call.method.element?.let { ServiceSnapshots.locationOf(project, it) }, checked,
                )
            }
        }
    }

    internal fun tree(results: List<Result>): Pair<String, ChainNode> {
        val root = ChainNode(ChainNode.Kind.SECTION, "")
        fun section(title: String) = ChainNode(ChainNode.Kind.SECTION, title).also { root.children += it }
        fun methods(n: Int) = if (n == 1) "1 method" else "$n methods"

        val checked = results.filter { it.checked.status == CheckedCall.Status.CHECKED }
        val wrong = checked.filter { it.checked.findings.isNotEmpty() }
        if (results.isEmpty()) section("No Feign methods found")
        if (wrong.isNotEmpty()) section("Does not fit").children += wrong.map { r ->
            ChainNode(ChainNode.Kind.FEIGN, r.handler, r.route, r.location).apply {
                r.checked.findings.forEach { children += ChainNode(ChainNode.Kind.NOTE, it.message, location = r.location) }
                r.checked.target?.let { t ->
                    val saved = if (t.surface.state == ServiceSource.State.SAVED && t.surface.savedAt != null) " · saved ${ServiceCallsPopup.age(t.surface.savedAt)}" else ""
                    children += ChainNode(
                        ChainNode.Kind.ENDPOINT, t.endpoint.handler, t.surface.apps[t.endpoint.app].name + saved, t.endpoint.location, t.surface.projectPath,
                    )
                }
            }
        }
        val open = results.filter { it.checked.status != CheckedCall.Status.CHECKED }.groupBy { it.service to it.checked.status }
        if (open.isNotEmpty()) section("Not checked").children += open.map { (key, calls) ->
            val reason = when (key.second) {
                CheckedCall.Status.UNKNOWN_SERVICE -> "not a linked project, and no OpenAPI document could be read"
                CheckedCall.Status.OUTDATED -> "saved by an older Tendril: open the project once"
                else -> "the endpoint could not be told for certain"
            }
            ChainNode(ChainNode.Kind.NOTE, key.first, "${methods(calls.size)} · $reason").apply {
                children += calls.map { ChainNode(ChainNode.Kind.FEIGN, it.handler, it.route, it.location) }
            }
        }
        val good = checked.size - wrong.size
        if (good > 0) section("${methods(good)} without a difference")
        return "Feign contracts: ${wrong.size} of ${methods(checked.size)} checked do not fit" to root
    }
}
