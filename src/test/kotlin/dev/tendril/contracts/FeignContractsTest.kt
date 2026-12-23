package dev.tendril.contracts

import com.google.gson.Gson
import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.lang.annotation.HighlightSeverity
import dev.tendril.KotlinSpringTestCase
import dev.tendril.calls.AppInfo
import dev.tendril.calls.ProjectSnapshot
import dev.tendril.calls.ServiceMapStore
import dev.tendril.calls.ServiceSnapshots
import dev.tendril.calls.ServiceSource
import dev.tendril.config.TendrilSettings
import dev.tendril.openapi.OpenApiParser
import java.nio.file.Files

/** A Feign client against the controllers of another application, read from code, from disk and from OpenAPI. */
class FeignContractsTest : KotlinSpringTestCase() {

    override fun setUp() {
        super.setUp()
        fun annotation(name: String, members: String = "") =
            myFixture.addClass("package ${name.substringBeforeLast('.')}; public @interface ${name.substringAfterLast('.')} { $members }")
        annotation("com.fasterxml.jackson.annotation.JsonProperty", "String value() default \"\"; Access access() default Access.AUTO; enum Access { AUTO, READ_ONLY, WRITE_ONLY }")
        annotation("com.fasterxml.jackson.annotation.JsonIgnore", "boolean value() default true;")
        annotation("com.fasterxml.jackson.annotation.JsonAlias", "String[] value() default {};")
        annotation("com.fasterxml.jackson.annotation.JsonValue")
        annotation("com.fasterxml.jackson.annotation.JsonTypeInfo")
        annotation("com.fasterxml.jackson.databind.annotation.JsonNaming", "Class<?> value();")
        annotation("jakarta.validation.Valid")
        annotation("org.springframework.cloud.openfeign.SpringQueryMap")
        myFixture.addClass("package org.springframework.http; public class ResponseEntity<T> { }")
    }

    private fun backend(controller: String, vararg classes: String) {
        classes.forEach { myFixture.addClass("package backend; import com.fasterxml.jackson.annotation.*; import java.util.*; import java.math.*; import jakarta.validation.*; import jakarta.validation.constraints.*; $it") }
        myFixture.addClass(
            "package backend; import org.springframework.web.bind.annotation.*; import org.springframework.http.*; import java.util.*; import jakarta.validation.*; " +
                "@RestController public class OrderController { $controller }",
        )
    }

    private fun client(methods: String, vararg classes: String, name: String = "orders-service", url: String = "") {
        classes.forEach { myFixture.addClass("package bff; import com.fasterxml.jackson.annotation.*; import java.util.*; import java.math.*; $it") }
        myFixture.addClass(
            "package bff; import org.springframework.web.bind.annotation.*; import org.springframework.http.*; import java.util.*; " +
                "@org.springframework.cloud.openfeign.FeignClient(name = \"$name\", url = \"$url\") public interface OrdersClient { $methods }",
        )
    }

    /** The backend's classes live in the same module: they are handed over as the surface of another project. */
    private fun check(app: AppInfo = AppInfo("orders-service", "8081", "")): List<CheckedCall> {
        val s = ServiceSnapshots.surface(project, ServiceSource.State.OPEN)
        val other = ServiceSurface("/w/backend", s.state, null, s.apps.map { app }, s.endpoints, emptyMap(), s.contract)
        return FeignContracts.check(project, myFixture.findClass("bff.OrdersClient"), listOf(nothing, other)).map { it.second }
    }

    private val nothing = ServiceSurface("/w/bff", ServiceSource.State.CURRENT, null, emptyList(), emptyList(), emptyMap()) { null }

    private fun messages(app: AppInfo = AppInfo("orders-service", "8081", "")) = check(app).flatMap { c -> c.findings.map { it.message } }

