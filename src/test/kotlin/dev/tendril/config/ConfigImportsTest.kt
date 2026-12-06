package dev.tendril.config

import dev.tendril.SpringTestCase
import dev.tendril.feign.FeignResolver
import org.jetbrains.yaml.psi.YAMLKeyValue

class ConfigImportsTest : SpringTestCase() {

    private fun filesOf(key: String) = ConfigNavigation.allConfigElements(project, key).map { it.containingFile.name }

    private fun value(key: String, profile: String? = null) =
        FeignResolver.substitute(project, "\${$key}", profile).first

    fun `test a classpath import joins the config model`() {
        yaml("application.yml", "spring:\n  config:\n    import: classpath:extra.yml\n")
        yaml("extra.yml", "app:\n  greeting: hi\n")
        assertEquals(listOf("extra.yml"), filesOf("app.greeting"))
        assertNull(ConfigProfiles.profileOf(ConfigNavigation.allConfigElements(project, "app.greeting").single()))
        assertEquals("hi", value("app.greeting"))
    }

    fun `test a key of an imported file is a config key for navigation and inspections`() {
        yaml("application.properties", "spring.config.import=classpath:extra.yml")
        val extra = yaml("extra.yml", "app:\n  greeting: hi\n")
        val kv = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(extra, YAMLKeyValue::class.java).last()
        assertEquals("app.greeting", ConfigNavigation.keyOf(kv.key!!))
        assertTrue(SpringFiles.isConfigFile(extra))
    }

    fun `test a file that nothing imports is not config`() {
        yaml("application.yml", "app:\n  greeting: hi\n")
        val other = yaml("other.yml", "app:\n  greeting: no\n")
        assertFalse(SpringFiles.isConfigFile(other))
        assertEquals(listOf("application.yml"), filesOf("app.greeting"))
    }

    fun `test an import in a profile file belongs to that profile`() {
        yaml("application.yml", "app:\n  mode: base\n")
        yaml("application-dev.yml", "spring.config.import: optional:file:config/dev-extra.yml\n")
        yaml("config/dev-extra.yml", "app:\n  mode: dev\n")
        val entry = ConfigNavigation.allConfigElements(project, "app.mode").single { it.containingFile.name == "dev-extra.yml" }
        assertEquals("dev", ConfigProfiles.profileOf(entry))
        assertEquals("dev", value("app.mode", "dev"))
        assertEquals("base", value("app.mode"))
    }

    fun `test an import in a profile document of a yml belongs to that profile`() {
        yaml(
            "application.yml",
            """
            app:
              mode: base
            ---
            spring:
              config:
                activate:
                  on-profile: prod
                import: classpath:prod-extra.yml
            """,
        )
        yaml("prod-extra.yml", "app:\n  mode: prod\n")
        assertEquals("prod", value("app.mode", "prod"))
        assertEquals("base", value("app.mode"))
    }

    fun `test profile variants of an imported file are read and give their profile`() {
        myFixture.addFileToProject("application.properties", "spring.config.import=extra.properties")
        myFixture.addFileToProject("extra.properties", "app.mode=base")
        myFixture.addFileToProject("extra-prod.properties", "app.mode=prod")
        assertEquals("prod", value("app.mode", "prod"))
        assertEquals("base", value("app.mode"))
        assertTrue("prod" in ConfigProfiles.knownProfiles(project))
    }

    fun `test imports of imported files are followed, lists and placeholders understood`() {
        yaml(
            "application.yml",
            """
            spring:
              config:
                import:
                  - classpath:first.yml
                  - optional:${'$'}{EXTRA_CONFIG}
                  - configserver:http://config
            """,
        )
        yaml("first.yml", "spring.config.import: classpath:second.yml\nfirst: 1\n")
        yaml("second.yml", "second: 2\n")
        assertEquals("2", value("second"))
        assertEquals(setOf("first.yml", "second.yml"), ConfigImports.of(project).files.keys.map { it.name }.toSet())
    }

    fun `test a config tree gives keys from file names`() {
        myFixture.addFileToProject("application.properties", "spring.config.import=optional:configtree:secrets/")
        myFixture.addFileToProject("secrets/db.password", "s3cret\n")
        myFixture.addFileToProject("secrets/mail/user", "me\n")
        assertEquals("s3cret", value("db.password"))
        assertEquals("me", value("mail.user"))
    }
}
