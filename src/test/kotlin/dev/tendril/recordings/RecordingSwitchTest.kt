package dev.tendril.recordings

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

class RecordingSwitchTest : BasePlatformTestCase() {

    /** A recorder's control server that only knows /recording, keeping what it was sent. */
    private class FakeRecorder : AutoCloseable {
        val received = CopyOnWriteArrayList<String>()
        @Volatile
        var on = true
        private val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/recording") { exchange ->
                val form = String(exchange.requestBody.readAllBytes(), StandardCharsets.UTF_8)
                received += form
                form.substringAfter("on=", "").takeIf { it.isNotEmpty() }?.let { on = it.toBoolean() }
                val answer = (if (on) "on" else "off").toByteArray()
                exchange.sendResponseHeaders(200, answer.size.toLong())
                exchange.responseBody.write(answer)
                exchange.close()
            }
            start()
        }
        val port get() = server.address.port

        override fun close() = server.stop(0)
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    fun `test the switch reaches every running application and one that restarts`() {
        val store = RecordingStore.getInstance(project)
        val switch = RecordingSwitch.getInstance(project)
        FakeRecorder().use { bff ->
            FakeRecorder().use { backend ->
                try {
                    store.hello("bff-1", "bff", bff.port, 8080, null, "", true)
                    store.hello("backend-1", "backend", backend.port, 8081, null, "", true)
                    store.hello("old-1", "old", 1, 8082, null, "", null) // a recorder from before the switch

                    switch.set(false)
                    waitFor("both applications to stop recording") {
                        store.app("bff-1")?.recording == false && store.app("backend-1")?.recording == false
                    }
                    assertEquals(listOf("on=false"), bff.received)
                    assertEquals(listOf("on=false"), backend.received)
                    assertEquals(listOf("old"), switch.unswitchable().map { it.name })

                    // the backend restarts: it announces itself recording, and is switched off again
                    backend.on = true
                    switch.onHello(store.hello("backend-2", "backend", backend.port, 8081, null, "", true))
                    waitFor("the restarted backend to stop recording") { store.app("backend-2")?.recording == false }
                    assertEquals(listOf("on=false", "on=false"), backend.received)

                    // an application in line with the switch is left alone
                    switch.onHello(store.hello("bff-1", "bff", bff.port, 8080, null, "", false))
                    Thread.sleep(200)
                    assertEquals(1, bff.received.size)

                    switch.set(true)
                    waitFor("recording to be back on") {
                        store.app("bff-1")?.recording == true && store.app("backend-2")?.recording == true
                    }
                    assertEquals("on=true", bff.received.last())
                } finally {
                    switch.set(true)
                    store.controlPort = 0 // forget the applications
                }
            }
        }
    }

    fun `test the action shows what a click will do`() {
        val switch = RecordingSwitch.getInstance(project)
        val action = ToggleRecordingAction()
        try {
            val event = com.intellij.testFramework.TestActionEvent.createTestEvent(action,
                com.intellij.openapi.actionSystem.impl.SimpleDataContext.getProjectContext(project))
            action.update(event)
            assertEquals("Pause Recording", event.presentation.text)
            action.actionPerformed(event)
            assertFalse(switch.on)
            action.update(event)
            assertEquals("Resume Recording", event.presentation.text)
            action.actionPerformed(event)
            assertTrue(switch.on)
        } finally {
            switch.set(true)
        }
    }
}
