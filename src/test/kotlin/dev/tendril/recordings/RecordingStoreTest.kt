package dev.tendril.recordings

import com.google.gson.JsonParser
import com.intellij.testFramework.fixtures.BasePlatformTestCase

class RecordingStoreTest : BasePlatformTestCase() {

    private fun http(id: Int, kind: String = "http_in") = Recording.fromJson(
        JsonParser.parseString("""{"kind":"$kind","time":$id,"method":"GET","url":"http://localhost/$id","status":200}""").asJsonObject,
    )!!

    private fun message(id: Int) = Recording.fromJson(
        JsonParser.parseString("""{"kind":"message","transport":"rabbit","time":$id,"destination":"q$id"}""").asJsonObject,
    )!!

    fun `test keeps the latest ten of each kind with the newest first`() {
        val store = RecordingStore(project)
        for (i in 1..13) store.add(http(i))
        val kept = store.snapshot(RecordingKind.INCOMING)
        assertEquals(RecordingStore.DEFAULT_MAX, kept.size)
        assertEquals(13L, kept.first().time)
        assertEquals(4L, kept.last().time)
    }

    fun `test the number of kept recordings can be changed`() {
        val store = RecordingStore(project)
        try {
            store.max = 3
            for (i in 1..8) store.add(http(i))
            assertEquals(listOf(8L, 7L, 6L), store.snapshot(RecordingKind.INCOMING).map { it.time })
            store.max = 2 // lowering it trims what is held
            assertEquals(2, store.snapshot(RecordingKind.INCOMING).size)
            store.max = 5
            for (i in 9..14) store.add(http(i))
            assertEquals(5, store.snapshot(RecordingKind.INCOMING).size)
        } finally {
            store.max = RecordingStore.DEFAULT_MAX
        }
    }

    fun `test the kinds are limited independently`() {
        val store = RecordingStore(project)
        for (i in 1..12) {
            store.add(http(i))
            store.add(http(i, "http_out"))
            store.add(message(i))
        }
        assertEquals(10, store.snapshot(RecordingKind.INCOMING).size)
        assertEquals(10, store.snapshot(RecordingKind.OUTGOING).size)
        assertEquals(10, store.snapshot(RecordingKind.MESSAGE).size)
    }

    fun `test clear empties every list`() {
        val store = RecordingStore(project)
        store.add(http(1))
        store.add(message(1))
        store.clear()
        assertTrue(RecordingKind.entries.all { store.snapshot(it).isEmpty() })
    }

    fun `test clear only removes recordings counted in the confirmation`() {
        val store = RecordingStore(project)
        store.add(http(1))
        store.add(http(2, "http_out"))
        store.add(message(3))
        val confirmed = store.snapshotAll()
        assertEquals(listOf(1, 1, 1), RecordingKind.entries.map { confirmed.getValue(it).size })
        val newMessage = message(4)
        store.add(newMessage)
        store.clear(confirmed)
        assertEmpty(store.snapshot(RecordingKind.INCOMING))
        assertEmpty(store.snapshot(RecordingKind.OUTGOING))
        assertEquals(listOf(newMessage), store.snapshot(RecordingKind.MESSAGE))
    }

    fun `test listeners hear about additions and contact`() {
        val store = RecordingStore(project)
        var calls = 0
        store.addListener(testRootDisposable) { calls++ }
        store.add(http(1))
        store.touch(5555)
        store.clear()
        assertEquals(3, calls)
        assertEquals(5555, store.controlPort)
        assertTrue(store.lastContact > 0)
    }

    fun `test the control port is kept when a later contact does not carry one`() {
        val store = RecordingStore(project)
        store.touch(4444)
        store.touch(null)
        assertEquals(4444, store.controlPort)
    }

    fun `test several applications of one project are told apart and one is chosen`() {
        val store = RecordingStore(project)
        assertNull(store.chosenApp())
        store.hello("a", "orders", 7001, 8081, 11, "")
        Thread.sleep(5)
        store.hello("b", "billing", 7002, 8082, 12, "")
        assertEquals(listOf("billing", "orders"), store.connectedApps().map { it.name })
        // the one started last, until the user picks another
        assertEquals(7002, store.controlPort)
        store.selectedApp = "a"
        assertEquals(7001, store.controlPort)
        assertEquals("orders :8081", store.chosenApp()!!.label)

        // an announcement keeps when the application was first seen
        store.hello("a", "orders", 7001, null, null, "v2")
        assertEquals(8081, store.app("a")!!.httpPort)
        assertEquals("v2", store.app("a")!!.mocks)

        // gone quiet: no longer connected, but its recordings still name it
        val later = System.currentTimeMillis() + RecordingStore.CONNECTED_MS + 1
        assertEmpty(store.connectedApps(later))
        assertEquals("orders", store.appName("a"))
        store.lastContact = 0
        assertNull(store.chosenApp())
    }

    fun `test a recording names the application that recorded it`() {
        val r = Recording.fromJson(com.google.gson.JsonParser.parseString("""{"kind":"message","app":"a","transport":"kafka","destination":"t"}""").asJsonObject)!!
        assertEquals("a", r.app)
    }
}
