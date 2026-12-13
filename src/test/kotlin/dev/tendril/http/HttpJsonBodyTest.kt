package dev.tendril.http

import com.intellij.ide.DataManager
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class HttpJsonBodyTest : BasePlatformTestCase() {

    private val request = """
        POST {{host}}/orders
        Content-Type: application/json
        Authorization: Bearer {{token}}

        {
          "customerId": {{customerId}},
          "note": "for {{name}} and {{other}}",
          "lines": [{"sku": "a", "qty": 2}]
        }

        ### next
        GET {{host}}/orders
    """.trimIndent()

    fun `test each request body is one element, the headers are not in it`() {
        val file = myFixture.configureByText("orders.http", request)
        val bodies = PsiTreeUtil.findChildrenOfType(file, HttpBody::class.java)
        assertEquals(1, bodies.size)
        assertTrue(bodies.single().text.startsWith("{"))
        assertTrue(bodies.single().text.endsWith("}"))
        assertFalse(bodies.single().text.contains("Bearer"))
    }

    fun `test a JSON body is JSON, and its variables are no errors`() {
        val file = myFixture.configureByText("orders.http", request)
        val offset = request.indexOf("\"sku\"") + 2
        val injected = InjectedLanguageManager.getInstance(project).findInjectedElementAt(file, offset)
        assertEquals("JSON", injected?.containingFile?.language?.id)
        val errors = myFixture.doHighlighting(HighlightSeverity.ERROR)
        assertEquals(errors.joinToString { "${it.description} at ${it.text}" }, 0, errors.size)
    }

    fun `test a broken JSON body is marked`() {
        myFixture.configureByText("orders.http", "POST http://localhost/orders\n\n{\"id\": , \"name\": {{name}}}\n")
        val errors = myFixture.doHighlighting(HighlightSeverity.ERROR)
        assertTrue(errors.isNotEmpty())
    }

    fun `test a body that is not JSON gets nothing injected`() {
        val text = "POST http://localhost/form\n\nname={{name}}&age=3\n"
        val file = myFixture.configureByText("form.http", text)
        assertNull(InjectedLanguageManager.getInstance(project).findInjectedElementAt(file, text.indexOf("age")))
    }

    fun `test variables stand in as values between the pieces`() {
        val pieces = HttpJsonBody.pieces("""{"a": {{x}}{{y}}, "b": "{{z}}"}""")
        assertEquals(listOf(null, "11", "1"), pieces.map { it.prefix })
        assertEquals("""{"a": 11, "b": "1"}""", pieces.joinToString("") { (it.prefix ?: "") + it.range.substring("""{"a": {{x}}{{y}}, "b": "{{z}}"}""") + (it.suffix ?: "") })
        val ending = HttpJsonBody.pieces("""[1, {{last}}""")
        assertEquals("1", ending.last().suffix)
    }

    fun `test formatting keeps variables in values, strings and names`() {
        assertEquals(
            "{\n  \"id\": {{id}},\n  \"name\": \"Mr {{name}}\",\n  {{key}}: [\n    1,\n    {{n}}\n  ],\n  \"q\": \"say \\\"{\\\"\"\n}",
            HttpJsonBody.format("""{"id":{{id}},"name":"Mr {{name}}",{{key}}:[1,{{n}}],"q":"say \"{\""}"""),
        )
        assertNull(HttpJsonBody.format("""{"id": """))
        assertNull(HttpJsonBody.format("name=1"))
    }

    fun `test Format JSON Body formats the body at the caret only`() {
        myFixture.configureByText("orders.http", "POST http://localhost/orders\nX: 1\n\n{\"id\":{{id}},\"<caret>a\":[1,2]}\n\n###\nGET http://localhost/x\n")
        // with the caret in the JSON, the fixture's editor is the injected one; the action works from there
        val host = com.intellij.psi.impl.source.tree.injected.InjectedLanguageEditorUtil.getTopLevelEditor(myFixture.editor)
        val action = FormatJsonBodyAction()
        val event = TestActionEvent.createTestEvent(action, DataManager.getInstance().getDataContext(myFixture.editor.contentComponent))
        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
        action.actionPerformed(event)
        assertEquals(
            "POST http://localhost/orders\nX: 1\n\n{\n  \"id\": {{id}},\n  \"a\": [\n    1,\n    2\n  ]\n}\n\n###\nGET http://localhost/x\n",
            host.document.text,
        )
        host.caretModel.moveToOffset(host.document.text.indexOf("X: 1"))
        val onHeader = TestActionEvent.createTestEvent(action, DataManager.getInstance().getDataContext(host.contentComponent))
        action.update(onHeader)
        assertFalse("not on a header", onHeader.presentation.isEnabledAndVisible)
    }

    fun `test objects and arrays over more than one line fold`() {
        val file = myFixture.configureByText("orders.http", request)
        val regions = HttpJsonBodyFoldingBuilder().buildFoldRegions(file, myFixture.editor.document, false)
        val folded = regions.map { myFixture.editor.document.getText(it.range) }
        assertEquals(1, folded.size)
        assertTrue(folded.single().startsWith("{\n  \"customerId\""))
        assertEquals(listOf(TextRangeOf("{", "}")), listOf(TextRangeOf(folded.single().take(1), folded.single().takeLast(1))))
    }

    private data class TextRangeOf(val first: String, val last: String)
}
