package dev.tendril.feign

import com.intellij.openapi.command.undo.UndoManager
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.psi.PsiFile
import com.intellij.testFramework.PsiTestUtil
import dev.tendril.SpringTestCase
import org.jetbrains.yaml.psi.YAMLFile

class GenerateClientUrlsTest : SpringTestCase() {
    private fun client(name: String, attributes: String): PsiFile = myFixture.addFileToProject(
        "app/$name.java",
        "package app;\n\nimport org.springframework.cloud.openfeign.FeignClient;\n\n@FeignClient($attributes)\npublic interface $name {\n}\n",
    )

    private fun plan() = ClientUrlPlanner.plan(project)

    private fun apply(address: String? = null): List<UrlOutcome> {
        val table = ClientUrlTable(plan().groups)
        address?.let { table.fillEmpty(it) }
        assertNull(table.problem(), table.problem())
        return ClientUrlWriter.apply(project, table.choices())!!
    }

    private fun annotation(file: PsiFile) = file.text.lines().first { it.startsWith("@FeignClient") }

    fun `test keys are made from the service name`() {
        assertEquals(
            "feign.client.domain.credit.cash-credit.url",
            ClientUrlKeys.ofName("DOMAIN.CREDİT.cash-credit"),
        )
        assertEquals("feign.client.cash-credit.url", ClientUrlKeys.ofName("Cash_Credit"))
        assertEquals("feign.client.isik.url", ClientUrlKeys.ofName("IŞık"))
        assertNull(ClientUrlKeys.ofName("..."))
        assertEquals("feign.client.cash-credit.url", ClientUrlKeys.sibling("\${feign.client.cash-credit.name}"))
        assertEquals("a.b.url", ClientUrlKeys.sibling("\${a.b.name:x}"))
        assertNull(ClientUrlKeys.sibling("\${feign.client.cash-credit}"))
        assertNull(ClientUrlKeys.sibling("cash-\${env.name}"))
        assertTrue(ClientUrlKeys.isReserved("feign.client.config.url"))
        assertFalse(ClientUrlKeys.isReserved("feign.client.configuration.url"))
    }

    fun `test clients of one name get one key and the config gets the address once`() {
        val a = client("AClient", "name = \"CREDIT.cash-credit\", contextId = \"a\"")
        val b = client("BClient", "\"CREDIT.cash-credit\"")
        val config = yaml("application.yml", "server:\n  port: 8080\n")
        val outcomes = apply("http://gateway/{service}")
        val url = "\${feign.client.credit.cash-credit.url}"
        assertEquals("@FeignClient(name = \"CREDIT.cash-credit\", contextId = \"a\", url = \"$url\")", annotation(a))
        assertEquals("@FeignClient(value = \"CREDIT.cash-credit\", url = \"$url\")", annotation(b))
        assertEquals(
            "server:\n  port: 8080\nfeign:\n  client:\n    credit:\n      cash-credit:\n        url: http://gateway/cash-credit",
            config.text.trimEnd(),
        )
        assertEquals(2, outcomes.single().clients.size)
        // a second run has nothing left to do
        assertEmpty(plan().groups)
        assertEquals(1, plan().done.size)
    }

    fun `test the url goes beside a name that the config holds, and a literal name joins it`() {
        val a = client("AClient", "name = \"\${feign.client.cash-credit.name}\"")
        val b = client("BClient", "name = \"CREDIT.cash-credit\"")
        val config = yaml(
            "application.yml",
            """
            feign:
              client:
                cash-credit:
                  name: CREDIT.cash-credit # the service
                  timeout: 5
                other:
                  name: x
            """,
        )
        apply("http://credit")
        assertTrue(annotation(a), "url = \"\${feign.client.cash-credit.url}\"" in annotation(a))
        assertTrue(annotation(b), "url = \"\${feign.client.cash-credit.url}\"" in annotation(b))
        assertTrue(config.text, "      name: CREDIT.cash-credit # the service\n      url: http://credit\n      timeout: 5\n    other:" in config.text)
    }

    fun `test a key that holds the name itself is not nested below`() {
        client("AClient", "name = \"\${feign.client.cash-credit}\"")
        yaml("application.yml", "feign:\n  client:\n    cash-credit: CREDIT.cash\n")
        assertEquals("feign.client.credit.cash.url", plan().groups.single().keys.single().key)
    }

