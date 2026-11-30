package dev.tendril.scheduling

import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.codeInspection.AbstractBaseUastLocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.lang.java.JavaLanguage
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.searches.AnnotatedElementsSearch
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.uast.UastHintedVisitorAdapter
import dev.tendril.beans.addAnnotation
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.visitor.AbstractUastNonRecursiveVisitor

/**
 * `@Scheduled` methods never run unless something switches scheduling on: Spring Boot does not do it by itself. The
 * project (or a library it uses) needs `@EnableScheduling`, directly or through an annotation that carries it. The
 * quick fix adds it to the `@SpringBootApplication` class.
 */
class SchedulingNotEnabledInspection : AbstractBaseUastLocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor =
        UastHintedVisitorAdapter.create(
            holder.file.language,
            object : AbstractUastNonRecursiveVisitor() {
                override fun visitMethod(node: UMethod): Boolean {
                    val annotation = node.uAnnotations.firstOrNull {
                        it.qualifiedName == ScheduleReader.SCHEDULED || it.qualifiedName == ScheduleReader.SCHEDULES
                    } ?: return false
                    val project = holder.project
                    if (isEnabled(project)) return false
                    val anchor = annotation.sourcePsi ?: return false
                    val fixes = applicationClass(project)?.let { arrayOf<LocalQuickFix>(EnableSchedulingFix(it)) } ?: emptyArray()
                    holder.registerProblem(
                        anchor,
                        "Scheduling is not enabled: no @EnableScheduling in the project, so this method never runs",
                        ProblemHighlightType.WARNING,
                        *fixes,
                    )
                    return false
                }
            },
            arrayOf(UMethod::class.java),
        )

    companion object {
        const val ENABLE_SCHEDULING = "org.springframework.scheduling.annotation.EnableScheduling"
        private const val BOOT_APPLICATION = "org.springframework.boot.autoconfigure.SpringBootApplication"

        /**
         * True when some class carries `@EnableScheduling`, or an annotation meta-annotated with it, or when the
         * annotation is not on the class path (then this is not a Spring scheduling project to judge).
         */
        fun isEnabled(project: Project): Boolean = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(compute(project), PsiModificationTracker.getInstance(project))
        }

        private fun compute(project: Project): Boolean {
            val all = GlobalSearchScope.allScope(project)
            val enable = JavaPsiFacade.getInstance(project).findClass(ENABLE_SCHEDULING, all) ?: return true
            val users = AnnotatedElementsSearch.searchPsiClasses(enable, all).findAll()
            if (users.any { !it.isAnnotationType }) return true
            // one level of meta-annotation: @EnableScheduling on an annotation that a class uses
            return users.filter { it.isAnnotationType }.any { meta ->
                AnnotatedElementsSearch.searchPsiClasses(meta, all).findAll().any { !it.isAnnotationType }
            }
        }

        /** The one Java `@SpringBootApplication` class of the project, or null. */
        fun applicationClass(project: Project): PsiClass? {
            val boot = JavaPsiFacade.getInstance(project).findClass(BOOT_APPLICATION, GlobalSearchScope.allScope(project)) ?: return null
            return AnnotatedElementsSearch.searchPsiClasses(boot, GlobalSearchScope.projectScope(project)).findAll()
                .filter { it.navigationElement.language == JavaLanguage.INSTANCE }
                .singleOrNull()
        }
    }
}

private class EnableSchedulingFix(target: PsiClass) : LocalQuickFix {
    private val name = target.name ?: "the application class"
    private val pointer = SmartPointerManager.getInstance(target.project).createSmartPsiElementPointer(target)

    override fun getFamilyName() = "Tendril: enable scheduling"
    override fun getName() = "Add @EnableScheduling to '$name'"
    override fun generatePreview(project: Project, previewDescriptor: ProblemDescriptor) = IntentionPreviewInfo.EMPTY
    override fun startInWriteAction() = false

    override fun applyFix(project: Project, descriptor: ProblemDescriptor) {
        addAnnotation(project, pointer.element ?: return, SchedulingNotEnabledInspection.ENABLE_SCHEDULING)
    }
}
