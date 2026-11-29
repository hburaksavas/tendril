package dev.tendril.openapi

import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.PsiTreeUtil
import dev.tendril.SpringTestCase
import dev.tendril.calls.clientgen.ClientTargets
import dev.tendril.calls.clientgen.DtoStyle
import dev.tendril.calls.clientgen.ParamSpec
import dev.tendril.calls.clientgen.TypeRef

/** Feign clients made from an OpenAPI document: what is read from it, the text, and the write. */
class OpenApiClientsTest : SpringTestCase() {
    private val spec = """
        {"openapi":"3.0.1","info":{"title":"Order Service","version":"1"},"servers":[{"url":"http://localhost:8081/orders-api"}],
         "components":{"securitySchemes":{"bearer":{"type":"http","scheme":"bearer"}},"schemas":{
           "Order":{"type":"object","properties":{
             "id":{"type":"string","format":"uuid"},"created_at":{"type":"string","format":"date-time"},
             "status":{"${'$'}ref":"#/components/schemas/Status"},"stage":{"type":"string","enum":["in-progress","done"]},
             "lines":{"type":"array","items":{"${'$'}ref":"#/components/schemas/Line"}},"parent":{"${'$'}ref":"#/components/schemas/Order"},
             "meta":{"type":"object","additionalProperties":{"type":"string"}},"total":{"type":"number"},"count":{"type":"integer","format":"int64"}}},
           "Status":{"type":"string","enum":["NEW","PAID"]},
           "Line":{"type":"object","properties":{"sku":{"type":"string"},"quantity":{"type":"integer","format":"int32"}}},
           "NewOrder":{"allOf":[{"${'$'}ref":"#/components/schemas/Line"},{"type":"object","properties":{"note":{"type":"string"}}}]}}},
         "paths":{
           "/orders/{id}":{
             "get":{"tags":["orders"],"operationId":"getOrder","parameters":[
               {"name":"id","in":"path","required":true,"schema":{"type":"string"}},
               {"name":"expand","in":"query","schema":{"type":"boolean"}},
               {"name":"X-Tenant","in":"header","required":true,"schema":{"type":"string"}},
               {"name":"session","in":"cookie","schema":{"type":"string"}}],
               "responses":{"200":{"description":"OK","content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/Order"}}}}}},
             "delete":{"tags":["orders"],"operationId":"deleteOrder","parameters":[{"name":"id","in":"path","required":true,"schema":{"type":"string"}}],
               "responses":{"204":{"description":"Deleted"}}}},
           "/orders":{
             "get":{"tags":["orders"],"operationId":"search_1","parameters":[
               {"name":"status","in":"query","schema":{"${'$'}ref":"#/components/schemas/Status"}},
               {"name":"page","in":"query","schema":{"type":"integer"}},
               {"name":"size","in":"query","schema":{"type":"integer"}}],
               "responses":{"200":{"description":"OK","content":{"application/json":{"schema":{"type":"array","items":{"${'$'}ref":"#/components/schemas/Order"}}}}}}},
             "post":{"tags":["orders"],"operationId":"create","requestBody":{"required":true,"content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/NewOrder"}}}},
               "responses":{"201":{"description":"Created","content":{"application/json":{"schema":{"${'$'}ref":"#/components/schemas/Order"}}}}}}}}}
    """.trimIndent()

    private val doc by lazy { OpenApiParser.parseJson(spec) }
    private val source = ApiSource(ApiSource.Kind.URL, "orders", "http://localhost:8081/orders-api/v3/api-docs", null, "http://localhost:8081/orders-api")

    private fun op(method: String, path: String) = doc.operations.single { it.method.equals(method, true) && it.path == path }

    private fun assertParses(text: String, extension: String) {
        val file = PsiFileFactory.getInstance(project).createFileFromText("T.$extension", FileTypeManager.getInstance().getFileTypeByExtension(extension), text)
        val errors = PsiTreeUtil.collectElementsOfType(file, PsiErrorElement::class.java)
        assertTrue(errors.joinToString { "${it.errorDescription} at ${it.textOffset}" } + "\n" + text, errors.isEmpty())
    }

