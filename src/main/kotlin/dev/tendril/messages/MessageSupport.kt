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
import com.intellij.openapi.util.TextRange
import com.intellij.patterns.PlatformPatterns
import com.intellij.patterns.XmlPatterns
import com.intellij.patterns.uast.injectionHostUExpression
import com.intellij.psi.*
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlAttributeValue
import com.intellij.uast.UastHintedVisitorAdapter
import com.intellij.util.ProcessingContext
import org.jetbrains.uast.UAnnotation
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
 * annotation's `message`. Java and Kotlin.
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

        val call = parent as? UCallExpression ?: return null
        if (call.valueArguments.firstOrNull()?.sourcePsi != host) return null
        if (!isMessageCall(call)) return null
        if (value.isBlank() || ' ' in value.trim()) return null
        return value to valueRange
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
        val usages = MessageUsages.find(element.project, key)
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

    private fun isUsed(project: com.intellij.openapi.project.Project, key: String): Boolean {
        // one search per key and change of the project, shared by the locale files of the bundle
        val cache = CachedValuesManager.getManager(project).getCachedValue(project) {
            CachedValueProvider.Result.create(java.util.concurrent.ConcurrentHashMap<String, Boolean>(), PsiModificationTracker.MODIFICATION_COUNT)
        }
        return cache.getOrPut(key) { MessageUsages.find(project, key, limit = 1).isNotEmpty() }
    }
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
