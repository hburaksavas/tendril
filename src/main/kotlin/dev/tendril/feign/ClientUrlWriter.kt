package dev.tendril.feign

import com.intellij.lang.java.JavaLanguage
import com.intellij.lang.properties.psi.PropertiesFile
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.ReadonlyStatusHandler
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiLanguageInjectionHost
import com.intellij.psi.PsiManager
import com.intellij.psi.util.PsiTreeUtil
import dev.tendril.config.ConfigProfiles
import dev.tendril.config.MetadataIndex
import dev.tendril.config.ProjectConfigProperties
import org.jetbrains.uast.UClass
import org.jetbrains.uast.toUElement
import org.jetbrains.yaml.psi.YAMLFile
import org.jetbrains.yaml.psi.YAMLKeyValue
import org.jetbrains.yaml.psi.YAMLMapping
import org.jetbrains.yaml.psi.YAMLScalar

/** A group the user confirmed, with the key and the address to write. */
internal class UrlChoice(val group: UrlGroup, val key: UrlKey, val address: String)

internal class ClientChange(val className: String, val file: VirtualFile?, val before: String, val after: String)

internal class ConfigChange(val spot: ConfigSpot, val value: String)

/** What happened to one [choice]; with [error] set nothing was changed for it. */
internal class UrlOutcome(
    val choice: UrlChoice,
    val config: List<ConfigChange>,
    val clients: List<ClientChange>,
    val error: String? = null,
) {
    /** A stand-in was written that the user has to replace. */
    val isDummy: Boolean get() = choice.key.dummy && choice.address == choice.key.address
}

/** Writes the chosen keys into the config files and the `url` attributes into the clients. */
internal object ClientUrlWriter {
    /** Applies [choices] as one undoable command. Call on the EDT. Returns null when the files stay read-only. */
    fun apply(project: Project, choices: List<UrlChoice>): List<UrlOutcome>? {
        val files = choices.flatMap { c -> writes(c).map { it.spot.file } + c.group.clients.mapNotNull { it.file } }.distinct()
        if (ReadonlyStatusHandler.getInstance(project).ensureFilesWritable(files).hasReadonlyFiles()) return null
        val outcomes = mutableListOf<UrlOutcome>()
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        WriteCommandAction.writeCommandAction(project).withName("Generate Client URLs").withGlobalUndo().run<RuntimeException> {
            choices.mapTo(outcomes) { applyOne(project, it) }
            // the application reads the files, not the editors
            val documents = FileDocumentManager.getInstance()
            files.mapNotNull { documents.getCachedDocument(it) }.forEach {
                PsiDocumentManager.getInstance(project).doPostponedOperationsAndUnblockDocument(it)
                documents.saveDocument(it)
            }
        }
        return outcomes
    }

    private fun writes(choice: UrlChoice): List<ConfigChange> {
        val own = choice.key.overrides.filter { it.second != choice.address }.map { ConfigChange(it.first, it.second) }
        return choice.key.missing.filter { spot -> own.none { it.spot == spot } }.map { ConfigChange(it, choice.address) } + own
    }

    private fun applyOne(project: Project, choice: UrlChoice): UrlOutcome {
        val config = writes(choice)
        // look at every file first: a key that cannot be written must not leave clients that refer to it
        for (change in config) {
            val place = ConfigInsertion.find(project, change.spot, choice.key.key)
            if (place is ConfigInsertion.Blocked) return UrlOutcome(choice, emptyList(), emptyList(), "${change.spot.file.name}: ${place.reason}")
        }
        config.forEach { ConfigInsertion.write(project, it.spot, choice.key.key, it.value) }
        val changes = choice.group.clients.mapNotNull { client ->
            val cls = client.cls.element ?: return@mapNotNull null
            val after = ClientUrlKeys.placeholder(choice.key.key)
            setUrl(project, cls, after)
            ClientChange(client.className, client.file, client.rawUrl, after)
        }
        return UrlOutcome(choice, config, changes)
    }

