package dev.tendril.config

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import dev.tendril.SpringTestCase

class ConfigPerformanceTest : SpringTestCase() {
    private val stats get() = ConfigPerformance.get(project)

    private fun edit(file: PsiFile, text: String) {
        WriteCommandAction.runWriteCommandAction(project) {
            val manager = PsiDocumentManager.getInstance(project)
            val doc = manager.getDocument(file)!!
            doc.setText(text)
            manager.commitDocument(doc)
        }
    }

    fun `test unrelated edits preserve the index and imported properties stay live`() {
        val main = yaml("application.yml", "spring.config.import: classpath:extra.properties")
        val extra = myFixture.addFileToProject("extra.properties", "app.old=1")
        val notes = yaml("notes.yml", "other: one")
        val index = ConfigNavigation.allEntries(project)
        assertTrue("app.old" in index)
        edit(notes, "other: two")
        assertSame(index, ConfigNavigation.allEntries(project))
        edit(extra, "app.new=2")
        assertTrue("app.new" in ConfigNavigation.allEntries(project))
        edit(main, "server.port: 123")
        val removed = ConfigNavigation.allEntries(project)
        assertFalse("app.new" in removed)
        edit(extra, "app.more=3")
        assertSame(removed, ConfigNavigation.allEntries(project))
    }

    fun `test changed references in other files reuse the word search`() {
        yaml("application.yml", "checkout.timeout: 5")
        val other = yaml("other.yml", "url: none")
        val third = myFixture.addFileToProject("extra.properties", "url=none")
        fun used() = ConfigUsages.isRead(project, "checkout.timeout")
        assertFalse(used())
        val before = stats.searches.get()
        edit(other, "url: \${checkout.timeout}")
        assertTrue(used())
        edit(third, "url=\${checkout.timeout}")
        edit(other, "url: gone")
        assertTrue(used())
        edit(third, "url=none")
        assertFalse(used())
        assertEquals(before, stats.searches.get())
        assertTrue(stats.reused.get() > 0)
    }

    fun `test large file delay coalesces inspections but never delays explicit checks`() {
        val file = yaml("application.yml", "app.key: " + "x".repeat(17000))
        val state = TendrilSettings.getInstance(project).state
        try {
            assertEquals(900, stats.delayMillis(file))
            state.autoPerformance = false
            assertEquals(350, stats.delayMillis(file))
            state.autoPerformance = true
            val before = stats.deferred.get()
            assertTrue(stats.allow(file, true, true))
            edit(file, file.text + "x")
            assertFalse(stats.allow(file, true, true))
            assertFalse(stats.allow(file, true, false))
            assertEquals(before + 1, stats.deferred.get())
            assertTrue(stats.allow(file, false, true))
            state.checkUnknown = false
            assertFalse(stats.allow(file, false, true))
            assertTrue(stats.allow(file, false, false))
            state.checkUnknown = true
            state.checkUnused = false
            assertFalse(stats.allow(file, false, false))
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching(
                "Checks did not resume", { !stats.isPending(file) && stats.allow(file, true, true) }, 4
            )
        } finally {
            state.autoPerformance = true
            state.checkUnknown = true
            state.checkUnused = true
        }
    }
}
