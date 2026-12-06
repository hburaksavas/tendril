package dev.tendril.hints

import com.intellij.codeInsight.hints.declarative.HintFormat
import com.intellij.codeInsight.hints.declarative.InlayHintsCollector
import com.intellij.codeInsight.hints.declarative.InlayHintsProvider
import com.intellij.codeInsight.hints.declarative.InlayTreeSink
import com.intellij.codeInsight.hints.declarative.InlineInlayPosition
import com.intellij.codeInsight.hints.declarative.SharedBypassCollector
import com.intellij.openapi.editor.Editor
import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import dev.tendril.beans.SpringNames
import dev.tendril.feign.FeignResolver
import dev.tendril.feign.FeignScanner
import dev.tendril.scheduling.ScheduleReader
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.evaluateString
import org.jetbrains.uast.getContainingUClass
import org.jetbrains.uast.toUElementOfType

/**
 * Inline text after a Spring annotation, in Java and Kotlin. One subclass per kind of hint, so each can be switched
 * off on its own in Settings | Editor | Inlay Hints.
 */
abstract class SpringAnnotationHints : InlayHintsProvider {

    /** The qualified names of the annotations this provider adds text to. */
    protected abstract val annotations: Set<String>

    /** The text for [annotation], or null for none. Runs in a read action, on UAST so that Java and Kotlin share it. */
    abstract fun hint(annotation: UAnnotation): String?

    final override fun createCollector(file: PsiFile, editor: Editor): InlayHintsCollector =
        object : SharedBypassCollector {
            override fun collectFromElement(element: PsiElement, sink: InlayTreeSink) {
                if (!isAnnotation(element)) return
                val annotation = element.toUElementOfType<UAnnotation>() ?: return
                if (annotation.qualifiedName !in annotations) return
                val text = hint(annotation) ?: return
                sink.addPresentation(InlineInlayPosition(element.textRange.endOffset, true), hintFormat = HintFormat.default) {
                    text(text)
                }
            }
        }

    private fun isAnnotation(element: PsiElement) =
        element is PsiAnnotation || element.node?.elementType?.toString() == "ANNOTATION_ENTRY"
}

/** `@Value("${a.b}")` -> the value `a.b` has in the profile chosen in the Feign window. */
class ValueHints : SpringAnnotationHints() {
    override val annotations = setOf("org.springframework.beans.factory.annotation.Value")

    override fun hint(annotation: UAnnotation): String? {
        val raw = annotation.findAttributeValue("value")?.evaluateString() ?: return null
        val project = annotation.sourcePsi?.project ?: return null
        val value = resolvedValue(raw) { FeignResolver.substitute(project, it, FeignResolver.selectedProfile(project)) }
        val env = envOverride(raw) { name -> dev.tendril.config.DeploymentEnv.byName(project)[name]?.firstOrNull()?.file?.name }
        return listOfNotNull(value, env).joinToString("  ·  ").takeIf { it.isNotEmpty() }
    }

    companion object {
        private val KEY = Regex("""\$\{\s*([^}:\s]+)""")

        /**
         * The environment variable that overrides the one key of [raw] (`${server.port}` -> `env SERVER_PORT`), with the
         * deployment file that sets it when [setIn] names one. Null for none or several placeholders, an expression or a
         * key that is an environment variable already.
         */
        fun envOverride(raw: String, setIn: (String) -> String?): String? {
            if ("#{" in raw) return null
            val key = KEY.findAll(raw).map { it.groupValues[1] }.distinct().singleOrNull() ?: return null
            if ('.' !in key && '-' !in key) return null
            val name = dev.tendril.config.EnvNames.envNameOf(key)
            return "env $name" + (setIn(name)?.let { " set in $it" } ?: "")
        }

        private val SECRET = Regex("(secret|password|passwd|token|credential|private[-._]?key|api[-._]?key)", RegexOption.IGNORE_CASE)

        /**
         * The text to show for the placeholder [raw], or null when there is nothing to add: no placeholder, an
         * expression (`#{...}`), something unresolved, or no difference. Values of keys that look like secrets are
         * not shown.
         */
        fun resolvedValue(raw: String, substitute: (String) -> Pair<String, List<String>>): String? {
            if ("\${" !in raw || "#{" in raw) return null
            val (resolved, unresolved) = substitute(raw)
            if (unresolved.isNotEmpty() || resolved == raw || resolved.isBlank()) return null
            val shown = if (SECRET.containsMatchIn(raw)) "••••••" else resolved
            return "→ " + if (shown.length > 60) shown.take(57) + "…" else shown
        }
    }
}

