package dev.tendril.mocks

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import dev.tendril.recordings.RecorderAgent
import dev.tendril.recordings.RecorderSettings
import dev.tendril.recordings.RecordingStore
import dev.tendril.recordings.RunningApp
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The mocks of a project: the files under `.tendril/mocks`, read again whenever one changes, and sent to the
 * application running with the recorder. The application reports the version it holds every 15 seconds, so a
 * restarted application gets them again without anyone asking.
 */
@Service(Service.Level.PROJECT)
class MockStore(private val project: Project) : Disposable {
    @Volatile
    var entries: List<MockEntry> = emptyList()
        private set

    /** What the user last needs to know about the mocks in the application. */
    @Volatile
    var status: String = "Not sent yet"
        private set


    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val pushing = AtomicBoolean()
    private val pushAgain = AtomicBoolean()
    private val reloading = AtomicBoolean()
    private val reloadAgain = AtomicBoolean()

    @Volatile
    private var pendingReload: ScheduledFuture<*>? = null

    init {
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (events.any { inMocks(it.path) }) scheduleReload()
            }
        })
        // the IDE saves an edited file later (on leaving the window, or idle), so a request sent from the IDE
        // right after an edit would otherwise still meet the old mock
        EditorFactory.getInstance().eventMulticaster.addDocumentListener(object : DocumentListener {
            override fun documentChanged(event: DocumentEvent) {
                val file = FileDocumentManager.getInstance().getFile(event.document) ?: return
                if (file.isInLocalFileSystem && inMocks(file.path)) scheduleReload()
            }
        }, this)
        reload()
    }

    fun directory(): Path? = project.basePath?.let { MockFiles.directory(it) }

    /** [directory] with forward slashes; worked out once, as [inMocks] runs for every edit and file event of the IDE. */
    private val directoryPath: String? by lazy(LazyThreadSafetyMode.PUBLICATION) { directory()?.toString()?.replace('\\', '/') }

    /** [path] is the mocks folder, a file in it, or a folder it is in (created or deleted with it). */
    private fun inMocks(path: String): Boolean {
        val dir = directoryPath ?: return false
        val p = path.replace('\\', '/')
        return p == dir || p.startsWith("$dir/") || dir.startsWith("$p/")
    }

    /** A reload shortly after the last of a run of changes (typing, a save, a VCS update). */
    private fun scheduleReload() {
        pendingReload?.cancel(false)
        pendingReload = AppExecutorUtil.getAppScheduledExecutorService().schedule({ reload() }, 300, TimeUnit.MILLISECONDS)
    }

    /** The text of the mock files open with unsaved changes. */
    private fun unsavedTexts(): Map<Path, String> = ReadAction.compute<Map<Path, String>, RuntimeException> {
        if (project.isDisposed) return@compute emptyMap()
        val manager = FileDocumentManager.getInstance()
        manager.unsavedDocuments.mapNotNull { document ->
            val file = manager.getFile(document)?.takeIf { it.isInLocalFileSystem && inMocks(it.path) } ?: return@mapNotNull null
            file.toNioPath() to document.text
        }.toMap()
    }

    /** All mocks on or off at once; off sends an empty set, the files stay. */
    var enabled: Boolean
        get() = PropertiesComponent.getInstance(project).getBoolean(ENABLED_KEY, true)
        set(value) {
            PropertiesComponent.getInstance(project).setValue(ENABLED_KEY, value, true)
            changed()
            push()
        }

    /** The rules the application should hold now, in order. */
    fun active(): List<Pair<String, MockDefinition>> = if (enabled) MockFiles.active(entries) else emptyList()

    /** Reads the mock files (with unsaved edits) and sends them; one read at a time, so an older one never wins. */
    fun reload() {
        if (!reloading.compareAndSet(false, true)) {
            reloadAgain.set(true)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                do {
                    reloadAgain.set(false)
                    if (project.isDisposed) return@executeOnPooledThread
                    val unsaved = runCatching { unsavedTexts() }.getOrDefault(emptyMap())
                    entries = directory()?.let { dir -> runCatching { MockFiles.read(dir) { unsaved[it] } }.getOrNull() }.orEmpty()
                    changed()
                    push()
                } while (reloadAgain.get())
            } finally {
                reloading.set(false)
            }
        }
    }

    /** [app] announced itself with the version of the mocks it holds (null when its recorder predates mocks). */
    fun onHello(app: RunningApp) {
        val version = app.mocks
        if (version == null) {
            if (active().isNotEmpty()) setStatus("Restart ${app.name}: its recorder is older than this plugin and cannot mock")
            return
        }
        if (version != MockFiles.form(active()).second) push()
    }

    /** Sends the current set to the application, if one is connected; overlapping calls are merged. */
    fun push() {
        if (!pushing.compareAndSet(false, true)) {
            pushAgain.set(true)
            return
        }
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                do {
                    pushAgain.set(false)
                    send()
                } while (pushAgain.get())
            } finally {
                pushing.set(false)
            }
        }
    }

    /** Sends the mocks to every connected application that can hold them (each service of a project mocks what it calls). */
    private fun send() {
        val rules = active()
        val apps = RecordingStore.getInstance(project).connectedApps().filter { it.mocks != null }
        if (apps.isEmpty()) {
            setStatus(if (rules.isEmpty()) "No active mocks" else "${count(rules.size)} waiting for the application to start with the recorder")
            return
        }
        val (form, _) = MockFiles.form(rules)
        val failures = apps.mapNotNull { app ->
            runCatching {
                val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${app.controlPort}/mocks"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("X-Tendril-Token", RecorderSettings.getInstance().token)
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build()
                val response = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
                    .use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
                check(response.statusCode() == 200) { response.body().ifBlank { "HTTP ${response.statusCode()}" } }
            }.exceptionOrNull()?.let { "${app.name}: ${it.message}" }
        }
        val where = if (apps.size == 1) "the application" else "${apps.size} applications"
        setStatus(
            when {
                failures.isNotEmpty() -> "Could not send the mocks: ${failures.joinToString("; ")}"
                !enabled -> "Mocks are off in $where"
                rules.isEmpty() -> "No active mocks"
                else -> "${count(rules.size)} active in $where"
            },
        )
    }

    private fun count(n: Int) = if (n == 1) "1 mock" else "$n mocks"

    private fun setStatus(text: String) {
        status = text
        changed()
    }

    private fun changed() = listeners.forEach { it() }

    fun addListener(parent: Disposable, listener: () -> Unit) {
        listeners += listener
        Disposer.register(parent) { listeners -= listener }
    }

    /** Writes a new mock file and opens it. Call on the EDT. */
    fun create(definition: MockDefinition): VirtualFile? {
        val dir = directory() ?: return null
        val name = MockFiles.freeName(dir, definition.label.ifEmpty { "mock" })
        val file = WriteCommandAction.writeCommandAction(project).withName("Create Mock").compute<VirtualFile, RuntimeException> {
            val folder = VfsUtil.createDirectoryIfMissing(dir.toString().replace('\\', '/')) ?: error("Cannot create $dir")
            folder.createChildData(this, name).also { VfsUtil.saveText(it, MockFiles.toText(definition)) }
        }
        FileEditorManager.getInstance(project).openFile(file, true)
        return file
    }

    fun open(entry: MockEntry) {
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(entry.file)?.let { FileEditorManager.getInstance(project).openFile(it, true) }
    }

    /** Turns one mock on or off by editing its file (an open editor sees the change). Call on the EDT. */
    fun setEnabled(entry: MockEntry, on: Boolean) {
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(entry.file) ?: return
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return
        val text = runCatching { MockFiles.withEnabled(document.text, on) }.getOrNull() ?: return
        WriteCommandAction.runWriteCommandAction(project, if (on) "Enable Mock" else "Disable Mock", null, {
            document.setText(text)
            FileDocumentManager.getInstance().saveDocument(document)
        })
    }

    /** Deletes the file of [entry]. Call on the EDT, after asking. */
    fun delete(entry: MockEntry) {
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(entry.file) ?: return
        WriteCommandAction.runWriteCommandAction(project, "Delete Mock", null, { file.delete(this) })
    }

    override fun dispose() {
        pendingReload?.cancel(false)
    }

    companion object {
        private const val ENABLED_KEY = "tendril.mocks.enabled"
        fun getInstance(project: Project): MockStore = project.service()
    }
}
