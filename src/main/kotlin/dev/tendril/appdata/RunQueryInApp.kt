package dev.tendril.appdata

import com.intellij.codeInsight.daemon.GutterIconNavigationHandler
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.InheritanceUtil
import dev.tendril.jpa.EntityModels
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.getUParentForIdentifier
import org.jetbrains.uast.evaluateString
import org.jetbrains.uast.getUastParentOfType
import org.jetbrains.uast.toUElement

/** A query written in the code, ready to run in the application: JPQL, or native SQL. */
internal data class RunnableQuery(val text: String, val native: Boolean)

/**
 * Queries in the code that can run in the application:
 * - Spring Data `@Query` on a repository method (`#{#entityName}` filled in), `@NamedQuery` and `@NamedNativeQuery`;
 * - the string given to `EntityManager.createQuery` (JPQL) or `createNativeQuery`, to a `JdbcTemplate` /
 *   `NamedParameterJdbcTemplate` method, or to `JdbcClient.sql` (SQL). Constants and concatenated constants count.
 */
internal object RunnableQueries {
    const val QUERY = "org.springframework.data.jpa.repository.Query"
    private val ENTITY_NAME = Regex("""#\{\s*#entityName\s*}""")

    private val NAMED_QUERY = setOf("jakarta.persistence.NamedQuery", "javax.persistence.NamedQuery")
    private val NAMED_NATIVE_QUERY = setOf("jakarta.persistence.NamedNativeQuery", "javax.persistence.NamedNativeQuery")

    private val ENTITY_MANAGERS = listOf(
        "jakarta.persistence.EntityManager", "javax.persistence.EntityManager", "org.hibernate.query.QueryProducer",
    )
    private val JDBC_TYPES = listOf(
        "org.springframework.jdbc.core.JdbcOperations",
        "org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations",
        "org.springframework.jdbc.core.simple.JdbcClient",
    )
    private val JDBC_METHODS = setOf(
        "query", "queryForList", "queryForObject", "queryForMap", "queryForRowSet", "queryForStream", "update",
        "execute", "batchUpdate", "sql",
    )

    /** Method names worth resolving: a cheap filter for the gutter pass, which visits every call. */
    val CALL_NAMES = JDBC_METHODS + setOf("createQuery", "createNativeQuery")

    /** The query at [offset]: in a query call's arguments, on a query annotation, or anywhere in a `@Query` method. */
    fun at(file: PsiFile, offset: Int): RunnableQuery? {
        val element = file.findElementAt(offset)?.takeIf { it !is PsiWhiteSpace }
            ?: file.findElementAt(maxOf(0, offset - 1)) ?: return null
        var call = element.getUastParentOfType<UCallExpression>()
        while (call != null) {
            ofCall(call)?.let { return it }
            call = call.sourcePsi?.getUastParentOfType<UCallExpression>(strict = true)
        }
        element.getUastParentOfType<UAnnotation>()?.let { annotation -> ofAnnotation(annotation)?.let { return it } }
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

    /** `@NamedQuery(query = ...)` (JPQL) or `@NamedNativeQuery(query = ...)` (SQL). */
    fun ofAnnotation(annotation: UAnnotation): RunnableQuery? {
        val name = annotation.qualifiedName ?: return null
        val native = when (name) {
            in NAMED_QUERY -> false
            in NAMED_NATIVE_QUERY -> true
            else -> return null
        }
        val text = annotation.findAttributeValue("query")?.evaluateString()?.takeIf { it.isNotBlank() } ?: return null
        return RunnableQuery(text, native)
    }

    /** The statement given to a JPA or JDBC call, when it is a constant. */
    fun ofCall(call: UCallExpression): RunnableQuery? {
        val name = call.methodName ?: return null
        if (name !in CALL_NAMES) return null
        val owner = call.resolve()?.containingClass ?: return null
        val native = when {
            (name == "createQuery" || name == "createNativeQuery") && ENTITY_MANAGERS.any { isA(owner, it) } -> name == "createNativeQuery"
            name in JDBC_METHODS && JDBC_TYPES.any { isA(owner, it) } -> true
            else -> return null
        }
        val text = statementArgument(call)?.evaluateString()?.takeIf { it.isNotBlank() } ?: return null
        return RunnableQuery(text, native)
    }

    /** The first String argument: the statement in every method above (`createQuery(String, Class)`, `query(String, ...)`). */
    private fun statementArgument(call: UCallExpression): UExpression? =
        call.valueArguments.firstOrNull { it.getExpressionType()?.canonicalText == "java.lang.String" }

    private fun isA(cls: PsiClass, name: String) = cls.qualifiedName == name || InheritanceUtil.isInheritor(cls, name)

    /** Opens [query] in the App Data window: SQL for native queries, JPQL for the rest. */
    fun open(project: com.intellij.openapi.project.Project, query: RunnableQuery) =
        AppDataToolWindowFactory.open(project, if (query.native) AppDataTab.SQL else AppDataTab.JPQL, query.text)
}

/**
 * Right-click | Run Query in App on a query in the code (see [RunnableQueries]): opens it in the App Data window (JPQL,
 * or SQL for a native one), asks for its parameters, and runs it in the running application, read-only by default.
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
        RunnableQueries.open(project, query)
    }
}

/**
 * A Run icon in the gutter on each query in the code: on the name of a `@Query` / `@NamedQuery` /
 * `@NamedNativeQuery` annotation and on the method name of a `createQuery`, `JdbcTemplate` or `JdbcClient` call.
 */
class RunQueryLineMarkerProvider : LineMarkerProviderDescriptor() {
    override fun getName() = "Tendril: run query in the application"

