package dev.tendril

import com.intellij.codeInspection.InspectionProfileEntry
import com.intellij.codeInspection.LocalInspectionEP
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Not part of the normal run: what one edit costs in a project of several hundred classes, and how much of it is
 * spent in the plugin. Run with TENDRIL_BENCH=1; the numbers go to build/typing-benchmark.txt.
 */
class TypingBenchmark : SpringTestCase() {
    private val out = StringBuilder()

    private fun project() {
        myFixture.addClass("package org.springframework.context; public interface MessageSource { String getMessage(String code, Object[] args, java.util.Locale l); }")
        myFixture.addFileToProject("messages.properties", (1..200).joinToString("\n") { "error.k$it=text $it" })
        myFixture.addFileToProject("application.yml", "server:\n  port: 8080\napp:\n" + (1..100).joinToString("\n") { "  key$it: v$it" } + "\n")
        repeat(150) { i ->
            myFixture.addClass("package app.e$i; public enum Status$i { A(\"a$i\"), B(\"b$i\"), C(\"c$i\"); private final String code; Status$i(String code) { this.code = code; } public String getCode() { return code; } }")
            myFixture.addClass("package app.e$i; public class Dto$i { private String code; public String getCode() { return code; } public void setCode(String code) { this.code = code; } }")
        }
        repeat(200) { i ->
            val e = i % 150
            myFixture.addClass(
                """
                package app.s$i;
                import app.e$e.*;
                @org.springframework.stereotype.Service
                public class Service$i {
                    @org.springframework.beans.factory.annotation.Value("${'$'}{app.key${i % 100 + 1}}") String value;
                    @org.springframework.beans.factory.annotation.Autowired ${if (i > 0) "app.s${i - 1}.Service${i - 1}" else "java.util.List<String>"} other;
                    ${(1..15).joinToString("\n") { m -> "public String run$m(Dto$e d, Status$e code) { String x = code.getCode() + d.getCode(); d.setCode(\"code\"); return x; }" }}
                }
                """.trimIndent(),
            )
            if (i % 4 == 0) myFixture.addClass(
                "package app.c$i; @org.springframework.web.bind.annotation.RestController public class C$i { " +
                    (1..5).joinToString(" ") { "@org.springframework.web.bind.annotation.GetMapping(\"/c$i/$it\") public String m$it() { return \"x\"; }" } + " }",
            )
        }
    }

