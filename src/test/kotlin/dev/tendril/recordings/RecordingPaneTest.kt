package dev.tendril.recordings

import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBList
import com.intellij.util.ui.UIUtil
import javax.swing.JFrame

class RecordingPaneTest : BasePlatformTestCase() {

    fun `test structured filter stays active when new recordings arrive`() {
        val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable)
        val recordings = (1..3).map(::http)
        pane.show(recordings)
        val list = UIUtil.findComponentOfType(pane, JBList::class.java)!!
        val search = UIUtil.findComponentOfType(pane, com.intellij.ui.SearchTextField::class.java)!!
        search.text = "method:POST /r2 status:2xx"
        assertEquals(1, list.model.size)
        assertSame(recordings[1], list.selectedValue)
        pane.show(listOf(http(20)) + recordings)
        assertEquals(2, list.model.size)
        assertSame(recordings[1], list.selectedValue)
        search.text = "status:404"
        assertEquals(0, list.model.size)
        search.text = ""
        assertEquals(4, list.model.size)
    }

    fun `test overview opens the peak request and filters errors`() {
        val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable)
        val records = listOf(http(1), http(2))
        pane.show(records)
        val overview = RecordingOverview { kind, filter, item ->
            assertEquals(RecordingKind.INCOMING, kind)
            pane.openFilter(filter, item)
        }
        overview.update(mapOf(RecordingKind.INCOMING to records))
        val links = overview.components.filterIsInstance<com.intellij.ui.components.ActionLink>()
        val list = UIUtil.findComponentOfType(pane, JBList::class.java)!!
        links.first { it.text.endsWith("/r2") }.doClick()
        assertSame(records.last(), list.selectedValue)
        links.first { it.text.contains("errors") }.doClick()
        assertEquals(0, list.model.size)
    }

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

    fun `test after a replay the request and response of recordings are still shown`() {
        val replies = mutableMapOf<Recording, (String) -> Unit>()
        val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable, sendReplay = { r, done -> replies[r] = done })
        val recordings = (1..3).map(::http)
        pane.show(recordings)
        UIUtil.findComponentsOfType(pane, EditorTextField::class.java).forEach { it.addNotify() }
        val list = UIUtil.findComponentOfType(pane, JBList::class.java)!!
        fun texts() = UIUtil.findComponentsOfType(pane, EditorTextField::class.java).map { it.text }
        list.selectedIndex = 0
        UIUtil.findComponentsOfType(pane, com.intellij.ui.components.ActionLink::class.java).first { it.text == "Replay request" }.doClick()
        replies.getValue(recordings[0])("replayed")
        assertEquals(listOf("replayed"), texts())
        // another recording, with nothing replayed: its Replay result tab goes away and its request shows
        list.selectedIndex = 1
        assertEquals(listOf("h: req2", "{\n  \"req\": 2\n}"), texts())
        // back to the replayed one, then to the third
        list.selectedIndex = 0
        list.selectedIndex = 2
        assertEquals(listOf("h: req3", "{\n  \"req\": 3\n}"), texts())
    }

    private fun layOut(c: java.awt.Component) {
        c.doLayout()
        if (c is java.awt.Container) c.components.forEach(::layOut)
    }

    private fun laidOut(pane: RecordingPane): JBList<*> {
        pane.setSize(900, 300)
        repeat(3) { layOut(pane) }
        return UIUtil.findComponentOfType(pane, JBList::class.java)!!
    }

    fun `test the recording being read stays when newer ones push it out, until another is selected`() {
        val store = RecordingStore.getInstance(project)
        val max = store.max
        store.max = 3
        try {
            val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable)
            val list = UIUtil.findComponentOfType(pane, JBList::class.java)!!
            val all = (1..6).map(::http)
            pane.show(listOf(all[2], all[1], all[0]))
            list.selectedIndex = 2
            pane.show(listOf(all[3], all[2], all[1]))
            pane.show(listOf(all[4], all[3], all[2]))
            assertSame(all[0], list.selectedValue)
            assertEquals(4, list.model.size)
            list.selectedIndex = 0
            pane.show(listOf(all[5], all[4], all[3]))
            assertSame(all[4], list.selectedValue)
            assertEquals(3, list.model.size)
            // clearing takes it away too
            pane.show(emptyList())
            assertEquals(0, list.model.size)
        } finally {
            store.max = max
        }
    }

    fun `test an arriving recording does not move a list that is scrolled down`() {
        val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable)
        val all = (1..60).map(::http).reversed()
        pane.show(all.drop(2))
        val list = laidOut(pane)
        val viewport = list.parent as javax.swing.JViewport
        val row = list.fixedCellHeight
        assertTrue(viewport.extentSize.height in 1 until 40 * row)
        list.selectedIndex = 0
        viewport.viewPosition = java.awt.Point(0, 20 * row + 5)
        val top = list.model.getElementAt(20)
        pane.show(all)
        assertEquals(22 * row + 5, viewport.viewPosition.y)
        assertSame(top, list.model.getElementAt(22))
        // at the top, the list stays there and shows what arrives
        viewport.viewPosition = java.awt.Point(0, 0)
        pane.show(listOf(http(99)) + all)
        assertEquals(0, viewport.viewPosition.y)
    }

    fun `test leaving a replayed recording goes back to the tab that was open before the replay`() {
        val replies = mutableMapOf<Recording, (String) -> Unit>()
        val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable, sendReplay = { r, done -> replies[r] = done })
        pane.show((1..2).map(::http))
        val list = UIUtil.findComponentOfType(pane, JBList::class.java)!!
        val tabs = generateSequence<java.awt.Component>(UIUtil.findComponentsOfType(pane, EditorTextField::class.java).first()) { it.parent }
            .filterIsInstance<com.intellij.ui.tabs.JBTabs>().first()
        fun tab(name: String) = tabs.tabs.first { it.text == name }
        tabs.select(tab("Response"), false)
        UIUtil.findComponentsOfType(pane, com.intellij.ui.components.ActionLink::class.java).first { it.text == "Replay request" }.doClick()
        assertEquals("Replay result", tabs.selectedInfo?.text)
        replies.values.single()("replayed")
        list.selectedIndex = 1
        assertEquals("Response", tabs.selectedInfo?.text)
    }

    fun `test a cut-off body is marked and cannot be replayed`() {
        val cut = Recording.fromJson(JsonParser.parseString(
            """{"kind":"http_in","method":"POST","url":"http://localhost/r","status":200,"body":"{\"a\":","bodyTruncated":true}""",
        ).asJsonObject)!!
        val pane = RecordingPane(project, RecordingKind.INCOMING, testRootDisposable)
        pane.show(listOf(cut))
        assertFalse(UIUtil.findComponentsOfType(pane, com.intellij.ui.components.ActionLink::class.java).first { it.text == "Replay request" }.isEnabled)
        val labels = UIUtil.findComponentsOfType(pane, javax.swing.JLabel::class.java).map { it.text.orEmpty() }
        assertTrue("$labels", labels.any { it.contains("FIRST 64 KB") })
        assertTrue("$labels", labels.any { it.startsWith("Only the first 64 KB") })
    }
}