/** `@FeignClient(...)` -> the address it resolves to in the chosen profile. */
class FeignHints : SpringAnnotationHints() {
    override val annotations = setOf(
        SpringNames.FEIGN_CLIENT, "org.springframework.cloud.netflix.feign.FeignClient",
    )

    override fun hint(annotation: UAnnotation): String? {
        val cls = annotation.getContainingUClass()?.javaPsi ?: return null
        val def = FeignScanner.defOf(cls) ?: return null
        val project = cls.project
        val info = FeignResolver.resolve(project, def, FeignResolver.selectedProfile(project))
        val url = info.resolution.url ?: return null
        return "→ " + url + info.path.takeIf { it.isNotBlank() }?.let { "/" + it.trim('/') }.orEmpty()
    }
}

/** `@Scheduled(...)` -> when it runs next, or how often. */
class ScheduledHints : SpringAnnotationHints() {
    override val annotations = setOf("org.springframework.scheduling.annotation.Scheduled")

    override fun hint(annotation: UAnnotation): String? {
        val project = annotation.sourcePsi?.project ?: return null
        val schedule = ScheduleReader.read(annotation, project) ?: return null
        return when {
            schedule.disabled -> "disabled"
            schedule.kind == "cron" -> schedule.next?.let { "next: $it" }
            else -> schedule.text
        }
    }

    companion object {
        /** Spring accepts plain milliseconds or an ISO-8601 duration (`PT30S`) in the `...String` attributes. */
        fun parseDuration(text: String): Long? = ScheduleReader.parseDuration(text)

        fun formatMillis(millis: Long): String = ScheduleReader.formatMillis(millis)
    }
}

/** `@Transactional` -> propagation, access mode and the other attributes that are not the default. */
class TransactionalHints : SpringAnnotationHints() {
    override val annotations = setOf(
        "org.springframework.transaction.annotation.Transactional", "jakarta.transaction.Transactional",
        "javax.transaction.Transactional",
    )

    override fun hint(annotation: UAnnotation): String? {
        fun constant(name: String) = annotation.findAttributeValue(name)?.sourcePsi?.text?.substringAfterLast('.')?.trim()
        val jakarta = annotation.qualifiedName != "org.springframework.transaction.annotation.Transactional"
        val classes = annotation.findAttributeValue("rollbackFor")?.sourcePsi?.text
            ?.let { Regex("([A-Za-z_][A-Za-z0-9_]*)(?:::class|\\.class)").findAll(it).map { m -> m.groupValues[1] }.toList() }
            .orEmpty()
        return summary(
            propagation = if (jakarta) constant("value") else constant("propagation"),
            isolation = constant("isolation"),
            readOnly = annotation.findAttributeValue("readOnly")?.evaluate() as? Boolean ?: false,
            timeout = (annotation.findAttributeValue("timeout")?.evaluate() as? Number)?.toInt()?.takeIf { it >= 0 },
            rollbackFor = classes,
        )
    }

    companion object {
        /** `REQUIRED · read-only`, with isolation, timeout and `rollbackFor` appended when they are set. */
        fun summary(propagation: String?, isolation: String?, readOnly: Boolean, timeout: Int?, rollbackFor: List<String>): String =
            buildList {
                add(propagation?.takeIf { it.isNotBlank() } ?: "REQUIRED")
                add(if (readOnly) "read-only" else "read-write")
                isolation?.takeIf { it.isNotBlank() && it != "DEFAULT" }?.let { add(it) }
                timeout?.let { add("${it}s timeout") }
                if (rollbackFor.isNotEmpty()) add("rollback on ${rollbackFor.joinToString()}")
            }.joinToString(" · ")
    }
}