    fun `test a matching client has no findings`() {
        backend(
            "@GetMapping(\"/orders/{id}\") public ResponseEntity<Order> get(@PathVariable String id, @RequestParam(required = false) String lang) { return null; } " +
                "@PostMapping(\"/orders\") public Order create(@Valid @RequestBody Order o) { return null; }",
            "public class Order { @NotNull private String id; private BigDecimal total; private List<Line> lines; private Order parent; }",
            "public record Line(String sku, int count) { }",
        )
        client(
            "@GetMapping(\"/orders/{orderId}\") OrderDto get(@PathVariable(\"orderId\") String id); @PostMapping(\"/orders\") OrderDto create(@RequestBody OrderDto o);",
            "public class OrderDto { private String id; private BigDecimal total; private List<LineDto> lines; private OrderDto parent; }",
            "public record LineDto(String sku, Integer count) { }",
        )
        val all = check()
        assertEquals(listOf(CheckedCall.Status.CHECKED, CheckedCall.Status.CHECKED), all.map { it.status })
        assertEquals(emptyList<String>(), all.flatMap { it.findings }.map { it.message })
    }

    fun `test response fields`() {
        backend(
            "@GetMapping(\"/orders\") public List<Order> list() { return null; }",
            "public class Order { private String id; private BigDecimal total; private Status status; private Address address; private boolean paid; private String more; }",
            "public class Address { private String city; }",
            "public enum Status { NEW, PAID, CANCELLED }",
        )
        client(
            "@GetMapping(\"/orders\") List<OrderDto> list();",
            "public class OrderDto { private String id; private Long total; private State status; private AddressDto address; private int paid; private String customerNo; }",
            "public class AddressDto { private String city; private String zip; }",
            "public enum State { NEW, PAID }",
        )
        assertEquals(
            listOf(
                "'[].total': orders-service sends a decimal number and this client reads a whole one, so the decimals are lost",
                "'[].status': orders-service can send CANCELLED, which this client cannot read",
                "'[].address.zip' is not in the response of orders-service, so it is never set",
                "'[].paid': orders-service sends true or false and this client reads a number",
                "'[].customerNo' is not in the response of orders-service, so it is never set",
            ),
            messages(),
        )
    }

    fun `test request body`() {
        backend(
            "@PostMapping(\"/orders\") public void create(@Valid @RequestBody Order o) { } @PostMapping(\"/loose\") public void loose(@RequestBody Order o) { }",
            "public class Order { @NotBlank private String customer; private String note; @Valid private Address address; }",
            "public class Address { @NotNull private String city; }",
        )
        client(
            "@PostMapping(\"/loose\") void loose(OrderDto o); @PostMapping(\"/orders\") void create(@RequestBody OrderDto o);",
            "public class OrderDto { private String note; private String channel; private AddressDto address; }", "public class AddressDto { private String street; }",
        )
        assertEquals(
            listOf(
                "orders-service does not know 'address.street', so its value is lost",
                "orders-service does not know 'channel', so its value is lost",
                "orders-service requires 'customer' and this client does not send it",
                "orders-service requires 'address.city' and this client does not send it",
                "orders-service does not know 'address.street', so its value is lost",
                "orders-service does not know 'channel', so its value is lost",
            ),
            messages(),
        )
    }

    fun `test parameters and headers`() {
        backend(
            "@GetMapping(\"/a\") public String a(@RequestParam String from, @RequestParam(required = false) String to, @RequestHeader(\"X-Channel\") String channel) { return null; } " +
                "@GetMapping(\"/b\") public String b(@RequestParam Map<String, String> all) { return null; } " +
                "@GetMapping(\"/c\") public String c(Filter filter) { return null; } ",
            "public class Filter { private String city; }",
        )
        client(
            "@GetMapping(\"/a\") String a(@RequestParam(\"until\") String until); @GetMapping(\"/b?x=1\") String b(@RequestParam(\"y\") String y); " +
                "@GetMapping(\"/c\") String c(@org.springframework.cloud.openfeign.SpringQueryMap Query q);",
            "public class Query { private String city; private String town; }",
        )
        val findings = check().flatMap { it.findings }
        assertEquals(
            listOf(
                "orders-service requires the query parameter 'from' and this method does not send it",
                "orders-service does not read the query parameter 'until'",
                "orders-service requires the header 'X-Channel' and this method does not send it, unless a RequestInterceptor adds it",
                "orders-service does not read the query parameter 'town'",
            ),
            findings.map { it.message },
        )
        assertEquals(listOf(true, true, false, true), findings.map { it.certain })
    }

