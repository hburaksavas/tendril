package dev.tendril.appdata

import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.SearchTextField
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpServer
import dev.tendril.SpringTestCase
import dev.tendril.jpa.QuerySupportTest
import dev.tendril.recordings.RecordingStore
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

class AppDataTest : SpringTestCase() {

    private var server: HttpServer? = null

    override fun tearDown() {
        try {
            server?.stop(0)
            RecordingStore.getInstance(project).controlPort = 0
            RecordingStore.getInstance(project).lastContact = 0
            TestDialogManager.setTestDialog(TestDialog.DEFAULT)
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    /** A stand-in for the recorder in the application: answers [answer] and keeps the forms it got. */
    private fun fakeApplication(answer: (String, Map<String, String>) -> Pair<Int, String>): MutableList<Pair<String, Map<String, String>>> {
        val calls = java.util.Collections.synchronizedList(mutableListOf<Pair<String, Map<String, String>>>())
        val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.createContext("/") { exchange ->
            val form = String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8).split('&').filter { '=' in it }
                .associate { URLDecoder.decode(it.substringBefore('='), StandardCharsets.UTF_8) to URLDecoder.decode(it.substringAfter('='), StandardCharsets.UTF_8) }
            calls += exchange.requestURI.path to form
            val (status, body) = answer(exchange.requestURI.path, form)
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.write(bytes)
            exchange.close()
        }
        http.start()
        server = http
        RecordingStore.getInstance(project).touch(http.address.port)
        return calls
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 10_000
        while (!condition() && System.currentTimeMillis() < until) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(20)
        }
        assertTrue("timed out", condition())
    }

    fun `test parameters are found outside quotes and comments`() {
        assertEquals(listOf("id", "1", "name"), QueryParameters.of("select ':no', a::text from t where id = :id and x = ? -- :c\n and n = :name and i = :id"))
        assertEquals(listOf("2", "1"), QueryParameters.of("select u from User u where u.a = ?2 and u.b = ?1"))
        assertEquals(":id", QueryParameters.label("id"))
        assertEquals("?1", QueryParameters.label("1"))
        assertTrue(QueryParameters.isWrite("/* x */ DELETE FROM t"))
        assertFalse(QueryParameters.isWrite("(select 1)"))
        assertFalse(QueryParameters.isWrite("with x as (select 1) select * from x"))
    }

    fun `test the answers of the application are read`() {
        val table = AppDataJson.table("""{"columns":["NAME","LEVEL"],"rows":[["Ada","3"],["Bo",null]],"truncated":true,"millis":8}""")
        assertEquals(listOf(listOf("Ada", "3"), listOf("Bo", null)), table.rows)
        assertEquals("First 2 rows in 8 ms (more not shown)", table.summary())
        assertEquals("1 row changed in 3 ms", AppDataJson.table("""{"updateCount":1,"millis":3}""").summary())

        val schema = AppDataJson.schema("""{"dataSources":["dataSource"],"product":"H2 2.3","tables":[["PUBLIC","CUSTOMER","BASE TABLE"],["PUBLIC","V","VIEW"]]}""")
        assertEquals(listOf("CUSTOMER", "V"), schema.tables.map { it.name })
        assertTrue(schema.tables[1].isView)

        val (keys, truncated) = AppDataJson.keys("""{"keys":[["session:1","string","30"],["cart","hash","-1"]],"truncated":false}""")
        assertEquals(listOf(RedisKey("session:1", "string", 30), RedisKey("cart", "hash", -1)), keys)
        assertFalse(truncated)

        val hash = AppDataJson.value("""{"key":"cart","type":"hash","ttl":-1,"columns":["field","value"],"rows":[["a","1"]],"size":1,"editable":true}""")
        assertEquals("hash", hash.type)
        assertEquals(listOf(listOf("a", "1")), hash.table!!.rows)
        val binary = AppDataJson.value("""{"key":"k","type":"string","ttl":5,"value":"User(id=1)","editable":false,"decodedBy":"JdkSerializationRedisSerializer"}""")
        assertNull(binary.table)
        assertFalse(binary.editable)
    }

