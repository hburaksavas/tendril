package dev.tendril.recordings

import com.google.gson.JsonObject
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.util.concurrent.CopyOnWriteArrayList

enum class RecordingKind { INCOMING, OUTGOING, MESSAGE }

data class SqlSummary(val template: String, val count: Long, val durationMicros: Long, val caller: String? = null) {
    val possibleNPlusOne get() = count >= 5 && template.trimStart().startsWith("select ", ignoreCase = true)
}

/** One event sent by the recorder inside the running application. */
class Recording(
    val kind: RecordingKind,
    val time: Long,
    val durationMs: Long,
    val flow: Long,
    val method: String?,
    val url: String?,
    val headers: List<Pair<String, String>>,
    val body: String?,
    val bodyEncoding: String?,
    val status: Int?,
    val responseHeaders: List<Pair<String, String>>,
    val responseBody: String?,
    val responseBodyEncoding: String?,
    val handler: String?,
    val pattern: String?,
    val client: String?,
    val error: String?,
    // messages
    val transport: String?,
    val destination: String?,
    val exchange: String?,
    val routingKey: String?,
    val contentType: String?,
    val replayable: Boolean,
    val detail: String?,
    val sql: List<SqlSummary> = emptyList(),
    /** The mock that answered instead of the real service or controller, when one did. */
    val mock: String? = null,
    /** The run of the application that recorded it ([RunningApp.id]); null from recorders before 0.18. */
    val app: String? = null,
    /** A message the application sent (RabbitTemplate, KafkaTemplate) rather than one a listener received. */
    val sent: Boolean = false,
    /** The recorder kept only the first 64 KB of the body. */
    val bodyTruncated: Boolean = false,
    val responseBodyTruncated: Boolean = false,
    val responseBytes: Long? = null,
    val group: String? = null,
    val partition: Long? = null,
    val offset: Long? = null,
) {
    /** Whether [call] was made while serving this request. Flows count from 1 in every run of an application. */
    fun made(call: Recording): Boolean = flow > 0 && call.flow == flow && call.app == app

    companion object {
        fun supports(o: JsonObject): Boolean = !o.has("protocolVersion") || o.str("protocolVersion") == "1"

        fun fromJson(o: JsonObject): Recording? {
            if (!supports(o)) return null
            val kind = when (o.str("kind")) {
                "http_in" -> RecordingKind.INCOMING
                "http_out" -> RecordingKind.OUTGOING
                "message" -> RecordingKind.MESSAGE
                else -> return null
            }
            val extra = listOfNotNull(
                o.str("valueType")?.let { "value type $it" },
                o.str("consumerGroup")?.let { "group $it" },
                o.long("partition")?.let { "partition $it" },
                o.long("offset")?.let { "offset $it" },
            ).joinToString(", ").ifEmpty { null }
            return Recording(
                kind = kind,
                time = o.long("time") ?: System.currentTimeMillis(),
                durationMs = o.long("durationMs") ?: 0,
                flow = o.long("flow") ?: 0,
                method = o.str("method"),
                url = o.str("url"),
                headers = o.pairs("headers"),
                body = o.str("body"),
                bodyEncoding = o.str("bodyEncoding"),
                status = o.long("status")?.toInt(),
                responseHeaders = o.pairs("responseHeaders"),
                responseBody = o.str("responseBody"),
                responseBodyEncoding = o.str("responseBodyEncoding"),
                handler = o.str("handler"),
                pattern = o.str("pattern"),
                client = o.str("client"),
                error = o.str("error"),
                transport = o.str("transport"),
                destination = o.str("destination"),
                exchange = o.str("exchange"),
                routingKey = o.str("routingKey"),
                contentType = o.str("contentType"),
                replayable = o.get("replayable")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
                detail = extra,
                sql = o.get("sql")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
                    if (!element.isJsonObject) return@mapNotNull null
                    val summary = element.asJsonObject
                    SqlSummary(
                        summary.str("template") ?: return@mapNotNull null,
                        summary.long("count") ?: return@mapNotNull null,
                        summary.long("durationMicros") ?: return@mapNotNull null,
                        summary.str("caller"),
                    )
                }.orEmpty(),
                mock = o.str("mock"),
                app = o.str("app"),
                responseBytes = o.long("responseBytes"),
                group = o.str("consumerGroup"),
                partition = o.long("partition"),
                offset = o.long("offset"),
                sent = o.str("direction") == "out",
                bodyTruncated = o.str("bodyTruncated") == "true",
                responseBodyTruncated = o.str("responseBodyTruncated") == "true",
            )
        }

        private fun JsonObject.str(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        private fun JsonObject.long(key: String): Long? = get(key)?.takeIf { it.isJsonPrimitive }?.asLong
        private fun JsonObject.pairs(key: String): List<Pair<String, String>> =
            get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { e ->
                e.takeIf { it.isJsonArray && it.asJsonArray.size() == 2 }?.asJsonArray?.let { it[0].asString to it[1].asString }
            }.orEmpty()
    }
}