    fun `test JSON names`() {
        backend(
            "@GetMapping(\"/a\") public Order a() { return null; }",
            "@com.fasterxml.jackson.databind.annotation.JsonNaming(com.x.PropertyNamingStrategies.SnakeCaseStrategy.class) " +
                "public class Order { private String customerNo; @JsonProperty(\"KIND\") private String kind; private String oldName; @JsonIgnore private String secret; private boolean isActive; public String getLabelText() { return null; } }",
        )
        client(
            "@GetMapping(\"/a\") OrderDto a();",
            "public class OrderDto { @JsonProperty(\"customer_no\") private String customer; @JsonProperty(\"KIND\") private String type; @JsonAlias(\"old_name\") private String name; " +
                "private String secret; private boolean active; @JsonProperty(\"label_text\") private String label; }",
        )
        assertEquals(listOf("'secret' is not in the response of orders-service, so it is never set"), messages())
    }

    fun `test what Jackson is told to change is not compared`() {
        backend(
            "@GetMapping(\"/a\") public Order a() { return null; } @GetMapping(\"/b\") public Object b() { return null; }",
            "public class Order { private Money money; private Shape shape; }",
            "public class Money { private String amount; @JsonValue public String text() { return null; } }",
            "@JsonTypeInfo public class Shape { private String x; }",
        )
        client(
            "@GetMapping(\"/a\") OrderDto a(); @GetMapping(\"/b\") OrderDto b();",
            "public class OrderDto { private String money; private ShapeDto shape; }", "public class ShapeDto { private int side; }",
        )
        assertEquals(emptyList<String>(), messages())
    }

    fun `test paths and verbs`() {
        backend("@PostMapping(\"/orders\") public void create() { } @GetMapping(\"/orders/{id}\") public String get(@PathVariable String id) { return null; }")
        client("@GetMapping(\"/orders\") String a(); @GetMapping(\"/orderz/{id}\") String b(@PathVariable(\"id\") String id);")
        assertEquals(
            listOf("orders-service maps this path to POST, not to GET", "orders-service has no endpoint GET /orderz/{id}"), messages(),
        )
        assertEquals(
            "orders-service has no endpoint GET /orderz/{id}", messages(AppInfo("orders-service", "8081", "/api")).last(),
        )
        // an application with endpoints that are not listed: nothing is said to be missing
        val partial = check(AppInfo("orders-service", "8081", "", partial = true))
        assertEquals(listOf(CheckedCall.Status.UNSURE, CheckedCall.Status.UNSURE), partial.map { it.status })
    }

    fun `test a controller mapped on an interface makes the application partial`() {
        myFixture.addClass("package backend; import org.springframework.web.bind.annotation.*; public interface StockApi { @GetMapping(\"/stock\") String stock(); }")
        myFixture.addClass("package backend; @org.springframework.web.bind.annotation.RestController public class StockController implements StockApi { public String stock() { return null; } }")
        backend("@GetMapping(\"/orders\") public String get() { return null; }")
        assertEquals(true, ServiceSnapshots.surface(project, ServiceSource.State.OPEN).apps.single().partial)
    }

    fun `test the context path is part of the address`() {
        backend("@GetMapping(\"/orders\") public String get() { return null; }")
        client("@GetMapping(\"/orders\") String a();")
        assertEquals(listOf("orders-service serves this under its context path: /api/orders"), messages(AppInfo("orders-service", "8081", "/api")))
    }

