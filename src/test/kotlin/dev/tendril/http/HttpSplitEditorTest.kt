package dev.tendril.http

import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** A `.http` file opens as its editor alone; the response part only comes with a request sent. */
class HttpSplitEditorTest : BasePlatformTestCase() {

    fun `test a http file opens as the editor alone`() {
        val file = myFixture.configureByText("orders.http", "GET http://localhost:8080/orders\n").virtualFile
        val provider = HttpSplitEditorProvider()
        assertTrue(provider.accept(project, file))
        assertFalse(provider.accept(project, myFixture.configureByText("a.txt", "x").virtualFile))

        val editor = provider.createEditor(project, file) as HttpSplitEditor
        try {
            assertFalse(editor.responseShown)
            assertEquals(file, editor.file)
            assertEquals("GET http://localhost:8080/orders\n", editor.editor.document.text)
        } finally {
            Disposer.dispose(editor)
        }
    }
}
