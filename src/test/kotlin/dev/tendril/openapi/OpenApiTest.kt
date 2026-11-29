package dev.tendril.openapi

import com.google.gson.JsonParser
import dev.tendril.SpringTestCase
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner

class OpenApiTest : SpringTestCase() {

    private val spec = """
        {
          "openapi": "3.0.1",
          "info": {"title": "Shop", "version": "1.2"},
          "servers": [{"url": "http://localhost:8080/shop"}],
          "paths": {
            "/orders/{id}": {
              "parameters": [{"name": "id", "in": "path", "schema": {"type": "integer", "format": "int64"}}],
              "get": {
                "tags": ["order-controller"], "operationId": "get", "summary": "One order",
                "parameters": [{"${'$'}ref": "#/components/parameters/Trace"}],
                "responses": {"200": {"description": "OK", "content": {"*/*": {"schema": {"${'$'}ref": "#/components/schemas/Order"}}}}}
              }
            },
            "/orders": {
              "post": {
                "tags": ["order-controller"], "operationId": "create",
                "parameters": [{"name": "dryRun", "in": "query", "schema": {"type": "boolean"}}],
                "requestBody": {"required": true, "content": {"application/json": {"schema": {"${'$'}ref": "#/components/schemas/Order"}}}},
                "responses": {"201": {"description": "Created"}}
              }
            }
          },
          "components": {
            "parameters": {"Trace": {"name": "X-Trace", "in": "header", "schema": {"type": "string"}}},
            "schemas": {
              "Order": {
                "type": "object", "required": ["id"],
                "properties": {
                  "id": {"type": "integer", "format": "int64"},
                  "status": {"type": "string", "enum": ["NEW", "PAID"]},
                  "created": {"type": "string", "format": "date-time"},
                  "lines": {"type": "array", "items": {"${'$'}ref": "#/components/schemas/Line"}},
                  "parent": {"${'$'}ref": "#/components/schemas/Order"}
                }
              },
              "Line": {"allOf": [{"${'$'}ref": "#/components/schemas/Base"}, {"type": "object", "properties": {"sku": {"type": "string", "example": "A-1"}}}]},
              "Base": {"type": "object", "properties": {"qty": {"type": "integer"}}}
            }
          }
        }
    """.trimIndent()

    private val doc get() = OpenApiParser.parseJson(spec)
    private val app = ApiSource(ApiSource.Kind.APPLICATION, "app", "http://localhost:8080/shop/v3/api-docs", null, "http://localhost:8080/shop")

    fun `test operations with shared and referenced parameters`() {
        val d = doc
        assertEquals("Shop", d.title)
        assertEquals(listOf("GET /orders/{id}", "POST /orders"), d.operations.map { "${it.method} ${it.path}" })
        val get = d.operations.first()
        assertEquals(listOf("X-Trace:header", "id:path"), get.parameters.map { "${it.name}:${it.location}" })
        assertTrue(get.parameters.single { it.name == "id" }.required)
        assertEquals("*/*", get.responses.single().contentType)
        assertTrue(d.operations[1].requestBody!!.required)
    }

    fun `test swagger 2 and other json are refused`() {
        for (text in listOf("""{"swagger": "2.0"}""", """{"name": "x"}""", "<html>")) {
            val failure = try {
                OpenApiParser.parseJson(text)
                null
            } catch (e: OpenApiParser.Failure) {
                e
            }
            assertNotNull(text, failure)
        }
    }

    fun `test sample body follows refs, allOf, enums and stops at cycles`() {
        val d = doc
        val sample = SchemaSamples.of(d, d.operations[1].requestBody!!.schema)!!.asJsonObject
        assertEquals(0, sample["id"].asInt)
        assertEquals("NEW", sample["status"].asString)
        assertEquals("2026-01-31T12:00:00Z", sample["created"].asString)
        assertEquals(JsonParser.parseString("""[{"qty": 0, "sku": "A-1"}]"""), sample["lines"])
        assertEquals(JsonParser.parseString("{}"), sample["parent"])
    }

    fun `test type labels`() {
        val d = doc
        val order = d.root.getAsJsonObject("components").getAsJsonObject("schemas").getAsJsonObject("Order").getAsJsonObject("properties")
        assertEquals("integer(int64)", OpenApiHtml.typeLabel(d, order["id"]))
        assertEquals("array<Line>", OpenApiHtml.typeLabel(d, order["lines"]))
        assertEquals("Order", OpenApiHtml.typeLabel(d, order["parent"]))
    }

    fun `test page renders the parts`() {
        val html = OpenApiHtml.page(doc, doc.operations[1])
        assertTrue(html.contains("Request body") && html.contains("dryRun") && html.contains("201") && html.contains("&quot;sku&quot;") || html.contains("\"sku\""))
    }