    fun `test a gateway in between may take a prefix off`() {
        backend("@GetMapping(\"/orders\") public String get(@RequestParam String q) { return null; }")
        client("@GetMapping(\"/orders\") String a(); @GetMapping(\"/other\") String b();", url = "http://gateway.example/orders-service")
        val all = check()
        assertEquals(listOf(CheckedCall.Status.CHECKED, CheckedCall.Status.UNSURE), all.map { it.status })
        assertEquals("orders-service requires the query parameter 'q' and this method does not send it", all[0].findings.single().message)
    }

    fun `test how the service is found`() {
        backend("@GetMapping(\"/orders\") public String get() { return null; }")
        client("@GetMapping(\"/orders\") String a();", name = "SHOP.SALES.orders-service")
        assertEquals(CheckedCall.Status.CHECKED, check().single().status)
        assertEquals(CheckedCall.Status.UNKNOWN_SERVICE, check(AppInfo("stock-service", "8081", "")).single().status)
    }

    fun `test the most specific mapping is the one compared`() {
        backend("@GetMapping(\"/orders/{id}\") public String get(@RequestParam String q) { return null; } @GetMapping(\"/orders/last\") public String last() { return null; }")
        client("@GetMapping(\"/orders/last\") String a();")
        assertEquals(emptyList<String>(), messages())
    }

    fun `test Kotlin classes on both sides`() {
        myFixture.configureByText(
            "Backend.kt",
            """
            package backend
            import org.springframework.web.bind.annotation.*
            data class Order(val id: String, val total: Long, val isPaid: Boolean)
            @RestController class OrderController { @GetMapping("/orders") fun list(): List<Order> = listOf() }
            """.trimIndent(),
        )
        myFixture.configureByText(
            "Client.kt",
            """
            package bff
            import org.springframework.web.bind.annotation.*
            data class OrderDto(val id: String, val total: Int, val isPaid: Boolean, val note: String?)
            @org.springframework.cloud.openfeign.FeignClient(name = "orders-service")
            interface OrdersClient { @GetMapping("/orders") fun list(): List<OrderDto> }
            """.trimIndent(),
        )
        assertEquals(listOf("'[].note' is not in the response of orders-service, so it is never set"), messages())
    }

