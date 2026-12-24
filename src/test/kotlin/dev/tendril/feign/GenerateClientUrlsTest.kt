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
        address?.let { table.fillDummies(it) }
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
        val url = "\${feign.client.credit.cash-credit.url:}"
        assertEquals("@FeignClient(name = \"CREDIT.cash-credit\", contextId = \"a\", url = \"$url\")", annotation(a))
        assertEquals("@FeignClient(value = \"CREDIT.cash-credit\", url = \"$url\")", annotation(b))
        assertEquals(
            "server:\n  port: 8080\nfeign:\n  client:\n    credit:\n      cash-credit:\n        url: http://gateway/cash-credit",
            config.text.trimEnd(),
        )
        assertEquals(2, outcomes.single().clients.size)
        // a second run has nothing left to do
        assertEmpty(plan().groups)
        assertEquals(2, plan().withUrl)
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
        assertTrue(annotation(a), "url = \"\${feign.client.cash-credit.url:}\"" in annotation(a))
        assertTrue(annotation(b), "url = \"\${feign.client.cash-credit.url:}\"" in annotation(b))
        assertTrue(config.text, "      name: CREDIT.cash-credit # the service\n      url: http://credit\n      timeout: 5\n    other:" in config.text)
    }

    fun `test a key that holds the name itself is not nested below`() {
        client("AClient", "name = \"\${feign.client.cash-credit}\"")
        yaml("application.yml", "feign:\n  client:\n    cash-credit: CREDIT.cash\n")
        assertEquals("feign.client.credit.cash.url", plan().groups.single().keys.single().key)
    }

    fun `test a scalar in the way puts the key on one line`() {
        val a = client("AClient", "name = \"cash\"")
        val config = yaml("application.yml", "feign:\n  client:\n    cash: something\nserver:\n  port: 1\n")
        assertNull(apply("http://cash").single().error)
        assertEquals("feign:\n  client:\n    cash: something\nserver:\n  port: 1\nfeign.client.cash.url: http://cash", config.text.trimEnd())
        assertTrue("url = \"\${feign.client.cash.url:}\"" in annotation(a))
    }

    fun `test a file that cannot take the key leaves config and client alone`() {
        val a = client("AClient", "name = \"cash\"")
        val config = yaml("application.yml", "{a: 1}\n")
        val before = a.text to config.text
        val outcome = apply().single()
        assertNotNull(outcome.error)
        assertEquals(before, a.text to config.text)
        assertTrue("conflicts: 1" in ClientUrlReport.text(null, listOf(outcome), emptyList(), emptyList(), 0))
    }

    fun `test an address that is in the config is kept`() {
        val a = client("AClient", "name = \"cash\"")
        val config = yaml("application.yml", "feign:\n  client:\n    CASH:\n      url: http://mine\n")
        val before = config.text
        apply()
        assertEquals(before, config.text)
        assertTrue("url = \"\${feign.client.cash.url:}\"" in annotation(a))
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

    fun `test clients with a url are left alone and do not get in the way`() {
        val a = client("AClient", "name = \"x\", url = \"http://one\"")
        val b = client("BClient", "name = \"x\", url = \"http://two\"")
        val c = client("CClient", "name = \"x\"")
        val d = client("DClient", "name = \"y\", url = \"http://y\"")
        val e = client("EClient", "name = \"y\"")
        val before = listOf(a, b, d).map { it.text }
        val config = yaml("application.yml", "a: 1\n")
        apply()
        assertEquals(before, listOf(a, b, d).map { it.text })
        assertEquals("@FeignClient(name = \"x\", url = \"\${feign.client.x.url:}\")", annotation(c))
        assertEquals("@FeignClient(name = \"y\", url = \"\${feign.client.y.url:}\")", annotation(e))
        assertTrue(config.text, "url: http://replace-with-original-url/x" in config.text)
        assertTrue(config.text, "url: http://y" in config.text)
    }

    fun `test two names that give one key share it`() {
        client("AClient", "name = \"cash_credit\"")
        client("BClient", "name = \"CASH-CREDIT\"")
        yaml("application.yml", "a: 1\n")
        val group = plan().groups.single()
        assertNull(group.blocked)
        assertEquals(2, group.clients.size)
    }

    fun `test an unknown or guessed address becomes a dummy and is selected`() {
        client("AClient", "name = \"CREDIT.cash\"")
        client("BClient", "name = \"ledger\"")
        val config = yaml("application.yml", "docs:\n  ledger-page: http://wiki/ledger\n")
        val table = ClientUrlTable(plan().groups)
        assertTrue(table.rows.all { it.selected && it.isDummy })
        table.setValueAt("http://real", 1, ClientUrlTable.ADDRESS)
        assertFalse(table.rows[1].isDummy)
        table.fillDummies("http://gw/{service}")
        assertEquals(listOf("http://gw/cash", "http://real"), table.rows.map { it.address })
        assertTrue(apply().all { it.isDummy })
        assertTrue(config.text, "url: http://replace-with-original-url/cash" in config.text)
        assertTrue(config.text, "url: http://replace-with-original-url/ledger" in config.text)
    }

    fun `test a name that is not in the config files, or reserved, still gives a key`() {
        val a = client("AClient", "name = \"\${services.cash}\"")
        val b = client("BClient", "name = \"config\"")
        yaml("application.yml", "a: 1\n")
        apply()
        assertTrue(annotation(a), "url = \"\${feign.client.services.cash.url:}\"" in annotation(a))
        assertTrue(annotation(b), "url = \"\${feign.client.config-service.url:}\"" in annotation(b))
    }

    fun `test without a default config every profile gets the key`() {
        client("AClient", "name = \"cash\"")
        val dev = yaml("application-dev.yml", "services:\n  cash:\n    url: http://dev\n")
        val prod = yaml("application-prod.yml", "a: 1\n")
        apply()
        assertTrue(dev.text, "url: http://dev" in dev.text.substringAfter("feign:", ""))
        assertTrue(prod.text, "url: http://replace-with-original-url/cash" in prod.text)
    }

    fun `test bootstrap is used when there is no application file`() {
        client("AClient", "name = \"cash\"")
        val config = yaml("bootstrap.yml", "a: 1\n")
        apply()
        assertTrue(config.text, "url: http://replace-with-original-url/cash" in config.text)
    }

    fun `test a client without any config is offered but not selected, one without a name is blocked`() {
        val a = client("AClient", "name = \"cash\"")
        client("BClient", "contextId = \"only\"")
        val table = ClientUrlTable(plan().groups)
        assertEquals("the client has no name", table.rows.single { it.group.name != "cash" }.group.blocked)
        assertTrue(table.rows.none { it.selected })
        table.setValueAt(true, 0, ClientUrlTable.SELECTED)
        ClientUrlWriter.apply(project, table.choices())
        assertTrue(annotation(a), "url = \"\${feign.client.cash.url:}\"" in annotation(a))
    }

    fun `test the generated url falls back to the name where the key is missing`() {
        val a = client("AClient", "name = \"cash\"")
        val config = yaml("application.yml", "a: 1\n")
        apply("http://gateway/cash")
        assertTrue("url = \"\${feign.client.cash.url:}\"" in annotation(a))
        fun resolution() = FeignResolver.resolveIn(project, FeignScanner.cached(project).single(), emptyList()).resolution
        assertEquals("http://gateway/cash", resolution().url)
        myFixture.saveText(config.virtualFile, "a: 1\n")
        com.intellij.psi.PsiDocumentManager.getInstance(project).commitAllDocuments()
        assertNull(resolution().url)
        assertEmpty(resolution().unresolved)
    }

    fun `test Kotlin clients`() {
        val a = myFixture.addFileToProject(
            "app/K.kt",
            "package app\n\nimport org.springframework.cloud.openfeign.FeignClient\n\n@FeignClient(\"cash\")\ninterface K1\n\n" +
                "@FeignClient(\n    name = \"\\\${feign.client.k.name}\",\n)\ninterface K2\n\n@FeignClient(name = \"old\", url = \"http://old\")\ninterface K3\n",
        )
        yaml("application.yml", "feign:\n  client:\n    k:\n      name: K\n")
        apply("http://{name}")
        assertTrue(a.text, "@FeignClient(\"cash\", url = \"\\\${feign.client.cash.url:}\")" in a.text)
        assertTrue(a.text, "url = \"\\\${feign.client.k.url:}\"" in a.text)
        assertTrue(a.text, "@FeignClient(name = \"old\", url = \"http://old\")" in a.text)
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
        client("AClient", "name = \"cash\"")
        client("BClient", "name = \"cash\", url = \"http://user:secret@cash\"")
        client("CClient", "contextId = \"x\"")
        client("DClient", "name = \"none\"")
        yaml("application.yml", "a: 1\n")
        val plan = plan()
        val table = ClientUrlTable(plan.groups)
        table.setValueAt(false, table.rows.indexOfFirst { it.group.name == "none" }, ClientUrlTable.SELECTED)
        val outcomes = ClientUrlWriter.apply(project, table.choices())!!
        val text = ClientUrlReport.text(null, outcomes, table.skipped(), plan.groups.filter { it.blocked != null }, plan.withUrl)
        assertFalse(text, "secret" in text)
        assertTrue(text, "address: \"http://***@cash\"" in text)
        assertTrue(text, "property: \"feign.client.cash.url\"" in text)
        assertTrue(text, "reason: \"the client has no name\"" in text)
        assertTrue(text, "changed-clients: 1" in text && "skipped: 1" in text && "clients-with-url: 1" in text)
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
