package dev.tendril.json

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.datatransfer.DataFlavor

class JsonPathsTest : BasePlatformTestCase() {

    override fun tearDown() {
        try {
            FileEditorManager.getInstance(project).let { manager -> manager.openFiles.forEach { manager.closeFile(it) } }
        } finally {
            super.tearDown()
        }
    }

    private val order = """
        {
          "id": 7,
          "items": [
            {"sku": "a", "price": 1.5},
            {"sku": "b", "price": 2, "tags": ["x", "y"]}
          ],
          "odd key": {"a/b": "~", "it's": null},
          "note": "say \"hi\" [here]"
        }
    """.trimIndent()

    private fun at(marker: String, shift: Int = 0) = JsonPaths.at(order, order.indexOf(marker) + shift)!!

    fun `test the path of a value, from the value or from its name`() {
        val price = at("2, \"tags\"")
        assertEquals("$.items[1].price", price.jsonPath)
        assertEquals("/items/1/price", price.pointer)
        assertEquals("2", price.value)
        assertEquals("on a member's name: its value", "$.items[1].tags", at("\"tags\"", 2).jsonPath)
        assertEquals("$.items[1].tags[1]", at("\"y\"", 1).jsonPath)
        assertEquals("y", at("\"y\"", 1).value)
        assertEquals("$.id", at("7").jsonPath)
    }

    fun `test names that need quoting and escaping`() {
        assertEquals("$['odd key']['a/b']", at("\"~\"", 1).jsonPath)
        assertEquals("/odd key/a~1b", at("\"~\"", 1).pointer)
        assertEquals("$['odd key']['it\\'s']", at("null").jsonPath)
        assertEquals("/odd key/it's", at("null").pointer)
    }

    fun `test brackets and quotes in a string do not move the path`() {
        val note = at("[here]")
        assertEquals("$.note", note.jsonPath)
        assertEquals("say \"hi\" [here]", note.value)
    }

    fun `test an object or array value is copied formatted, the root is $`() {
        val item = at("{\"sku\": \"a\"")
        assertEquals("$.items[0]", item.jsonPath)
        assertTrue(item.isContainer)
        assertEquals("{\n  \"sku\": \"a\",\n  \"price\": 1.5\n}", item.value)
        val root = JsonPaths.at(order, 0)!!
        assertEquals("$", root.jsonPath)
        assertEquals("", root.pointer)
        assertFalse(at("7").isContainer)
    }

    fun `test a body cut off still gives the path up to where it goes`() {
        val cut = """{"orders": [{"id": 1}, {"id": 2, "lines": [{"sku": "x"""
        val sku = JsonPaths.at(cut, cut.length - 1)!!
        assertEquals("$.orders[1].lines[0].sku", sku.jsonPath)
        assertNull(JsonPaths.at("   ", 1))
    }

    fun `test the submenu in a JSON file copies the path and opens a subtree`() {
        myFixture.configureByText("order.json", order.replace("\"sku\": \"b\"", "\"sku\": \"<caret>b\""))
        val group = JsonPathAndValueGroup()
        val context = com.intellij.ide.DataManager.getInstance().getDataContext(myFixture.editor.contentComponent)
        val event = TestActionEvent.createTestEvent(group, context)
        group.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)

        val actions = group.getChildren(null).associateBy { it.templateText }
        val copyPath = actions.getValue("Copy JSONPath")
        copyPath.actionPerformed(TestActionEvent.createTestEvent(copyPath, context))
        assertEquals("$.items[1].sku", CopyPasteManager.getInstance().getContents<String>(DataFlavor.stringFlavor))

        val open = actions.getValue("Open Value in Tab")
        val openEvent = TestActionEvent.createTestEvent(open, context)
        open.update(openEvent)
        assertFalse("a string is no subtree to open", openEvent.presentation.isEnabledAndVisible)

        myFixture.editor.caretModel.moveToOffset(myFixture.editor.document.text.indexOf("\"tags\""))
        open.update(openEvent)
        assertTrue(openEvent.presentation.isEnabledAndVisible)
        open.actionPerformed(openEvent)
        val tab = FileEditorManager.getInstance(project).openFiles.single { it.name != "order.json" }
        assertEquals("order \$.items[1].tags.json", tab.name)
    }
}