    fun `test a query method is opened as JPQL or native SQL`() {
        QuerySupportTest.addJpaStubs { myFixture.addClass(it) }
        myFixture.addClass("package app; @jakarta.persistence.Entity(name = \"Person\") public class User { @jakarta.persistence.Id Long id; String email; }")
        myFixture.configureByText(
            "UserRepository.java",
            """
            package app;
            import org.springframework.data.jpa.repository.*;
            public interface UserRepository extends JpaRepository<User, Long> {
                @Query("select u from #{#entityName} u where u.email = :email")
                User byEmail(String em<caret>ail);
                @Query(value = "select * from users where id = ?1", nativeQuery = true)
                User raw(Long id);
                User plain(Long id);
            }
            """.trimIndent(),
        )
        val text = myFixture.file.text
        assertEquals(RunnableQuery("select u from Person u where u.email = :email", false), RunnableQueries.at(myFixture.file, myFixture.caretOffset))
        assertEquals(RunnableQuery("select * from users where id = ?1", true), RunnableQueries.at(myFixture.file, text.indexOf("nativeQuery")))
        assertNull(RunnableQueries.at(myFixture.file, text.indexOf("plain")))
    }

    private fun addQueryApiStubs() {
        QuerySupportTest.addJpaStubs { myFixture.addClass(it) }
        myFixture.addClass("package jakarta.persistence; public interface EntityManager { Object createQuery(String q); <T> Object createQuery(String q, Class<T> c); Object createNativeQuery(String q); }")
        myFixture.addClass("package jakarta.persistence; public @interface NamedQuery { String name(); String query(); }")
        myFixture.addClass("package jakarta.persistence; public @interface NamedNativeQuery { String name(); String query(); }")
        myFixture.addClass("package org.springframework.jdbc.core; public interface JdbcOperations { java.util.List<?> queryForList(String sql, Object... args); int update(String sql, Object... args); }")
        myFixture.addClass("package org.springframework.jdbc.core; public class JdbcTemplate implements JdbcOperations { public java.util.List<?> queryForList(String sql, Object... args) { return null; } public int update(String sql, Object... args) { return 0; } }")
        myFixture.addClass("package org.springframework.jdbc.core.simple; public interface JdbcClient { Object sql(String sql); }")
    }

    fun `test queries written in the code are found, with a gutter icon on each`() {
        addQueryApiStubs()
        myFixture.configureByText(
            "Dao.java",
            """
            package app;
            import jakarta.persistence.*;
            @NamedQuery(name = "byLevel", query = "select c from Customer c where c.level = :level")
            @NamedNativeQuery(name = "raw", query = "select * from customer")
            public class Dao {
                static final String TABLE = "customer";
                EntityManager em;
                org.springframework.jdbc.core.JdbcTemplate jdbc;
                org.springframework.jdbc.core.simple.JdbcClient client;
                void run(String dynamic) {
                    em.createQuery("select c from Customer c", Object.class);
                    em.createNativeQuery("select * from " + TABLE + " where id = ?1");
                    jdbc.queryForList("select name from customer where level > ?", 2);
                    client.sql("update customer set level = :level");
                    em.createQuery(dynamic);
                    java.util.List.of("not a query");
                }
            }
            """.trimIndent(),
        )
        val text = myFixture.file.text
        fun at(snippet: String) = RunnableQueries.at(myFixture.file, text.indexOf(snippet) + 1)
        assertEquals(RunnableQuery("select c from Customer c where c.level = :level", false), at("byLevel"))
        assertEquals(RunnableQuery("select * from customer", true), at("\"raw\""))
        assertEquals(RunnableQuery("select c from Customer c", false), at("Customer c\", Object"))
        assertEquals(RunnableQuery("select * from customer where id = ?1", true), at("createNativeQuery"))
        assertEquals(RunnableQuery("select name from customer where level > ?", true), at("queryForList"))
        assertEquals(RunnableQuery("update customer set level = :level", true), at("update customer"))
        assertNull(at("dynamic);"))
        assertNull(at("not a query"))

        myFixture.doHighlighting()
        val runs = myFixture.findAllGutters().filter { it.tooltipText == "Run query in the application" }
        assertEquals(6, runs.size)
    }