    private fun setUrl(project: Project, cls: PsiClass, url: String) {
        val source = cls.navigationElement
        val documents = PsiDocumentManager.getInstance(project)
        if (source.language == JavaLanguage.INSTANCE) {
            val annotation = FeignScanner.annotationOf(source as PsiClass) ?: error("${cls.name} is not a Feign client any more")
            annotation.setDeclaredAttributeValue(
                "url", JavaPsiFacade.getElementFactory(project).createExpressionFromText("\"$url\"", annotation),
            )
            documents.getDocument(source.containingFile)?.let { documents.doPostponedOperationsAndUnblockDocument(it) }
            return
        }
        // Kotlin, as text: the plugin does not depend on the Kotlin plugin
        val annotation = (source.toUElement() as? UClass)?.uAnnotations
            ?.firstOrNull { it.qualifiedName in ProjectConfigProperties.FEIGN_CLIENT } ?: error("${cls.name} is not a Feign client any more")
        val element = annotation.sourcePsi ?: error("${cls.name} has no source")
        val document = documents.getDocument(element.containingFile) ?: error("${cls.name} cannot be edited")
        val literal = "\"\\$url\""
        val old = annotation.findDeclaredAttributeValue("url")?.sourcePsi
        if (old != null) {
            val whole = PsiTreeUtil.getParentOfType(old, PsiLanguageInjectionHost::class.java, false) ?: old
            document.replaceString(whole.textRange.startOffset, whole.textRange.endOffset, literal)
        } else {
            val start = element.textRange.startOffset
            val body = element.text.substringBeforeLast(')').trimEnd()
            val separator = if (body.endsWith('(')) "" else if (body.endsWith(',')) " " else ", "
            document.insertString(start + body.length, "${separator}url = $literal")
        }
        documents.commitDocument(document)
    }
}

/** Adds one key to one section of a YAML or properties file, next to its relatives and without touching the rest. */
internal object ConfigInsertion {
    sealed interface Place
    class Blocked(val reason: String, val hasValue: Boolean = false) : Place

    /** Insert at [offset]; `text(value)` is what to insert. */
    private class At(val document: Document, val offset: Int, val end: Int = offset, val text: (String) -> String) : Place

    fun find(project: Project, spot: ConfigSpot, key: String): Place {
        val psi = PsiManager.getInstance(project).findFile(spot.file) ?: return Blocked("the file is gone")
        val document = PsiDocumentManager.getInstance(project).getDocument(psi) ?: return Blocked("the file cannot be edited")
        return when (psi) {
            is YAMLFile -> yaml(psi, document, spot.profile, key)
            is PropertiesFile -> properties(psi, document, key)
            else -> Blocked("not a YAML or properties file")
        }
    }

    /** Writes the key. Call in a write command, after [find] has found a place. */
    fun write(project: Project, spot: ConfigSpot, key: String, value: String) {
        val at = find(project, spot, key) as? At ?: error("No place for $key in ${spot.file.name}")
        at.document.replaceString(at.offset, at.end, at.text(value))
        PsiDocumentManager.getInstance(project).commitDocument(at.document)
    }

    private fun properties(file: PropertiesFile, document: Document, key: String): Place {
        file.findPropertyByKey(key)?.let { existing ->
            val range = existing.psiElement.textRange
            return At(document, range.startOffset, range.endOffset) { "$key=$it" }
        }
        val name = file.findPropertyByKey(key.substringBeforeLast('.') + ".name")
        if (name != null) return At(document, lineEnd(document, name.psiElement.textRange.endOffset)) { "\n$key=$it" }
        // `#---` starts another document, which may belong to a profile
        val text = document.text
        val end = Regex("^[#!]---\\s*$", RegexOption.MULTILINE).find(text)?.range?.first ?: text.length
        val newLine = if (end == 0 || text[end - 1] == '\n') "" else "\n"
        return At(document, end) { "$newLine$key=$it\n" }
    }

