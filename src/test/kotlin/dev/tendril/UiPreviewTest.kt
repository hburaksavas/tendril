package dev.tendril

import com.google.gson.JsonParser
import dev.tendril.endpoints.EndpointScanner
import dev.tendril.endpoints.EndpointsPanel
import dev.tendril.feign.FeignPanel
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner
import dev.tendril.http.HttpResponsePanel
import dev.tendril.http.HttpResult
import dev.tendril.http.RequestHost
import dev.tendril.recordings.Recording
import dev.tendril.recordings.RecordingKind
import dev.tendril.recordings.RecordingPane

/**
 * Not a test of behaviour: renders the main panels with sample data to PNG files in build/ui-preview, toolbars
 * included. The IDE's own icons only appear when this class runs on its own
 * (`gradlew test --tests dev.tendril.UiPreviewTest`): in a full run an earlier test has already loaded them as
 * placeholders, and the pictures show the layout with empty icon places.
 */
class UiPreviewTest : SpringTestCase() {

    /** Tests run with placeholder icons; the pictures should show the IDE's real ones. */
    override fun isIconRequired() = true

    private val host = object : RequestHost {
        override fun sendRequest(text: String) {}
    }

    private fun sampleProject() {
        myFixture.addClass(
            """
            package app;
            import org.springframework.web.bind.annotation.*;
            @RestController @RequestMapping("/api/brands")
            public class BrandController {
                @GetMapping public String list() { return ""; }
                @GetMapping("/{id}") public String get(@PathVariable Long id) { return ""; }
                @GetMapping("/search") public String search(@RequestParam("q") String q) { return ""; }
                @PostMapping public String create(@RequestBody String body) { return ""; }
                @PutMapping("/{id}") public String update(@PathVariable Long id, @RequestBody String body) { return ""; }
                @DeleteMapping("/{id}") public void delete(@PathVariable Long id) {}
            }
            """.trimIndent(),
        )
        myFixture.addClass(
            """
            package app;
            import org.springframework.web.bind.annotation.*;
            @RestController @RequestMapping("/api/orders")
            public class OrderController {
                @PostMapping public String create(@RequestBody String body) { return ""; }
                @GetMapping("/{orderId}/items/{itemId}") public String item(@PathVariable String orderId, @PathVariable String itemId) { return ""; }
                @RequestMapping("/ping") public String ping() { return ""; }
                @PatchMapping("/{orderId}") public String patch(@PathVariable String orderId) { return ""; }
            }
            """.trimIndent(),
        )
        for ((name, url, extra) in listOf(
            Triple("InventoryClient", "name = \"inventory-service\", url = \"\${clients.inventory.url}\", path = \"/v1\"", ""),
            Triple("PricingClient", "name = \"pricing-service\"", ""),
            Triple("LegacyLedgerClient", "name = \"legacy-ledger\"", ""),
        )) {
            myFixture.addClass(
                """
                package app;
                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.*;
                @FeignClient($url)
                public interface $name {
                    @GetMapping("/stock/{sku}") String stock(@PathVariable("sku") String sku);
                    @PostMapping("/reservations") String reserve(@RequestBody String body);
                }
                """.trimIndent(),
            )
        }
        yaml("application.yml", "clients:\n  inventory:\n    url: http://localhost:8081/playground/mock\npricing-service:\n  url: https://pricing.test.example.com")
        yaml("application-test.yml", "x: 1")
    }


    private fun rec(vararg fields: Pair<String, Any>): Recording {
        val o = com.google.gson.JsonObject()
        for ((k, v) in fields) when (v) {
            is String -> o.addProperty(k, v)
            is Number -> o.addProperty(k, v)
            is Boolean -> o.addProperty(k, v)
            is List<*> -> o.add(k, com.google.gson.JsonArray().also { arr ->
                v.forEach { p ->
                    val (a, b) = p as Pair<*, *>
                    arr.add(com.google.gson.JsonArray().also { it.add(a as String); it.add(b as String) })
                }
            })
        }
        return Recording.fromJson(o)!!
    }