    fun `test results are copied as CSV, TSV, JSON and INSERT statements`() {
        val columns = listOf("id", "name", "note")
        val rows = listOf(listOf("1", "Ada", "says \"hi\", twice"), listOf("2", "O'Brien", null))
        assertEquals("id,name,note\r\n1,Ada,\"says \"\"hi\"\", twice\"\r\n2,O'Brien,", ResultExport.csv(columns, rows))
        assertEquals("1\tAda\tsays \"hi\", twice\n2\tO'Brien\t", ResultExport.tsv(null, rows))
        assertEquals(
            "INSERT INTO customer (id, name, note) VALUES (1, 'Ada', 'says \"hi\", twice');\nINSERT INTO customer (id, name, note) VALUES (2, 'O''Brien', NULL);",
            ResultExport.inserts("customer", columns, rows),
        )
        val json = ResultExport.json(columns, rows)
        assertTrue(json, json.contains("\"id\": 1,") && json.contains("\"note\": null"))

        assertEquals("customer", ResultExport.tableOf("select * from customer where id = 1"))
        assertEquals("PUBLIC.CUSTOMER", ResultExport.tableOf("SELECT id, name FROM PUBLIC.CUSTOMER c ORDER BY id"))
        assertNull(ResultExport.tableOf("select * from a join b on a.id = b.a_id"))
        assertNull(ResultExport.tableOf("select * from a, b"))

        assertEquals("{\n  \"a\": 1,\n  \"b\": [\n    true\n  ]\n}", ResultExport.prettyJson("{\"a\":1,\"b\":[true]}"))
        assertNull(ResultExport.prettyJson("plain text"))
        assertEquals("{\"a\":1,\"b\":[true]}", ResultExport.compactJson("{\n  \"a\": 1,\n  \"b\": [true]\n}"))
    }

    fun `test the grid sorts numbers as numbers, filters and copies the selection`() {
        val grid = ResultGrid()
        grid.show(ResultTable(listOf("id", "name"), listOf(listOf("10", "Ada"), listOf("9", "Bo"), listOf(null, "Cy"))))
        grid.rowSorter.toggleSortOrder(0)
        assertEquals(listOf(null, "9", "10"), (0 until grid.rowCount).map { grid.getValueAt(it, 0) })

        grid.filter("bo")
        assertEquals(listOf(listOf("9", "Bo")), grid.shownRows())
        grid.filter("")
        assertEquals(3, grid.rowCount)

        grid.setRowSelectionInterval(1, 2)
        grid.setColumnSelectionInterval(0, 1)
        assertEquals("9\tBo\n10\tAda", grid.selectionText())
        assertEquals(listOf(listOf("9", "Bo"), listOf("10", "Ada")), grid.chosenRows())
        grid.clearSelection()
        assertEquals(3, grid.chosenRows().size)
    }

    fun `test statements are written for a table`() {
        val columns = listOf(
            ColumnInfo("ID", "bigint", false, true, null),
            ColumnInfo("FULL NAME", "varchar", true, false, null),
        )
        assertEquals("select ID,\n       FULL NAME\nfrom PUBLIC.T\nwhere ID = :id", Statements.select("PUBLIC.T", columns))
        assertEquals("insert into T (ID, FULL NAME)\nvalues (:id, :full_name)", Statements.insert("T", columns))
        assertEquals("update T\nset FULL NAME = :full_name\nwhere ID = :id", Statements.update("T", columns))
    }

    fun `test Load More runs the query again with more rows`() {
        val calls = fakeApplication { _, form ->
            200 to if (form["maxRows"] == "500") """{"columns":["id"],"rows":[["1"]],"truncated":true,"millis":2}"""
            else """{"columns":["id"],"rows":[["1"],["2"]],"truncated":false,"millis":3}"""
        }
        val console = QueryConsole(project, QueryKind.SQL)
        Disposer.register(testRootDisposable, console)
        console.load("select id from customer")
        waitFor { console.statusText.startsWith("First 1 rows") }
        assertTrue(console.statusText, console.statusText.endsWith("Load More Rows shows up to 2000"))
        assertEquals("customer", console.grid.insertTable())

        console.loadMore()
        waitFor { console.statusText == "2 rows in 3 ms" }
        assertEquals(listOf("500", "2000"), calls.map { it.second["maxRows"] })
        console.loadMore() // nothing more to load
        assertEquals(2, calls.size)
    }

