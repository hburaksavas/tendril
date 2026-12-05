package dev.tendril.appdata

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiWhiteSpace
import dev.tendril.jpa.EntityModels
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.evaluateString
import org.jetbrains.uast.getUastParentOfType
import org.jetbrains.uast.toUElement

/** The text of a Spring Data `@Query`, ready to run in the application. */
internal data class RunnableQuery(val text: String, val native: Boolean)

internal object RunnableQueries {
    const val QUERY = "org.springframework.data.jpa.repository.Query"
    private val ENTITY_NAME = Regex("""#\{\s*#entityName\s*}""")

    /** The `@Query` of the method around [offset] (on its annotation, its signature or in its body), or null. */
    fun at(file: PsiFile, offset: Int): RunnableQuery? {
        val element = file.findElementAt(offset)?.takeIf { it !is PsiWhiteSpace }
            ?: file.findElementAt(maxOf(0, offset - 1)) ?: return null
        // inside the method, or on its @Query annotation (which UAST puts under the method too)
        val method = element.getUastParentOfType<UMethod>()
            ?: element.getUastParentOfType<UAnnotation>()?.uastParent as? UMethod ?: return null
        return of(method.javaPsi)
    }

    /** `#{#entityName}` becomes the entity the repository manages. Needs a read action. */
    fun of(method: PsiMethod): RunnableQuery? {
        val annotation = (method.getAnnotation(QUERY) ?: return null).toUElement() as? UAnnotation ?: return null
        val text = annotation.findAttributeValue("value")?.evaluateString()?.takeIf { it.isNotBlank() } ?: return null
        val native = annotation.findAttributeValue("nativeQuery")?.evaluate() == true
        val entity = if (ENTITY_NAME.containsMatchIn(text)) {
            EntityModels.get(method.project).domainTypeOf(method)?.entityName
        } else null
        return RunnableQuery(entity?.let { text.replace(ENTITY_NAME, it) } ?: text, native)
    }
}

/**
 * Right-click | Run Query in App on a repository method with `@Query`: opens the query in the App Data window (JPQL,
 * or SQL for a native query), asks for its parameters, and runs it in the running application, read-only by default.
 */
class RunQueryInAppAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val editor = e.getData(CommonDataKeys.EDITOR)
        val file = e.getData(CommonDataKeys.PSI_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && editor != null && file != null &&
            RunnableQueries.at(file, editor.caretModel.offset) != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return
        val file = e.getData(CommonDataKeys.PSI_FILE) ?: return
        val query = RunnableQueries.at(file, editor.caretModel.offset) ?: return
        AppDataToolWindowFactory.open(project, if (query.native) AppDataTab.SQL else AppDataTab.JPQL, query.text)
    }
}
