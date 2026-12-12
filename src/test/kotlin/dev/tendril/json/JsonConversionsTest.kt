package dev.tendril.json

import com.intellij.ide.DataManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.datatransfer.DataFlavor
import java.util.Base64

class JsonConversionsTest : BasePlatformTestCase() {

    private val order = """{"id": 12345678901234567890, "name": "O'Brien", "price": 1.50, "tags": ["a", "b"], "meta": {"z": 1, "a": null}}"""

    fun `test format, minify and sort keys keep numbers as written`() {
        assertEquals(
            """{"id":12345678901234567890,"name":"O'Brien","price":1.50,"tags":["a","b"],"meta":{"z":1,"a":null}}""",
            JsonConversions.minify(order),
        )
        assertEquals("{\n  \"b\": [\n    1\n  ],\n  \"a\": \"<x>\"\n}", JsonConversions.format("""{"b":[1],"a":"<x>"}"""))
        assertEquals(
            "{\n  \"a\": {\n    \"x\": 1,\n    \"y\": 2\n  },\n  \"b\": [\n    {\n      \"c\": 1,\n      \"d\": 2\n    }\n  ]\n}",
            JsonConversions.sortKeys("""{"b":[{"d":2,"c":1}],"a":{"y":2,"x":1}}"""),
        )
        assertNull(JsonConversions.format("""{"cut": """))
        assertNull(JsonConversions.minify("plain text"))
    }

    fun `test a body carrying JSON as Base64 or a string converts too`() {
        val base64 = Base64.getEncoder().encodeToString("""{"id": 1}""".toByteArray())
        assertEquals("""{"id":1}""", JsonConversions.minify(base64))
        assertEquals("""{"id":1}""", JsonConversions.minify("\"{\\\"id\\\": 1}\""))
    }

    fun `test escape and unescape are each other's reverse`() {
        val escaped = JsonConversions.escape("""{"q": "say \"hi\"", "path": "C:\\x"}""")!!
        assertEquals("""{\"q\":\"say \\\"hi\\\"\",\"path\":\"C:\\\\x\"}""", escaped)
        assertEquals("{\n  \"q\": \"say \\\"hi\\\"\",\n  \"path\": \"C:\\\\x\"\n}", JsonConversions.unescape(escaped))
        assertEquals("the quoted form too", JsonConversions.unescape(escaped), JsonConversions.unescape("\"$escaped\""))
        assertEquals("a line\nbreak", JsonConversions.unescape("a line\\nbreak"))
        assertNull("a quote that is not escaped", JsonConversions.unescape("""{"id":1}"""))
    }

    fun `test string literals and the HTTP and cURL forms`() {
        val json = """{"price": "${'$'}5", "who": "O'Brien"}"""
        assertEquals(""""{\"price\":\"${'$'}5\",\"who\":\"O'Brien\"}"""", JsonConversions.javaLiteral(json))
        assertEquals(""""{\"price\":\"\${'$'}5\",\"who\":\"O'Brien\"}"""", JsonConversions.kotlinLiteral(json))
        assertEquals("Content-Type: application/json\n\n{\n  \"id\": 1\n}", JsonConversions.httpBody("""{"id":1}"""))
        assertEquals(
            """-H 'Content-Type: application/json' -d '{"price":"${'$'}5","who":"O'\''Brien"}'""",
            JsonConversions.curlData(json),
        )
    }

    fun `test YAML in block style, quoting what YAML would read otherwise`() {
        val json = """
            {"name": "shop", "port": 8080, "ok": true, "none": null, "empty": {}, "list": [],
             "items": [{"sku": "a", "qty": 2}, {"sku": "yes", "tags": ["x", "1.5"]}],
             "matrix": [[1, 2], [3]], "odd key": "a: b", "text": "line\nbreak", "dash": "-x", "plain": "hello world"}
        """.trimIndent()
        assertEquals(
            """
            name: shop
            port: 8080
            ok: true
            none: null
            empty: {}
            list: []
            items:
              - sku: a
                qty: 2
              - sku: "yes"
                tags:
                  - x
                  - "1.5"
            matrix:
              - - 1
                - 2
              - - 3
            odd key: "a: b"
            text: "line\nbreak"
            dash: "-x"
            plain: hello world
            """.trimIndent(),
            JsonConversions.yaml(json),
        )
        assertEquals("- 1\n- \"true\"", JsonConversions.yaml("""[1, "true"]"""))
    }

    private fun actions(): Map<String, AnAction> =
        JsonConversionsGroup().getChildren(null).filter { it.templateText != null }.associateBy { it.templateText }

    private fun perform(action: AnAction): String {
        val event = TestActionEvent.createTestEvent(action, DataManager.getInstance().getDataContext(myFixture.editor.contentComponent))
        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
        action.actionPerformed(event)
        return event.presentation.text
    }

    fun `test in a JSON file Format replaces the selection and the Copy items copy`() {
        myFixture.configureByText("order.json", """{"a": <selection>{"y":2,"x":1}</selection>, "b": 1}""")
        val actions = actions()
        assertEquals("Sort Keys", perform(actions.getValue("Sort Keys")))
        assertEquals("""{"a": {""" + "\n  \"x\": 1,\n  \"y\": 2\n}" + """, "b": 1}""", myFixture.editor.document.text)

        myFixture.editor.selectionModel.removeSelection()
        perform(actions.getValue("Copy as YAML"))
        assertEquals("y is quoted: YAML 1.1 reads it as true", "a:\n  x: 1\n  \"y\": 2\nb: 1", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
        perform(actions.getValue("Minify"))
        assertEquals("""{"a":{"x":1,"y":2},"b":1}""", myFixture.editor.document.text)
    }

    fun `test in a read-only editor Format copies instead`() {
        myFixture.configureByText("body.json", """{"b": 1, "a": 2}""")
        myFixture.editor.document.setReadOnly(true)
        val text = perform(actions().getValue("Format"))
        assertEquals("Copy Formatted", text)
        assertEquals("{\n  \"b\": 1,\n  \"a\": 2\n}", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))
        assertEquals("""{"b": 1, "a": 2}""", myFixture.editor.document.text)
    }
}
