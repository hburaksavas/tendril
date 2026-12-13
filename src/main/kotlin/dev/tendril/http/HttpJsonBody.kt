package dev.tendril.http

import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.intellij.codeInsight.hint.HintManager
import com.intellij.extapi.psi.ASTWrapperPsiElement
import com.intellij.lang.ASTNode
import com.intellij.lang.Language
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.lang.injection.MultiHostInjector
import com.intellij.lang.injection.MultiHostRegistrar
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.util.TextRange
import com.intellij.psi.AbstractElementManipulator
import com.intellij.psi.LiteralTextEscaper
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.impl.source.tree.injected.InjectedLanguageEditorUtil
import com.intellij.psi.PsiFileFactory
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.util.PsiTreeUtil

/** The body of a request in a `.http` file: JSON is injected into it when it is an object or an array. */
class HttpBody(node: ASTNode) : ASTWrapperPsiElement(node), PsiLanguageInjectionHost {

    override fun isValidHost() = true

    override fun updateText(text: String): PsiLanguageInjectionHost {
        val file = PsiFileFactory.getInstance(project).createFileFromText("body.http", HttpFileType, "GET http://localhost\n\n$text")
        val body = PsiTreeUtil.findChildOfType(file, HttpBody::class.java) ?: return this
        return replace(body) as PsiLanguageInjectionHost
    }

    override fun createLiteralTextEscaper(): LiteralTextEscaper<out PsiLanguageInjectionHost> = LiteralTextEscaper.createSimple(this)
}

class HttpBodyManipulator : AbstractElementManipulator<HttpBody>() {
    override fun handleContentChange(element: HttpBody, range: TextRange, newContent: String): HttpBody =
        element.updateText(range.replace(element.text, newContent)) as HttpBody
}

/** What makes a body JSON, and how its `{{variables}}` are kept out of the JSON's way. */
internal object HttpJsonBody {

    private val VARIABLE = Regex("""\{\{[^{}\n]*}}""")

    /** A body is taken as JSON when it starts with an object or an array. */
    fun isJson(body: String): Boolean = body.trimStart().let { it.startsWith("{") || it.startsWith("[") }

    /** A part of the body between `{{variables}}`, with what stands in for the variables before or after it. */
    class Piece(val prefix: String?, val range: TextRange, val suffix: String?)

    /**
     * The body split around its variables. Each variable is seen by the JSON as `1`: a valid value where a value
     * goes (`"id": {{id}}`) and plain text inside a string (`"name": "{{name}}"`), so neither is marked as an error.
     */
    fun pieces(body: String): List<Piece> {
        val pieces = ArrayList<Piece>()
        var start = 0
        var standIn = ""
        for (m in VARIABLE.findAll(body)) {
            if (m.range.first > start) {
                pieces += Piece(standIn.ifEmpty { null }, TextRange(start, m.range.first), null)
                standIn = ""
            }
            standIn += STAND_IN
            start = m.range.last + 1
        }
        when {
            start < body.length -> pieces += Piece(standIn.ifEmpty { null }, TextRange(start, body.length), null)
            standIn.isNotEmpty() && pieces.isNotEmpty() -> pieces[pieces.lastIndex] = pieces.last().let { Piece(it.prefix, it.range, standIn) }
        }
        return pieces
    }

    private const val STAND_IN = "1"

    /**
     * The body formatted as JSON, its `{{variables}}` left as they are (in a value, inside a string or as a name);
     * null when it is not JSON.
     */
    fun format(body: String): String? {
        val variables = ArrayList<String>()
        val bare = HashSet<Int>()
        val protected = StringBuilder()
        var inString = false
        var i = 0
        while (i < body.length) {
            val c = body[i]
            val variable = if (c == '{') VARIABLE.matchAt(body, i) else null
            when {
                variable != null -> {
                    val n = variables.size
                    variables += variable.value
                    if (inString) protected.append(marker(n)) else protected.append('"').append(marker(n)).append('"').also { bare += n }
                    i = variable.range.last + 1
                    continue
                }
                inString && c == '\\' && i + 1 < body.length -> { protected.append(c).append(body[i + 1]); i += 2; continue }
                c == '"' -> inString = !inString
            }
            protected.append(c)
            i++
        }
        val parsed = runCatching { JsonParser.parseString(protected.toString()) }.getOrNull()
            ?.takeIf { it.isJsonObject || it.isJsonArray } ?: return null
        var formatted = PRETTY.toJson(parsed)
        variables.forEachIndexed { n, variable ->
            formatted = if (n in bare) formatted.replace("\"${marker(n)}\"", variable) else formatted.replace(marker(n), variable)
        }
        return formatted
    }

