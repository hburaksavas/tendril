package dev.tendril.feign

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Files
import java.nio.file.Path

/** `tendril-feign-report.yml` in the project folder: what Generate Client URLs changed, and what it left alone. */
internal object ClientUrlReport {
    const val FILE_NAME = "tendril-feign-report.yml"
    private val CREDENTIALS = Regex("""(?<=//)[^/@\s]+@""")

    /** Replaces the report of the last run. Call on the EDT, outside a write action. */
    fun write(project: Project, text: String): VirtualFile? {
        val target = Path.of(project.basePath ?: return null).resolve(FILE_NAME)
        Files.writeString(target, text)
        return LocalFileSystem.getInstance().refreshAndFindFileByNioFile(target)?.also { it.refresh(false, false) }
    }

    fun changedClients(outcomes: List<UrlOutcome>) = outcomes.sumOf { it.clients.size }

    /** [skipped] are the groups the user left out, [blocked] those that could not be offered, [done] those that needed nothing. */
    fun text(basePath: String?, outcomes: List<UrlOutcome>, skipped: List<UrlGroup>, blocked: List<UrlGroup>, done: List<UrlGroup>): String {
        fun path(file: VirtualFile?) = file?.path?.let { if (basePath != null) it.removePrefix("$basePath/") else it }.orEmpty()
        val written = outcomes.filter { it.error == null }
        val problems = blocked.map { it to it.blocked.orEmpty() } + outcomes.mapNotNull { o -> o.error?.let { o.choice.group to it } }
        val out = StringBuilder("# Written by Tendril: Generate Client URLs\n")
        fun line(indent: Int, text: String) = out.append(" ".repeat(indent)).append(text).append('\n')
        fun section(name: String, empty: Boolean) = line(0, if (empty) "$name: []" else "$name:")

        line(0, "summary:")
        line(2, "groups: ${written.size}")
        line(2, "changed-clients: ${changedClients(written)}")
        line(2, "conflicts: ${problems.size}")
        line(2, "skipped: ${skipped.size}")
        line(2, "already-shared: ${done.size}")

        section("clients", written.isEmpty())
        for (o in written) {
            line(2, "- name: ${quote(o.choice.group.name)}")
            line(4, "property: ${quote(o.choice.key.key)}")
            line(4, "address: ${quote(o.choice.address)}")
            line(4, "address-source: ${quote(if (o.choice.address == o.choice.key.address) o.choice.key.source else "entered in the preview")}")
            if (o.config.isNotEmpty()) line(4, "config:")
            for (c in o.config) {
                line(6, "- file: ${quote(path(c.spot.file))}")
                line(8, "profile: ${quote(c.spot.profile ?: "default")}")
                line(8, "value: ${quote(c.value)}")
            }
            if (o.clients.isNotEmpty()) line(4, "changes:")
            for (c in o.clients) {
                line(6, "- class: ${quote(c.className)}")
                line(8, "file: ${quote(path(c.file))}")
                line(8, "before: ${quote(c.before)}")
                line(8, "after: ${quote(c.after)}")
            }
            if (o.choice.group.warnings.isNotEmpty()) line(4, "warnings:")
            for (w in o.choice.group.warnings) line(6, "- ${quote(w)}")
        }

        section("conflicts", problems.isEmpty())
        for ((group, reason) in problems) {
            line(2, "- name: ${quote(group.name)}")
            line(4, "reason: ${quote(reason)}")
            line(4, "classes: [${group.clients.joinToString { quote(it.className) }}]")
            if (group.conflictingUrls.isNotEmpty()) line(4, "urls: [${group.conflictingUrls.joinToString { quote(it) }}]")
        }

        section("skipped", skipped.isEmpty())
        for (group in skipped) {
            line(2, "- name: ${quote(group.name)}")
            line(4, "classes: [${group.clients.joinToString { quote(it.className) }}]")
        }
        return out.toString()
    }

    /** A double-quoted scalar, with a user name and password in a URL hidden. */
    private fun quote(value: String): String =
        "\"" + CREDENTIALS.replace(value, "***@").replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\t", "\\t") + "\""
}
