package dev.tendril.config

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer
import com.intellij.lang.properties.psi.PropertiesFile
import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.SimpleModificationTracker
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiTreeChangeAdapter
import com.intellij.psi.PsiTreeChangeEvent
import com.intellij.util.Alarm
import org.jetbrains.yaml.psi.YAMLFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Only committed edits matter to PSI consumers. Never resolve imports or walk PSI in the write action. */
@Service(Service.Level.PROJECT)
internal class ConfigPerformance(private val project: Project) : Disposable {
    val spring = SimpleModificationTracker()
    val generation = SimpleModificationTracker()
    @Volatile private var imports = emptySet<VirtualFile>()
    @Volatile private var trees = emptySet<VirtualFile>()
    @Volatile private var manyConfigs = false
    // PSI writes exclude readers. Rebase cached word searches after edits to many different files.
    val changedFiles = LinkedHashMap<VirtualFile, Long>()
    var revision = 0L
        private set
    val searches = AtomicLong()
    val reused = AtomicLong()
    val deferred = AtomicLong()
    val builds = AtomicLong()
    val buildNanos = AtomicLong()
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private val pending = ConcurrentHashMap.newKeySet<PsiFile>()
    private val lastEdit = Key.create<Long>("tendril.config.edit")
    private val inspected = Key.create<Boolean>("tendril.config.inspected")

    init {
        PsiManager.getInstance(project).addPsiTreeChangeListener(object : PsiTreeChangeAdapter() {
            override fun childAdded(event: PsiTreeChangeEvent) = changed(event.file)
            override fun childRemoved(event: PsiTreeChangeEvent) = changed(event.file)
            override fun childReplaced(event: PsiTreeChangeEvent) = changed(event.file)
            override fun childMoved(event: PsiTreeChangeEvent) = changed(event.file)
            override fun childrenChanged(event: PsiTreeChangeEvent) = changed(event.file)
        }, this)
    }

    fun watch(files: Set<VirtualFile>, directories: Set<VirtualFile>, count: Int) {
        imports = files
        trees = directories
        manyConfigs = count >= 50
    }

    private fun changed(file: PsiFile?) {
        if (file == null || !file.isPhysical) return
        val config = file is YAMLFile || file is PropertiesFile
        if (!config && trees.isEmpty() && imports.isEmpty()) return
        val vf = file.virtualFile ?: return
        if (config) changedFiles[vf] = ++revision
        if (changedFiles.size > 32) {
            changedFiles.clear()
            generation.incModificationCount()
        }
        if ((config && SpringFiles.isAppConfig(vf.name)) || vf in imports ||
            (trees.isNotEmpty() && generateSequence(vf.parent) { it.parent }.any { it in trees })) {
            spring.incModificationCount()
            // Loading a file can also emit PSI changes. Always run its first inspection.
            if (file.getUserData(inspected) == true) file.putUserData(lastEdit, System.nanoTime())
        }
    }

    fun allow(file: PsiFile, onTheFly: Boolean, unknown: Boolean): Boolean {
        val state = TendrilSettings.getInstance(project).state
        if (!(if (unknown) state.checkUnknown else state.checkUnused)) return false
        if (!SpringFiles.isConfigFile(file)) return false
        if (!onTheFly) return true
        if (file.getUserData(inspected) == null) file.putUserData(inspected, true)
        val edited = file.getUserData(lastEdit) ?: return true
        val delay = delayMillis(file)
        val remaining = delay - (System.nanoTime() - edited) / 1_000_000
        if (remaining <= 0) return true
        if (pending.add(file)) {
            deferred.incrementAndGet()
            schedule(file, delay, remaining.toInt())
        }
        return false
    }

    fun delayMillis(file: PsiFile): Int {
        val large = TendrilSettings.getInstance(project).state.autoPerformance && (manyConfigs || file.textLength >= 16_384 ||
            ModuleManager.getInstance(project).modules.size >= 20)
        return if (large) 900 else 350
    }

    fun isPending(file: PsiFile): Boolean = file in pending

    private fun schedule(file: PsiFile, delay: Int, remaining: Int) {
        alarm.addRequest(Runnable {
            if (project.isDisposed || !file.isValid) {
                pending.remove(file)
                return@Runnable
            }
            val elapsed = (System.nanoTime() - (file.getUserData(lastEdit) ?: 0L)) / 1_000_000
            if (elapsed < delay) schedule(file, delay, (delay - elapsed).toInt())
            else {
                pending.remove(file)
                DaemonCodeAnalyzer.getInstance(project).restart(file, "Tendril config checks after typing")
            }
        }, remaining)
    }

    fun summary(): String = "Config index builds ${builds.get()} (${buildNanos.get() / 1_000_000} ms total) · " +
        "Key searches ${searches.get()} · Reused ${reused.get()} · Deferred passes ${deferred.get()}"

    override fun dispose() = pending.clear()

    companion object {
        fun get(project: Project): ConfigPerformance = project.service()
    }
}
