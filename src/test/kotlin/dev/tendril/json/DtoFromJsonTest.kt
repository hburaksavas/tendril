package dev.tendril.json

import com.google.gson.JsonParser
import com.intellij.psi.PsiErrorElement
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.tendril.json.DtoFromJson.Style

class DtoFromJsonTest : BasePlatformTestCase() {

    private val order = """
        {
          "id": 7,
          "order_number": "A-100",
          "customerId": "3fa85f64-5717-4562-b3fc-2c963f66afa6",
          "createdAt": "2026-01-01T12:00:00Z",
          "deliveryDate": "2026-01-05",
          "total": 19.9,
          "big": 12345678901,
          "paid": true,
          "note": null,
          "class": "gold",
          "2fa": false,
          "customer": { "name": "Ada", "address": { "city": "Ankara" } },
          "items": [
            { "sku": "a", "quantity": 1 },
            { "sku": "b", "quantity": 2, "gift": true }
          ],
          "tags": ["x", "y"]
        }
    """.trimIndent()

    private fun generate(style: Style, json: String = order, name: String = "Order", pkg: String = "") =
        DtoFromJson.generate(JsonParser.parseString(json), name, style, pkg)

    /** The source parses in its language without an error. */
    private fun assertParses(source: String, extension: String) {
        val file = PsiFileFactory.getInstance(project).createFileFromText("Dto.$extension",
            com.intellij.openapi.fileTypes.FileTypeManager.getInstance().getFileTypeByExtension(extension), source)
        val errors = PsiTreeUtil.findChildrenOfType(file, PsiErrorElement::class.java)
        assertTrue("does not parse: ${errors.map { it.errorDescription }}\n$source", errors.isEmpty())
    }

    fun `test a Java record with nested records and the types the values suggest`() {
        val source = generate(Style.RECORD, pkg = "com.shop.dto")
        assertParses(source, "java")
        assertTrue(source, source.startsWith("package com.shop.dto;\n\n"))
        for (line in listOf(
            "import com.fasterxml.jackson.annotation.JsonProperty;",
            "import java.time.LocalDate;",
            "import java.time.OffsetDateTime;",
            "import java.util.List;",
            "import java.util.UUID;",
            "public record Order(",
            "Integer id,",
            "@JsonProperty(\"order_number\") String orderNumber,",
            "UUID customerId,",
            "OffsetDateTime createdAt,",
            "LocalDate deliveryDate,",
            "Double total,",
            "Long big,",
            "Boolean paid,",
            "Object note,",
            "@JsonProperty(\"class\") String classValue,",
            "@JsonProperty(\"2fa\") Boolean _2fa,",
            "Customer customer,",
            "List<Item> items,",
            "List<String> tags",
            "public record Customer(",
            "Address address",
            "public record Address(",
            "public record Item(",
            "Boolean gift",
        )) assertTrue("missing `$line` in\n$source", source.contains(line))
        // a nested type sits in the type that uses it
        assertTrue(source, source.indexOf("public record Address(") > source.indexOf("public record Customer("))
    }

    fun `test a Lombok class with the same fields`() {
        val source = generate(Style.LOMBOK)
        assertParses(source, "java")
        for (line in listOf(
            "import lombok.Data;",
            "@Data\npublic class Order {",
            "    @JsonProperty(\"order_number\")\n    private String orderNumber;",
            "    private List<Item> items;",
            "    @Data\n    public static class Customer {",
            "        @Data\n        public static class Address {",
        )) assertTrue("missing `$line` in\n$source", source.contains(line))
    }

    fun `test Kotlin data classes, a field missing from some elements is nullable`() {
        val source = generate(Style.KOTLIN, pkg = "com.shop.dto")
        assertParses(source, "kt")
        for (line in listOf(
            "package com.shop.dto\n\n",
            "import java.util.UUID\n",
            "data class Order(",
            "    val id: Int,",
            "    @JsonProperty(\"order_number\") val orderNumber: String,",
            "    val note: Any? = null,",
            "    @JsonProperty(\"class\") val classValue: String,",
            "    val items: List<Item>,",
            "data class Item(",
            "    val quantity: Int,",
            "    val gift: Boolean? = null,",
        )) assertTrue("missing `$line` in\n$source", source.contains(line))
    }

    fun `test values that disagree are merged into a type that holds both`() {
        val source = generate(Style.KOTLIN, """[{"n": 1, "d": "2026-01-01", "x": 1}, {"n": 2.5, "d": "soon", "x": "one"}]""", "Row")
        assertTrue(source, source.contains("val n: Double,"))
        assertTrue(source, source.contains("val d: String,"))
        assertTrue(source, source.contains("val x: Any,"))
    }

    fun `test an array at the top makes the type of its elements`() {
        val source = generate(Style.RECORD, """[{"categories": [{"id": 1}], "addresses": [{"zip": "06"}]}]""", "product")
        assertParses(source, "java")
        assertTrue(source, source.contains("public record Product("))
        assertTrue(source, source.contains("List<Category> categories"))
        assertTrue(source, source.contains("List<Address> addresses"))
    }