    fun `test the inspection reads a saved project and marks the method`() {
        backend(
            "@GetMapping(\"/orders/{id}\") public Order get(@PathVariable String id) { return null; }", "public class Order { private String id; }",
        )
        val directory = Files.createTempDirectory("service-map")
        val previous = ServiceMapStore.directory
        val linked = TendrilSettings.getInstance(project).state.linkedProjects
        try {
            ServiceMapStore.directory = directory
            val s = ServiceSnapshots.build(project)
            ServiceMapStore.write(ProjectSnapshot(s.version, "/w/backend", "backend", 1, listOf(AppInfo("orders-service", "8081", "")), s.endpoints, s.feign, s.types))
            linked += "/w/backend"

            myFixture.addClass("package bff; public class OrderDto { private String id; private String note; }")
            myFixture.configureByText(
                "OrdersClient.java",
                """
                package bff;
                import org.springframework.web.bind.annotation.*;
                @org.springframework.cloud.openfeign.FeignClient(name = "orders-service")
                public interface OrdersClient {
                    @GetMapping("/orders/{id}") OrderDto get(@PathVariable("id") String id, @RequestParam("lang") String lang);
                    @GetMapping("/gone") String gone();
                }
                """.trimIndent(),
            )
            myFixture.enableInspections(FeignContractInspection())
            val found: List<HighlightInfo> = myFixture.doHighlighting(HighlightSeverity.WEAK_WARNING)
            assertEquals(
                listOf(
                    "OrderDto" to "'note' is not in the response of orders-service, so it is never set",
                    "@RequestParam(\"lang\") String lang" to "orders-service does not read the query parameter 'lang'",
                    "gone" to "orders-service has no endpoint GET /gone",
                ),
                found.sortedBy { it.startOffset }.map { it.text to it.description },
            )
            myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("OrderDto get"))
            assertEquals(1, myFixture.filterAvailableIntentions("Open OrderController.get").size)

            val (title, root) = CheckFeignContracts.tree(CheckFeignContracts.check(project, null))
            assertEquals("Feign contracts: 2 of 2 methods checked do not fit", title)
            assertEquals("Does not fit", root.children.single().text)
        } finally {
            linked.clear()
            ServiceMapStore.directory = previous
            directory.toFile().deleteRecursively()
        }
    }

    fun `test a snapshot of an older version says nothing`() {
        backend("@GetMapping(\"/orders\") public Map<String, String> get(@RequestParam String q) { return null; }")
        client("@GetMapping(\"/orders\") String a();")
        val s = ServiceSnapshots.surface(project, ServiceSource.State.OPEN)
        val old = Gson().fromJson("""{"version":1,"projectPath":"/w/backend","projectName":"b","generatedAt":1,"apps":[{"name":"orders-service","port":"8081","contextPath":""}],"endpoints":[{"app":0,"httpMethod":"GET","path":"/orders","handler":"A.get","feignCalls":[]}],"feign":[]}""", ProjectSnapshot::class.java)
        val surface = ServiceSurface("/w/backend", ServiceSource.State.SAVED, 1, old.apps, old.endpoints, emptyMap()) { null }
        assertNull(old.types)
        assertNotNull(s.contract(0))
        assertEquals(CheckedCall.Status.OUTDATED, FeignContracts.check(project, myFixture.findClass("bff.OrdersClient"), listOf(nothing, surface)).single().second.status)
    }

    fun `test an OpenAPI document stands in for a service that is not linked`() {
        client(
            "@GetMapping(\"/orders/{id}\") OrderDto get(@PathVariable(\"id\") String id); @PostMapping(\"/orders\") void create(OrderDto o); @GetMapping(\"/gone\") String gone();",
            "public class OrderDto { private String id; private int total; private String note; }",
        )
        val doc = OpenApiParser.parseJson(
            """
            {"openapi":"3.0.1","info":{"title":"x","version":"1"},"paths":{
              "/orders/{id}":{"get":{"parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"string"}},{"name":"q","in":"query","required":true,"schema":{"type":"string"}}],
                "responses":{"200":{"description":"ok","content":{"*/*":{"schema":{"${'$'}ref":"#/components/schemas/Order"}}}}}}},
              "/orders":{"post":{"requestBody":{"required":true,"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/Order"}}}},"responses":{"200":{"description":"ok"}}}}},
             "components":{"schemas":{"Order":{"type":"object","required":["customer"],"properties":{"id":{"type":"string"},"total":{"type":"number"},"customer":{"type":"string"},"parent":{"${'$'}ref":"#/components/schemas/Order"}}}}}}
            """.trimIndent(),
        )
        val cls = myFixture.findClass("bff.OrdersClient")
        val surface = OpenApiContracts(doc).surface("orders-service")
        val messages = dev.tendril.feign.FeignScanner.defOf(cls)!!.calls.flatMap { call ->
            val reader = ContractReader(project)
            val out = OutgoingCall("orders-service", "http://host/api", call.httpMethod, call.subPath)
            FeignContracts.check(out, { reader.client(call.method.element!!, call.subPath) to reader.types }, listOf(nothing), null) { surface }.findings.map { it.message }
        }
        assertEquals(
            listOf(
                "orders-service has no endpoint GET /api/gone",
                "orders-service requires 'customer' and this client does not send it",
                "orders-service does not know 'note', so its value is lost",
                "orders-service requires the query parameter 'q' and this method does not send it",
                "'total': orders-service sends a decimal number and this client reads a whole one, so the decimals are lost",
                "'note' is not in the response of orders-service, so it is never set",
            ),
            messages,
        )
    }
}