    fun `test a scalar in the way leaves config and client alone`() {
        val a = client("AClient", "name = \"cash\"")
        val config = yaml("application.yml", "feign:\n  client:\n    cash: something\n")
        val before = a.text to config.text
        val outcome = apply("http://cash").single()
        assertNotNull(outcome.error)
        assertEquals(before, a.text to config.text)
        assertTrue("conflicts: 1" in ClientUrlReport.text(null, listOf(outcome), emptyList(), emptyList(), emptyList()))
    }

    fun `test an address that is in the config is kept`() {
        val a = client("AClient", "name = \"cash\"")
        val config = yaml("application.yml", "feign:\n  client:\n    CASH:\n      url: http://mine\n")
        val before = config.text
        apply()
        assertEquals(before, config.text)
        assertTrue("url = \"\${feign.client.cash.url}\"" in annotation(a))
    }

    fun `test the address is found under known keys, with its environment variable and per profile`() {
        client("AClient", "name = \"cash\"")
        val config = yaml(
            "application.yml",
            "spring:\n  profiles:\n    active: dev\nservices:\n  cash:\n    url: \${CASH_URL:http://cash}\n",
        )
        val dev = yaml("application-dev.yml", "services:\n  cash:\n    url: http://localhost:81\n")
        apply()
        assertTrue(config.text, "    cash:\n      url: \${CASH_URL:http://cash}" in config.text.substringAfter("feign:"))
        assertTrue(dev.text, "    cash:\n      url: http://localhost:81" in dev.text.substringAfter("feign:"))
    }

    fun `test a profile document in application yml gets its own address`() {
        client("AClient", "name = \"cash\"")
        val config = yaml(
            "application.yml",
            """
            services:
              cash:
                url: http://cash
            ---
            spring:
              config:
                activate:
                  on-profile: dev
            services:
              cash:
                url: http://dev
            """,
        )
        apply()
        val documents = (myFixture.psiManager.findFile(config.virtualFile) as YAMLFile).documents
        assertEquals(2, documents.size)
        assertTrue(config.text, "url: http://cash" in documents[0].text.substringAfter("feign:"))
        assertTrue(config.text, "url: http://dev" in documents[1].text.substringAfter("feign:"))
    }

    fun `test properties files`() {
        client("AClient", "name = \"\${feign.client.cash.name}\"")
        client("BClient", "name = \"other\"")
        val config = myFixture.addFileToProject("application.properties", "feign.client.cash.name=CASH\nserver.port=1\n#---\nspring.config.activate.on-profile=dev\n")
        apply("http://{name}")
        assertEquals(
            "feign.client.cash.name=CASH\nfeign.client.cash.url=http://CASH\nserver.port=1\nfeign.client.other.url=http://other\n" +
                "#---\nspring.config.activate.on-profile=dev\n",
            config.text,
        )
    }

    fun `test different urls of one name are a conflict and equal ones are shared`() {
        client("AClient", "name = \"x\", url = \"http://one\"")
        client("BClient", "name = \"x\", url = \"http://two\"")
        val c = client("CClient", "name = \"y\", url = \"http://y\"")
        val d = client("DClient", "name = \"y\"")
        val config = yaml("application.yml", "a: 1\n")
        val groups = plan().groups
        assertEquals(listOf("http://one", "http://two"), groups.single { it.name == "x" }.conflictingUrls)
        apply()
        assertEquals("@FeignClient(name = \"y\", url = \"\${feign.client.y.url}\")", annotation(c))
        assertEquals("@FeignClient(name = \"y\", url = \"\${feign.client.y.url}\")", annotation(d))
        assertTrue(config.text, "url: http://y" in config.text)
        assertFalse(config.text, "http://one" in config.text)
    }

    fun `test two names that give one key are a conflict`() {
        client("AClient", "name = \"cash_credit\"")
        client("BClient", "name = \"CASH-CREDIT\"")
        yaml("application.yml", "a: 1\n")
        assertTrue(plan().groups.all { it.blocked != null })
        assertEquals(2, plan().groups.size)
    }