    fun `test the console sends the statement and its parameters and shows the rows`() {
        val calls = fakeApplication { _, _ -> 200 to """{"columns":["email"],"rows":[["a@b.c"]],"truncated":false,"millis":4}""" }
        val console = QueryConsole(project, QueryKind.JPQL)
        Disposer.register(testRootDisposable, console)

        console.load("select u.email from User u where u.id = :id")
        assertTrue(console.statusText.startsWith("Fill in :id"))
        assertEmpty(calls)

        console.load("select u.email from User u")
        waitFor { console.statusText == "1 row in 4 ms" }
        assertEquals("/jpql" to mapOf("jpql" to "select u.email from User u", "write" to "false", "maxRows" to "500"), calls.single())
        assertEquals("a@b.c", console.grid.getValueAt(0, 0))
    }

    fun `test a write needs Allow Writes and a confirmation`() {
        val calls = fakeApplication { _, _ -> 200 to """{"updateCount":2,"millis":1}""" }
        val console = QueryConsole(project, QueryKind.SQL)
        Disposer.register(testRootDisposable, console)

        console.load("delete from customer where level = 0")
        assertEquals("Read-only: turn on Allow Writes to run DELETE", console.statusText)

        console.allowWrites = true
        TestDialogManager.setTestDialog(TestDialog.NO)
        console.run()
        assertEmpty(calls)

        TestDialogManager.setTestDialog(TestDialog.OK)
        console.run()
        waitFor { console.statusText == "2 rows changed in 1 ms" }
        assertEquals("true", calls.single().second["write"])
    }

    fun `test an error of the application is shown`() {
        fakeApplication { _, _ -> 500 to "The application has no JPA EntityManagerFactory" }
        val console = QueryConsole(project, QueryKind.JPQL)
        Disposer.register(testRootDisposable, console)
        console.load("select 1")
        waitFor { console.statusText == "The application has no JPA EntityManagerFactory" }
    }

    fun `test without the application the console says so`() {
        val console = QueryConsole(project, QueryKind.SQL)
        Disposer.register(testRootDisposable, console)
        console.load("select 1")
        waitFor { console.statusText.startsWith("The application is not connected") }
    }

