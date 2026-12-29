package dev.tendril.messages

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionProvider
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.CompletionType
import com.intellij.codeInsight.completion.CompletionUtilCore
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder
import com.intellij.codeInspection.AbstractBaseUastLocalInspectionTool
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.icons.AllIcons
import com.intellij.lang.properties.parsing.PropertiesTokenTypes
import com.intellij.lang.properties.psi.Property
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.patterns.PlatformPatterns
import com.intellij.patterns.XmlPatterns
import com.intellij.patterns.uast.injectionHostUExpression
import com.intellij.psi.*
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.LocalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import dev.tendril.CodeStructureTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlAttributeValue
import com.intellij.uast.UastHintedVisitorAdapter
import com.intellij.util.ProcessingContext
import org.jetbrains.uast.UAnnotation
import org.jetbrains.uast.UBinaryExpression
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UEnumConstant
import org.jetbrains.uast.UMethod
import org.jetbrains.uast.UResolvable
import org.jetbrains.uast.UReturnExpression
import org.jetbrains.uast.UastBinaryOperator
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UExpression
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.UNamedExpression
import org.jetbrains.uast.UPolyadicExpression
import org.jetbrains.uast.UastCallKind
import org.jetbrains.uast.expressions.UInjectionHost
import org.jetbrains.uast.getParentOfType
import org.jetbrains.uast.toUElement
import org.jetbrains.uast.visitor.AbstractUastNonRecursiveVisitor

/**
 * Strings in code that name a message key: the first argument of `MessageSource.getMessage(...)` /
 * `MessageSourceAccessor.getMessage(...)`, of `new DefaultMessageSourceResolvable(...)`, and the `{key}` of a constraint
 * annotation's `message`, and the argument of an enum constant whose value code passes to one of those
 * (`USER_NOT_FOUND("error.user.not-found")` with `getMessage(code.getKey(), ...)`). Java and Kotlin.
 */
internal object MessageKeyPositions {
    private const val MESSAGE_SOURCE = "org.springframework.context.MessageSource"
    private const val ACCESSOR = "org.springframework.context.support.MessageSourceAccessor"
    private const val RESOLVABLE = "org.springframework.context.support.DefaultMessageSourceResolvable"
    private val BRACED = Regex("""^\{\s*([A-Za-z0-9_.\-]+)\s*}?$""") // `}` may not be typed yet

    /** The key a string literal names and its range in [host], or null when the literal is not a message key. */
    fun keyIn(host: PsiLanguageInjectionHost): Pair<String, TextRange>? {
        val literal = host.toUElement() as? UInjectionHost ?: return null
        if (!literal.isString) return null
        val value = literal.evaluateToString() ?: return null
        val valueRange = ElementManipulators.getValueTextRange(host)
        val parent = (literal as UElement).uastParent

        // @NotNull(message = "{user.name.required}")
        if (parent is UNamedExpression && parent.name == "message" && parent.uastParent is UAnnotation) {
            val m = BRACED.matchEntire(value) ?: return null
            val g = m.groups[1] ?: return null
            return g.value to TextRange(valueRange.startOffset + g.range.first, valueRange.startOffset + g.range.last + 1)
        }

        if (value.isBlank() || ' ' in value.trim()) return null

        // enum ErrorCode { USER_NOT_FOUND("error.user.not-found"); ... }
        if (parent is UEnumConstant) {
            if (!MessageBundles.hasBundles(host.project)) return null
            val index = parent.valueArguments.indexOfFirst { it.sourcePsi == host }.takeIf { it >= 0 } ?: argumentIndex(host)
            return if (index >= 0 && carriesKey(parent, index)) value to valueRange else null
        }

        val call = parent as? UCallExpression ?: return null
        if (call.valueArguments.firstOrNull()?.sourcePsi != host) return null
        if (!isMessageCall(call)) return null
        return value to valueRange
    }

    /** Kotlin enum entries have no UAST arguments: the place of `"key"` among the entry's `(arguments)`. */
    private fun argumentIndex(host: PsiElement): Int {
        val argument = host.parent ?: return -1
        val list = argument.parent ?: return -1
        if (!list.text.startsWith("(")) return -1
        return list.children.filter { it.javaClass == argument.javaClass }.indexOf(argument)
    }

    /** The [index]th constructor argument of an enum constant ends up as the key of a message call somewhere. */
    private fun carriesKey(constant: UEnumConstant, index: Int): Boolean {
        // Kotlin enum entries do not resolve to their constructor: take the one that fits the arguments
        val constructor = constant.resolve()
            ?: constant.getParentOfType<UClass>()?.javaPsi?.constructors
                ?.filter { it.parameterList.parametersCount > index }
                ?.singleOrNull()
        val parameter = constructor?.parameterList?.parameters?.getOrNull(index) ?: return false
        val source = parameter.navigationElement
        return CachedValuesManager.getCachedValue(source) {
            CachedValueProvider.Result.create(computeCarriesKey(source), *messageDependencies(source.project))
        }
    }