    private fun batchProject() {
        myFixture.addClass("package org.springframework.batch.core; public interface Job {}")
        myFixture.addClass("package org.springframework.batch.core; public interface Step {}")
        myFixture.addClass(
            """
            package org.springframework.batch.core.job.builder;
            import org.springframework.batch.core.*;
            public class JobBuilder {
                public JobBuilder start(Step step) { return this; }
                public JobBuilder next(Step step) { return this; }
                public Job build() { return null; }
            }
            """.trimIndent(),
        )
        myFixture.addClass(
            """
            package org.springframework.batch.core.step.builder;
            import org.springframework.batch.core.Step;
            public class StepBuilder {
                public StepBuilder tasklet(Runnable task) { return this; }
                public Step build() { return null; }
            }
            """.trimIndent(),
        )
        myFixture.addClass(
            """
            package app;
            import org.springframework.batch.core.*;
            import org.springframework.batch.core.job.builder.JobBuilder;
            import org.springframework.batch.core.step.builder.StepBuilder;
            import org.springframework.context.annotation.Bean;
            public class BatchConfiguration {
                @Bean Job importCustomersJob(Step prepareCustomerImport, Step finish) {
                    return new JobBuilder().start(prepareCustomerImport).next(finish).build();
                }
                @Bean Step prepareCustomerImport(Runnable loadCustomersFromLegacyLedger) {
                    return new StepBuilder().tasklet(loadCustomersFromLegacyLedger).build();
                }
                @Bean Step finish() { return null; }
                @Bean Step standalone() { return null; }
                @Bean Runnable loadCustomersFromLegacyLedger() { return () -> {}; }
            }
            """.trimIndent(),
        )
    }

    private fun java.awt.Component.descendants(): Sequence<java.awt.Component> = sequence {
        yield(this@descendants)
        if (this@descendants is java.awt.Container) components.forEach { yieldAll(it.descendants()) }
    }

