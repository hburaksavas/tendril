package dev.tendril.recordings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.io.File
import java.nio.file.Path

/**
 * The IDE side with real applications: two started with the agent argument the IDE builds, one stopped and started
 * again. Both stay connected and App Data reaches the restarted one.
 */
class TwoAppsEndToEndTest : BasePlatformTestCase() {
    private val processes = mutableListOf<Process>()

    override fun tearDown() {
        try {
            processes.forEach { it.destroyForcibly() }
        } finally {
            super.tearDown()
        }
    }

    fun `test a restarted application connects again`() {
        val classpath = System.getProperty("tendril.sample.classpath") ?: return // only with the recorder build
        val store = RecordingStore.getInstance(project)
        val a = start(classpath, "app-a")
        start(classpath, "app-b")
        await("both apps") { store.connectedApps().map { it.name }.toSet() == setOf("app-a", "app-b") }
        val first = store.connectedApps().single { it.name == "app-a" }

        a.destroyForcibly().waitFor()
        start(classpath, "app-a")
        await("the restarted app-a") { store.connectedApps().any { it.name == "app-a" && it.id != first.id } }
        val restarted = store.connectedApps().filter { it.name == "app-a" }.maxBy { it.firstSeen }
        assertEquals(restarted.id, store.chosenApp()?.id)
        val result = RecorderServer.getInstance().call(project, "/sql", listOf("sql" to "select 1", "write" to "false", "maxRows" to "10"))
        assertTrue(result.exceptionOrNull()?.toString() ?: "", result.isSuccess)
    }

    fun `test a recording connects its application when no hello came`() {
        val server = RecorderServer.getInstance()
        server.register(project)
        val event = """{"kind":"http_in","project":"${project.locationHash}","app":"run-1","control":45678,"name":"orders",""" +
            """"method":"GET","url":"/orders","status":200}"""
        val response = java.net.http.HttpClient.newHttpClient().send(
            java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:${server.port}/events"))
                .header("X-Tendril-Token", RecorderSettings.getInstance().token)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(event)).build(),
            java.net.http.HttpResponse.BodyHandlers.discarding(),
        )
        assertEquals(204, response.statusCode())
        val store = RecordingStore.getInstance(project)
        val app = store.connectedApps().single { it.id == "run-1" }
        assertEquals("orders", app.name)
        assertEquals(45678, store.chosenApp()?.controlPort)
        assertEquals("/orders", store.snapshot(RecordingKind.INCOMING).first().url)
    }

    fun `test spring kafka send reaches the messages list through the agent`() {
        val classpath = checkNotNull(System.getProperty("tendril.sample.classpath"))
        val store = RecordingStore.getInstance(project)
        start(classpath, "message-sample", "dev.tendril.recorder.MessageSample")
        await("Kafka send and producer diagnostics") {
            store.snapshot(RecordingKind.MESSAGE).isNotEmpty() &&
                store.connectedApps().any { it.messageHooks?.contains("producer") == true }
        }
        val pane = RecordingPane(project, RecordingKind.MESSAGE, testRootDisposable)
        pane.show(store.snapshot(RecordingKind.MESSAGE))
        pane.openFilter("direction:sent")
        val list = com.intellij.util.ui.UIUtil.findComponentOfType(pane, com.intellij.ui.components.JBList::class.java)!!
        val event = list.selectedValue as Recording
        assertEquals("orders", event.destination)
        assertEquals("order-7", event.routingKey)
        assertEquals("kafka", event.transport)
        pane.openFilter("direction:received")
        assertEquals(0, list.model.size)
    }

    private fun start(classpath: String, name: String, main: String = "dev.tendril.recorder.TwoAppsRestartTest\$App"): Process {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val log = File.createTempFile(name, ".log")
        println("$name log: $log")
        return ProcessBuilder(
            java, RecorderAgent.rawArgument(project), "-cp", classpath,
            main, "--spring.application.name=$name", "--server.port=0",
        ).redirectErrorStream(true).redirectOutput(log).start().also { processes += it }
    }

    private fun await(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < until) {
            if (condition()) return
            Thread.sleep(250)
        }
        fail("Timed out waiting for $what; connected: ${RecordingStore.getInstance(project).connectedApps()}")
    }
}