    private fun computeCarriesKey(parameter: PsiElement): Boolean {
        // the parameter (a Kotlin `val`), the fields it is assigned to, and getters returning those fields
        val carriers = mutableListOf(parameter)
        for (ref in ReferencesSearch.search(parameter, LocalSearchScope(parameter.containingFile)).findAll()) {
            val assignment = ref.element.toUElement()?.uastParent as? UBinaryExpression ?: continue
            if (assignment.operator != UastBinaryOperator.ASSIGN || assignment.rightOperand.sourcePsi != ref.element) continue
            val field = (assignment.leftOperand as? UResolvable)?.resolve() as? PsiField ?: continue
            carriers += field
            for (fieldRef in ReferencesSearch.search(field, LocalSearchScope(parameter.containingFile)).findAll()) {
                if (fieldRef.element.toUElement()?.uastParent !is UReturnExpression) continue
                val getter = fieldRef.element.toUElement()?.getParentOfType<UMethod>()?.javaPsi ?: continue
                if (!getter.hasParameters()) carriers += getter
            }
        }
        // only the files that ask for a message: a getter such as getCode() has references all over a project
        val scope = GlobalSearchScope.filesScope(parameter.project, messageFiles(parameter.project))
        return carriers.any { carrier -> ReferencesSearch.search(carrier, scope).anyMatch { isMessageArgument(it.element) } }
    }

    private fun messageDependencies(project: Project): Array<Any> {
        val tracker = CodeStructureTracker.getInstance(project)
        return arrayOf(tracker, tracker.jvmEdits)
    }

    /** The files that name a message call, from the word index. */
    private fun messageFiles(project: Project): Collection<VirtualFile> = CachedValuesManager.getManager(project).getCachedValue(project) {
        val found = LinkedHashSet<VirtualFile>()
        for (word in listOf("getMessage", RESOLVABLE.substringAfterLast('.'))) {
            PsiSearchHelper.getInstance(project).processCandidateFilesForText(
                GlobalSearchScope.projectScope(project), UsageSearchContext.IN_CODE, true, word,
            ) { found.add(it); true }
        }
        CachedValueProvider.Result.create(found, *messageDependencies(project))
    }

    /** [element] is (part of) the first argument of a message call: `getMessage(code.getKey(), ...)`. */
    private fun isMessageArgument(element: PsiElement): Boolean {
        var e: PsiElement? = element
        repeat(4) {
            val current = e ?: return false
            val call = current.toUElement()?.uastParent as? UCallExpression
            if (call != null && call.valueArguments.firstOrNull()?.sourcePsi == current) return isMessageCall(call)
            e = current.parent
        }
        return false
    }

    private fun isMessageCall(call: UCallExpression): Boolean {
        if (call.kind == UastCallKind.CONSTRUCTOR_CALL) {
            return call.classReference?.resolvedName == RESOLVABLE.substringAfterLast('.') ||
                call.returnType?.canonicalText == RESOLVABLE
        }
        if (call.methodName != "getMessage") return false
        val owner = call.resolve()?.containingClass ?: return false
        return owner.qualifiedName == ACCESSOR ||
            com.intellij.psi.util.InheritanceUtil.isInheritor(owner, MESSAGE_SOURCE)
    }
}

/** Ctrl+Click from a message key in code to its entries in every locale. */
class MessageKeyReferenceContributor : PsiReferenceContributor() {
    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        registrar.registerUastReferenceProvider(
            injectionHostUExpression(),
            uastInjectionHostReferenceProvider { _, host ->
                MessageKeyPositions.keyIn(host)?.let { (_, range) -> arrayOf<PsiReference>(MessageKeyReference(host, range)) }
                    ?: PsiReference.EMPTY_ARRAY
            },
            PsiReferenceRegistrar.LOWER_PRIORITY,
        )
    }
}

/** Ctrl+Click from `#{key}` in a Thymeleaf template to its entries. */
class ThymeleafMessageReferenceContributor : PsiReferenceContributor() {
    override fun registerReferenceProviders(registrar: PsiReferenceRegistrar) {
        registrar.registerReferenceProvider(
            XmlPatterns.xmlAttributeValue(),
            object : PsiReferenceProvider() {
                override fun getReferencesByElement(element: PsiElement, context: ProcessingContext): Array<PsiReference> {
                    if ("#{" !in element.text) return PsiReference.EMPTY_ARRAY
                    return MessageUsages.thymeleafKeys(element.text)
                        .map { (_, range) -> MessageKeyReference(element, range) }
                        .toTypedArray()
                }
            },
        )
    }
}

internal class MessageKeyReference(element: PsiElement, range: TextRange) :
    PsiPolyVariantReferenceBase<PsiElement>(element, range, true) {

    val key: String get() = rangeInElement.substring(element.text)

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        MessageBundles.definitions(element.project, key).map { PsiElementResolveResult(it) }.toTypedArray()

    override fun isReferenceTo(element: PsiElement): Boolean =
        element is Property && element.unescapedKey == key && multiResolve(false).any { it.element == element }
}