    override fun getIcon() = AllIcons.Actions.Execute

    // Finding a query resolves the call, which is too slow for the first pass: the icons come with the slow one.
    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

    override fun collectSlowLineMarkers(elements: MutableList<out PsiElement>, result: MutableCollection<in LineMarkerInfo<*>>) {
        for (element in elements) {
            com.intellij.openapi.progress.ProgressManager.checkCanceled()
            markerOf(element)?.let(result::add)
        }
    }

    private fun markerOf(element: PsiElement): LineMarkerInfo<*>? {
        // only identifiers (leaves): an annotation's name or a called method's name
        if (element.firstChild != null) return null
        val text = element.text
        if (text != "Query" && text != "NamedQuery" && text != "NamedNativeQuery" && text !in RunnableQueries.CALL_NAMES) return null
        if (queryOf(element) == null) return null
        val handler = GutterIconNavigationHandler<PsiElement> { _, e ->
            queryOf(e)?.let { RunnableQueries.open(e.project, it) }
        }
        return LineMarkerInfo(
            element, element.textRange, AllIcons.Actions.Execute,
            { "Run query in the application" }, handler, GutterIconRenderer.Alignment.LEFT,
            { "Run query in the application" },
        )
    }

    private fun queryOf(identifier: PsiElement): RunnableQuery? {
        if (identifier.text in RunnableQueries.CALL_NAMES) {
            val call = getUParentForIdentifier(identifier) as? UCallExpression
                ?: identifier.getUastParentOfType<UCallExpression>() ?: return null
            if (call.methodIdentifier?.sourcePsi?.textRange != identifier.textRange) return null
            return RunnableQueries.ofCall(call)
        }
        val annotation = identifier.getUastParentOfType<UAnnotation>() ?: return null
        if (annotationNameOf(annotation)?.textRange != identifier.textRange) return null
        return if (annotation.qualifiedName == RunnableQueries.QUERY) {
            (annotation.uastParent as? UMethod)?.let { RunnableQueries.of(it.javaPsi) }
        } else RunnableQueries.ofAnnotation(annotation)
    }

    /** The identifier of an annotation's name (`Query` in `@Query` or `@org...Query`). */
    private fun annotationNameOf(annotation: UAnnotation): PsiElement? {
        val psi = annotation.sourcePsi ?: return null
        if (psi is com.intellij.psi.PsiAnnotation) return psi.nameReferenceElement?.referenceNameElement
        val short = annotation.qualifiedName?.substringAfterLast('.') ?: return null
        return com.intellij.psi.util.PsiTreeUtil.collectElements(psi) { it.firstChild == null && it.text == short }.firstOrNull()
    }
}