    fun `test operations become endpoints with path, query and header parameters`() {
        val result = OpenApiClients.build(doc, source, listOf(op("get", "/orders/{id}"), op("delete", "/orders/{id}")), OpenApiClients.Options())
        val get = result.endpoints.first()
        assertEquals("getOrder", get.methodName)
        assertEquals("/orders/{id}", get.path)
        assertEquals("/orders-api", get.contextPath)
        assertEquals("order-service", get.service)
        assertEquals("http://localhost:8081", get.baseUrl)
        assertEquals(
            listOf("PATH id id true", "QUERY expand expand false", "HEADER xTenant X-Tenant true"),
            get.params.map { "${it.role} ${it.name} ${it.httpName} ${it.required}" },
        )
        assertEquals(TypeRef.dto("Order"), get.returns)
        assertTrue(get.notes.single(), get.notes.single().contains("cookie session"))
        assertNull(result.endpoints[1].returns) // 204: nothing comes back

        val order = result.dtos.single { it.name == "Order" }
        assertEquals(listOf("id", "createdAt", "status", "stage", "lines", "parent", "meta", "total", "count"), order.fields.map { it.name })
        assertEquals("created_at", order.fields[1].jsonName)
        val types = order.fields.associate { it.name to it.type }
        assertEquals(TypeRef.cls("java.util.UUID"), types["id"])
        assertEquals(TypeRef.cls("java.time.OffsetDateTime"), types["createdAt"])
        assertEquals(TypeRef.dto("Status"), types["status"])
        assertEquals(TypeRef.cls("java.lang.String"), types["stage"]) // "in-progress" cannot be an enum constant
        assertEquals(TypeRef.cls("java.util.List", TypeRef.dto("Line")), types["lines"])
        assertEquals(TypeRef.dto("Order"), types["parent"]) // a cycle is one class
        assertEquals(TypeRef.cls("java.util.Map", TypeRef.cls("java.lang.String"), TypeRef.cls("java.lang.String")), types["meta"])
        assertEquals(TypeRef.cls("java.math.BigDecimal"), types["total"])
        assertEquals(TypeRef.cls("java.lang.Long"), types["count"])
        assertEquals(listOf("NEW", "PAID"), result.dtos.single { it.name == "Status" }.constants)
        assertEquals(listOf("Order", "Status", "Line"), result.dtos.map { it.name })
    }

    fun `test query parameters as one SpringQueryMap object, the body, and an Authorization header`() {
        assertTrue(OpenApiClients.hasSecurity(doc))
        val result = OpenApiClients.build(
            doc, source, listOf(op("get", "/orders"), op("post", "/orders")),
            OpenApiClients.Options(queryObject = true, authorization = true),
        )
        val search = result.endpoints[0]
        assertEquals("search", search.methodName) // springdoc's _1 is dropped
        assertEquals(listOf("QUERY_MAP query", "HEADER authorization"), search.params.map { "${it.role} ${it.name}" })
        assertEquals("Authorization", search.params[1].httpName)
        assertEquals(TypeRef.cls("java.util.List", TypeRef.dto("Order")), search.returns)
        val query = result.dtos.single { it.name == "SearchQuery" }
        assertTrue(query.queryObject)
        assertEquals(listOf("status", "page", "size"), query.fields.map { it.name })

        val create = result.endpoints[1]
        val body = create.params.single { it.role == ParamSpec.Role.BODY }
        assertEquals(TypeRef.dto("NewOrder"), body.type)
        assertEquals(listOf("sku", "quantity", "note"), result.dtos.single { it.name == "NewOrder" }.fields.map { it.name }) // allOf merged
    }

    fun `test a new client with records, request and response packages`() {
        val result = OpenApiClients.build(
            doc, source, doc.operations.filter { it.path.startsWith("/orders") }, OpenApiClients.Options(queryObject = true),
        )
        val info = ClientTargets.analyze(project, result.endpoints.first())
        val choice = ClientTargets.Choice(
            null, "OrderServiceClient", "shop.client", "shop.client.dto", "", true,
            dtoStyle = DtoStyle.RECORD, splitDtos = true, reuseExisting = false,
        )
        val plan = ClientTargets.planMany(info, result.endpoints, result.dtos, choice)
        val files = plan.files.associate { "${it.first}.${it.second}" to it.third }
        assertEquals(
            setOf(
                "shop.client.response.Order.java", "shop.client.response.Status.java", "shop.client.response.Line.java",
                "shop.client.request.SearchQuery.java", "shop.client.request.NewOrder.java", "shop.client.OrderServiceClient.java",
            ),
            files.keys,
        )
        files.forEach { (name, text) -> assertParses(text, "java").also { assertTrue(name, text.isNotBlank()) } }
        assertTrue(files.getValue("shop.client.response.Order.java").contains("public record Order("))
        val query = files.getValue("shop.client.request.SearchQuery.java")
        assertTrue(query, query.contains("public class SearchQuery {")) // what @SpringQueryMap reads, whatever the style
        assertTrue(query, query.contains("public Status getStatus()"))
        assertTrue(query, query.contains("import shop.client.response.Status;"))
        val client = files.getValue("shop.client.OrderServiceClient.java")
        assertTrue(client, client.contains("@FeignClient(name = \"order-service\", url = \"\${order-service.url:http://localhost:8081}\", path = \"/orders-api\")"))
        assertTrue(client, client.contains("List<Order> search(@SpringQueryMap SearchQuery query);"))
        assertTrue(client, client.contains("Order getOrder(@PathVariable(\"id\") String id, @RequestParam(value = \"expand\", required = false) Boolean expand, @RequestHeader(\"X-Tenant\") String xTenant);"))
        assertTrue(client, client.contains("Order create(@RequestBody NewOrder body);"))
        assertTrue(client, client.contains("void deleteOrder(@PathVariable(\"id\") String id);"))
        assertTrue(client, client.contains("import shop.client.request.NewOrder;"))
        assertTrue(client, client.contains("import shop.client.response.Order;"))
        assertEquals(listOf("getOrder", "deleteOrder", "search", "create"), plan.methodNames)
        assertTrue(plan.summary, plan.summary.startsWith("Creates OrderServiceClient with 4 methods; writes "))

        ClientTargets.write(plan).getOrThrow()
        assertEquals(4, myFixture.findClass("shop.client.OrderServiceClient").methods.size)
        assertNotNull(myFixture.findClass("shop.client.request.SearchQuery"))
        assertNotNull(myFixture.findClass("shop.client.response.Line"))
    }

