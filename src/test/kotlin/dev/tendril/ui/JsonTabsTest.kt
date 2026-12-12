package dev.tendril.ui

import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.testFramework.TestActionEvent
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.google.gson.JsonParser
import dev.tendril.recordings.Recording
import dev.tendril.recordings.RecordingText

class JsonTabsTest : BasePlatformTestCase() {

    override fun tearDown() {
        try {
            FileEditorManager.getInstance(project).let { manager -> manager.openFiles.forEach { manager.closeFile(it) } }
        } finally {
            super.tearDown()
        }
    }

    fun `test a tab name holds no path separators`() {
        assertEquals("GET _orders_7 response.json", JsonTabs.fileName("GET /orders/7 response"))
        assertEquals("a_b.json", JsonTabs.fileName("a:\\b"))
        assertEquals("JSON.json", JsonTabs.fileName(" // "))
        assertEquals("data.json", JsonTabs.fileName("data.json"))
        assertEquals(85, JsonTabs.fileName("x".repeat(200)).length) // 80 characters and .json
    }

    fun `test objects and arrays count as JSON, cut off ones too`() {
        assertTrue(JsonTabs.looksLikeJson("  {\"a\": 1}"))
        assertTrue(JsonTabs.looksLikeJson("[1, 2"))
        assertFalse(JsonTabs.looksLikeJson("plain text"))
        assertFalse(JsonTabs.looksLikeJson("42"))
        assertFalse(JsonTabs.looksLikeJson(null))
    }

    fun `test the JSON opens in a JSON editor tab`() {
        val file = JsonTabs.open(project, "GET /orders/7 response", "{\r\n  \"id\": 7\r\n}")
        assertEquals("GET _orders_7 response.json", file.name)
        assertEquals(Editors.jsonType(), file.fileType)
        assertEquals("{\n  \"id\": 7\n}", file.content.toString())
        assertTrue(FileEditorManager.getInstance(project).isFileOpen(file))
    }

    fun `test the menu item opens what a body viewer shows, under the title it was given`() {
        val field = Editors.viewer(project)
        Editors.show(field, "{\"id\": 7}", Editors.jsonType(), "orders.created message")
        val action = OpenAsJsonTabAction(field)
        val event = TestActionEvent.createTestEvent(action, SimpleDataContext.getProjectContext(project))
        action.update(event)
        assertTrue(event.presentation.isEnabledAndVisible)
        action.actionPerformed(event)
        val opened = FileEditorManager.getInstance(project).openFiles.single()
        assertEquals("orders.created message.json", opened.name)

        Editors.show(field, "not JSON", PlainTextFileType.INSTANCE)
        action.update(event)
        assertFalse("hidden for text that is not JSON", event.presentation.isEnabledAndVisible)
        assertEquals("the title stays until another is given", "orders.created message", Editors.titleOf(field))
    }

    fun `test a body the recorder cut off opens closed, marked where it stops`() {
        val field = Editors.viewer(project)
        Editors.show(field, "{\"orders\": [{\"id\": 1}, {\"id\": 2, \"na", Editors.jsonType(), "GET /orders response")
        val action = OpenAsJsonTabAction(field)
        action.actionPerformed(TestActionEvent.createTestEvent(action, SimpleDataContext.getProjectContext(project)))
        val opened = FileEditorManager.getInstance(project).openFiles.single()
        assertEquals("GET _orders response (cut off).json", opened.name)
        val text = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(opened)!!.text
        assertEquals("""{"orders":[{"id":1},{"id":2,"na":null,"…":"… cut off here"}]}""", com.google.gson.JsonParser.parseString(text).toString())
    }

    fun `test a recording tab is named after its method and path, or its destination`() {
        fun recording(json: String) = Recording.fromJson(JsonParser.parseString(json).asJsonObject)!!
        val incoming = recording("""{"kind":"http_in","time":1,"method":"POST","url":"http://localhost:8080/orders?x=1","status":201}""")
        assertEquals("POST /orders request", RecordingText.tabTitle(incoming, "request"))
        assertEquals("POST /orders response", RecordingText.tabTitle(incoming, "response"))
        val message = recording("""{"kind":"message","transport":"rabbit","time":1,"destination":"orders.created"}""")
        assertEquals("orders.created", RecordingText.tabTitle(message, "message"))
    }
}