    private fun marker(n: Int) = "__tendril_variable_${n}__"

    private val PRETTY = GsonBuilder().setPrettyPrinting().serializeNulls().disableHtmlEscaping().create()

    /** The objects and arrays of a JSON body that span more than one line, as ranges in the body. */
    fun foldRanges(body: String): List<TextRange> {
        val ranges = ArrayList<TextRange>()
        val open = ArrayList<Int>()
        var inString = false
        var i = 0
        while (i < body.length) {
            val c = body[i]
            val variable = if (!inString && c == '{') VARIABLE.matchAt(body, i) else null
            if (variable != null) {
                i = variable.range.last + 1
                continue
            }
            when {
                inString && c == '\\' -> i++
                c == '"' -> inString = !inString
                inString -> {}
                c == '{' || c == '[' -> open += i
                (c == '}' || c == ']') && open.isNotEmpty() -> {
                    val start = open.removeAt(open.lastIndex)
                    if (body.indexOf('\n', start) in start..i) ranges += TextRange(start, i + 1)
                }
            }
            i++
        }
        return ranges
    }
}

/** Injects JSON into request bodies that are JSON, so they get its highlighting and error marks. */
class HttpJsonBodyInjector : MultiHostInjector {

    override fun elementsToInjectIn(): List<Class<out PsiElement>> = listOf(HttpBody::class.java)

    override fun getLanguagesToInject(registrar: MultiHostRegistrar, context: PsiElement) {
        val body = context as? HttpBody ?: return
        val json = Language.findLanguageByID("JSON") ?: return
        val text = body.text
        if (!HttpJsonBody.isJson(text)) return
        val pieces = HttpJsonBody.pieces(text)
        if (pieces.isEmpty()) return
        registrar.startInjecting(json)
        for (piece in pieces) registrar.addPlace(piece.prefix, piece.suffix, body, piece.range)
        registrar.doneInjecting()
    }
}

/** Folds the objects and arrays of JSON request bodies. */
class HttpJsonBodyFoldingBuilder : FoldingBuilderEx(), DumbAware {

    override fun buildFoldRegions(root: PsiElement, document: Document, quick: Boolean): Array<FoldingDescriptor> =
        PsiTreeUtil.findChildrenOfType(root, HttpBody::class.java).filter { HttpJsonBody.isJson(it.text) }.flatMap { body ->
            val offset = body.textRange.startOffset
            HttpJsonBody.foldRanges(body.text).map { FoldingDescriptor(body.node, it.shiftRight(offset)) }
        }.toTypedArray()

    override fun getPlaceholderText(node: ASTNode, range: TextRange): String =
        if (node.chars.getOrNull(range.startOffset - node.startOffset) == '[') "[...]" else "{...}"

    override fun getPlaceholderText(node: ASTNode): String = "{...}"

    override fun isCollapsedByDefault(node: ASTNode) = false
}

/** "Format JSON Body": the JSON body of the request at the caret, formatted with its variables kept. */
class FormatJsonBodyAction : DumbAwareAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible = bodyAt(e, commit = false)?.let { HttpJsonBody.isJson(it.second.text) } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val (editor, body) = bodyAt(e, commit = true) ?: return
        val formatted = HttpJsonBody.format(body.text)
        if (formatted == null) {
            HintManager.getInstance().showErrorHint(editor, "The body is not valid JSON")
            return
        }
        val range = body.textRange
        WriteCommandAction.runWriteCommandAction(project, "Format JSON Body", null, {
            editor.document.replaceString(range.startOffset, range.endOffset, formatted)
        })
    }

    /**
     * The `.http` editor and the body at its caret. With the caret in the JSON, the context's editor is the injected
     * one, so the editor of the file around it is taken.
     */
    private fun bodyAt(e: AnActionEvent, commit: Boolean): Pair<Editor, HttpBody>? {
        val project = e.project ?: return null
        val editor = e.getData(CommonDataKeys.EDITOR)?.let { InjectedLanguageEditorUtil.getTopLevelEditor(it) } ?: return null
        val documents = PsiDocumentManager.getInstance(project)
        if (commit) documents.commitDocument(editor.document)
        val file = documents.getPsiFile(editor.document) as? HttpFile ?: return null
        val offset = editor.caretModel.offset
        val at = file.findElementAt(offset) ?: file.findElementAt((offset - 1).coerceAtLeast(0)) ?: return null
        return PsiTreeUtil.getParentOfType(at, HttpBody::class.java, false)?.let { editor to it }
    }
}