    fun `test the same nested name twice gets two types`() {
        val source = generate(Style.KOTLIN, """{"from": {"address": {"city": "a"}}, "to": {"address": {"zip": "b"}}}""", "Route")
        assertTrue(source, source.contains("data class Address("))
        assertTrue(source, source.contains("data class Address2("))
    }

    fun `test JSON that is not an object is refused`() {
        assertThrows(IllegalArgumentException::class.java) { generate(Style.RECORD, "42") }
        assertThrows(IllegalArgumentException::class.java) { generate(Style.RECORD, "[1, 2]") }
    }

    fun `test names`() {
        assertEquals("OrderItem", DtoFromJson.typeName("order_item"))
        assertEquals("OrderId", DtoFromJson.typeName("orderID"))
        assertEquals("orderId", DtoFromJson.fieldName("order-id", kotlin = false))
        assertEquals("userName", DtoFromJson.fieldName("userName", kotlin = false))
        assertEquals("publicKey", DtoFromJson.fieldName("PublicKey", kotlin = false))
        assertEquals("whenValue", DtoFromJson.fieldName("when", kotlin = true))
        assertEquals("when", DtoFromJson.fieldName("when", kotlin = false))
        assertEquals("Category", DtoFromJson.singular("categories"))
        assertEquals("Box", DtoFromJson.singular("boxes"))
        assertEquals("Address", DtoFromJson.singular("addresses"))
        assertEquals("StatusItem", DtoFromJson.singular("status"))
        assertEquals("DataItem", DtoFromJson.singular("data"))
    }
}

class CreateDtoFromJsonTest : BasePlatformTestCase() {

    fun `test a class name is suggested from where the JSON came from`() {
        assertEquals("OrderResponse", CreateDtoFromJson.suggestName("GET /orders/7 response"))
        assertEquals("OrderRequest", CreateDtoFromJson.suggestName("POST /orders request"))
        assertEquals("ProfileResponse", CreateDtoFromJson.suggestName("GET /users/{id}/profile response"))
        assertEquals("CategoryResponse", CreateDtoFromJson.suggestName("GET /categories response"))
        assertEquals("OrdersCreated", CreateDtoFromJson.suggestName("orders.created"))
        assertEquals("DtoResponse", CreateDtoFromJson.suggestName("200 response"))
        assertEquals("CustomerList", CreateDtoFromJson.suggestName("customer-list.json"))
        assertEquals("User42Profile", CreateDtoFromJson.suggestName("user:42:profile"))
        assertEquals("Dto", CreateDtoFromJson.suggestName(""))
    }

    fun `test the DTO is written to the package folder`() {
        val json = CreateDtoFromJson.parse("""{"order_id": 7, "lines": [{"sku": "a"}]}""")!!
        val directory = myFixture.tempDirFixture.findOrCreateDir("com/shop").let { com.intellij.psi.PsiManager.getInstance(project).findDirectory(it)!! }
        val source = DtoFromJson.generate(json, "Order", DtoFromJson.Style.RECORD, "com.shop")
        val file = CreateDtoFromJson.write(directory, "Order.java", DtoFromJson.Style.RECORD, source)!!
        assertEquals("Order.java", file.name)
        val order = (file as com.intellij.psi.PsiJavaFile).classes.single()
        assertEquals("com.shop.Order", order.qualifiedName)
        assertTrue(order.isRecord)
        assertEquals(listOf("orderId", "lines"), order.recordComponents.map { it.name })
        assertEquals(listOf("Line"), order.innerClasses.map { it.name })
    }

    fun `test only objects and arrays of objects can make a DTO`() {
        assertNotNull(CreateDtoFromJson.parse("""{"a": 1}"""))
        assertNotNull(CreateDtoFromJson.parse("""[{"a": 1}]"""))
        assertNull(CreateDtoFromJson.parse("""[1, 2]"""))
        assertNotNull("a body cut off makes one of what is there", CreateDtoFromJson.parse("""{"a": 1, "b": """))
        assertNull(CreateDtoFromJson.parse("""{"a" 1"""))
        assertNull(CreateDtoFromJson.parse("text"))
    }

    fun `test the action shows only in the editor of a JSON file`() {
        val action = CreateDtoFromJsonFileAction()
        myFixture.configureByText("order.json", """{"id": 1}""")
        val event = com.intellij.testFramework.TestActionEvent.createTestEvent(action,
            com.intellij.ide.DataManager.getInstance().getDataContext(myFixture.editor.contentComponent))
        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
        myFixture.configureByText("Order.java", "class Order {}")
        val other = com.intellij.testFramework.TestActionEvent.createTestEvent(action,
            com.intellij.ide.DataManager.getInstance().getDataContext(myFixture.editor.contentComponent))
        action.update(other)
        assertFalse(other.presentation.isEnabledAndVisible)
    }
}
