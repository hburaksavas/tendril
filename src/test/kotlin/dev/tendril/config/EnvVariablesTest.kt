package dev.tendril.config

import dev.tendril.SpringTestCase
import dev.tendril.hints.ValueHints
import org.jetbrains.yaml.psi.YAMLKeyValue

class EnvVariablesTest : SpringTestCase() {

    fun `test key and environment variable names follow relaxed binding`() {
        assertEquals("SPRING_DATASOURCE_URL", EnvNames.envNameOf("spring.datasource.url"))
        assertEquals("MY_LIST_0_FIRSTNAME", EnvNames.envNameOf("my.list[0].first-name"))
        assertEquals(EnvNames.flatKey("my.list[0].first-name"), EnvNames.flatEnv("MY_LIST_0_FIRSTNAME"))
        assertEquals(EnvNames.flatKey("server.port"), EnvNames.flatEnv("SERVER_PORT"))
        assertTrue(EnvNames.looksLikeProperty("SERVER_PORT"))
        assertFalse(EnvNames.looksLikeProperty("PATH"))
        assertFalse(EnvNames.looksLikeProperty("server_port"))
    }

    fun `test the value hint names the environment variable and where it is set`() {
        assertEquals("env SERVER_PORT", ValueHints.envOverride("\${server.port}") { null })
        assertEquals("env SERVER_PORT set in compose.yaml", ValueHints.envOverride("\${server.port:8080}") { "compose.yaml" })
        assertNull(ValueHints.envOverride("\${HOME}") { null })
        assertNull(ValueHints.envOverride("\${a.b}-\${c.d}") { null })
        assertNull(ValueHints.envOverride("#{'\${a.b}'}") { null })
    }

    private fun appConfig() = yaml(
        "application.yml",
        """
        spring:
          datasource:
            url: jdbc:h2:mem:x
        app:
          greeting: hi
        """,
    )

    fun `test compose, kubernetes and list forms are found`() {
        appConfig()
        val compose = yaml(
            "docker-compose.yml",
            """
            services:
              app:
                environment:
                  SPRING_DATASOURCE_URL: jdbc:postgresql://db/app
              worker:
                environment:
                  - APP_GREETING=hello
                  - JAVA_OPTS
            """,
        )
        val k8s = yaml(
            "k8s/deployment.yaml",
            """
            apiVersion: apps/v1
            kind: Deployment
            spec:
              template:
                spec:
                  containers:
                    - name: app
                      env:
                        - name: SERVER_PORT
                          value: "8081"
                        - name: APP_GREETING
                          valueFrom:
                            configMapKeyRef: { name: cfg, key: greeting }
            """,
        )
        assertEquals(listOf("SPRING_DATASOURCE_URL", "APP_GREETING", "JAVA_OPTS"), DeploymentEnv.entries(compose).map { it.name })
        assertEquals(listOf("SERVER_PORT", "APP_GREETING"), DeploymentEnv.entries(k8s).map { it.name })
        assertEquals(listOf("docker-compose.yml", "deployment.yaml"), DeploymentEnv.byName(project)["APP_GREETING"]!!.map { it.file.name })
    }

    fun `test a yml that is no deployment file has no variables`() {
        val other = yaml("data.yml", "environment:\n  SPRING_X: 1\n")
        assertEmpty(DeploymentEnv.entries(other))
    }

    fun `test a variable leads to the configuration key it sets`() {
        appConfig()
        assertEquals(listOf("spring.datasource.url"), EnvKeys.keysOf(project, "SPRING_DATASOURCE_URL"))
        val targets = EnvKeys.targets(project, "APP_GREETING")
        assertEquals(listOf("app.greeting"), targets.map { ConfigNavigation.yamlPath(it as YAMLKeyValue) })

        val compose = yaml("compose.yaml", "services:\n  app:\n    environment:\n      APP_GREETING: x\n")
        val entry = DeploymentEnv.entries(compose).single()
        val handler = EnvVariableGotoDeclarationHandler()
        val leaf = compose.findElementAt(entry.element.textRange.startOffset + 2)
        assertEquals(targets, handler.getGotoDeclarationTargets(leaf, 0, null)!!.toList())
    }

    fun `test a misspelled variable is reported with a fix, others are left alone`() {
        appConfig()
        myFixture.enableInspections(UnknownEnvVariableInspection())
        myFixture.configureByText(
            "docker-compose.yml",
            """
            services:
              app:
                environment:
                  SPRING_DATASOURCE_URL: jdbc:postgresql://db/app
                  <weak_warning descr="Environment variable 'APP_GRETING' sets no Spring Boot configuration key (did you mean APP_GREETING?)">APP_GR<caret>ETING</weak_warning>: hello
                  JAVA_OPTS: -Xmx1g
                  POSTGRES_PASSWORD: secret
            """.trimIndent(),
        )
        myFixture.checkHighlighting()
        myFixture.launchAction(myFixture.findSingleIntention("Rename to APP_GREETING"))
        assertTrue("APP_GREETING: hello" in myFixture.editor.document.text)
    }

    fun `test a misspelled variable in a kubernetes env list is renamed in place`() {
        appConfig()
        myFixture.enableInspections(UnknownEnvVariableInspection())
        myFixture.configureByText(
            "deployment.yaml",
            """
            apiVersion: v1
            kind: Pod
            spec:
              containers:
                - name: app
                  env:
                    - name: <weak_warning descr="Environment variable 'SPRING_DATASOURCE_ULR' sets no Spring Boot configuration key (did you mean SPRING_DATASOURCE_URL?)">SPRING_<caret>DATASOURCE_ULR</weak_warning>
                      value: jdbc:x
            """.trimIndent(),
        )
        myFixture.checkHighlighting()
        myFixture.launchAction(myFixture.findSingleIntention("Rename to SPRING_DATASOURCE_URL"))
        assertTrue("- name: SPRING_DATASOURCE_URL" in myFixture.editor.document.text)
    }
}
