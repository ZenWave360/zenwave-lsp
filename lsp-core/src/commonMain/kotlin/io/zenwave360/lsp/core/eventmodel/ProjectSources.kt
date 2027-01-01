package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.language.eventmodeling.navigation.NavigationProblem
import io.zenwave360.language.eventmodeling.project.ProjectSpec
import io.zenwave360.language.eventmodeling.project.SpecEntry
import io.zenwave360.language.eventmodeling.project.SpecFile
import io.zenwave360.language.eventmodeling.project.SpecFileKind
import io.zenwave360.lsp.core.config.ResourceReferenceResolver
import io.zenwave360.lsp.core.dossier.DossierHost
import io.zenwave360.lsp.core.dossier.FileSpellings
import io.zenwave360.lsp.core.dossier.Place
import io.zenwave360.lsp.core.dossier.SpecPlaces
import io.zenwave360.lsp.core.dossier.canonical
import io.zenwave360.lsp.core.dossier.uriOf
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.DirectoryEntry
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader

/**
 * The ZDLs that the `spec` block of a project names, [own], the [others] that only the `@zdl` of its flows do, and its [zfls]. When it is
 * not [complete] some were not found, and [problems] says which.
 */
internal class ProjectSources(val own: List<String>, val others: List<String>, val zfls: List<String>, val problems: List<NavigationProblem>, val complete: Boolean)

/** What is wrong at a [line] of the block, from 1, and at the [path] written there when it is of one. */
internal class SpecFinding(val line: Int, val path: String?, val message: String, val code: String)

/**
 * Finds the project of an event model, and the files it is checked against (spec:flows/project-spec#ps-r5). [read] gives the text of the
 * editor when it is open there; [zdlsOf], for each system of a ZFL, the locations its `@zdl` lists.
 */