    fun `test http request uses the server and placeholders`() {
        val d = doc
        assertEquals(
            "### One order\nGET http://localhost:8080/shop/orders/{{id}}\nX-Trace: {{X_Trace}}\n",
            OpenApiRequests.http(app, d, d.operations[0]),
        )
        val post = OpenApiRequests.http(app, d, d.operations[1])
        assertTrue(post, post.startsWith("### create\nPOST http://localhost:8080/shop/orders?dryRun={{dryRun}}\nContent-Type: application/json\n\n{"))
    }

    fun `test relative server goes under the source address`() {
        val d = OpenApiParser.parseJson("""{"openapi": "3.1.0", "info": {"title": "x"}, "servers": [{"url": "/api"}], "paths": {}}""")
        assertEquals("http://orders:8081/api", OpenApiRequests.baseUrl(ApiSource(ApiSource.Kind.URL, "x", "http://orders:8081/docs", null, "http://orders:8081"), d))
        assertEquals("{{baseUrl}}/api", OpenApiRequests.baseUrl(ApiSource(ApiSource.Kind.FILE, "x", null, null, null), d))
    }

    fun `test yaml document`() {
        val file = yaml(
            "openapi.yaml",
            """
            openapi: 3.0.3
            info:
              title: Billing
              version: "2"
            paths:
              /invoices/{id}:
                get:
                  operationId: invoice
                  deprecated: true
                  parameters:
                    - name: id
                      in: path
                      required: true
                      schema:
                        type: integer
                  responses:
                    '200':
                      description: |
                        The invoice
            """,
        ) as org.jetbrains.yaml.psi.YAMLFile
        val d = OpenApiParser.parse(OpenApiYaml.toJson(file))
        assertEquals("Billing", d.title)
        assertEquals("2", d.version)
        val op = d.operations.single()
        assertTrue(op.deprecated)
        assertEquals("200", op.responses.single().status)
        assertEquals("The invoice", op.responses.single().description?.trim())
    }

    fun `test a feign address called by several clients gets a short label`() {
        assertEquals("orders-api", OpenApiSources.feignLabel(listOf("orders-api")))
        assertEquals("orders-api +2", OpenApiSources.feignLabel(listOf("orders-api", "customers-api", "payments-api")))
    }

    fun `test spec files are found`() {
        yaml("api/openapi.yaml", "openapi: 3.0.0\ninfo:\n  title: x\npaths: {}")
        yaml("api/other.yaml", "openapi: 3.0.0")
        myFixture.addFileToProject("swagger.json", """{"swagger": "2.0"}""")
        val files = OpenApiSources.discover(project).filter { it.kind == ApiSource.Kind.FILE }
        assertEquals(listOf("openapi.yaml"), files.map { it.file!!.name })
    }

    fun `test go to source finds the controller method`() {
        myFixture.addClass(
            "package app; @org.springframework.web.bind.annotation.RestController @org.springframework.web.bind.annotation.RequestMapping(\"/orders\") " +
                "public class OrderController { @org.springframework.web.bind.annotation.GetMapping(\"/{orderId}\") public void one(long orderId) {} " +
                "@org.springframework.web.bind.annotation.PostMapping public void create() {} }",
        )
        val d = doc
        assertEquals(listOf("one"), OpenApiRequests.targets(project, app, d, d.operations[0]).map { (it as com.intellij.psi.PsiMethod).name })
        assertEquals(listOf("create"), OpenApiRequests.targets(project, app, d, d.operations[1]).map { (it as com.intellij.psi.PsiMethod).name })
    }

    fun `test go to source of a called service finds the feign call`() {
        myFixture.addClass(
            "package app; @org.springframework.cloud.openfeign.FeignClient(name = \"orders\", url = \"http://orders:8081/shop\") " +
                "public interface Orders { @org.springframework.web.bind.annotation.GetMapping(\"/orders/{id}\") void get(long id); }",
        )
        val info = FeignResolver.resolve(project, FeignScanner.scan(project).single(), null)
        val source = ApiSource(ApiSource.Kind.FEIGN, "orders", "http://orders:8081/shop/v3/api-docs", null, info.resolution.url, listOf("orders"))
        val remote = OpenApiParser.parseJson(spec.replace("http://localhost:8080/shop", "http://orders:8081/shop"))
        assertEquals(listOf("get"), OpenApiRequests.targets(project, source, remote, remote.operations[0]).map { (it as com.intellij.psi.PsiMethod).name })
        assertEquals(emptyList<Any>(), OpenApiRequests.targets(project, source, remote, remote.operations[1]))
    }
}