    fun `test rows without a sure address are not selected`() {
        client("AClient", "name = \"cash\"")
        client("BClient", "name = \"ledger\"")
        yaml("application.yml", "docs:\n  ledger-page: http://wiki/ledger\n")
        val table = ClientUrlTable(plan().groups)
        assertTrue(table.rows.none { it.selected })
        table.setValueAt(true, 0, ClientUrlTable.SELECTED)
        assertFalse(table.rows[0].selected) // no address
        assertNotNull(table.problem())
        table.setValueAt("http://cash", 0, ClientUrlTable.ADDRESS)
        assertTrue(table.rows[0].selected)
        assertNull(table.problem())
    }

    fun `test a client without application config, or without a name, is blocked`() {
        client("AClient", "name = \"cash\"")
        assertNotNull(plan().groups.single().blocked)
        yaml("application.yml", "a: 1\n")
        client("BClient", "contextId = \"only\"")
        assertEquals("the client has no name", plan().groups.single { it.name != "cash" }.blocked)
    }

    fun `test Kotlin clients`() {
        val a = myFixture.addFileToProject(
            "app/K.kt",
            "package app\n\nimport org.springframework.cloud.openfeign.FeignClient\n\n@FeignClient(\"cash\")\ninterface K1\n\n" +
                "@FeignClient(\n    name = \"\\\${feign.client.k.name}\",\n)\ninterface K2\n\n@FeignClient(name = \"old\", url = \"http://old\")\ninterface K3\n",
        )
        yaml("application.yml", "feign:\n  client:\n    k:\n      name: K\n")
        apply("http://{name}")
        assertTrue(a.text, "@FeignClient(\"cash\", url = \"\\\${feign.client.cash.url}\")" in a.text)
        assertTrue(a.text, "url = \"\\\${feign.client.k.url}\"" in a.text)
        assertTrue(a.text, "@FeignClient(name = \"old\", url = \"\\\${feign.client.old.url}\")" in a.text)
        PsiTestUtil.checkErrorElements(a)
        assertEmpty(plan().groups)
    }

    fun `test one undo takes back code and config`() {
        val a = client("AClient", "name = \"cash\"")
        val config = yaml("application.yml", "a: 1\n")
        val before = a.text to config.text
        apply("http://cash")
        assertFalse(before == a.text to config.text)
        val old = TestDialogManager.setTestDialog(TestDialog.OK)
        try {
            assertTrue(UndoManager.getInstance(project).isUndoAvailable(null))
            UndoManager.getInstance(project).undo(null)
            com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        } finally {
            TestDialogManager.setTestDialog(old)
        }
        assertEquals(before, a.text to config.text)
    }

    fun `test the report is YAML, names what was done and hides credentials`() {
        client("AClient", "name = \"cash\", url = \"http://user:secret@cash\"")
        client("BClient", "name = \"x\", url = \"http://one\"")
        client("CClient", "name = \"x\", url = \"http://two\"")
        client("DClient", "name = \"none\"")
        yaml("application.yml", "a: 1\n")
        val groups = plan().groups
        val table = ClientUrlTable(groups)
        val outcomes = ClientUrlWriter.apply(project, table.choices())!!
        val text = ClientUrlReport.text(null, outcomes, table.skipped(), groups.filter { it.blocked != null }, emptyList())
        assertFalse(text, "secret" in text)
        assertTrue(text, "before: \"http://***@cash\"" in text)
        assertTrue(text, "property: \"feign.client.cash.url\"" in text)
        assertTrue(text, "urls: [\"http://one\", \"http://two\"]" in text)
        assertTrue(text, "changed-clients: 1" in text && "skipped: 1" in text)
        PsiTestUtil.checkErrorElements(myFixture.addFileToProject("report.yml", text))
    }

    fun `test the intention is offered on a client without a url only`() {
        myFixture.configureByText("A.java", "@org.springframework.cloud.openfeign.FeignClient(name = \"ca<caret>sh\") interface A {}")
        assertNotEmpty(myFixture.filterAvailableIntentions("Generate shared URL"))
        myFixture.configureByText("B.java", "@org.springframework.cloud.openfeign.FeignClient(name = \"ca<caret>sh\", url = \"http://x\") interface B {}")
        assertEmpty(myFixture.filterAvailableIntentions("Generate shared URL"))
        myFixture.configureByText("C.kt", "@org.springframework.cloud.openfeign.FeignClient(name = \"ca<caret>sh\")\ninterface C")
        assertNotEmpty(myFixture.filterAvailableIntentions("Generate shared URL"))
    }
}
