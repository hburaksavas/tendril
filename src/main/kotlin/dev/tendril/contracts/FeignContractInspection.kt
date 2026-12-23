package dev.tendril.contracts

import com.intellij.codeInsight.intention.preview.IntentionPreviewInfo
import com.intellij.codeInspection.AbstractBaseUastLocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemDescriptor
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.uast.UastHintedVisitorAdapter
import dev.tendril.calls.Location
import dev.tendril.calls.ServiceCallsPopup
import dev.tendril.feign.FeignScanner
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.visitor.AbstractUastNonRecursiveVisitor

/**
 * A Feign method that does not fit the endpoint it calls: no such path or verb, a parameter or field one side needs and
 * the other does not send, types that do not match. See [ContractCheck] for what counts. Java and Kotlin.
 */
class FeignContractInspection : AbstractBaseUastLocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor =
        UastHintedVisitorAdapter.create(
            holder.file.language,
            object : AbstractUastNonRecursiveVisitor() {
                override fun visitClass(node: UClass): Boolean {
                    if (node.isInterface && FeignScanner.isClient(node.javaPsi)) check(node)
                    return false
                }

                private fun check(node: UClass) {
                    val reported = HashSet<Pair<PsiElement, String>>()
                    for ((call, checked) in FeignContracts.check(holder.project, node.javaPsi)) {
                        if (checked.findings.isEmpty()) continue
                        val method = call.method.element ?: continue
                        // a method inherited from another interface is marked on the client itself
                        val own = node.methods.firstOrNull { it.javaPsi == method || it.javaPsi.isEquivalentTo(method) }
                        val fixes = checked.target?.endpoint?.location
                            ?.let { arrayOf<LocalQuickFix>(OpenEndpoint(checked.target.endpoint.handler, it, checked.target.surface.projectPath)) }.orEmpty()
                        for (f in checked.findings) {
                            val place = (own?.let { anchor(it, f) } ?: node.uastAnchor?.sourcePsi) ?: continue
                            val text = if (own == null) "${method.name}: ${f.message}" else f.message
                            if (!reported.add(place to text)) continue
                            holder.registerProblem(
                                place, text, if (f.certain) ProblemHighlightType.WARNING else ProblemHighlightType.WEAK_WARNING, *fixes,
                            )
                        }
                    }
                }

                private fun anchor(method: UMethod, f: Finding): PsiElement? = when (f.place) {
                    Finding.Place.RESPONSE -> method.returnTypeReference?.sourcePsi
                    Finding.Place.PARAMETER -> method.uastParameters.getOrNull(f.param)?.sourcePsi
                    Finding.Place.MAPPING -> null
                }?.takeIf { it.isPhysical && it.textLength > 0 } ?: method.uastAnchor?.sourcePsi
            },
            arrayOf(UClass::class.java),
        )

    private class OpenEndpoint(private val handler: String, private val location: Location, private val projectPath: String) : LocalQuickFix {
        override fun getFamilyName() = "Open the called endpoint"
        override fun getName() = "Open $handler"
        override fun startInWriteAction() = false
        override fun generatePreview(project: Project, previewDescriptor: ProblemDescriptor): IntentionPreviewInfo = IntentionPreviewInfo.EMPTY
        override fun applyFix(project: Project, descriptor: ProblemDescriptor) = ServiceCallsPopup.navigate(project, location, projectPath)
    }
}
