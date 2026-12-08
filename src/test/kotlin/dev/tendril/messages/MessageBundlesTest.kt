package dev.tendril.messages

import com.intellij.lang.properties.psi.Property
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.impl.source.resolve.reference.ReferenceProvidersRegistry
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlAttributeValue
import dev.tendril.SpringTestCase

class MessageBundlesTest : SpringTestCase() {

    override fun setUp() {
        super.setUp()
        myFixture.addClass(
            """
            package org.springframework.context;
            public interface MessageSource { String getMessage(String code, Object[] args, java.util.Locale locale); }
            """.trimIndent(),
        )
        myFixture.addClass("package app; public @interface Check { String message() default \"\"; }")
    }

    private fun bundle() {
        myFixture.addFileToProject("messages.properties", "greeting=Hello\nfarewell=Bye\n")
        myFixture.addFileToProject("messages_tr.properties", "greeting=Merhaba\n")
    }

    private fun descriptions() = myFixture.doHighlighting().mapNotNull { it.description }

    private fun messageReferences(host: com.intellij.psi.PsiElement) =
        ReferenceProvidersRegistry.getReferencesFromProviders(host).filterIsInstance<MessageKeyReference>()

    fun `test bundles are found by basename and locale`() {
        bundle()
        myFixture.addFileToProject("i18n/labels_pt_BR.properties", "x=y")
        myFixture.addFileToProject("other.properties", "x=y")
        val messages = MessageBundles.bundles(project).single()
        assertEquals("messages", messages.basename)
        assertEquals(listOf("", "tr"), messages.files.keys.toList())
    }

    fun `test the basename comes from spring messages basename`() {
        myFixture.addFileToProject("application.properties", "spring.messages.basename=classpath:i18n.labels")
        myFixture.addFileToProject("i18n/labels.properties", "x=y")
        myFixture.addFileToProject("i18n/labels_pt_BR.properties", "x=z")
        myFixture.addFileToProject("messages.properties", "not=used")
        val bundle = MessageBundles.bundles(project).single()
        assertEquals("i18n/labels", bundle.basename)
        assertEquals(listOf("", "pt_BR"), bundle.files.keys.toList())
    }

    fun `test getMessage and a constraint message resolve to every locale`() {
        bundle()
        myFixture.addFileToProject("ValidationMessages.properties", "user.name.required=Name is required\n")
        val file = myFixture.configureByText(
            "Greeter.java",
            """
            package app;
            import org.springframework.context.MessageSource;
            public class Greeter {
                @Check(message = "{user.name.required}") String name;
                String greet(MessageSource ms) { return ms.getMessage("greeting", null, null); }
                String other() { return "greeting"; }
            }
            """.trimIndent(),
        )
        val literals = PsiTreeUtil.findChildrenOfType(file, PsiLanguageInjectionHost::class.java).toList()
        val greeting = literals.first { it.text == "\"greeting\"" && it.parent.parent.text.startsWith("ms.") }
        val resolved = messageReferences(greeting).single().multiResolve(false).map { (it.element as Property).containingFile.name }
        assertEquals(listOf("messages.properties", "messages_tr.properties"), resolved)

        val constraint = literals.first { it.text == "\"{user.name.required}\"" }
        assertEquals("user.name.required", messageReferences(constraint).single().key)

        val plain = literals.first { it.text == "\"greeting\"" && it !== greeting }
        assertEmpty(messageReferences(plain))
    }

    fun `test keys are completed in getMessage`() {
        bundle()
        myFixture.configureByText(
            "Greeter.java",
            """
            package app;
            public class Greeter { String g(org.springframework.context.MessageSource ms) { return ms.getMessage("<caret>", null, null); } }
            """.trimIndent(),
        )
        myFixture.completeBasic()
        assertSameElements(myFixture.lookupElementStrings!!, "greeting", "farewell")
    }

    fun `test a thymeleaf template uses and resolves a key`() {
        bundle()
        assertEquals(listOf("home.title" to 2, "a" to 16), MessageUsages.thymeleafKeys("#{home.title} #{a(\${x})}").map { it.first to it.second.startOffset })
        val html = myFixture.configureByText("page.html", "<html><h1 th:text=\"#{greeting}\">x</h1></html>")
        val value = PsiTreeUtil.findChildOfType(html, XmlAttributeValue::class.java)!!
        assertEquals("greeting", messageReferences(value).single().key)
        assertTrue(MessageUsages.find(project, "greeting").any { it.containingFile.name == "page.html" })
    }

    fun `test missing locales, unused and implicit keys in a bundle`() {
        myFixture.addFileToProject("messages_tr.properties", "greeting=Merhaba\nstatus.active=Aktif\n")
        myFixture.addClass(
            """
            package app;
            public class Greeter {
                String g(org.springframework.context.MessageSource ms) { return ms.getMessage("greeting", null, null); }
                String s(org.springframework.context.MessageSource ms, String code) { return ms.getMessage("status." + code, null, null); }
            }
            """.trimIndent(),
        )
        myFixture.enableInspections(MessageBundleInspection())
        myFixture.configureByText(
            "messages.properties",
            "greeting=Hello\nfarewell=Bye\nstatus.active=Active\nNotNull.user.name=Required\n",
        )
        assertSameElements(
            descriptions(),
            "'farewell' is missing in messages_tr.properties",
            "'NotNull.user.name' is missing in messages_tr.properties",
            "Message key 'farewell' is not used",
        )
    }

