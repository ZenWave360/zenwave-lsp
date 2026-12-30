package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSeverity
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.project.ProjectSpec
import io.zenwave360.language.eventmodeling.project.SpecEntry
import io.zenwave360.language.eventmodeling.project.SpecFile
import io.zenwave360.language.eventmodeling.project.SpecFileKind
import io.zenwave360.lsp.core.config.ResourceReferenceResolver
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.index.WorkspaceFileRules
import io.zenwave360.lsp.core.index.WorkspaceScanner
import io.zenwave360.lsp.core.index.yieldToEventLoop
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.zfl.resolveZdlUri
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** What the search of the files of a dossier asks of the language server. */
internal interface DossierHost {
    val directories: WorkspaceDirectories

    /** The documents open in the editor, saved or not. */
    fun openDocuments(): List<String>

    /** The text of [uri], from the editor when it is open there. */
    suspend fun read(uri: String): ClosedRead

    /** For each system of a ZFL, the locations its `@zdl` lists, in order (NAV-R9). */
    fun zdlAlternatives(uri: String, text: String): List<List<String>>
}

/** A file of a dossier. Its [uri] is the one a client opens; the path of [source] is relative to the folder of the dossier file. */
internal class DossierFile(val uri: String, val source: DocsSource)

/** The [files] of a dossier. [base] is where the folder of the dossier file is, from the root and not encoded. [since] has the paths of [files]. */
internal class DossierFiles(val base: String, val root: String?, val files: List<DossierFile>, val problems: List<DossierProblem>, val since: DossierSince?)

/**
 * Finds and reads the files of the dossier file [dossier] (spec:flows/dossier#dos-r23), by convention in the workspace folder
 * [folder], by the links between them, and those added by hand. Only `.zfl`, `.zdl` and `.md` files are ever read. Without a [folder],
 * for a dossier outside the workspace, only its own folder is looked at, and the `use-cases/` beside it: what is around may be anything.
 *
 * The event models are the ones that the use cases link to, and their ZDLs, those of the workspace folder that their diagrams name
 * (spec:flows/dossier#dos-r26).
 *
 * A dossier made from an iteration has the use cases that it lists, wherever they are, and its verification contract, which is beside it
 * (spec:flows/dossier#dos-r30). One made from `project.md` has the files of its `spec` block, wherever they are, instead of the ones by
 * convention (spec:flows/project-spec#ps-r5); the glossary and the ADRs are the ones of its repository.
 *
 * A model that a flow or a use case names and that is not there is not a problem here: `dsl-docs` says it, with the name.
 */
