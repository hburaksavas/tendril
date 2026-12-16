package dev.tendril

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiFile
import dev.tendril.beans.BeanModels

/** Edits inside bodies must not invalidate the project-wide models; edits to declarations must. */
class CodeStructureTrackerTest : KotlinSpringTestCase() {

    private val tracker get() = CodeStructureTracker.getInstance(project)

    /** Replaces the first [old] in [file] by [new] through the document, as typing would, and commits. */
    private fun edit(file: PsiFile, old: String, new: String) {
        WriteCommandAction.runWriteCommandAction(project) {
            val document = PsiDocumentManager.getInstance(project).getDocument(file)!!
            val at = document.text.indexOf(old)
            assertTrue("'$old' not in file", at >= 0)
            document.replaceString(at, at + old.length, new)
            PsiDocumentManager.getInstance(project).commitAllDocuments()
        }
    }

    private fun changes(action: () -> Unit): Boolean {
        val before = tracker.modificationCount
        action()
        return tracker.modificationCount != before
    }

    fun `test a Java method body edit is not a change`() {
        val file = myFixture.configureByText(
            "C.java",
            "class C { int f; @Deprecated int m() { int a = 1; return a; } }",
        )
        assertFalse(changes { edit(file, "int a = 1;", "int a = 2; int b = a;") })
    }

    fun `test a Java annotation or signature edit is a change`() {
        val file = myFixture.configureByText("C.java", "class C { @Deprecated int m() { return 1; } }")
        assertTrue(changes { edit(file, "@Deprecated", "@SuppressWarnings(\"x\")") })
        assertTrue(changes { edit(file, "int m()", "long m()") })
    }

    fun `test a Kotlin function body edit is not a change`() {
        val file = myFixture.configureByText("K.kt", "class K { fun m(): Int { val a = 1; return a } }")
        assertFalse(changes { edit(file, "val a = 1", "val a = 2 + 3") })
    }

    fun `test a Kotlin expression body or declaration edit is a change`() {
        val file = myFixture.configureByText("K.kt", "class K { fun m() = run { 1 }\n val p: Int = 0 }")
        // the type of an expression-bodied function comes from its body
        assertTrue(changes { edit(file, "run { 1 }", "run { \"s\" }") })
        assertTrue(changes { edit(file, "val p: Int", "val q: Int") })
    }

    fun `test a comment or blank space between members is not a change`() {
        val file = myFixture.configureByText("C.java", "class C { int f; int m() { return 1; } }")
        assertFalse(changes { edit(file, "int f; ", "int f; /* a note */ ") })
        assertFalse(changes { edit(file, "a note", "another note") })
        assertFalse(changes { edit(file, "*/ int m", "*/\n\n    int m") })
        // code taken out of a comment, or put into one, is
        assertTrue(changes { edit(file, "int f;", "/* int f; */") })
        assertTrue(changes { edit(file, "/* int f; */", "int f;") })
        val kotlin = myFixture.configureByText("K.kt", "class K { val p: Int = 0\n fun m() { } }")
        assertFalse(changes { edit(kotlin, "\n fun m", "\n /** a note */ fun m") })
        assertFalse(changes { edit(kotlin, "a note", "another note") })
    }

    fun `test an edit in a file without code is not a change, a new code file is`() {
        val yaml = myFixture.configureByText("application.yml", "server:\n  port: 8080\n")
        assertFalse(changes { edit(yaml, "8080", "8081") })
        val html = myFixture.configureByText("a.html", "<p>one</p>")
        assertFalse(changes { edit(html, "one", "two") })
        assertTrue(changes { myFixture.addFileToProject("app/New.java", "package app; class New { }") })
    }

    fun `test the bean model is rebuilt only for declaration edits`() {
        val file = myFixture.addClass(
            """
            package app;
            @org.springframework.stereotype.Service
            public class A { public void run() { int x = 1; } }
            """.trimIndent(),
        ).containingFile
        val model = BeanModels.get(project)
        edit(file, "int x = 1;", "int x = 2;")
        assertSame(model, BeanModels.get(project))

        edit(file, "public class A", "public class B")
        assertEquals(listOf("b"), BeanModels.get(project).beans.map { it.name })
    }

    fun `test editing a bundle keeps the searched usages of its keys, editing code does not`() {
        val bundle = myFixture.addFileToProject("messages.properties", "greeting.one=Hi\n")
        val code = myFixture.addClass("package app; class U { String a = \"greeting.one\"; }").containingFile
        fun usages() = dev.tendril.messages.MessageUsages.cached(project, "greeting.one")
        val before = usages()
        assertEquals(1, before.size)
        edit(bundle, "Hi", "Hello")
        assertSame(before, usages())
        edit(code, "greeting.one", "greeting.two")
        assertEmpty(usages())
    }
}
