package dev.tendril.json

import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.util.Base64

class JsonTableTest : BasePlatformTestCase() {

    fun `test one row per element, nested objects as dotted columns`() {
        val table = JsonTable.of(
            """[
              {"id": 1, "name": "Ada", "address": {"city": "Ankara", "geo": {"lat": 39.9, "deep": {"x": 1}}}, "tags": ["a", "b"]},
              {"id": 2, "name": null, "vip": true, "address": {}}
            ]""",
        )!!
        assertEquals(listOf("id", "name", "address.city", "address.geo.lat", "address.geo.deep", "tags", "vip", "address"), table.columns)
        assertEquals(listOf("1", "Ada", "Ankara", "39.9", """{"x":1}""", """["a","b"]""", null, null), table.rows[0])
        assertEquals(listOf("2", null, null, null, null, null, "true", "{}"), table.rows[1])
        assertFalse(table.truncated)
    }

    fun `test plain values get one column, an object holding one array is that array`() {
        assertEquals(listOf(listOf("1"), listOf("x"), listOf(null)), JsonTable.of("""[1, "x", null]""")!!.rows)
        assertEquals(listOf("value"), JsonTable.of("""[1]""")!!.columns)
        val page = JsonTable.of("""{"total": 2, "content": [{"id": 1}, {"id": 2}]}""")!!
        assertEquals(listOf(listOf("1"), listOf("2")), page.rows)
        assertNull("two arrays: which one is meant is not known", JsonTable.of("""{"a": [1], "b": [2]}"""))
        assertNull(JsonTable.of("""{"id": 1}"""))
        assertNull(JsonTable.of("not json"))
    }

    fun `test a very long array is cut`() {
        val table = JsonTable.of((1..JsonTable.MAX_ROWS + 5).joinToString(",", "[", "]") { """{"n":$it}""" })!!
        assertEquals(JsonTable.MAX_ROWS, table.rows.size)
        assertTrue(table.truncated)
    }

    fun `test the array around the caret, brackets in strings ignored`() {
        val text = """{"note": "a [not] array", "orders": [{"id": 1, "lines": [{"sku": "x"}]}, {"id": 2}]}"""
        assertEquals("""[{"sku": "x"}]""", JsonTable.arrayAt(text, text.indexOf("sku")))
        assertTrue(JsonTable.arrayAt(text, text.indexOf("\"id\": 2"))!!.startsWith("""[{"id": 1"""))
        assertNull(JsonTable.arrayAt(text, text.indexOf("not")))
        assertNull(JsonTable.arrayAt(text, 1))
    }

    fun `test a table from the caret's array, else from the whole body, Base64 too`() {
        val text = """{"orders": [{"id": 1}, {"id": 2}], "lines": [{"sku": "x"}]}"""
        assertEquals(listOf("sku"), OpenJsonAsTable.tableOf(text, text.indexOf("sku"))!!.columns)
        assertNull("two arrays and the caret in neither", OpenJsonAsTable.tableOf(text, 1))
        val encoded = Base64.getEncoder().encodeToString("""[{"id": 1}]""".toByteArray())
        assertEquals(listOf(listOf("1")), OpenJsonAsTable.tableOf(encoded, 0)!!.rows)
    }

    fun `test the file action shows inside an array of a JSON file only`() {
        val action = OpenJsonArrayAsTableAction()
        myFixture.configureByText("orders.json", """{"orders": [{"id": 1}<caret>, {"id": 2}], "count": 2}""")
        val inside = TestActionEvent.createTestEvent(action, com.intellij.ide.DataManager.getInstance().getDataContext(myFixture.editor.contentComponent))
        action.update(inside)
        assertTrue(inside.presentation.isEnabledAndVisible)
        myFixture.configureByText("one.json", """{"id": <caret>1}""")
        val outside = TestActionEvent.createTestEvent(action, com.intellij.ide.DataManager.getInstance().getDataContext(myFixture.editor.contentComponent))
        action.update(outside)
        assertFalse(outside.presentation.isEnabledAndVisible)
    }

    fun `test the body item hides for JSON that is no table`() {
        val field = dev.tendril.ui.Editors.viewer(project)
        dev.tendril.ui.Editors.show(field, """{"id": 1}""", dev.tendril.ui.Editors.jsonType())
        val action = OpenBodyAsTableAction(field)
        val event = TestActionEvent.createTestEvent(action, SimpleDataContext.getProjectContext(project))
        action.update(event)
        assertFalse(event.presentation.isEnabledAndVisible)
        dev.tendril.ui.Editors.show(field, """[{"id": 1}]""", dev.tendril.ui.Editors.jsonType())
        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
    }
}