    fun `test an empty default file is not a locale to fill`() {
        myFixture.addFileToProject("messages.properties", "# Spring Boot needs it to exist\n")
        myFixture.addFileToProject("messages_en.properties", "greeting=Hello\n")
        myFixture.addClass(
            """
            package app;
            public class Greeter { String g(org.springframework.context.MessageSource ms) { return ms.getMessage("greeting", null, null); } }
            """.trimIndent(),
        )
        myFixture.enableInspections(MessageBundleInspection())
        myFixture.configureByText("messages_tr.properties", "greeting=Merhaba\nfarewell=Hoşça kal\n")
        assertSameElements(
            descriptions(),
            "'farewell' is missing in messages_en.properties",
            "Message key 'farewell' is not used",
        )
    }

    fun `test only string literals and template expressions use a key`() {
        myFixture.addFileToProject("messages.properties", "1000=Too many\n")
        myFixture.addClass(
            """
            package app;
            public class Waits {
                // 1000 in a comment
                void w() throws Exception { Thread.sleep(1000); int x1000 = 1000; }
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject("page.html", "<html><p style=\"width: 1000px\">1000</p></html>")
        assertEmpty(MessageUsages.find(project, "1000"))

        myFixture.addClass(
            """
            package app;
            public class Errors { String e(org.springframework.context.MessageSource ms) { return ms.getMessage("1000", null, null); } }
            """.trimIndent(),
        )
        myFixture.addFileToProject("error.html", "<html><p th:text=\"#{1000}\">x</p></html>")
        myFixture.addFileToProject("app/Codes.kt", "package app\nval limit = 1000\nval code = \"1000\"\n")
        assertSameElements(MessageUsages.find(project, "1000").map { it.containingFile.name }, "Errors.java", "error.html", "Codes.kt")
    }

    fun `test an unknown key in code is reported`() {
        bundle()
        myFixture.enableInspections(UnknownMessageKeyInspection())
        myFixture.configureByText(
            "Greeter.java",
            """
            package app;
            import org.springframework.context.MessageSource;
            public class Greeter {
                String a(MessageSource ms) { return ms.getMessage("greeting", null, null); }
                String b(MessageSource ms) { return ms.getMessage("<warning descr="Message key 'greting' is not defined in any message bundle">greting</warning>", null, null); }
                @Check(message = "{jakarta.validation.constraints.NotNull.message}") String c;
            }
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, false)
    }

    fun `test a key in a bundle leads to its usages`() {
        myFixture.addClass(
            """
            package app;
            public class Greeter { String g(org.springframework.context.MessageSource ms) { return ms.getMessage("greeting", null, null); } }
            """.trimIndent(),
        )
        myFixture.configureByText("messages.properties", "gree<caret>ting=Hello\nunused=x\n")
        val gutter = myFixture.findGuttersAtCaret().single()
        assertTrue(gutter.tooltipText!!.contains("used in 1 place"))
        assertTrue(MessageUsages.mentions("ms.getMessage(\"greeting\")", "greeting"))
        assertFalse(MessageUsages.mentions("\"greeting.long\"", "greeting"))
        assertTrue(MessageUsages.mentions("Say greeting.", "greeting"))
    }

    private fun keysIn(file: com.intellij.psi.PsiFile) =
        PsiTreeUtil.findChildrenOfType(file, PsiLanguageInjectionHost::class.java).flatMap { host -> messageReferences(host).map { it.key } }

    fun `test a key in a Java enum that reaches getMessage resolves, is completed and checked`() {
        bundle()
        myFixture.addClass(
            """
            package app;
            public class Greeter {
                String g(org.springframework.context.MessageSource ms, Greeting code) { return ms.getMessage(code.getKey(), null, null); }
            }
            """.trimIndent(),
        )
        myFixture.addClass("package app; public enum Color { RED(\"greeting\"); final String css; Color(String css) { this.css = css; } }")
        myFixture.enableInspections(UnknownMessageKeyInspection())
        val file = myFixture.configureByText(
            "Greeting.java",
            """
            package app;
            public enum Greeting {
                HELLO("greeting", 1), BYE("<warning descr="Message key 'farwell' is not defined in any message bundle">farwell</warning>", 2);
                private final String key;
                private final int order;
                Greeting(String key, int order) { this.key = key; this.order = order; }
                public String getKey() { return key; }
            }
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, false)
        assertEquals(listOf("greeting", "farwell"), keysIn(file))
        val resolved = PsiTreeUtil.findChildrenOfType(file, PsiLanguageInjectionHost::class.java).first().let { messageReferences(it).single().multiResolve(false) }
        assertEquals(2, resolved.size)
        assertEmpty(keysIn(myFixture.findClass("app.Color").containingFile))
    }

    fun `test a key in a Kotlin enum that reaches getMessage resolves and is completed`() {
        bundle()
        myFixture.addFileToProject(
            "app/Greeter.kt",
            """
            package app
            fun greet(ms: org.springframework.context.MessageSource, code: Greeting): String = ms.getMessage(code.key, null, null)
            """.trimIndent(),
        )
        val file = myFixture.configureByText(
            "Greeting.kt",
            """
            package app
            enum class Greeting(val key: String, val css: String) { HELLO("greeting", "red"), BYE("<caret>", "blue") }
            """.trimIndent(),
        )
        assertEquals(listOf("greeting"), keysIn(file)) // not "red", and the empty one is still being typed
        myFixture.completeBasic()
        assertSameElements(myFixture.lookupElementStrings!!, "greeting", "farewell")
    }
}