/** Key completion in message positions of code (`getMessage("`, `message = "{`) and in Thymeleaf `#{`. */
class MessageKeyCompletionContributor : CompletionContributor() {
    init {
        extend(CompletionType.BASIC, PlatformPatterns.psiElement(), object : CompletionProvider<CompletionParameters>() {
            override fun addCompletions(parameters: CompletionParameters, context: ProcessingContext, result: CompletionResultSet) {
                val position = parameters.position
                val project = position.project
                val dummy = CompletionUtilCore.DUMMY_IDENTIFIER_TRIMMED

                val attribute = PsiTreeUtil.getParentOfType(position, XmlAttributeValue::class.java, false)
                val typed: String = if (attribute != null) {
                    val before = attribute.text.substringBefore(dummy)
                    val open = before.lastIndexOf("#{")
                    if (open < 0) return
                    before.substring(open + 2).trimStart().takeIf { '}' !in it && '(' !in it } ?: return
                } else {
                    val host = PsiTreeUtil.getParentOfType(position, PsiLanguageInjectionHost::class.java, false) ?: return
                    val (key, _) = MessageKeyPositions.keyIn(host) ?: return
                    key.substringBefore(dummy)
                }
                if (!MessageBundles.hasBundles(project)) return
                val matcher = result.withPrefixMatcher(typed)
                for ((key, text) in MessageBundles.keysWithText(project)) {
                    matcher.addElement(LookupElementBuilder.create(key).withTailText("  " + text.take(60), true))
                }
                matcher.stopHere()
            }
        })
    }
}

/** A key in a message bundle -> the code and templates that use it. */
class MessageKeyLineMarkerProvider : RelatedItemLineMarkerProvider() {
    override fun getName() = "Tendril: message key to its usages"

    override fun collectNavigationMarkers(element: PsiElement, result: MutableCollection<in RelatedItemLineMarkerInfo<*>>) {
        if (element.node?.elementType != PropertiesTokenTypes.KEY_CHARACTERS) return
        val property = element.parent as? Property ?: return
        val key = property.unescapedKey ?: return
        MessageBundles.bundleOf(element.containingFile ?: return) ?: return
        val usages = MessageUsages.cached(element.project, key)
        if (usages.isEmpty()) return
        result.add(
            NavigationGutterIconBuilder.create(AllIcons.Gutter.ImplementedMethod)
                .setTargets(usages)
                .setTooltipText("<html><b>${key.replace("<", "&lt;")}</b> is used in ${usages.size} place${if (usages.size == 1) "" else "s"}</html>")
                .setPopupTitle("Usages of '$key'")
                .createLineMarkerInfo(element),
        )
    }
}

/**
 * In a message bundle: a key that another locale of the same bundle lacks, and a key nothing in code or templates
 * uses (keys Spring and Bean Validation resolve on their own, such as `NotNull.user.name`, are left alone).
 */
class MessageBundleInspection : LocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val bundle = MessageBundles.bundleOf(holder.file) ?: return PsiElementVisitor.EMPTY_VISITOR
        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is Property) return
                val key = element.unescapedKey ?: return
                val keyElement = element.firstChild ?: return

                // an empty default file is only there so Spring Boot sets up the MessageSource: not a locale to fill
                val missing = bundle.files.filter { (locale, file) ->
                    file != holder.file.originalFile &&
                        !(locale.isEmpty() && file.properties.isEmpty()) &&
                        file.findPropertyByKey(key) == null
                }
                if (missing.isNotEmpty() && bundle.files.size > 1) {
                    holder.registerProblem(
                        keyElement,
                        "'$key' is missing in ${missing.values.joinToString { it.name }}",
                        ProblemHighlightType.WARNING,
                    )
                }
                if (!MessageBundles.isImplicit(key) && !isUsed(holder.project, key)) {
                    holder.registerProblem(keyElement, "Message key '$key' is not used", ProblemHighlightType.LIKE_UNUSED_SYMBOL)
                }
            }
        }
    }

    private fun isUsed(project: Project, key: String): Boolean = MessageUsages.cached(project, key).isNotEmpty()
}

/** A message key in code that no bundle defines. Java and Kotlin. */
class UnknownMessageKeyInspection : AbstractBaseUastLocalInspectionTool() {
    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        if (!MessageBundles.hasBundles(holder.project)) return PsiElementVisitor.EMPTY_VISITOR
        return UastHintedVisitorAdapter.create(
            holder.file.language,
            object : AbstractUastNonRecursiveVisitor() {
                override fun visitLiteralExpression(node: ULiteralExpression): Boolean = check(node).let { true }
                override fun visitPolyadicExpression(node: UPolyadicExpression): Boolean = check(node).let { true }

                private fun check(node: UExpression) {
                    val host = node.sourcePsi as? PsiLanguageInjectionHost ?: return
                    val (key, range) = MessageKeyPositions.keyIn(host) ?: return
                    if (MessageBundles.isImplicit(key)) return
                    if (MessageBundles.definitions(holder.project, key).isNotEmpty()) return
                    holder.registerProblem(
                        host, "Message key '$key' is not defined in any message bundle",
                        ProblemHighlightType.WARNING, range,
                    )
                }
            },
            arrayOf(ULiteralExpression::class.java, UPolyadicExpression::class.java),
        )
    }
}