    fun `test classes, and methods added to an interface the user picked`() {
        myFixture.addClass(
            """
            package shop.mine;
            public interface Orders {
                void getOrder();
            }
            """.trimIndent(),
        )
        val result = OpenApiClients.build(doc, source, listOf(op("get", "/orders/{id}")), OpenApiClients.Options())
        val info = ClientTargets.analyze(project, result.endpoints.first())
        val picked = ClientTargets.clientOf(project, myFixture.findClass("shop.mine.Orders"))
        assertEquals("", picked.path) // not a Feign client: the methods carry the full path
        val choice = ClientTargets.Choice(picked, "", "", "shop.mine.dto", "", false, dtoStyle = DtoStyle.CLASS, splitDtos = true, reuseExisting = false)
        val plan = ClientTargets.planMany(info, result.endpoints, result.dtos, choice)
        assertEquals(listOf("getOrder2"), plan.methodNames) // the interface has a getOrder already
        val line = plan.files.single { it.second == "Line.java" }
        assertEquals("shop.mine.response", line.first)
        assertTrue(line.third, line.third.contains("private Integer quantity;"))
        assertTrue(line.third, line.third.contains("public void setQuantity(Integer quantity)"))
        assertParses(line.third, "java")

        val kept = ClientTargets.write(plan).getOrThrow()
        assertEmpty(kept)
        val text = myFixture.findClass("shop.mine.Orders").containingFile.text
        assertTrue(text, text.contains("@GetMapping(\"/orders-api/orders/{id}\")"))
        assertTrue(text, text.contains("Order getOrder2("))
        assertTrue(text, text.contains("import shop.mine.response.Order;"))
        assertNotNull(myFixture.findClass("shop.mine.response.Order"))
        // a second run keeps what is there and says so
        val again = ClientTargets.planMany(info, result.endpoints, result.dtos, choice)
        assertTrue(ClientTargets.write(again).getOrThrow().contains("shop.mine.response.Order.java"))
    }

    fun `test Expand All, Collapse All, and a closed tag stays closed`() {
        val panel = OpenApiPanel(project, object : dev.tendril.http.RequestHost { override fun sendRequest(text: String) {} }) {}
        com.intellij.openapi.util.Disposer.register(testRootDisposable, panel)
        val twoTags = OpenApiParser.parseJson(
            """{"openapi":"3.0.1","info":{"title":"t","version":"1"},"paths":{
                "/a":{"get":{"tags":["alpha"],"responses":{"200":{"description":"OK"}}}},
                "/b":{"get":{"tags":["beta"],"responses":{"200":{"description":"OK"}}}}}}""",
        )
        panel.show(LoadedDoc(source, twoTags, null))
        val tree = com.intellij.util.ui.UIUtil.findComponentOfType(panel, javax.swing.JTree::class.java)!!
        fun expanded() = (0 until tree.model.getChildCount(tree.model.root)).map { i ->
            tree.isExpanded(javax.swing.tree.TreePath(arrayOf(tree.model.root, tree.model.getChild(tree.model.root, i))))
        }
        assertEquals(listOf(true, true), expanded())
        val actions = com.intellij.util.ui.UIUtil.findComponentsOfType(panel, com.intellij.openapi.actionSystem.impl.ActionToolbarImpl::class.java)
            .flatMap { it.actionGroup.getChildren(null).toList() }
        val collapse = actions.single { it.templateText == "Collapse All" }
        val expand = actions.single { it.templateText == "Expand All" }
        collapse.actionPerformed(com.intellij.testFramework.TestActionEvent.createTestEvent(collapse))
        assertEquals(listOf(false, false), expanded())
        expand.actionPerformed(com.intellij.testFramework.TestActionEvent.createTestEvent(expand))
        assertEquals(listOf(true, true), expanded())

        tree.collapseRow(0) // the user closes alpha
        panel.show(LoadedDoc(source, twoTags, null)) // a reload builds the list again
        assertEquals(listOf(false, true), expanded())

        tree.selectionPath = javax.swing.tree.TreePath(arrayOf(tree.model.root, tree.model.getChild(tree.model.root, 1)))
        assertEquals(listOf("/b"), panel.selectedOperations().map { it.path }) // a tag stands for its operations
    }
}
