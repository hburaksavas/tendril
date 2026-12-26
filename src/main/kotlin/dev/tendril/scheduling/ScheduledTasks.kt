package dev.tendril.scheduling

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiArrayInitializerMemberValue
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiMethod
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.AnnotatedElementsSearch
import com.intellij.psi.util.ClassUtil
import dev.tendril.feign.FeignResolver
import dev.tendril.hints.CronSchedule
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.evaluateString
import org.jetbrains.uast.toUElementOfType
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** When a `@Scheduled` annotation runs its method, as far as the code and config files tell. */
data class Schedule(
    /** "cron", "fixedRate", "fixedDelay", or "once" (only an initial delay). */
    val kind: String,
    /** `0 30 14 * * *`, `every 5 s`, `every 1 min after each run`; the raw text when a placeholder is unresolved. */
    val text: String,
    /** The next run of a cron schedule, "14:30" / "tomorrow 02:00"; null otherwise or when it cannot be worked out. */
    val next: String? = null,
    /** `cron = "-"`: Spring registers no task. */
    val disabled: Boolean = false,
    /** "first after 10 s" for an `initialDelay`. */
    val initialDelay: String? = null,
)

object ScheduleReader {
    const val SCHEDULED = "org.springframework.scheduling.annotation.Scheduled"
    const val SCHEDULES = "org.springframework.scheduling.annotation.Schedules"

    /** The schedule [annotation] describes, with placeholders resolved for the chosen profile. Needs a read action. */
    fun read(annotation: UAnnotation, project: Project): Schedule? {
        val profile = FeignResolver.selectedProfile(project)
        fun text(name: String): String? = annotation.findAttributeValue(name)?.evaluateString()?.takeIf { it.isNotBlank() }
        fun resolved(value: String) = FeignResolver.substitute(project, value, profile).takeIf { it.second.isEmpty() }?.first
        val unit = annotation.findAttributeValue("timeUnit")?.sourcePsi?.text?.substringAfterLast('.')?.trim()
            ?.let { runCatching { TimeUnit.valueOf(it) }.getOrNull() } ?: TimeUnit.MILLISECONDS
        fun millis(number: String, string: String): Long? =
            (annotation.findAttributeValue(number)?.evaluate() as? Number)?.toLong()?.takeIf { it >= 0 }?.let(unit::toMillis)
                ?: text(string)?.let { resolved(it) }?.let { parseDuration(it, unit) }

        val initial = millis("initialDelay", "initialDelayString")?.takeIf { it > 0 }?.let { "first after " + formatMillis(it) }

        text("cron")?.let { cron ->
            val value = resolved(cron) ?: return Schedule("cron", cron, initialDelay = initial)
            if (value == "-") return Schedule("cron", "disabled", disabled = true)
            val zone = text("zone")?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: ZoneId.systemDefault()
            return Schedule("cron", value, CronSchedule.nextRun(value, zone), initialDelay = initial)
        }
        millis("fixedRate", "fixedRateString")?.takeIf { it > 0 }?.let {
            return Schedule("fixedRate", "every " + formatMillis(it), initialDelay = initial)
        }
        millis("fixedDelay", "fixedDelayString")?.takeIf { it > 0 }?.let {
            return Schedule("fixedDelay", "every " + formatMillis(it) + " after each run", initialDelay = initial)
        }
        // Spring 6.1: only an initial delay runs the method once
        return initial?.let { Schedule("once", "once, " + it.removePrefix("first ")) }
    }

    /** Plain numbers in [unit] (milliseconds by default), or an ISO-8601 duration (`PT30S`), as Spring reads them. */
    fun parseDuration(text: String, unit: TimeUnit = TimeUnit.MILLISECONDS): Long? =
        text.trim().toLongOrNull()?.let(unit::toMillis) ?: runCatching { Duration.parse(text.trim()).toMillis() }.getOrNull()

    fun formatMillis(millis: Long): String = when {
        millis % 86_400_000 == 0L -> "${millis / 86_400_000} d"
        millis % 3_600_000 == 0L -> "${millis / 3_600_000} h"
        millis % 60_000 == 0L -> "${millis / 60_000} min"
        millis % 1000 == 0L -> "${millis / 1000} s"
        else -> "$millis ms"
    }
}

/** A `@Scheduled` method of the project. */
data class ScheduledMethod(
    /** The JVM name of the declaring class (`app.Jobs$Inner`), as the application and the Actuator know it. */
    val className: String,
    val classLabel: String,
    val packageName: String,
    val method: String,
    val schedules: List<Schedule>,
    val target: SmartPsiElementPointer<PsiElement>,
) {
    /** `app.Jobs.cleanup`: the Actuator's name for the task. */
    val taskName get() = "$className.$method"
    val label get() = "$classLabel.$method"
}

object ScheduledTasks {
    /** True when Spring's `@Scheduled` is on the class path. Needs a read action. */
    fun isPresent(project: Project): Boolean =
        JavaPsiFacade.getInstance(project).findClass(ScheduleReader.SCHEDULED, GlobalSearchScope.allScope(project)) != null