    fun `test render the panels`() {
        sampleProject()

        val incoming = EndpointsPanel(project, host) {}
        incoming.show(EndpointScanner.scan(project))
        UiSnapshot.save(incoming, "endpoints-incoming", 820, 360)

        val outgoing = FeignPanel(project, host) {}
        outgoing.show(FeignScanner.scan(project).map { FeignResolver.resolve(project, it, null) })
        UiSnapshot.save(outgoing, "endpoints-outgoing", 820, 360)
        UiSnapshot.save(incoming, "endpoints-incoming-narrow", 300, 360)
        UiSnapshot.save(outgoing, "endpoints-outgoing-narrow", 300, 360)

        val docs = dev.tendril.openapi.OpenApiPanel(project, host) {}.also { com.intellij.openapi.util.Disposer.register(testRootDisposable, it) }
        val spec = dev.tendril.openapi.OpenApiParser.parseJson(
            """
            {"openapi":"3.0.1","info":{"title":"Shop","version":"1.0"},"paths":{
              "/api/brands":{"get":{"tags":["brands"],"summary":"List all brands","responses":{"200":{"description":"OK"}}},
                             "post":{"tags":["brands"],"summary":"Create a brand","operationId":"createBrand",
                               "description":"Names must be unique; a brand with the same name is refused with 409.",
                               "parameters":[{"name":"dryRun","in":"query","schema":{"type":"boolean"},"description":"Validate only"},
                                             {"name":"X-Trace","in":"header","schema":{"type":"string"}}],
                               "requestBody":{"required":true,"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/Brand"}}}},
                               "responses":{"201":{"description":"Created","content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/Brand"}}}},
                                            "409":{"description":"A brand with this name exists"}}}},
              "/api/brands/{id}":{"get":{"tags":["brands"],"summary":"Find a brand by its identifier",
                "parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"integer"}}],"responses":{"200":{"description":"OK"}}}},
              "/api/orders/{orderId}/items/{itemId}":{"get":{"tags":["orders"],"summary":"One item of an order","responses":{"200":{"description":"OK"}}}}
            },"components":{"schemas":{"Brand":{"type":"object","required":["name"],"properties":{
              "id":{"type":"integer","format":"int64"},"name":{"type":"string","description":"Shown in the shop"},
              "status":{"type":"string","enum":["ACTIVE","HIDDEN"]},
              "owner":{"type":"object","properties":{"email":{"type":"string"},"since":{"type":"string","format":"date"}}}}}}}}
            """.trimIndent(),
        )
        docs.show(dev.tendril.openapi.LoadedDoc(
            dev.tendril.openapi.ApiSource(dev.tendril.openapi.ApiSource.Kind.APPLICATION, "This application", "http://localhost:8080/v3/api-docs", null, null),
            spec, null,
        ))
        docs.descendants().filterIsInstance<javax.swing.JTree>().first().setSelectionRow(1)
        UiSnapshot.save(docs, "api-docs", 900, 380)
        UiSnapshot.save(docs, "api-docs-narrow", 340, 600)
        docs.descendants().filterIsInstance<javax.swing.JTree>().first().setSelectionRow(2)
        UiSnapshot.save(docs, "api-docs-detail", 1000, 760)

        val dialog = dev.tendril.openapi.GenerateFeignClientDialog(
            project, spec,
            dev.tendril.openapi.ApiSource(dev.tendril.openapi.ApiSource.Kind.FEIGN, "inventory-service", "http://localhost:8081/v3/api-docs", null, "http://localhost:8081", listOf("inventory-service")),
            spec.operations,
        )
        com.intellij.openapi.util.Disposer.register(testRootDisposable, dialog.disposable)
        // a dialog builds no window in tests: its centre panel is made directly
        val center = dialog.javaClass.getDeclaredMethod("createCenterPanel").apply { isAccessible = true }.invoke(dialog) as javax.swing.JComponent
        UiSnapshot.save(center, "generate-feign-client", 720, 560)

        val failed = dev.tendril.openapi.OpenApiPanel(project, host) {}.also { com.intellij.openapi.util.Disposer.register(testRootDisposable, it) }
        failed.show(dev.tendril.openapi.LoadedDoc(
            dev.tendril.openapi.ApiSource(dev.tendril.openapi.ApiSource.Kind.APPLICATION, "This application", "http://localhost:8080/v3/api-docs", null, null),
            null,
            "localhost:8080 did not accept a connection within 5 s. A firewall, VPN or proxy may be in the way. It was sent directly, " +
                "without a proxy: if this network needs one, set it in Settings | Appearance & Behavior | System Settings | HTTP Proxy",
        ))
        UiSnapshot.save(failed, "api-docs-failed-narrow", 340, 400)

        UiSnapshot.save(EndpointsPanel(project, host) {}, "endpoints-empty", 820, 200)

        val response = HttpResponsePanel(project).also { com.intellij.openapi.util.Disposer.register(testRootDisposable, it) }
        response.show(HttpResult(201, listOf("Content-Type" to "application/json"), "{\"id\":1,\"name\":\"Acme\"}", 42, 24))
        UiSnapshot.save(response, "response-section", 820, 380)

        val incomingPane = RecordingPane(project, RecordingKind.INCOMING)
        val samples = listOf(
            rec(
                "kind" to "http_in", "time" to 1795214823047L, "durationMs" to 51, "method" to "GET",
                "url" to "http://localhost:8081/playground/api/demo/stock/sku-9", "status" to 200,
                "headers" to listOf("accept" to "*/*", "authorization" to "***"),
                "responseHeaders" to listOf("Content-Type" to "application/json"),
                "responseBody" to "{\"sku\":\"sku-9\",\"quantity\":42}", "handler" to "FeignDemoController.stock",
            ),
            rec(
                "kind" to "http_in", "time" to 1795214823137L, "durationMs" to 76, "method" to "POST",
                "url" to "http://localhost:8081/playground/api/brands", "status" to 201,
                "headers" to listOf("content-type" to "application/json"),
                "body" to "{\"name\":\"Acme\",\"password\":\"***\"}", "responseBody" to "{\"id\":1}",
                "handler" to "BrandController.create",
            ),
            rec(
                "kind" to "http_in", "time" to 1795214823500L, "durationMs" to 9, "method" to "GET",
                "url" to "http://localhost:8081/playground/api/brands/99", "status" to 404,
                "responseBody" to "{\"error\":\"not found\"}", "handler" to "BrandController.get",
            ),
            rec(
                "kind" to "http_in", "time" to 1795214824000L, "durationMs" to 610, "method" to "DELETE",
                "url" to "http://localhost:8081/playground/api/brands/1", "status" to 500,
            ),
        )
        incomingPane.show(samples)
        val overview = dev.tendril.recordings.RecordingOverview { _, _, _ -> }
        overview.update(mapOf(RecordingKind.INCOMING to samples))
        UiSnapshot.save(overview, "recordings-overview", 650, 570)
        val laf = javax.swing.UIManager.getLookAndFeel()
        val bright = com.intellij.ui.JBColor.isBright()
        try {
            javax.swing.UIManager.setLookAndFeel(com.intellij.ide.ui.laf.darcula.DarculaLaf())
            com.intellij.ui.JBColor.setDark(true)
            val dark = dev.tendril.recordings.RecordingOverview { _, _, _ -> }
            dark.update(mapOf(RecordingKind.INCOMING to samples))
            UiSnapshot.save(dark, "overview-darcula", 650, 570)
        } finally {
            javax.swing.UIManager.setLookAndFeel(laf)
            com.intellij.ui.JBColor.setDark(!bright)
        }
        UiSnapshot.save(dev.tendril.http.CollectionsPanel(project, testRootDisposable), "collections", 910, 510)
        val analysis = dev.tendril.recordings.TrafficPanel(project, testRootDisposable) {}
        analysis.display(2, listOf(
            dev.tendril.recordings.TrafficRow(listOf("orders", "inventory", "Live", 24, 73L, 0)),
            dev.tendril.recordings.TrafficRow(listOf("orders", "billing", "Live", 12, 602L, 3)),
            dev.tendril.recordings.TrafficRow(listOf("inventory", "catalog", "Source", "—", "—", "—")),
        ))
        UiSnapshot.save(analysis, "analysis", 810, 410)
        analysis.display(1, listOf(
            dev.tendril.recordings.TrafficRow(listOf("select id from orders where id = ?", 120L, 5.5, 660.0, 3, 20.0)),
            dev.tendril.recordings.TrafficRow(listOf("update inventory set quantity = ?", 2L, 7.0, 14.0, 0, -8.0)),
        ))
        UiSnapshot.save(analysis, "sql-explorer", 810, 400)
        UiSnapshot.save(incomingPane, "recordings-incoming", 900, 380)

        UiSnapshot.save(incomingPane, "recordings-incoming-narrow", 650, 380)
        UiSnapshot.save(incomingPane, "recordings-incoming-narrower", 480, 380)

        val recordings = dev.tendril.recordings.RecordingsPanel(project).also { com.intellij.openapi.util.Disposer.register(testRootDisposable, it) }
        UiSnapshot.save(recordings, "recordings-window", 900, 300)
        UiSnapshot.save(recordings, "recordings-window-narrow", 480, 300)


        val outgoingPane = RecordingPane(project, RecordingKind.OUTGOING)
        val records = listOf(
            Triple("inventory.test.local", 503, 81), Triple("mirror.test.local", 200, 42),
            Triple("inventory.test.local", 200, 9),
        ).mapIndexed { index, (host, status, duration) ->
            rec("kind" to "http_out", "time" to 1795214823000L - index * 1000L, "method" to "GET",
                "url" to "https://$host/api/warehouse/catalog/availability/stock/sku-9",
                "status" to status, "durationMs" to duration)
        }
        outgoingPane.show(records)
        UiSnapshot.save(outgoingPane, "recordings-outgoing-narrow", 900, 380)
        UiSnapshot.save(outgoingPane, "recordings-outgoing-wide", 2000, 380)

        val messagePane = RecordingPane(project, RecordingKind.MESSAGE)
        messagePane.show(
            listOf(
                rec(
                    "kind" to "message", "transport" to "rabbit", "time" to 1795214823047L, "durationMs" to 12,
                    "destination" to "orders.created", "exchange" to "orders", "routingKey" to "created",
                    "headers" to listOf("x-trace" to "a1"), "body" to "{\"orderId\":7}", "bodyEncoding" to "text",
                    "replayable" to true,
                ),
                rec(
                    "kind" to "message", "transport" to "kafka", "time" to 1795214823100L, "destination" to "payments",
                    "routingKey" to "k1", "partition" to 2, "offset" to 77, "body" to "hello", "replayable" to false,
                    "valueType" to "com.acme.Payment",
                ),
            ),
        )
        UiSnapshot.save(messagePane, "recordings-messages", 900, 300)

        val health = """
            {"status":"UP","components":{"db":{"status":"UP","details":{"database":"PostgreSQL","validationQuery":"isValid()"}},
             "diskSpace":{"status":"UP","details":{"total":499963174912,"free":91300069376}},
             "rabbit":{"status":"DOWN","details":{"error":"Connection refused"}}}}
        """.trimIndent()
        val actuator = dev.tendril.actuator.ActuatorPanel(project) { _, done ->
            done(Result.success(JsonParser.parseString(health).asJsonObject))
        }.also { com.intellij.openapi.util.Disposer.register(testRootDisposable, it) }
        actuator.descendants().filterIsInstance<com.intellij.ui.SearchTextField>().first().text = "http://localhost:8080/actuator"
        actuator.refreshAll()
        UiSnapshot.save(actuator, "actuator-health", 820, 320)
        UiSnapshot.save(actuator, "actuator-health-narrow", 300, 320)

        batchProject()
        val batch = dev.tendril.batch.BatchJobsPanel(project).also { com.intellij.openapi.util.Disposer.register(testRootDisposable, it) }
        val (jobs, steps) = dev.tendril.batch.BatchJobs.scan(project)
        batch.show(jobs, steps)
        // headless Metal cannot paint the collapsed-node icon, so every node is open in the preview
        batch.descendants().filterIsInstance<javax.swing.JTree>().forEach { com.intellij.util.ui.tree.TreeUtil.expandAll(it) }
        UiSnapshot.save(batch, "batch-jobs", 820, 300)
        UiSnapshot.save(batch, "batch-jobs-narrow", 260, 300)

        val beans = dev.tendril.beans.BeansPanel(project)
        beans.show(
            listOf(
                dev.tendril.beans.BeanRow("brandController", "BrandController", "@RestController", "app", 0, null),
                dev.tendril.beans.BeanRow("orderController", "OrderController", "@RestController", "app", 0, null),
                dev.tendril.beans.BeanRow("orderService", "OrderService", "@Service", "app", 2, null),
                dev.tendril.beans.BeanRow("auditService", "AuditService", "@Service", "shared", 4, null),
                dev.tendril.beans.BeanRow("brandRepository", "BrandRepository", "Spring Data repository", "app", 3, null),
                dev.tendril.beans.BeanRow("clock", "Clock", "@Bean", "app", 1, null),
                dev.tendril.beans.BeanRow("appProperties", "AppProperties", "@ConfigurationProperties", "app", 5, null),
            ),
        )
        UiSnapshot.save(beans, "beans", 820, 300)

        val state = dev.tendril.config.TendrilSettings.getInstance(project).state
        state.ignoredKeys.addAll(listOf("jwt", "legacy.flag"))
        state.serviceUrls["credit-service"] = "https://credit.test.example.com"
        state.serviceUrls["legacy-ledger"] = "http://ledger.internal:8443"
        state.nameKeyTemplates.add("urls.{name}.base")
        val page = dev.tendril.settings.TendrilConfigurable(project)
        UiSnapshot.save(page.createComponent(), "settings", 760, 700)
        page.disposeUIResources()
        state.ignoredKeys.clear()
        state.serviceUrls.clear()
        state.nameKeyTemplates.clear()
    }

