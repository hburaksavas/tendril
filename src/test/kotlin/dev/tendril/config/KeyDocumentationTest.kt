package dev.tendril.config

import com.intellij.openapi.roots.ModuleRootModificationUtil
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.ui.TestInputDialog
import dev.tendril.SpringTestCase

class KeyDocumentationTest : SpringTestCase() {

    override fun tearDown() {
        try {
            TestDialogManager.setTestInputDialog(TestInputDialog.DEFAULT)
            TendrilSettings.getInstance(project).state.ignoredKeys.clear()
            TendrilSettings.getInstance(project).changed()
            ModuleRootModificationUtil.updateModel(module) { model ->
                model.moduleLibraryTable.getLibraryByName(LIBRARY)?.let { model.moduleLibraryTable.removeLibrary(it) }
            }
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /** Spring Boot's own metadata as a library, so the unknown- and unused-key checks have something to compare with. */
    private fun bootMetadata() {
        val dir = myFixture.tempDirFixture.findOrCreateDir("boot-metadata")
        myFixture.tempDirFixture.createFile(
            "boot-metadata/META-INF/spring-configuration-metadata.json",
            """{"properties":[{"name":"server.port","type":"java.lang.Integer"}]}""",
        )
        ModuleRootModificationUtil.addModuleLibrary(module, LIBRARY, listOf(dir.url), emptyList())
    }

    private fun descriptions() = myFixture.doHighlighting().mapNotNull { it.description }

    fun `test a property is added to a new or an existing metadata document`() {
        val first = ProjectMetadataFiles.withProperty("", SpringProperty("app.timeout", "java.lang.Integer", "Seconds", "30"))
        assertEquals(
            listOf(SpringProperty("app.timeout", "java.lang.Integer", "Seconds", "30")),
            ProjectMetadataFiles.parse(first),
        )
        assertTrue("\"defaultValue\": 30" in first)

        val second = ProjectMetadataFiles.withProperty(
            """{"properties":[{"name":"a.b"}],"hints":[{"name":"a.b","values":[]}]}""",
            SpringProperty("app.mode", "java.lang.String", null, null),
        )
        assertEquals(listOf("a.b", "app.mode"), ProjectMetadataFiles.parse(second).map { it.name })
        assertTrue("\"hints\"" in second)

        val replaced = ProjectMetadataFiles.withProperty(second, SpringProperty("a.b", null, "now described", null))
        assertEquals("now described", ProjectMetadataFiles.parse(replaced).first().description)
    }

    fun `test documenting a value key writes the metadata file and the key becomes known`() {
        TestDialogManager.setTestInputDialog { "How long to wait, in seconds" }
        myFixture.configureByText(
            "Timeouts.java",
            """
            package app;
            import org.springframework.beans.factory.annotation.Value;
            public class Timeouts { @Value("${'$'}{app.time<caret>out:30}") int timeout; }
            """.trimIndent(),
        )
        myFixture.launchAction(myFixture.findSingleIntention("Document 'app.timeout' in additional metadata"))

        val file = myFixture.findFileInTempDir("META-INF/${ProjectMetadataFiles.NAME}")
        assertNotNull(file)
        val documented = ProjectMetadataFiles.properties(project).single()
        assertEquals(SpringProperty("app.timeout", "java.lang.Integer", "How long to wait, in seconds", "30"), documented)
        assertEquals("How long to wait, in seconds", ConfigMetadata.index(module).propertyByKey("app.timeout")?.description)

        // documented now: no intention any more
        myFixture.configureByText(
            "Again.java",
            """
            package app;
            import org.springframework.beans.factory.annotation.Value;
            public class Again { @Value("${'$'}{app.time<caret>out:30}") int timeout; }
            """.trimIndent(),
        )
        assertEmpty(myFixture.filterAvailableIntentions("Document 'app.timeout'"))
    }

    fun `test an unknown key can be documented from the config file`() {
        bootMetadata()
        TestDialogManager.setTestInputDialog { "Feature switch" }
        myFixture.enableInspections(UnknownPropertiesKeyInspection())
        myFixture.configureByText("application.properties", "feature.<caret>beta=true")
        assertTrue(descriptions().any { it.startsWith("Unknown Spring Boot property 'feature.beta'") })
        myFixture.launchAction(myFixture.findSingleIntention("Document 'feature.beta' in additional metadata"))
        assertEquals(SpringProperty("feature.beta", "java.lang.Boolean", "Feature switch", null), ProjectMetadataFiles.properties(project).single())
        assertFalse(descriptions().any { it.startsWith("Unknown Spring Boot property") })
    }

    fun `test a key read through the environment is not unknown`() {
        bootMetadata()
        myFixture.addClass(
            """
            package app;
            public class Flags { boolean on(org.springframework.core.env.Environment env) { return env.getProperty("feature.beta") != null; } }
            """.trimIndent(),
        )
        myFixture.enableInspections(UnknownPropertiesKeyInspection())
        myFixture.configureByText("application.properties", "feature.beta=true\nfeature.gamma=true\nserver.port=1")
        assertEquals(listOf("feature.gamma"), descriptions().filter { it.startsWith("Unknown") }.map { it.substringAfter("'").substringBefore("'") })
    }

    fun `test warnings return after editing a known key into a typo`() {
        bootMetadata()
        myFixture.enableInspections(UnknownYamlKeyInspection())
        val file = myFixture.configureByText("application.yml", "server.port<caret>: 8080")
        assertFalse(descriptions().any { it.startsWith("Unknown Spring Boot property") })
        myFixture.type("x")
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        val stats = ConfigPerformance.get(project)
        com.intellij.testFramework.PlatformTestUtil.waitWithEventsDispatching(
            "Inspection never resumed", { !stats.isPending(file) && stats.allow(file, true, true) }, 5,
        )
        assertTrue(descriptions().any { it.startsWith("Unknown Spring Boot property 'server.portx'") })
    }

    fun `test a custom key that no code reads is reported`() {
        bootMetadata()
        TendrilSettings.getInstance(project).ignore("legacy")
        myFixture.addClass(
            """
            package app;
            import org.springframework.beans.factory.annotation.Value;
            public class Uses { @Value("${'$'}{legacy.read}") String read; }
            """.trimIndent(),
        )
        myFixture.enableInspections(UnusedYamlKeyInspection(), UnknownYamlKeyInspection())
        myFixture.configureByText(
            "application.yml",
            """
            server:
              port: 8080
            legacy:
              read: yes
              forgot<caret>ten: x
            """.trimIndent(),
        )
        assertEquals(listOf("Custom property 'legacy.forgotten' is not read by any code"), descriptions())
        myFixture.launchAction(myFixture.findSingleIntention("Remove 'legacy.forgotten'"))
        assertFalse("forgotten" in myFixture.editor.document.text)
        assertTrue("read: yes" in myFixture.editor.document.text)
    }

    fun `test a key used as a placeholder in another value is read`() {
        bootMetadata()
        TendrilSettings.getInstance(project).ignore("base")
        myFixture.enableInspections(UnusedPropertiesKeyInspection())
        myFixture.configureByText("application.properties", "base.url=http://x\nserver.port=1\nother.link=\${base.url}/a")
        assertFalse(descriptions().any { "base.url" in it })
    }

    fun `test whether a key is read follows edits of code and config`() {
        val code = myFixture.addClass("package app; public class Env { String key = \"app.other\"; }").containingFile
        val config = myFixture.addFileToProject("application.yml", "app:\n  mode: x\nlink: none\n")
        fun replace(file: com.intellij.psi.PsiFile, from: String, to: String) =
            com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
                val document = com.intellij.psi.PsiDocumentManager.getInstance(project).getDocument(file)!!
                document.setText(document.text.replace(from, to))
                com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
            }
        fun read() = ConfigUsages.isRead(project, "app.mode")
        assertFalse(read()) // the key itself does not count
        replace(code, "app.other", "app.mode")
        assertTrue(read())
        replace(code, "app.mode", "app.other")
        assertFalse(read())
        replace(config, "none", "\${APP.MODE}")
        assertTrue(read())
        replace(config, "\${APP.MODE}", "none")
        assertFalse(read())
        myFixture.addFileToProject("beans.xml", "<bean value=\"\${app.mode}\"/>")
        assertTrue(read())
    }

    private companion object {
        const val LIBRARY = "boot-metadata"
    }
}