    private fun measure(label: String, file: PsiFile, marker: String, text: (Int) -> String) {
        myFixture.openFileInEditor(file.virtualFile)
        myFixture.doHighlighting()
        val inner = ConcurrentHashMap<String, Int>()
        var total = 0
        var ours = 0
        var last = marker
        val times = mutableListOf<Double>()
        repeat(7) { run ->
            WriteCommandAction.runWriteCommandAction(project) {
                val doc = myFixture.editor.document
                val at = doc.text.indexOf(last)
                check(at >= 0) { "$last not in file" }
                last = text(run)
                doc.replaceString(at, at + (if (run == 0) marker else text(run - 1)).length, last)
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
            val done = java.util.concurrent.atomic.AtomicBoolean()
            val sampler = Thread {
                while (!done.get()) {
                    var any = false
                    for ((thread, stack) in Thread.getAllStackTraces()) {
                        if (thread === Thread.currentThread() || stack.none { "GeneralHighlighting" in it.className || "Inspection" in it.className || "LineMarker" in it.className || "dev.tendril" in it.className }) continue
                        val mine = stack.filter { it.className.startsWith("dev.tendril") && "Benchmark" !in it.className }
                        if (mine.isEmpty()) continue
                        any = true
                        val names = mine.map { it.className.substringAfterLast('.') + "." + it.methodName }.distinct()
                        inner.merge(names.takeLast(1).single() + "  >  " + names.first(), 1, Int::plus)
                    }
                    if (run > 0) { total++; if (any) ours++ }
                    Thread.sleep(2)
                }
            }.apply { isDaemon = true; start() }
            val start = System.nanoTime()
            myFixture.doHighlighting()
            val ms = (System.nanoTime() - start) / 1e6
            done.set(true); sampler.join()
            if (run > 0) times += ms
        }
        out.append(String.format("%-44s median %7.0f ms, max %7.0f ms, in Tendril %3d%%%n", label, times.sorted()[times.size / 2], times.max(), if (total == 0) 0 else ours * 100 / total))
        inner.entries.sortedByDescending { it.value }.take(8).forEach { out.append("      ${it.value}  ${it.key}\n") }
    }

    fun `test typing`() {
        if (System.getenv("TENDRIL_BENCH") != "1") return
        val tools = LocalInspectionEP.LOCAL_INSPECTION.extensionList.filter { it.implementationClass.startsWith("dev.tendril") }
            .map { it.instantiateTool() as InspectionProfileEntry }
        if (System.getenv("TENDRIL_BENCH_ONLY") != "off") myFixture.enableInspections(*tools.toTypedArray())
        project()
        fun file(path: String) = psiManager.findFile(myFixture.findFileInTempDir(path))!!
        val service = file("app/s77/Service77.java")
        measure("method body of a service", service, "d.setCode(\"code\");", { "d.setCode(\"code$it\");" })
        measure("field of a service", service, "String value;", { "String value$it;" })
        measure("comment between members of a service", service, "public String run2(", { "/* note $it */ public String run2(" })
        measure("getter body of an enum with strings", file("app/e10/Status10.java"), "return code;", { "return code + $it;" })
        measure("constant of an enum with strings", file("app/e10/Status10.java"), "\"b10\"", { "\"b10x$it\"" })
        measure("application.yml value", file("application.yml"), "v50", { "v50x$it" })
        measure("messages.properties value", file("messages.properties"), "text 100", { "text 100 x$it" })
        // another kind of file, then back to code: are the models rebuilt?
        val text = myFixture.addFileToProject("notes.html", "<p>one</p>")
        measure("html file", text, "one", { "one$it" })
        File("build/typing-benchmark.txt").writeText(out.toString())
    }

    /** How long a keystroke (a write action) waits while the plugin computes [work] in a background read action. */
    private fun blocked(label: String, file: PsiFile, edit: (Long) -> String = { " int f$it; " }, before: String = "}", work: () -> Unit) {
        val waits = mutableListOf<Double>()
        for (delay in listOf(30L, 60L, 120L, 250L, 400L, 600L, 900L, 1300L, 1800L, 2500L)) {
            WriteCommandAction.runWriteCommandAction(project) {
                val doc = PsiDocumentManager.getInstance(project).getDocument(file)!!
                doc.insertString(doc.text.lastIndexOf(before), edit(delay))
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
            val started = java.util.concurrent.CountDownLatch(1)
            val promise = com.intellij.openapi.application.ReadAction.nonBlocking<Unit> { started.countDown(); work() }
                .submit(com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService())
            started.await()
            Thread.sleep(delay)
            val running = !promise.isDone
            val start = System.nanoTime()
            com.intellij.openapi.application.WriteAction.run<RuntimeException> { }
            if (running) waits += (System.nanoTime() - start) / 1e6
            promise.cancel()
        }
        out.append(String.format("%-44s typing waited: max %7.0f ms  %s%n", label, waits.maxOrNull() ?: 0.0, waits.map { it.toInt() }))
    }

    /** A config file with keys of the project's own, checked against Spring Boot's metadata as in a real application. */
    fun `test typing in a config file`() {
        if (System.getenv("TENDRIL_BENCH") != "1") return
        val library = "bench-metadata"
        val dir = myFixture.tempDirFixture.findOrCreateDir(library)
        myFixture.tempDirFixture.createFile(
            "$library/META-INF/spring-configuration-metadata.json", """{"properties":[{"name":"server.port","type":"java.lang.Integer"}]}""",
        )
        ModuleRootModificationUtil.addModuleLibrary(module, library, listOf(dir.url), emptyList())
        try {
            repeat(800) { i ->
                myFixture.addClass(
                    "package app.d${i % 40}; public class Credit$i { private String name; private String address; " +
                        (1..12).joinToString(" ") { "public String getName$it(String name) { String address = name + \"address\"; return address; }" } + " }",
                )
            }
            val config = myFixture.addFileToProject(
                "application.yml",
                "server:\n  port: 8080\nfeign:\n  client:\n" +
                    (1..120).joinToString("\n") { "    s$it:\n      name: SERVICE$it\n      address: http://host$it" } + "\n",
            )
            myFixture.enableInspections(dev.tendril.config.UnknownYamlKeyInspection(), dev.tendril.config.UnusedYamlKeyInspection())
            measure("application.yml value, own keys", config, "host50", { "host50x$it" })
            // Report the deferred work separately so moving work off the typing path
            // cannot hide a slow inspection after the user pauses.
            val performance = dev.tendril.config.ConfigPerformance.get(project)
            com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching(
                "Config checks stayed deferred", { !performance.isPending(config) && performance.allow(config, true, true) }, 5,
            )
            // The test fixture can reuse a completed highlighting pass. Force a full
            // pass here to measure the work separately from the debounce interval.
            com.intellij.codeInsight.daemon.DaemonCodeAnalyzer.getInstance(project).restart(config, "Idle benchmark")
            val idle = System.nanoTime()
            myFixture.doHighlighting()
            out.append(String.format("after typing stopped: %.0f ms%n", (System.nanoTime() - idle) / 1e6))
            out.append(performance.summary()).append('\n')
            val keys = (1..120).flatMap { listOf("feign.client.s$it.name", "feign.client.s$it.address") }
            blocked("application.yml, own keys", config, { "      k$it: v\n" }, "    s120:") { keys.forEach { dev.tendril.config.ConfigUsages.isRead(project, it) } }
        } finally {
            ModuleRootModificationUtil.updateModel(module) { m -> m.moduleLibraryTable.getLibraryByName(library)?.let { m.moduleLibraryTable.removeLibrary(it) } }
        }
        File("build/config-benchmark.txt").writeText(out.toString())
    }

    /** Many clients with a name only, whose address is looked for in a large config after each change of it. */
    fun `test typing in a config file with many Feign clients`() {
        if (System.getenv("TENDRIL_BENCH") != "1") return
        repeat(200) { myFixture.addClass("package app.f; @org.springframework.cloud.openfeign.FeignClient(name = \"DOMAIN.SUB.service-$it\") public interface Client$it { }") }
        val config = myFixture.addFileToProject(
            "application.yml", "app:\n" + (1..3000).joinToString("\n") { "  group$it:\n    value: v$it" } + "\n",
        )
        for (p in listOf("dev", "test", "prod")) {
            myFixture.addFileToProject("application-$p.yml", "app:\n" + (1..1000).joinToString("\n") { "  group$it:\n    value: $p$it" } + "\n")
        }
        val works = linkedMapOf<String, () -> Unit>(
            "config key index" to { dev.tendril.config.ConfigNavigation.allEntries(project) },
            "profiles" to { dev.tendril.config.ConfigProfiles.knownProfiles(project) },
            "addresses of the clients" to {
                dev.tendril.feign.FeignScanner.cached(project).forEach { dev.tendril.feign.FeignResolver.resolve(project, it, null) }
            },
            "service map" to { dev.tendril.calls.ServiceSnapshots.live(project) },
        )
        for ((label, work) in works) {
            WriteCommandAction.runWriteCommandAction(project) {
                val doc = PsiDocumentManager.getInstance(project).getDocument(config)!!
                doc.insertString(doc.textLength, "  x${label.hashCode()}: 1\n")
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
            val start = System.nanoTime()
            work()
            out.append(String.format("%-44s once after an edit: %.0f ms%n", label, (System.nanoTime() - start) / 1e6))
            blocked(label, config, { "  g$it: v\n" }, "  group3000:", work)
        }
        File("build/feign-config-benchmark.txt").writeText(out.toString())
    }

    /** 400 controllers with 1600 endpoints and 800 DTOs, and a client with 40 methods that calls them. */
    fun `test checking Feign contracts`() {
        if (System.getenv("TENDRIL_BENCH") != "1") return
        repeat(400) { i ->
            val fields = (1..15).joinToString(" ") { "private String f$it;" }
            myFixture.addClass("package app.c$i; public class Req$i { $fields private Res$i nested; }")
            myFixture.addClass("package app.c$i; public class Res$i { $fields private java.util.List<Req$i> items; }")
            myFixture.addClass(
                "package app.c$i; import org.springframework.web.bind.annotation.*; @RestController @RequestMapping(\"/c$i\") public class Controller$i { " +
                    (1..4).joinToString(" ") { "@PostMapping(\"/m$it\") public Res$i m$it(@RequestBody Req$i r) { return null; }" } + " }",
            )
        }
        val client = myFixture.addClass(
            "package app.f; import org.springframework.web.bind.annotation.*; @org.springframework.cloud.openfeign.FeignClient(name = \"orders\") public interface Client { " +
                (0 until 40).joinToString(" ") { "@PostMapping(\"/c$it/m1\") app.c$it.Res$it m$it(@RequestBody app.c$it.Req$it r);" } + " }",
        )
        val config = myFixture.addFileToProject("application.yml", "spring:\n  application:\n    name: orders\napp:\n  a: 1\n")
        val check = {
            val own = dev.tendril.calls.ServiceSnapshots.surface(project, dev.tendril.calls.ServiceSource.State.CURRENT)
            val found = dev.tendril.contracts.FeignContracts.check(
                project, client, listOf(dev.tendril.contracts.ServiceSurface("", own.state, null, emptyList(), emptyList(), emptyMap()) { null }, own),
            )
            check(found.size == 40 && found.all { it.second.target != null && it.second.findings.isEmpty() })
        }
        fun timed(label: String, work: () -> Unit) {
            val start = System.nanoTime()
            work()
            out.append(String.format("%-44s %.0f ms%n", label, (System.nanoTime() - start) / 1e6))
        }
        timed("contracts of one client, first time", check)
        timed("contracts of one client, nothing changed", check)
        repeat(3) { n ->
            WriteCommandAction.runWriteCommandAction(project) {
                val doc = PsiDocumentManager.getInstance(project).getDocument(config)!!
                doc.insertString(doc.textLength, "  x$n: 1\n")
                PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
            timed("contracts of one client, after a YAML edit", check)
        }
        timed("service map with every contract, first time") { dev.tendril.calls.ServiceSnapshots.build(project) }
        File("build/contracts-benchmark.txt").writeText(out.toString())
    }

    fun `test typing is not blocked`() {
        if (System.getenv("TENDRIL_BENCH") != "1") return
        val n = 1500
        repeat(n) { i ->
            myFixture.addClass("package app.p${i % 50}; public interface Port$i { }")
            myFixture.addClass(
                "package app.p${i % 50}; @org.springframework.stereotype.Service public class Impl$i extends Base${i % 50} implements Port$i { " +
                    "public Impl$i(${(1..3).joinToString { "app.p${(i + it * 7) % n % 50}.Port${(i + it * 7) % n} a$it" }}) { } }",
            )
            if (i < 50) myFixture.addClass("package app.p$i; public abstract class Base$i { }")
        }
        val file = psiManager.findFile(myFixture.findFileInTempDir("app/p7/Impl7.java"))!!
        val beans = { dev.tendril.beans.BeanModels.get(project) }
        val t0 = System.nanoTime()
        val model = beans()
        val t1 = System.nanoTime()
        model.injectedInto
        out.append(String.format("%d beans: build %.0f ms, then who is injected where %.0f ms%n", model.beans.size, (t1 - t0) / 1e6, (System.nanoTime() - t1) / 1e6))
        blocked("bean model", file) { beans().injectedInto }
        val others = java.util.concurrent.ConcurrentLinkedQueue<org.jetbrains.concurrency.CancellablePromise<Unit>>()
        blocked("bean model, 4 passes at once", file) {
            val pool = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService()
            repeat(3) { others += com.intellij.openapi.application.ReadAction.nonBlocking<Unit> { beans().injectedInto }.expireWith(testRootDisposable).submit(pool) }
            beans().injectedInto
        }
        others.forEach { it.cancel() }
        File("build/blocking-benchmark.txt").writeText(out.toString())
    }
}