    /** Every `@Scheduled` method of the project's main sources, sorted by class and method. Needs a read action. */
    fun scan(project: Project): List<ScheduledMethod> {
        val facade = JavaPsiFacade.getInstance(project)
        val all = GlobalSearchScope.allScope(project)
        val scope = GlobalSearchScope.projectScope(project)
        val fileIndex = ProjectFileIndex.getInstance(project)
        val methods = listOf(ScheduleReader.SCHEDULED, ScheduleReader.SCHEDULES)
            .mapNotNull { facade.findClass(it, all) }
            .flatMap { AnnotatedElementsSearch.searchPsiMethods(it, scope).findAll() }
            .distinct()
            .filter { m -> m.containingFile?.virtualFile?.let { !fileIndex.isInTestSourceContent(it) } == true }
        return methods.mapNotNull { of(it, project) }.sortedWith(compareBy({ it.classLabel }, { it.method }))
    }

    /** The scheduled method [method] is, or null when it has no `@Scheduled`. Needs a read action. */
    fun of(method: PsiMethod, project: Project): ScheduledMethod? {
        ProgressManager.checkCanceled()
        val cls = method.containingClass ?: return null
        val schedules = annotations(method).mapNotNull { ScheduleReader.read(it, project) }
        if (schedules.isEmpty()) return null
        val jvmName = ClassUtil.getJVMClassName(cls) ?: cls.qualifiedName ?: return null
        return ScheduledMethod(
            className = jvmName,
            classLabel = jvmName.substringAfterLast('.').replace('$', '.'),
            packageName = jvmName.substringBeforeLast('.', ""),
            method = method.name,
            schedules = schedules,
            target = SmartPointerManager.createPointer<PsiElement>(method.navigationElement),
        )
    }

    /** `@Scheduled` annotations of [method], including those repeated in `@Schedules` (Java). */
    fun annotations(method: PsiMethod): List<UAnnotation> {
        val declaration = method.navigationElement.toUElementOfType<UMethod>() ?: method.toUElementOfType<UMethod>() ?: return emptyList()
        return declaration.uAnnotations.flatMap { annotation ->
            when (annotation.qualifiedName) {
                ScheduleReader.SCHEDULED -> listOf(annotation)
                ScheduleReader.SCHEDULES -> ((annotation.sourcePsi as? PsiAnnotation)?.findAttributeValue("value") as? PsiArrayInitializerMemberValue)
                    ?.initializers?.filterIsInstance<PsiAnnotation>()?.mapNotNull { it.toUElementOfType<UAnnotation>() }.orEmpty()
                else -> emptyList()
            }
        }
    }
}

/** What the Actuator's `/scheduledtasks` says about one task. */
data class LiveTask(
    val next: LocalDateTime?,
    val lastTime: LocalDateTime?,
    /** SUCCESS, ERROR or STARTED (Boot 3.4+); null before. */
    val lastStatus: String?,
    val lastError: String?,
)

/** The `/scheduledtasks` endpoint of a running application. */
object ActuatorScheduledTasks {
    /** Fetches and parses `/scheduledtasks` under [base]. Blocks: call off the EDT. */
    fun fetch(base: String): Result<Map<String, LiveTask>> = runCatching {
        val request = HttpRequest.newBuilder(URI.create(base.trimEnd('/') + "/scheduledtasks"))
            .timeout(Duration.ofSeconds(3))
            .header("Accept", "application/json")
            .GET().build()
        // polled while the window is open: closing the client ends its thread now instead of at some later GC
        val response = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(800)).build()
            .use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
        check(response.statusCode() == 200) { "HTTP ${response.statusCode()}" }
        parse(response.body())
    }

    /** Task name (`app.Jobs.cleanup`) to what the endpoint reports, over the cron, fixed delay, fixed rate and custom lists. */
    fun parse(json: String, zone: ZoneId = ZoneId.systemDefault()): Map<String, LiveTask> {
        val root = JsonParser.parseString(json).asJsonObject
        val out = LinkedHashMap<String, LiveTask>()
        for ((_, list) in root.entrySet()) {
            if (!list.isJsonArray) continue
            for (item in list.asJsonArray) {
                val task = item.obj() ?: continue
                val target = task.obj("runnable")?.str("target") ?: continue
                val last = task.obj("lastExecution")
                val error = last?.obj("exception")?.let { e ->
                    listOfNotNull(e.str("type")?.substringAfterLast('.'), e.str("message")).joinToString(": ")
                }
                out[target] = LiveTask(
                    next = time(task.obj("nextExecution")?.str("time"), zone),
                    lastTime = time(last?.str("time"), zone),
                    lastStatus = last?.str("status"),
                    lastError = error?.takeIf { it.isNotBlank() },
                )
            }
        }
        return out
    }

    private fun time(text: String?, zone: ZoneId): LocalDateTime? = text?.let {
        runCatching { OffsetDateTime.parse(it).atZoneSameInstant(zone).toLocalDateTime() }.getOrNull()
    }

    private fun JsonElement.obj(): JsonObject? = takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.obj(key: String): JsonObject? = get(key)?.obj()
    private fun JsonObject.str(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString
}