internal class DossierFinder(
    private val dossier: String,
    private val folder: String?,
    private val host: DossierHost,
    private val spellings: FileSpellings,
    private val maxFiles: Int = MAX_FILES,
) {
    private val home = Place.of(dossier).parent
    private val root = folder?.let(Place::of)
    private val files = linkedMapOf<SourceKind, MutableList<DossierFile>>()
    private val seen = mutableSetOf<String>()

    /** Each file that was read, by the address it was found with, and the ones that each file names. */
    private val read = mutableMapOf<String, String>()
    private val named = mutableMapOf<String, MutableList<String>>()
    private val leftOut = linkedSetOf<String>()
    private val eventModeling = EventModeling()
    private val problems = mutableListOf<DossierProblem>()

    /** The documents that are open with another spelling than the one used here. */
    private val openAs = mutableMapOf<String, String>()
    private var slice = TimeSource.Monotonic.markNow()

    /**
     * [added] are the paths added by hand; [candidates], the files the client found, which go instead of listing the folders; [since], the
     * version to compare with; [from], the file the dossier was made from.
     *
     * What matters most is read first, for when there are too many files: the ones added by hand, the use cases with what they link, each
     * flow with its models, the models of the event models, the glossary and the ADRs. The order of the answer does not depend on it.
     */
    suspend fun find(added: List<String>, candidates: List<String>?, since: DossierSince?, from: String? = null): DossierFiles {
        val source = from?.takeUnless(ResourceReferenceResolver::hasScheme)?.let { spellings.of(resolve(dossier, encoded(it))) }
        val project = source?.takeIf { Place.of(it).segments.last() == PROJECT }
        val spec = project?.let { project(it, candidates) }
        val present = present(candidates)
        val zfl = spec?.get(SpecFileKind.ZFL) ?: present.filter { it.isA(".zfl") }
        val markdown = present.filter { it.isA(".md") && (spec == null || Place.of(it).isInside(repository(project))) }
        val useCaseFolders = zfl.map { Place.of(it).parent }.filter { if (root == null) it == home else it.isInside(root) }.map { it.parent.child(USE_CASES) }.toSet()
        val iteration = source?.takeIf { Place.of(it).segments.last() == ITERATION }
        val listed = iteration?.let { iteration(it) }
        val useCases = spec?.get(SpecFileKind.USE_CASES) ?: listed ?: markdown.filter { Place.of(it).parent in useCaseFolders }
        val others = listOf(SourceKind.GLOSSARY, SourceKind.ADR).flatMap { kind -> markdown.filter { markdownKind(it) == kind }.map { kind to it } }
        val byHand = added.mapNotNull { byHand(it) }

        val links = byHand.flatMap { (kind, uri) -> add(kind, uri) }
        val linked = links + useCases.flatMap { add(SourceKind.USE_CASE, it) }
        for (link in linked) follow(link)
        for (uri in zfl) add(SourceKind.ZFL, uri).forEach { follow(it) }
        val models = spec?.let { it[SpecFileKind.EVENT_MODELS].orEmpty() + it[SpecFileKind.ZDL].orEmpty() }.orEmpty()
        for (uri in models) add(if (uri.isA(".zdl")) SourceKind.ZDL else SourceKind.EVENT_MODEL, uri)
        addModelsOfEventModels(spec?.get(SpecFileKind.ZDL) ?: present.filter { it.isA(".zdl") })
        for ((kind, uri) in others) add(kind, uri)

        if (leftOut.isNotEmpty()) problem(DossierProblemKind.SOURCE, "only $maxFiles files were read and ${some(leftOut)} left out: put the dossier file in a smaller workspace folder")
        if (root == null && files.isEmpty()) problem(DossierProblemKind.SOURCE, "the dossier file is outside every workspace folder, so only its own folder was looked at: open the folder of the project or add the files by hand")
        val ordered = ordered(listOfNotNull(project, iteration) + useCases + zfl + models + (others + byHand).map { it.second })
        val compared = since?.let { compared(it, ordered.map { file -> file.source.path }.toSet()) }
        return DossierFiles(home.segments.joinToString("/"), (rootOfGit() ?: project?.let(::repository) ?: root)?.segments?.joinToString("/"), ordered, problems, compared)
    }

    /** Adds `project.md` and gives the files of its `spec` block by kind; null when it has no block (spec:flows/project-spec#ps-r5). */
    private suspend fun project(uri: String, candidates: List<String>?): Map<SpecFileKind, List<String>>? {
        add(SourceKind.PROJECT, uri)
        val text = files[SourceKind.PROJECT]?.singleOrNull()?.source ?: return null
        val spec = ProjectSpec.read(text.content) ?: return null
        for (problem in spec.problems) problem(DossierProblemKind.SOURCE, "line ${problem.line}: ${problem.message}", text.path)
        val known = (candidates.orEmpty() + host.openDocuments()).map { spellings.of(it) }.distinctBy(FileUris::key)
        val found = SpecFileKind.entries.associateWith { mutableListOf<String>() }
        for (entry in spec.entries) for (file in entry.files) {
            val extension = READ[file.kind] ?: continue
            if (!file.path.endsWith(extension, ignoreCase = true)) {
                problem(DossierProblemKind.SOURCE, "line ${file.line}: a dossier only reads $extension files as ${file.kind.key}: ${file.path}", text.path)
                continue
            }
            val uris = placed(uri, entry, file, known)
            if (uris.isEmpty()) problem(DossierProblemKind.SOURCE, "line ${file.line}: there is no ${file.path}" + if (entry.from.isEmpty()) "" else " in " + entry.from.joinToString(", "), text.path)
            // One that is no event model is said where it is listed (spec:flows/project-spec#ps-r6).
            val (models, others) = uris.partition { file.kind != SpecFileKind.EVENT_MODELS || (read(it) as? ClosedRead.Text)?.let { read -> eventModeling.isEventModel(it, read.text) } == true }
            for (other in others) problem(DossierProblemKind.SOURCE, "line ${file.line}: ${pathOf(other)} is not an event model of a known format", text.path)
            found.getValue(file.kind) += models
        }
        return found.mapValues { (_, uris) -> uris.distinctBy(FileUris::key) }
    }

    /** The files of [file] in the first place of [entry] that has one (spec:flows/project-spec#ps-r3). */
    private suspend fun placed(project: String, entry: SpecEntry, file: SpecFile, known: List<String>): List<String> {
        val root = repository(project)
        for (from in entry.from.ifEmpty { listOf(".") }) {
            if (ResourceReferenceResolver.hasScheme(from)) {
                val uri = from + "/" + encoded(file.segments.joinToString("/"))
                if (!file.isPattern && read(uri) is ClosedRead.Text) return listOf(uri)
                continue
            }
            val place = Place.of(resolve(uriOf(root.child(PROJECT)), encoded(from) + "/" + PROJECT)).parent
            val open = known.filter { uri -> Place.of(uri).let { it.isInside(place) && file.matches(it.segments.drop(place.segments.size)) } }
            val uris = if (file.isPattern) (listed(place, file) + open).map { spellings.of(it) }.distinctBy(FileUris::key).sortedBy(::pathOf)
                else open.ifEmpty { listOf(spellings.of(uriOf(file.segments.fold(place, Place::child)))).filter { read(it) is ClosedRead.Text } }
            if (uris.isNotEmpty()) return uris
        }
        return emptyList()
    }

    /** The files on disk that [file], which has a `*`, names from [place]: only the folders of its path are listed. */
    private suspend fun listed(place: Place, file: SpecFile): List<String> {
        var folders = listOf(place)
        for (index in file.segments.indices) {
            val isLast = index == file.segments.lastIndex
            folders = if ('*' !in file.segments[index]) folders.map { it.child(file.segments[index]) } else folders.flatMap { folder ->
                breathe()
                val uri = uriOf(folder)
                if (!uri.startsWith("file:")) emptyList()
                else host.directories.entries(LoaderDocumentReader.loaderLocation(uri).trimEnd('/') + "/").orEmpty().filter { it.isDirectory != isLast && file.matches(index, it.name) }.map { folder.child(it.name) }
            }
        }
        return folders.map(::uriOf).filter { '*' !in file.segments.last() && read(it) is ClosedRead.Text || '*' in file.segments.last() }
    }

    /** The root of the repository of `docs/project.md`. */
    private fun repository(project: String): Place = Place.of(project).parent.let { if (it.segments.lastOrNull() == "docs") it.parent else it }

    /** The nearest folder of the dossier, or above it, that is a repository of git; null when the folders cannot be listed. */
    private suspend fun rootOfGit(): Place? {
        val start = uriOf(home)
        if (!start.startsWith("file:")) return null
        return generateSequence(home) { it.parent }.takeWhile { it.segments.isNotEmpty() }.firstOrNull { folder ->
            host.directories.entries(LoaderDocumentReader.loaderLocation(uriOf(folder)).trimEnd('/') + "/").orEmpty().any { it.name == ".git" }
        }
    }

    private fun uriOf(place: Place): String = canonical(place.root + "/" + place.segments.joinToString("/", transform = FileUris::encodeSegment))

    /** Adds the iteration [uri] and its contract, and gives its use cases; null when it cannot be read. */
    private suspend fun iteration(uri: String): List<String>? {
        add(SourceKind.ITERATION, uri)
        val file = files[SourceKind.ITERATION]?.singleOrNull() ?: return null
        val contract = spellings.of(resolve(file.uri, CONTRACT))
        (read(contract) as? ClosedRead.Text)?.let { if (!isFull(contract)) keep(SourceKind.VERIFICATION_CONTRACT, contract, it.text) }
        // The other links are of what is left out.
        val listed = USE_CASE_SECTION.find(file.source.content)?.value.orEmpty()
        return links(listed).mapNotNull { linked(file.uri, listed.substring(it)) }.filter { it.isA(".md") }.map { spellings.of(it) }.distinctBy(FileUris::key).filter { read(it) is ClosedRead.Text }
    }

    /** By kind, and in each kind the files in the order of [found], then the ones that others name. */
    private fun ordered(found: List<String>): List<DossierFile> {
        val roots = found.mapNotNull { read[it] }
        fun namedBy(kind: SourceKind, by: List<String>) = files[kind].orEmpty().map { it.uri }.toSet().let { uris -> by.filter { it in uris } }.flatMap { named[it].orEmpty() }
        val useCases = roots + namedBy(SourceKind.USE_CASE, roots)
        // The models of the flows go before the ones that a use case names, and those before the ones added by hand.
        val order = mapOf(SourceKind.ZDL to namedBy(SourceKind.ZFL, useCases) + namedBy(SourceKind.USE_CASE, roots) + namedBy(SourceKind.EVENT_MODEL, useCases) + roots)
        return KINDS.flatMap { kind ->
            val position = (order[kind] ?: useCases).withIndex().reversed().associate { it.value to it.index }
            files[kind].orEmpty().sortedBy { position[it.uri] ?: Int.MAX_VALUE }
        }
    }

    /** The files of the workspace folder in a fixed order: those on disk, or the ones the client found, and those open, also when not saved. */
    private suspend fun present(candidates: List<String>?): List<String> {
        val open = host.openDocuments().map { uri -> spellings.of(uri).also { if (it != uri) openAs[it] = uri } }
        return ((candidates?.map { spellings.of(it) } ?: listed()) + open).distinctBy(FileUris::key).filter { covers(Place.of(it)) }.sortedBy(::pathOf)
    }

    private suspend fun listed(): List<String> {
        val start = folder ?: dossier.substringBeforeLast('/')
        if (!start.startsWith("file:") || host.directories.entries(LoaderDocumentReader.loaderLocation(start).trimEnd('/') + "/") == null) {
            problem(DossierProblemKind.SOURCE, "the folders cannot be listed here, so only the files that are open, added by hand or named by others are found")
            return emptyList()
        }
        if (folder == null) {
            val alone = WorkspaceScanner(host.directories, EXTENSIONS, skips = { _, _ -> true })
            return alone.scan(start, ::breathe) + alone.scan(start.substringBeforeLast('/') + "/$USE_CASES", ::breathe)
        }
        val scanner = WorkspaceScanner(host.directories, EXTENSIONS, { name, _ -> skips(name) }, MAX_FOLDERS)
        return scanner.scan(folder, ::breathe).also {
            if (scanner.stopped) problem(DossierProblemKind.SOURCE, "only the first $MAX_FOLDERS folders of the workspace folder were looked at: add by hand the files that are missing")
        }
    }

    private fun covers(place: Place): Boolean = when (root) {
        null -> place.parent == home || place.parent == home.parent.child(USE_CASES)
        else -> place.isInside(root) && place.segments.drop(root.segments.size).dropLast(1).none(::skips)
    }

    private fun skips(directory: String) = WorkspaceFileRules.skipsDirectory(directory) || directory == "dist"

    /** A long search does not keep the only thread of the JS server. */
    private suspend fun breathe() {
        if (slice.elapsedNow() < SLICE) return
        yieldToEventLoop()
        slice = TimeSource.Monotonic.markNow()
    }

    private suspend fun byHand(path: String): Pair<SourceKind, String>? {
        val uri = if (ResourceReferenceResolver.hasScheme(path)) null else spellings.of(resolve(dossier, encoded(path)))
        val kind = when {
            uri == null -> null
            uri.isA(".zfl") -> SourceKind.ZFL
            uri.isA(".zdl") -> SourceKind.ZDL
            uri.isA(".md") -> SourceKind.USE_CASE
            else -> null
        }
        if (kind == null) problem(DossierProblemKind.SOURCE, "a dossier only reads .zfl, .zdl and .md files, by their relative path", path)
        return kind?.let { it to uri!! }
    }

    private fun markdownKind(uri: String): SourceKind? {
        val segments = Place.of(uri).segments
        return when {
            segments.last() == "GLOSSARY.md" -> SourceKind.GLOSSARY
            segments.dropLast(1).takeLast(2) == listOf("docs", "adr") -> SourceKind.ADR
            else -> null
        }
    }

    /** The kind of a Markdown file, which its place says or, when it is not one of the use cases, its text. */
    private fun markdownKind(uri: String, text: String): SourceKind = markdownKind(uri)
        ?: if (Place.of(uri).segments.dropLast(1).lastOrNull() != USE_CASES && eventModeling.isEventModel(uri, text)) SourceKind.EVENT_MODEL else SourceKind.USE_CASE

    /** Adds the ones of [zdls] that an event model names and that no other file brought. */
    private suspend fun addModelsOfEventModels(zdls: List<String>) {
        val eventModels = files[SourceKind.EVENT_MODEL].orEmpty().toList()
        if (eventModels.isEmpty()) return
        val texts = files[SourceKind.ZDL].orEmpty().associateTo(linkedMapOf()) { it.uri to it.source.content }
        for (uri in zdls.map { spellings.of(it) }) if (FileUris.key(uri) !in seen && texts.size < maxFiles) (read(uri) as? ClosedRead.Text)?.let { texts[uri] = it.text }
        val uris = texts.keys.associateBy(::pathOf)
        val models = texts.map { (uri, text) -> ZdlFile(pathOf(uri), text) }
        for (eventModel in eventModels) {
            breathe()
            val found = eventModeling.sections(eventModel.source.path, eventModel.source.content, models).flatMap { it.elements }.map { it.zdl }.distinct().mapNotNull { uris[it] }
            for (uri in found) if (FileUris.key(uri) in seen || !isFull(uri)) {
                if (FileUris.key(uri) !in seen) keep(SourceKind.ZDL, uri, texts.getValue(uri))
                named.getOrPut(eventModel.uri) { mutableListOf() } += uri
            }
        }
    }

    /** A file, the first of [uris] that can be read, named in the file [from]. */
    private class Link(val from: String, val uris: List<String>)

    /** Reads a file that was found or added by hand, and gives its links; when that is not possible it is a problem. */
    private suspend fun add(kind: SourceKind, found: String): List<Link> {
        val uri = spellings.of(found)
        read[found] = uri
        if (FileUris.key(uri) in seen || isFull(uri)) return emptyList()
        when (val text = read(uri)) {
            is ClosedRead.Text -> return keep(if (kind == SourceKind.USE_CASE) markdownKind(uri, text.text) else kind, uri, text.text)
            ClosedRead.Missing -> problem(DossierProblemKind.SOURCE, "the file does not exist", pathOf(uri))
            ClosedRead.Failed -> problem(DossierProblemKind.UNREADABLE, "the file cannot be read", pathOf(uri))
        }
        return emptyList()
    }

    /** Reads the first location of [link] that can be read, as a flow does with its `@zdl` (NAV-R9), and what it names. */
    private suspend fun follow(link: Link) {
        for (uri in link.uris) {
            if (FileUris.key(uri) !in seen) {
                if (isFull(uri)) return
                val text = (read(uri) as? ClosedRead.Text ?: continue).text
                val kind = if (uri.isA(".md")) markdownKind(uri, text) else if (uri.isA(".zfl")) SourceKind.ZFL else SourceKind.ZDL
                // A use case may link to any document: only the event models are of the dossier.
                if (uri.isA(".md") && kind != SourceKind.EVENT_MODEL) return
                keep(kind, uri, text).forEach { follow(it) }
            }
            named.getOrPut(link.from) { mutableListOf() } += uri
            return
        }
    }

    private suspend fun read(uri: String): ClosedRead {
        breathe()
        val read = host.read(openAs[uri] ?: uri)
        return if (read is ClosedRead.Text) ClosedRead.Text(read.text.removePrefix(BOM)) else read
    }

    private fun isFull(next: String): Boolean {
        if (files.values.sumOf { it.size } < maxFiles) return false
        leftOut += pathOf(next)
        return true
    }

    /** How many [paths] there are and the names of a few. */
    private fun some(paths: Collection<String>): String =
        "${paths.size} (${paths.take(3).joinToString(", ")}${if (paths.size > 3) ", …" else ""}) ${if (paths.size == 1) "was" else "were"}"

    private suspend fun keep(kind: SourceKind, uri: String, text: String): List<Link> {
        seen += FileUris.key(uri)
        files.getOrPut(kind) { mutableListOf() } += DossierFile(uri, source(kind, uri, text))
        return when (kind) {
            SourceKind.USE_CASE -> links(text).mapNotNull { linked(uri, text.substring(it)) }.map { Link(uri, listOf(spellings.of(it))) }
            SourceKind.ZFL -> host.zdlAlternatives(uri, text).map { group -> group.filter { it.isA(".zdl") }.map { spellings.of(canonical(it)) } }.filter { it.isNotEmpty() }
                .map { Link(uri, it) }
            else -> emptyList()
        }
    }

    /** The model or the document that a use case, [uri], links with [href]. */
    private fun linked(uri: String, href: String): String? =
        if ("://" in href) null else resolve(uri, encoded(FileUris.decode(href.substringBefore('#')))).takeIf { it.isA(".zfl") || it.isA(".zdl") || it.isA(".md") }

    /** `dsl-docs` finds a file by its exact path, so a link with another spelling of the file is given with the one of the source. */
    private suspend fun source(kind: SourceKind, uri: String, text: String) = DocsSource(
        kind, pathOf(uri),
        when (kind) {
            SourceKind.USE_CASE, SourceKind.ITERATION, SourceKind.VERIFICATION_CONTRACT -> respelled(uri, text, links(text)) { linked(uri, it) }
            SourceKind.ZFL -> respelled(uri, text, zdlReferences(text)) { reference -> resolve(uri, reference).takeIf { it.isA(".zdl") } }
            else -> text
        },
    )

    /**
     * The version to compare with, by the paths of the sources. It is not of the disk: [since] has the text of each file. With too many
     * files the ones of [present] go first, and the others are not known, which is not the same as not being there then.
     */
    private suspend fun compared(since: DossierSince, present: Set<String>): DossierSince {
        val all = since.sources.map { file ->
            breathe()
            sinceUri(file.path) to file
        }
        val (read, others) = all.sortedBy { (uri, _) -> pathOf(uri) !in present }.let { it.take(maxFiles) to it.drop(maxFiles).map { (uri, _) -> pathOf(uri) } }
        if (others.isNotEmpty()) problem(DossierProblemKind.SOURCE, "only $maxFiles files of ${since.label} were compared and ${some(others)} left out")
        return DossierSince(
            since.label,
            read.map { (uri, file) ->
                breathe()
                source(if (file.kind == SourceKind.USE_CASE) markdownKind(uri, file.content) else file.kind, uri, file.content.removePrefix(BOM))
            },
            since.missing.map { pathOf(sinceUri(it)) } + others,
        )
    }

    private suspend fun sinceUri(path: String): String = if (ResourceReferenceResolver.hasScheme(path)) canonical(path) else spellings.of(resolve(dossier, encoded(path)))

    /** [text], of the file [uri], where what is at [references] and [target] resolves is written with the spelling of its file. */
    private suspend fun respelled(uri: String, text: String, references: List<IntRange>, target: (String) -> String?): String {
        val result = StringBuilder()
        var end = 0
        for (reference in references) {
            val written = text.substring(reference)
            val named = target(written) ?: continue
            val file = spellings.of(named).takeIf { it != named } ?: continue
            val path = encoded(Place.of(file).path(Place.of(uri).parent).joinToString("/")).replace("(", "%28").replace(")", "%29")
            result.append(text, end, reference.first).append(path)
            end = reference.first + written.substringBefore('#').length
        }
        return if (end == 0) text else result.append(text, end, text.length).toString()
    }

    /** Where the targets of the Markdown links of [text] are. */
    private fun links(text: String): List<IntRange> = LINK.findAll(text).map { it.range.first + 2 until it.range.last }.toList()

    /** Where the strings of each `@zdl(…)` of a flow are, without their quotes. */
    private fun zdlReferences(text: String): List<IntRange> = ZDL.findAll(text).flatMap { annotation ->
        val strings = mutableListOf<IntRange>()
        var i = annotation.range.last + 1
        while (i < text.length && text[i] != ')') {
            if (text[i] == '"' || text[i] == '\'') {
                val close = text.indexOf(text[i], i + 1).takeIf { it > 0 } ?: break
                strings += i + 1 until close
                i = close
            }
            i++
        }
        strings
    }.toList()

    private fun problem(kind: DossierProblemKind, message: String, source: String? = null) {
        val problem = DossierProblem(DossierSeverity.WARNING, kind, message, source)
        if (problem !in problems) problems += problem
    }

    /** The path of a file from the folder of the dossier file, or its address when there is none: another scheme, host or drive. */
    private fun pathOf(uri: String): String {
        val place = Place.of(uri)
        return if (place.root == home.root) place.path(home).joinToString("/") else uri
    }

    private fun encoded(path: String): String = path.split('/', '\\').joinToString("/", transform = FileUris::encodeSegment)

    private fun resolve(base: String, reference: String): String = canonical(resolveZdlUri(base, reference))

    /** One way to write an address, whatever the client or a model wrote. */
    private fun canonical(uri: String): String = if (uri.startsWith("file:", ignoreCase = true)) FileUris.key(uri) else uri

    /** The extension of the file that a read of this address would open: a `file:` address ends at `#`, and is decoded. */
    private fun String.isA(extension: String): Boolean {
        val file = if (startsWith("file:", ignoreCase = true)) LoaderDocumentReader.loaderLocation(this) else substringBefore('#').substringBefore('?')
        return file.endsWith(extension, ignoreCase = true)
    }

    companion object {
        /** A search of more than this is of a folder that is not a project, and takes seconds for each answer. */
        const val MAX_FOLDERS = 2000
        const val MAX_FILES = 500
        const val BOM = "\uFEFF"
        private val SLICE = 4.milliseconds
        private const val USE_CASES = "use-cases"
        private const val ITERATION = "iteration.md"
        private const val PROJECT = "project.md"
        private const val CONTRACT = "verification-contract.md"
        private val EXTENSIONS = setOf(".zfl", ".zdl", ".md")
        private val KINDS = listOf(SourceKind.PROJECT, SourceKind.ITERATION, SourceKind.USE_CASE, SourceKind.VERIFICATION_CONTRACT, SourceKind.EVENT_MODEL, SourceKind.ZFL, SourceKind.ZDL, SourceKind.ADR, SourceKind.GLOSSARY)
        private val READ = mapOf(SpecFileKind.USE_CASES to ".md", SpecFileKind.EVENT_MODELS to ".md", SpecFileKind.ZFL to ".zfl", SpecFileKind.ZDL to ".zdl")
        private val USE_CASE_SECTION = Regex("(?:^|\\n)## +use cases[^\\n]*(?:\\n(?!## )[^\\n]*)*", RegexOption.IGNORE_CASE)
        private val LINK = Regex("\\]\\([^)\\s]*\\)")
        private val ZDL = Regex("@zdl\\s*\\(")

        /** The one of [workspaceFolders] that holds [uri], the innermost, or null when none does. */
        fun folderOf(uri: String, workspaceFolders: List<String>): String? =
            workspaceFolders.filter { Place.of(uri).isInside(Place.of(it)) }.maxByOrNull { Place.of(it).segments.size }
    }
}
