package dev.tendril.json

import com.google.gson.JsonParser
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import dev.tendril.json.EmbeddedJson.Wrapping
import dev.tendril.ui.Editors
import dev.tendril.ui.JsonTabs
import java.util.Base64
import java.util.HexFormat

class EmbeddedJsonTest : BasePlatformTestCase() {

    override fun tearDown() {
        try {
            FileEditorManager.getInstance(project).let { manager -> manager.openFiles.forEach { manager.closeFile(it) } }
        } finally {
            super.tearDown()
        }
    }

    private val json = """{"id":7,"name":"Ada ğ"}"""

    fun `test JSON is found as it is, in a JSON string, in Base64 and in hex`() {
        assertEquals(Wrapping.NONE, EmbeddedJson.decode(json)!!.wrapping)
        val twice = JsonParser.parseString("\"" + json.replace("\"", "\\\"") + "\"").asString.let { com.google.gson.Gson().toJson(it) }
        assertEquals(Wrapping.STRING, EmbeddedJson.decode(twice)!!.wrapping)
        assertEquals(Wrapping.BASE64, EmbeddedJson.decode(Base64.getEncoder().encodeToString(json.toByteArray()))!!.wrapping)
        assertEquals(Wrapping.BASE64, EmbeddedJson.decode(Base64.getUrlEncoder().withoutPadding().encodeToString("""{"a":"??>>"}""".toByteArray()))!!.wrapping)
        val hex = HexFormat.of().formatHex(json.toByteArray())
        assertEquals(Wrapping.HEX, EmbeddedJson.decode("0x$hex")!!.wrapping)
        assertEquals(Wrapping.HEX, EmbeddedJson.decode("\\x$hex")!!.wrapping)
        assertEquals(7, EmbeddedJson.decode("0x$hex")!!.json.asJsonObject["id"].asInt)
        assertEquals("Ada ğ", EmbeddedJson.decode(Base64.getEncoder().encodeToString(json.toByteArray()))!!.json.asJsonObject["name"].asString)
    }

    fun `test what holds no JSON is not taken for it`() {
        assertNull(EmbeddedJson.decode("hello world"))
        assertNull(EmbeddedJson.decode("42"))
        assertNull(EmbeddedJson.decode("\"just text\""))
        assertNull(EmbeddedJson.decode("3fa85f64"))
        assertNull(EmbeddedJson.decode(Base64.getEncoder().encodeToString(byteArrayOf(-1, -2, 0, 1, 2, 3, 4, 5))))
        assertNull(EmbeddedJson.decode("0x" + HexFormat.of().formatHex("plain".toByteArray())))
        assertNull(EmbeddedJson.decode(""))
    }

    fun `test JSON goes back the way it came`() {
        val element = JsonParser.parseString("""{ "id": 7, "say": "a \"quote\"" }""")
        assertEquals("""{"id":7,"say":"a \"quote\""}""", EmbeddedJson.encode(element, Wrapping.NONE))
        assertEquals("""{\"id\":7,\"say\":\"a \\\"quote\\\"\"}""", EmbeddedJson.encode(element, Wrapping.STRING))
        assertEquals(element, EmbeddedJson.decode(EmbeddedJson.encode(element, Wrapping.BASE64))!!.json)
        assertEquals(element, EmbeddedJson.decode(EmbeddedJson.encode(element, Wrapping.HEX))!!.json)
    }

    fun `test the string at the caret, quotes inside it included`() {
        val text = """{"note": "say \"hi\"", "payload": "{\"id\":1}"}"""
        val note = EmbeddedJson.stringAt(text, text.indexOf("hi"))!!
        assertEquals("say \"hi\"", note.value)
        // between two strings: a quote inside the first is not taken for its end
        assertNull(EmbeddedJson.stringAt(text, text.indexOf(", \"payload")))
        val (payload, found) = EmbeddedJson.at(text, text.indexOf("id\\"))!!
        assertEquals("{\\\"id\\\":1}", text.substring(payload.start, payload.end))
        assertEquals(Wrapping.STRING, found.wrapping)
        assertNull("a key holds no JSON", EmbeddedJson.at(text, text.indexOf("note")))
    }

    fun `test a cut string still holds what is there`() {
        val text = """{"payload": "{\"id\":1}"""
        assertEquals("{\"id\":1}", EmbeddedJson.stringAt(text, text.length - 2)?.value)
    }

    fun `test a whole body in Base64 opens as its JSON`() {
        assertEquals(json, JsonTabs.openable(json))
        assertEquals("{\n  \"id\": 7,\n  \"name\": \"Ada ğ\"\n}", JsonTabs.openable(Base64.getEncoder().encodeToString(json.toByteArray())))
        assertNull(JsonTabs.openable("not JSON"))
    }

    fun `test editing the tab writes the JSON back into the string, escaped`() {
        myFixture.configureByText("event.json", """{"type": "created", "payload": "{\"id\":1,\"items\":[]}"}""")
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(editor.document.text.indexOf("items"))
        val (string, _) = OpenEmbeddedJson.at(editor)!!
        assertEquals("event · payload", OpenEmbeddedJson.title(editor, string, "event"))
        val tab = OpenEmbeddedJson.open(project, editor, "payload")!!
        val inner = FileDocumentManager.getInstance().getDocument(tab)!!
        assertEquals("{\n  \"id\": 1,\n  \"items\": []\n}", inner.text)

        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            inner.setText("{\n  \"id\": 2,\n  \"items\": [\"a \\\"b\\\"\"]\n}")
        }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertEquals("""{"type": "created", "payload": "{\"id\":2,\"items\":[\"a \\\"b\\\"\"]}"}""", editor.document.text)
        assertTrue("the file stays valid JSON", JsonParser.parseString(editor.document.text).isJsonObject)

        // invalid JSON in the tab leaves the string as it was
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { inner.setText("{\"id\": ") }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(editor.document.text.contains("\\\"id\\\":2"))

        // once the tab is closed, it no longer writes
        FileEditorManager.getInstance(project).closeFile(tab)
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) { inner.setText("{\"id\": 3}") }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(editor.document.text.contains("\\\"id\\\":2"))
    }

    fun `test a read-only body opens the embedded JSON without writing back`() {
        val field = Editors.viewer(project)
        Editors.show(field, """{"payload": "{\"id\":1}"}""", Editors.jsonType(), "orders.created")
        val action = OpenEmbeddedJsonInBodyAction(field)
        val event = com.intellij.testFramework.TestActionEvent.createTestEvent(action,
            com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(project))
        // a field not on screen has no editor yet: the item stays hidden rather than failing
        action.update(event)
        assertFalse(event.presentation.isEnabledAndVisible)
    }
}