internal class ProjectSourcesFinder(
    private val host: DossierHost,
    private val workspaceFolders: List<String>,
    /** The files the client found, for a server that cannot list the folders: none is listed to find the project. */
    private val candidates: List<String>?,
    private val read: suspend (String) -> ClosedRead,
    private val zdlsOf: (uri: String, text: String) -> List<List<String>>,
    private val breathe: suspend () -> Unit,
) {
    private val spellings = FileSpellings(host.directories)

    private class Project(val uri: String, val spec: ProjectSpec)

    /** Null when [file], of this [kind], is of no project with a block: it is then checked against the files of the open folders. */
    suspend fun of(file: String, kind: SpecFileKind): ProjectSources? {
        if ("://" !in file) return null
        val own = above(Place.of(file).parent)
        val project = own?.takeIf { isOpen(it) } ?: workspaceFolders.firstNotNullOfOrNull { folder -> project(Place.of(folder))?.takeIf { lists(it, file, kind) } } ?: own
        return project?.let { sources(it) }
    }

    /** The event models of the projects that name the ZDL [zdl]: its own one and those of the open folders. */
    suspend fun eventModelsOf(zdl: String): List<String> {
        val projects = (listOfNotNull(above(Place.of(zdl).parent)) + workspaceFolders.mapNotNull { project(Place.of(it)) }).distinctBy { it.uri.lowercase() }
        return projects.filter { lists(it, zdl, SpecFileKind.ZDL) }.flatMap { project -> files(project, SpecFileKind.EVENT_MODELS) }.distinctBy { it.lowercase() }
    }

    /**
     * What is wrong in the block of [text], the one of the `project.md` [uri], by its line from 1 (spec:flows/project-spec#ps-r3). A file is
     * only said to be missing where the folders can be listed. [isEventModel] says whether a file is one of a known format.
     */
    suspend fun problems(uri: String, text: String, isEventModel: (uri: String, text: String) -> Boolean): List<SpecFinding> {
        val project = Project(FileUris.key(uri), ProjectSpec.read(text) ?: return emptyList())
        val findings = project.spec.problems.map { SpecFinding(it.line, null, it.message, "spec.invalid") }.toMutableList()
        if (entries(Place.of(project.uri).parent) == null) return findings
        val places = places(project)
        for (entry in project.spec.entries) for (file in entry.files) {
            val found = places.find(entry, file, known())?.uris.orEmpty()
            if (found.isEmpty() && !file.isDefault) findings += SpecFinding(file.line, file.path, missing(entry, file).replaceFirstChar(Char::uppercase), "spec.file-missing")
            if (file.kind != SpecFileKind.EVENT_MODELS) continue
            for (model in found) if ((read(model) as? ClosedRead.Text)?.let { isEventModel(model, it.text) } == false) {
                findings += SpecFinding(file.line, file.path, "${FileUris.decode(model.substringAfterLast('/'))} is not an event model of a known format", "spec.format-unknown")
            }
        }
        return findings
    }

    private fun missing(entry: SpecEntry, file: SpecFile): String {
        val (addresses, folders) = entry.from.partition(ResourceReferenceResolver::hasScheme)
        val inFolders = if (folders.isEmpty() && addresses.isNotEmpty()) null else "there is no ${file.path}" + if (folders.isEmpty()) "" else " in " + folders.joinToString(", ")
        // Why is not known: the server is not told, and it is not said to be missing.
        val atAddresses = addresses.ifEmpty { null }?.let {
            "${if (inFolders == null) "${file.path} of " else ""}${it.joinToString(", ")} cannot be read: it is not there, it is private and the editor has no credential for it, or its domain is not in the allowed domains of the editor"
        }
        return listOfNotNull(inFolders, atAddresses).joinToString(", and ")
    }

    private suspend fun files(project: Project, kind: SpecFileKind): List<String> {
        val places = places(project)
        return project.spec.entries.flatMap { entry -> entry.files.filter { it.kind == kind }.flatMap { places.find(entry, it, known())?.uris.orEmpty() } }.map(FileUris::key)
    }

    private fun isOpen(project: Project): Boolean {
        val root = Place.of(project.uri).parent.parent
        return workspaceFolders.map(Place::of).any { it == root || it.isInside(root) || root.isInside(it) }
    }

    /** The nearest one above, in the same repository. */
    private suspend fun above(folder: Place): Project? {
        for (place in generateSequence(folder) { it.parent }.takeWhile { it.segments.isNotEmpty() }) {
            val entries = entries(place)
            if (entries == null || entries.any { it.isDirectory && it.name == DOCS }) project(place)?.let { return it }
            if (entries?.any { it.name == ".git" } == true) return null
        }
        return null
    }

    private suspend fun entries(place: Place): List<DirectoryEntry>? =
        uriOf(place).takeIf { candidates == null && it.startsWith("file:") }?.let { host.directories.entries(LoaderDocumentReader.loaderLocation(it).trimEnd('/') + "/") }

    /** The one of the repository [root], when it has a block. */
    private suspend fun project(root: Place): Project? {
        val docs = root.child(DOCS)
        val uri = uriOf(docs.child(NAME))
        val isThere = known().any { it.equals(uri, ignoreCase = true) } || entries(docs)?.any { it.name == NAME } == true
        val text = (if (isThere) read(uri) else null) as? ClosedRead.Text ?: return null
        return ProjectSpec.read(text.text)?.let { Project(uri, it) }
    }

    private var known: List<String>? = null

    private suspend fun known(): List<String> = known ?: (candidates.orEmpty() + host.openDocuments()).map { FileUris.key(spellings.of(it)) }.distinct().also { known = it }

    private fun places(project: Project) = SpecPlaces(project.uri, host, spellings, read, breathe)

    private suspend fun lists(project: Project, file: String, kind: SpecFileKind): Boolean = files(project, kind).any { it.equals(file, ignoreCase = true) }

    private suspend fun sources(project: Project): ProjectSources {
        val problems = project.spec.problems.map { it.line to it.message }.toMutableList()
        val places = places(project)
        suspend fun found(kind: SpecFileKind): List<String> = project.spec.entries.flatMap { entry ->
            entry.files.filter { it.kind == kind }.flatMap { file ->
                val uris = places.find(entry, file, known())?.uris.orEmpty().filter { it.endsWith(".${kind.key}", ignoreCase = true) }
                if (uris.isEmpty()) problems += file.line to missing(entry, file)
                uris.map(FileUris::key)
            }
        }.distinctBy { it.lowercase() }
        val own = found(SpecFileKind.ZDL)
        val zfls = found(SpecFileKind.ZFL)
        val named = own.mapTo(mutableSetOf()) { it.lowercase() }
        val others = mutableListOf<String>()
        var complete = problems.isEmpty() && entries(Place.of(project.uri).parent) != null
        for (zfl in zfls) for (locations in (read(zfl) as? ClosedRead.Text)?.let { zdlsOf(zfl, it.text) }.orEmpty()) {
            val uri = locations.map { FileUris.key(spellings.of(canonical(it))) }.firstOrNull { it.lowercase() in named || read(it) is ClosedRead.Text }
            if (uri == null) { if (locations.isNotEmpty()) complete = false } else if (named.add(uri.lowercase())) others += uri
        }
        return ProjectSources(own, others, zfls, problems.map { (line, message) -> NavigationProblem(FileUris.key(project.uri), "line $line: $message") }, complete)
    }

    companion object {
        private const val DOCS = "docs"
        private const val NAME = "project.md"

        fun isProject(uri: String) = FileUris.key(uri).endsWith("/$DOCS/$NAME")
    }
}