/**
 * One run of an application started with the recorder: what it announces every 15 seconds. Several can run for one
 * project at once (services of a monorepo, or the same one twice); each has its own control server.
 */
data class RunningApp(
    val id: String,
    val name: String,
    val controlPort: Int,
    val httpPort: Int? = null,
    val pid: Long? = null,
    /** When the IDE first heard of it, to prefer the application started last. */
    val firstSeen: Long = System.currentTimeMillis(),
    val lastContact: Long = System.currentTimeMillis(),
    /** The version of the mocks it holds ("" for none); null when its recorder cannot mock. */
    val mocks: String? = null,
    /** Whether it records (false: switched off from the IDE); null when its recorder cannot be switched. */
    val recording: Boolean? = null,
    val delivery: String? = null,
    val messageHooks: String? = null,
) {
    /** `order-service :8081`, or the name alone. */
    val label: String get() = name + (httpPort?.let { " :$it" } ?: "")
}

/** What the recorder sent for one project: the latest [max] recordings of each kind. */
@Service(Service.Level.PROJECT)
class RecordingStore(val project: Project) : Disposable {
    private val lists = RecordingKind.entries.associateWith { ArrayDeque<Recording>() }
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    /** The applications that have announced themselves, by [RunningApp.id]; the ones gone quiet are dropped on reading. */
    private val apps = java.util.concurrent.ConcurrentHashMap<String, RunningApp>()

    /** The application the user chose for replays, App Data, Run Now and messages; null: the one started last. */
    @Volatile
    var selectedApp: String? = null
        set(value) {
            field = value
            listeners.forEach { it() }
        }

    /** The applications heard from in the last [CONNECTED_MS], by name. */
    fun connectedApps(now: Long = System.currentTimeMillis()): List<RunningApp> {
        apps.values.removeIf { now - it.lastContact >= FORGET_MS }
        return apps.values.filter { now - it.lastContact < CONNECTED_MS }.sortedWith(compareBy({ it.name.lowercase() }, { it.httpPort ?: 0 }))
    }

    /** The chosen application while it is connected, else the one started last. */
    fun chosenApp(): RunningApp? {
        val connected = connectedApps()
        return connected.firstOrNull { it.id == selectedApp } ?: connected.maxByOrNull { it.firstSeen }
    }

    /** The connected application with [id], if any. */
    fun app(id: String?): RunningApp? = id?.let { wanted -> connectedApps().firstOrNull { it.id == wanted } }

    /**
     * Port of the control server of the chosen application; 0 until one has connected. Setting it registers an
     * application that announces nothing else (a recorder before 0.18), and 0 forgets them all.
     */
    var controlPort: Int
        get() = chosenApp()?.controlPort ?: 0
        set(value) {
            if (value <= 0) apps.clear() else hello(null, null, value, null, null, apps["port:$value"]?.mocks)
        }

    @Volatile
    var lastContact: Long = 0
        set(value) {
            field = value
            if (value == 0L) apps.clear()
        }

