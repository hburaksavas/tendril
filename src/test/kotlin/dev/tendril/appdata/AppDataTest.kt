package dev.tendril.appdata

import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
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