    fun `test render the scheduled tasks window`() {
        val now = java.time.LocalDateTime.now()
        fun pointer() = com.intellij.psi.SmartPointerManager.createPointer<com.intellij.psi.PsiElement>(myFixture.addClass("package p; class P${System.nanoTime()} {}"))
        fun task(cls: String, method: String, vararg schedules: dev.tendril.scheduling.Schedule) =
            dev.tendril.scheduling.ScheduledMethod("app.jobs.$cls", cls, "app.jobs", method, schedules.toList(), pointer())
        fun S(kind: String, text: String, next: String?, disabled: Boolean, initial: String?) = dev.tendril.scheduling.Schedule(kind, text, next, disabled, initial)
        val tasks = listOf(
            task("CleanupJobs", "purgeExpiredSessions", S("fixedDelay", "every 10 min after each run", null, false, "first after 1 min")),
            task("CleanupJobs", "archiveOrders", S("cron", "0 0 2 * * *", "tomorrow 02:00", false, null)),
            task("ReportJobs", "dailyReport", S("cron", "0 30 7 * * MON-FRI", "tomorrow 07:30", false, null)),
            task("ReportJobs", "legacyExport", S("cron", "disabled", null, true, null)),
            task("SyncJobs", "pollPayments", S("fixedRate", "every 30 s", null, false, null)),
        )
        val live = mapOf(
            "app.jobs.CleanupJobs.purgeExpiredSessions" to dev.tendril.scheduling.LiveTask(now.plusMinutes(7), now.minusMinutes(3), "SUCCESS", null),
            "app.jobs.SyncJobs.pollPayments" to dev.tendril.scheduling.LiveTask(now.plusSeconds(12), now.minusSeconds(18), "ERROR", "SocketTimeoutException: Read timed out"),
        )
        val panel = dev.tendril.scheduling.ScheduledTasksPanel(project).also { com.intellij.openapi.util.Disposer.register(testRootDisposable, it) }
        panel.show(tasks, live, "Next and last runs from http://localhost:8080/actuator/scheduledtasks.")
        panel.descendants().filterIsInstance<javax.swing.JTree>().forEach { com.intellij.util.ui.tree.TreeUtil.expandAll(it) }
        UiSnapshot.save(panel, "scheduled-tasks", 820, 300)
        UiSnapshot.save(panel, "scheduled-tasks-narrow", 320, 300)
    }
}