    /**
     * An application announced itself: [id] is its run (null for recorders before 0.18, which are told apart by
     * their control port), [mocks] the version of the mocks it holds.
     */
    fun hello(id: String?, name: String?, controlPort: Int, httpPort: Int?, pid: Long?, mocks: String?, recording: Boolean? = null, delivery: String? = null, messageHooks: String? = null): RunningApp {
        val now = System.currentTimeMillis()
        val key = id?.takeIf { it.isNotEmpty() } ?: "port:$controlPort"
        val app = apps.compute(key) { _, old ->
            RunningApp(
                id = key,
                name = name?.takeIf { it.isNotBlank() } ?: old?.name ?: "application",
                controlPort = controlPort,
                httpPort = httpPort?.takeIf { it > 0 } ?: old?.httpPort,
                pid = pid?.takeIf { it > 0 } ?: old?.pid,
                firstSeen = old?.firstSeen ?: now,
                lastContact = now,
                mocks = mocks,
                delivery = delivery,
                messageHooks = messageHooks ?: old?.messageHooks,
                recording = recording ?: old?.recording, // a recording says nothing of it: keep what the hello said
            )
        }!!
        lastContact = now
        listeners.forEach { it() }
        return app
    }

    /** The application [id] switched recording on or off, as it answered. */
    fun recordingSwitched(id: String, on: Boolean) {
        apps.computeIfPresent(id) { _, app -> app.copy(recording = on) }
        listeners.forEach { it() }
    }

    /** Tells the listeners that something they show changed (such as the recording switch). */
    fun changed() = listeners.forEach { it() }

    /** The mocks version [id] last reported, also after it went quiet; "" when it never did. */
    fun lastMocks(id: String): String = apps[id]?.mocks ?: ""

    /** The name of the application [id], also shortly after it stopped; null when unknown. */
    fun appName(id: String?): String? = id?.let { apps[it]?.name }

    /** How many applications were heard from in the last minutes, connected or not. */
    fun knownAppCount(): Int = apps.size

    /** A recording arrived from the application [id]: it is still there. */
    private fun seen(id: String?) {
        if (id != null) apps.computeIfPresent(id) { _, app -> app.copy(lastContact = System.currentTimeMillis()) }
    }

    /** How many recordings of each kind are kept; the user sets it in the Tendril settings. */
    var max: Int
        get() = PropertiesComponent.getInstance(project).getInt(MAX_KEY, DEFAULT_MAX).coerceIn(1, LIMIT)
        set(value) {
            PropertiesComponent.getInstance(project).setValue(MAX_KEY, value.coerceIn(1, LIMIT), DEFAULT_MAX)
            synchronized(lists) { lists.values.forEach { while (it.size > max) it.removeLast() } }
            listeners.forEach { it() }
        }

    fun add(recording: Recording) {
        seen(recording.app)
        synchronized(lists) {
            val list = lists.getValue(recording.kind)
            list.addFirst(recording)
            while (list.size > max) list.removeLast()
        }
        listeners.forEach { it() }
    }

    fun snapshot(kind: RecordingKind): List<Recording> = synchronized(lists) { lists.getValue(kind).toList() }

    fun snapshotAll(): Map<RecordingKind, List<Recording>> = synchronized(lists) { lists.mapValues { it.value.toList() } }

    fun clear() = clear(snapshotAll())

    fun clear(snapshot: Map<RecordingKind, List<Recording>>) {
        synchronized(lists) {
            snapshot.forEach { (kind, confirmed) -> lists.getValue(kind).removeAll(confirmed.toSet()) }
        }
        listeners.forEach { it() }
    }

    /** Contact from the application; with a [controlPort], an announcement from a recorder before 0.18. */
    fun touch(controlPort: Int?) {
        if (controlPort != null && controlPort > 0) {
            hello(null, null, controlPort, null, null, apps["port:$controlPort"]?.mocks)
            return
        }
        lastContact = System.currentTimeMillis()
        listeners.forEach { it() }
    }

    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        com.intellij.openapi.util.Disposer.register(parent) { listeners -= listener }
    }

    override fun dispose() {
        com.intellij.openapi.application.ApplicationManager.getApplication()
            .getServiceIfCreated(RecorderServer::class.java)?.unregister(project)
    }

    companion object {
        /** An application announces itself every 15 seconds: one is connected while it was heard from this recently. */
        const val CONNECTED_MS = 40_000L

        /** Applications silent for this long are forgotten. */
        private const val FORGET_MS = 10 * 60_000L

        const val DEFAULT_MAX = 10
        const val LIMIT = 1000
        private const val MAX_KEY = "tendril.recordings.max"
        fun getInstance(project: Project): RecordingStore = project.service()
    }
}