    fun `test redis discards a pending read after clearing selection`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val calls = fakeApplication { _, form ->
            if (form["op"] == "scan") 200 to """{"keys":[["cart","string","-1"]],"truncated":false}"""
            else {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                200 to """{"key":"cart","type":"string","ttl":-1,"value":"old","editable":true}"""
            }
        }
        val panel = RedisPanel(project)
        Disposer.register(testRootDisposable, panel)
        panel.scan()
        waitFor { panel.keys.rowCount == 1 }
        panel.keys.setRowSelectionInterval(0, 0)
        waitFor { calls.size == 2 }
        panel.keys.clearSelection()
        release.countDown()
        panel.scan()
        waitFor { calls.size == 3 && !panel.keys.isRowSelected(0) }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals("Select a key", panel.title.text)
    }

    fun `test the schema and redis tabs read from the application`() {
        val calls = fakeApplication { path, form ->
            200 to when {
                path == "/schema" -> """{"dataSources":["dataSource"],"product":"H2 2.3","tables":[["PUBLIC","CUSTOMER","BASE TABLE"]]}"""
                form["op"] == "scan" -> """{"keys":[["cart:1","hash","-1"]],"truncated":false}"""
                else -> """{"key":"cart:1","type":"hash","ttl":-1,"columns":["field","value"],"rows":[["apples","3"]],"size":1,"editable":true}"""
            }
        }
        val sql = SqlPanel(project)
        Disposer.register(testRootDisposable, sql)
        sql.refresh()
        waitFor { sql.statusText == "1 tables · H2 2.3" }
        assertEquals("PUBLIC.CUSTOMER", sql.root.getChildAt(0).toString())

        val redis = RedisPanel(project)
        Disposer.register(testRootDisposable, redis)
        redis.scan()
        waitFor { redis.keys.rowCount == 1 }
        redis.keys.setRowSelectionInterval(0, 0)
        waitFor { redis.title.text.startsWith("cart:1 · hash") }
        assertEquals("3", redis.members.getValueAt(0, 1))
        assertEquals(mapOf("op" to "get", "key" to "cart:1"), calls.last().second)
    }

    fun `test a table shows its columns with keys, and its context actions write statements`() {
        fakeApplication { _, form ->
            200 to if (form["table"].isNullOrEmpty()) """{"dataSources":["dataSource"],"product":"H2","tables":[["PUBLIC","CUSTOMER","BASE TABLE"],["PUBLIC","ORDERS","BASE TABLE"]]}"""
            else """{"columns":[["ID","BIGINT(64)","not null","primary key",""],["REFERRER_ID","BIGINT(64)","null","","CUSTOMER.ID"]],"indexes":[["PK_C","ID","unique"]]}"""
        }
        val sql = SqlPanel(project)
        Disposer.register(testRootDisposable, sql)
        sql.refresh()
        waitFor { sql.root.childCount == 2 }
        val customer = sql.root.getChildAt(0) as SqlPanel.TableNode
        var details: TableDetails? = null
        sql.load(customer) { details = it }
        waitFor { details != null }
        assertEquals(ColumnInfo("REFERRER_ID", "BIGINT(64)", true, false, "CUSTOMER.ID"), details!!.columns[1])
        assertEquals(listOf("ID", "REFERRER_ID", "PK_C"), (0 until customer.childCount).map { customer.getChildAt(it).toString() })
        assertTrue(customer.getChildAt(2) is SqlPanel.IndexNode)

        sql.console.edit(Statements.insert(customer.qualifiedName, details!!.columns))
        assertEquals("insert into PUBLIC.CUSTOMER (ID, REFERRER_ID)\nvalues (:id, :referrer_id)", sql.console.editorText)
        assertEquals("Fill in :id, :referrer_id and press Run", sql.console.statusText)
    }

    fun `test redis keys matching a pattern are counted, confirmed and deleted`() {
        val calls = fakeApplication { _, form ->
            200 to when (form["op"]) {
                "count" -> """{"count":3,"capped":false}"""
                "delpattern" -> """{"deleted":3,"capped":false}"""
                else -> """{"keys":[],"truncated":false,"total":7}"""
            }
        }
        val redis = RedisPanel(project)
        Disposer.register(testRootDisposable, redis)
        redis.deleteMatching()
        assertTrue(redis.statusText.startsWith("Type a pattern narrower"))
        assertEmpty(calls)

        UIUtil.findComponentOfType(redis, SearchTextField::class.java)!!.text = "session:*"
        TestDialogManager.setTestDialog(TestDialog.NO)
        redis.deleteMatching()
        waitFor { redis.statusText == "Nothing deleted" }
        assertEquals(listOf("count"), calls.map { it.second["op"] })

        TestDialogManager.setTestDialog(TestDialog.OK)
        redis.deleteMatching()
        waitFor { calls.any { it.second["op"] == "delpattern" } }
        assertEquals("session:*", calls.first { it.second["op"] == "delpattern" }.second["pattern"])
        waitFor { redis.statusText == "Deleted 3 keys · 0 keys of 7 in the database" }
    }

    fun `test with two applications running, each call goes to the right one`() {
        val paths = java.util.Collections.synchronizedList(mutableListOf<String>())
        fun app(name: String): HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                paths += "$name ${exchange.requestURI.path}"
                val bytes = """{"columns":["n"],"rows":[["$name"]],"truncated":false,"millis":1}""".toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.write(bytes)
                exchange.close()
            }
            start()
        }
        val orders = app("orders")
        val billing = app("billing")
        try {
            val store = RecordingStore.getInstance(project)
            store.hello("o", "orders", orders.address.port, 8081, 1, null)
            store.hello("b", "billing", billing.address.port, 8082, 2, null)
            store.selectedApp = "o"

            // App Data follows the chosen application
            assertEquals("orders", AppDataClient.sql(project, "select 1", emptyMap(), false, null, 5).getOrThrow().rows.single().single())
            store.selectedApp = "b"
            assertEquals("billing", AppDataClient.sql(project, "select 1", emptyMap(), false, null, 5).getOrThrow().rows.single().single())

            // a message is republished through the application that received it, whichever is chosen
            val message = dev.tendril.recordings.Recording.fromJson(com.google.gson.JsonParser.parseString(
                """{"kind":"message","app":"o","transport":"kafka","destination":"orders","body":"{}","replayable":true}""",
            ).asJsonObject)!!
            dev.tendril.recordings.RecorderServer.getInstance().republish(project, message).getOrThrow()
            assertEquals(listOf("orders /sql", "billing /sql", "orders /replay"), paths.toList())
        } finally {
            orders.stop(0)
            billing.stop(0)
            RecordingStore.getInstance(project).selectedApp = null
        }
    }

    fun `test a JSON string is shown indented and saved back on one line`() {
        val calls = fakeApplication { _, form ->
            200 to when (form["op"]) {
                "scan" -> """{"keys":[["user:1","string","-1"]],"truncated":false,"total":1}"""
                "set" -> """{"result":"saved"}"""
                else -> """{"key":"user:1","type":"string","ttl":-1,"memory":72,"value":"{\"id\":1,\"tags\":[\"a\"]}","editable":true}"""
            }
        }
        val redis = RedisPanel(project)
        Disposer.register(testRootDisposable, redis)
        redis.scan()
        waitFor { redis.keys.rowCount == 1 }
        redis.keys.setRowSelectionInterval(0, 0)
        waitFor { redis.title.text.startsWith("user:1") }
        assertEquals("user:1 · string · no expiry · 72 B", redis.title.text)
        assertEquals("{\n  \"id\": 1,\n  \"tags\": [\n    \"a\"\n  ]\n}", redis.shownText)

        redis.save()
        waitFor { calls.any { it.second["op"] == "set" } }
        assertEquals("{\"id\":1,\"tags\":[\"a\"]}", calls.first { it.second["op"] == "set" }.second["value"])
    }

    /** Not a check: pictures of the tabs with data, in build/ui-preview. */
    fun `test preview`() {
        fakeApplication { path, form ->
            200 to when {
                path == "/schema" && form["table"].isNullOrEmpty() -> """{"dataSources":["dataSource"],"product":"PostgreSQL 16.4","tables":[["public","customer","TABLE"],["public","orders","TABLE"],["public","order_line","TABLE"]]}"""
                path == "/schema" -> """{"columns":[["id","int8(19)","not null","primary key"],["email","varchar(255)","not null",""]],"indexes":[["customer_email_key","email","unique"]]}"""
                path == "/sql" -> """{"columns":["id","email","level","created_at"],"rows":[["1","ada@example.com","3","2026-11-02 10:14:00"],["2","grace@example.com",null,"2026-11-03 08:01:12"]],"truncated":false,"millis":6}"""
                form["op"] == "scan" -> """{"keys":[["cart:42","hash","-1"],["session:9f2c","string","1740"],["rate:login:10.0.0.7","string","52"]],"truncated":false}"""
                else -> """{"key":"cart:42","type":"hash","ttl":-1,"columns":["field","value"],"rows":[["apples","3"],["pears","1"]],"size":2,"editable":true}"""
            }
        }
        val sql = SqlPanel(project)
        Disposer.register(testRootDisposable, sql)
        sql.refresh()
        waitFor { sql.root.childCount == 3 }
        sql.console.load("select * from customer where level > :min")
        dev.tendril.UiSnapshot.save(sql.console, "app-data-sql-params", 1000, 420)
        sql.console.load("select * from customer")
        waitFor { sql.console.statusText.startsWith("2 rows") }
        dev.tendril.UiSnapshot.save(sql.console, "app-data-sql", 1000, 420)

        val redis = RedisPanel(project)
        Disposer.register(testRootDisposable, redis)
        redis.scan()
        waitFor { redis.keys.rowCount == 3 }
        redis.keys.setRowSelectionInterval(0, 0)
        waitFor { redis.title.text.startsWith("cart:42") }
        dev.tendril.UiSnapshot.save(redis, "app-data-redis", 1000, 360)
    }
}