    private fun yaml(file: YAMLFile, document: Document, profile: String?, key: String): Place {
        val section = file.documents.firstOrNull { ConfigProfiles.profileOf(it) == profile } ?: return Blocked("the section is gone")
        val segments = key.split('.')
        val top = section.topLevelValue
        if (top == null) {
            val end = section.textRange.endOffset
            val newLine = if (end == 0 || document.text[end - 1] == '\n') "" else "\n"
            return At(document, end) { newLine + nested(segments, 0, it) + "\n" }
        }
        if (top !is YAMLMapping) return Blocked("the file does not hold keys")
        val place = inMapping(top, document, segments)
        if (place !is Blocked || place.hasValue) return place
        // a value is in the way: Spring reads the whole key on one line just as well
        val last = top.keyValues.lastOrNull()
        if (last == null || top.text.startsWith("{")) return place
        val indent = " ".repeat(column(document, last.textRange.startOffset))
        return At(document, lineEnd(document, contentEnd(document, last.textRange.endOffset))) { "\n$indent$key: ${scalar(it)}" }
    }

    /** The place for [segments] below [mapping]: inside the entry that shares the longest path, else after its last entry. */
    private fun inMapping(mapping: YAMLMapping, document: Document, segments: List<String>): Place {
        val step = segments.map(MetadataIndex::normalize)
        val related = mapping.keyValues.mapNotNull { kv ->
            val path = MetadataIndex.normalize(kv.keyText).split('.')
            if (path.size <= step.size && step.subList(0, path.size) == path) kv to segments.drop(path.size) else null
        }
        var blocked: Blocked? = null
        for ((kv, rest) in related.sortedBy { it.second.size }) {
            val value = kv.value
            val place = when {
                rest.isEmpty() -> if (value == null || value is YAMLScalar && value.textValue.isBlank()) fill(kv, document) else Blocked("${kv.keyText} has a value already", hasValue = true)
                value is YAMLMapping -> inMapping(value, document, rest)
                value == null -> {
                    val indent = column(document, kv.textRange.startOffset) + 2
                    At(document, lineEnd(document, kv.textRange.endOffset)) { "\n" + nested(rest, indent, it) }
                }
                else -> Blocked("${kv.keyText} holds a value, so nothing can be nested below it")
            }
            if (place !is Blocked) return place
            blocked = place
        }
        if (blocked != null) return blocked
        val last = mapping.keyValues.lastOrNull()
        if (last == null || mapping.text.startsWith("{")) return Blocked("the key belongs in a {…} mapping; add it by hand")
        val anchor = mapping.keyValues.firstOrNull { it.keyText == "name" && it.value is YAMLScalar && segments.size == 1 } ?: last
        val indent = column(document, last.textRange.startOffset)
        return At(document, lineEnd(document, contentEnd(document, anchor.textRange.endOffset))) { "\n" + nested(segments, indent, it) }
    }

    /** `url:` without a value. */
    private fun fill(kv: YAMLKeyValue, document: Document): Place {
        val value = kv.value
        if (value != null && value.textLength > 0) return At(document, value.textRange.startOffset, value.textRange.endOffset) { scalar(it) }
        val colon = document.text.indexOf(':', kv.key!!.textRange.endOffset)
        return At(document, colon + 1) { " " + scalar(it) }
    }

    private fun nested(segments: List<String>, indent: Int, value: String): String =
        segments.mapIndexed { i, s ->
            " ".repeat(indent + 2 * i) + s + ":" + if (i == segments.lastIndex) " " + scalar(value) else ""
        }.joinToString("\n")

    private val PLAIN = Regex("""[A-Za-z0-9$/][^\s#"'`]*""")

    /** [value] as a YAML scalar, quoted only when it has to be. */
    fun scalar(value: String): String =
        if (PLAIN.matches(value) && !value.endsWith(':') && value.any { !it.isDigit() }) value else "'" + value.replace("'", "''") + "'"

    private fun column(document: Document, offset: Int) = offset - document.getLineStartOffset(document.getLineNumber(offset))

    /** The end of the last character of an element whose range may run into the lines below. */
    private fun contentEnd(document: Document, offset: Int): Int {
        var end = offset
        while (end > 0 && document.charsSequence[end - 1].isWhitespace()) end--
        return end
    }

    /** The end of the line, past a comment behind the value. */
    private fun lineEnd(document: Document, offset: Int) = document.getLineEndOffset(document.getLineNumber(offset))
}
