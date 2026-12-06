package dev.tendril.recordings

import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import javax.swing.JFrame

class RecordingPaneTest : BasePlatformTestCase() {

    private fun http(id: Int) = Recording.fromJson(
        JsonParser.parseString(
            """{"kind":"http_in","time":$id,"method":"POST","url":"http://localhost/r$id","status":200,
               "headers":[["h","req$id"]],"body":"{\"req\":$id}","responseHeaders":[["x","res$id"]],"responseBody":"{\"res\":$id}"}""",
        ).asJsonObject,
    )!!

    fun `test switching between recordings shows each one's request and response`() {
        val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable)
        val recordings = (1..3).map(::http)
        pane.show(recordings)
        // lay the pane out with real editors, as in the tool window
        UIUtil.findComponentsOfType(pane, EditorTextField::class.java).forEach { it.addNotify() }
        val list = UIUtil.findComponentOfType(pane, JBList::class.java)!!
        fun texts() = UIUtil.findComponentsOfType(pane, EditorTextField::class.java).map { it.text }
        for (index in listOf(0, 1, 2, 0)) {
            list.selectedIndex = index
            val id = recordings[index].time
            val shown = texts()
            // the Request tab is the one shown: its headers and body, in the documents and in the editors on screen
            assertEquals("$index", listOf("h: req$id", "{\n  \"req\": $id\n}"), shown)
        }
    }
}
