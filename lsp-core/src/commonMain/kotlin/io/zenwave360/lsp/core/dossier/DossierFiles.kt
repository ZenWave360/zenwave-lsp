package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSeverity
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.ProjectMarkdown
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.project.IterationNames
import io.zenwave360.language.eventmodeling.project.ProjectSpec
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

    /** The `spec` block of a project names the address [uri]: from now on [read] may ask the client for a credential for it. */
    fun namedBySpec(uri: String) {}

    /** For each system of a ZFL, the locations its `@zdl` lists, in order (NAV-R9). */
    fun zdlAlternatives(uri: String, text: String): List<List<String>>
}

/** A file of a dossier. Its [uri] is the one a client opens; the path of [source] is relative to the folder of the document that the dossier is about. */
internal class DossierFile(val uri: String, val source: DocsSource)

/**
 * The [files] of a dossier. [base] is where the folder of its document is, from the root and not encoded. [iteration] is the path of its
 * iteration, null for a project. [since] has the paths of [files]. [own] are the ZDLs that a `spec` block names.
 */
internal class DossierFiles(
    val base: String, val root: String?, val files: List<DossierFile>, val problems: List<DossierProblem>, val since: DossierSince?,
    val own: Set<String> = emptySet(), val iteration: String? = null,
)

/**
 * Finds and reads the files of the dossier about [document], an iteration or a `project.md`. They are the ones of the `spec` block of its
 * project, wherever they are (spec:flows/dossier#dos-r41). Without a block they are the ones by convention in the workspace folder
 * [folder] (spec:flows/dossier#dos-r23); without a [folder], only what the document links to: what is around may be anything. Only
 * `.zfl`, `.zdl` and `.md` files are ever read.
 *
 * An iteration has the use cases that it lists, wherever they are, and its verification contract, which is beside it
 * (spec:flows/dossier#dos-r30). Its event models are the ones that its use cases link to. Their ZDLs are those of the block, or those of
 * the workspace folder that their diagrams name (spec:flows/dossier#dos-r26).
 *
 * A model that a flow or a use case names and that is not there is not a problem here: `dsl-docs` says it, with the name.
 */
internal class DossierFinder(
    private val document: String,
    private val folder: String?,
    private val host: DossierHost,
    private val spellings: FileSpellings,
    private val maxFiles: Int = MAX_FILES,
) {
    private val home = Place.of(document).parent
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
     * [candidates] are the files the client found, which go instead of listing the folders; [since], the version to compare with;
     * [projectOf], the `project.md` of an iteration, without it the nearest one above.
     *
     * What matters most is read first, for when there are too many files: the use cases with what they link, each flow with its models,
     * the models of the event models, the glossary and the ADRs. The order of the answer does not depend on it.
     */
    suspend fun find(candidates: List<String>?, since: DossierSince? = null, projectOf: String? = null): DossierFiles {
        val open = host.openDocuments().map { uri -> spellings.of(uri).also { if (it != uri) openAs[it] = uri } }
        val known = (candidates.orEmpty().map { spellings.of(it) } + open).distinctBy(FileUris::key)
        val own = spellings.of(document)
        val isProject = home.child(PROJECT) == Place.of(own)
        val project = if (isProject) own else projectOf?.let { spellings.of(it) } ?: projectAbove()
        val spec = project?.let { spec(it, known, isProject) }
        val listed = if (isProject) null else iteration(own, if (spec == null) IterationNames.DEFAULT else spec.names)
        val present = if (spec == null) present(candidates, open) else emptyList()
        val models = spec?.get(SpecFileKind.ZDL).orEmpty()
        val zfl = spec?.get(SpecFileKind.ZFL) ?: present.filter { it.isA(".zfl") }
        val useCaseFolders = zfl.map { Place.of(it).parent }.filter { root != null && it.isInside(root) }.map { it.parent.child(USE_CASES) }.toSet()
        val useCases = listed ?: spec?.get(SpecFileKind.USE_CASES) ?: present.filter { it.isA(".md") && Place.of(it).parent in useCaseFolders }
        val eventModels = if (isProject) spec?.get(SpecFileKind.EVENT_MODELS).orEmpty() else emptyList()
        val others = mapOf(SourceKind.GLOSSARY to SpecFileKind.GLOSSARY, SourceKind.ADR to SpecFileKind.ADRS)
            .flatMap { (kind, key) -> (spec?.get(key) ?: present.filter { it.isA(".md") && markdownKind(it) == kind }).map { kind to it } }

        for (link in useCases.flatMap { add(SourceKind.USE_CASE, it) }) follow(link)
        for (uri in zfl) add(SourceKind.ZFL, uri).forEach { follow(it) }
        for (uri in eventModels) add(SourceKind.EVENT_MODEL, uri)
        for (uri in models) add(SourceKind.ZDL, uri)
        val ownModels = models.mapTo(mutableSetOf(), FileUris::key)
        addModelsOfEventModels(if (spec == null) present.filter { it.isA(".zdl") } else models, ownModels)
        for ((kind, uri) in others) add(kind, uri)

        if (leftOut.isNotEmpty()) problem(DossierProblemKind.SOURCE, "only $maxFiles files were read and ${some(leftOut)} left out")
        if (root == null && spec == null) problem(DossierProblemKind.SOURCE, "it is outside every workspace folder, so only what it links to was found: open the folder of the project", pathOf(own))
        val ordered = ordered(listOf(own) + useCases + zfl + eventModels + models + others.map { it.second })
        val compared = since?.let { compared(it, ordered.associate { file -> file.source.path to file.source.kind }) }
        val repository = rootOfGit() ?: project?.let(::repositoryOf) ?: root
        return DossierFiles(home.segments.joinToString("/"), repository?.segments?.joinToString("/"), ordered, problems, compared, ownModels, if (isProject) null else pathOf(own))
    }

    /** The nearest `docs/project.md` above an iteration. */
    private suspend fun projectAbove(): String? = generateSequence(home) { if (it.segments.isEmpty()) null else it.parent }
        .map { above -> uriOf((if (above.segments.lastOrNull() == DOCS) above else above.child(DOCS)).child(PROJECT)) }
        .firstOrNull { read(it) is ClosedRead.Text }?.let { spellings.of(it) }

    /** The files of a `spec` block by kind, and the [names] of what goes with the iteration, null when it shares its folder with others. */
    private class SpecFiles(val files: Map<SpecFileKind, List<String>>, val names: IterationNames?) {
        operator fun get(kind: SpecFileKind): List<String> = files[kind].orEmpty()
    }

    /** The files of the `spec` block of the `project.md` [uri]; null when it has no block (spec:flows/project-spec#ps-r5). */
    private suspend fun spec(uri: String, known: List<String>, isDocument: Boolean): SpecFiles? {
        if (isDocument) add(SourceKind.PROJECT, uri)
        val path = pathOf(uri)
        val spec = (read(uri) as? ClosedRead.Text)?.let { ProjectSpec.read(it.text) } ?: return null
        for (problem in spec.problems) problem(DossierProblemKind.SOURCE, "line ${problem.line}: ${problem.message}", path)
        val places = SpecPlaces(uri, host, spellings, ::read, ::breathe)
        val found = SpecFileKind.entries.associateWith { mutableListOf<String>() }
        val iterations = mutableMapOf<String, IterationNames>()
        for (entry in spec.entries + spec.defaults) for (file in entry.files) {
            if (file.kind == SpecFileKind.ITERATIONS && !isDocument) {
                places.find(entry, file, known + spellings.of(document))?.uris.orEmpty().forEach { iterations.getOrPut(FileUris.key(it)) { file.names!! } }
            }
            val extension = READ[file.kind] ?: continue
            if (!file.path.endsWith(extension, ignoreCase = true)) {
                problem(DossierProblemKind.SOURCE, "line ${file.line}: a dossier only reads $extension files as ${file.kind.key}: ${file.path}", path)
                continue
            }
            val uris = places.find(entry, file, known)?.uris.orEmpty()
            if (uris.isEmpty() && !file.isDefault) problem(DossierProblemKind.SOURCE, "line ${file.line}: there is no ${file.path}" + if (entry.from.isEmpty()) "" else " in " + entry.from.joinToString(", "), path)
            // One that is no event model is said where it is listed (spec:flows/project-spec#ps-r6).
            val (models, others) = uris.partition { file.kind != SpecFileKind.EVENT_MODELS || (read(it) as? ClosedRead.Text)?.let { read -> eventModeling.isEventModel(it, read.text) } == true }
            for (other in others) problem(DossierProblemKind.SOURCE, "line ${file.line}: ${pathOf(other)} is not an event model of a known format", path)
            found.getValue(file.kind) += models
        }
        val isShared = iterations.keys.count { Place.of(it).parent == home } > 1
        return SpecFiles(found.mapValues { (_, uris) -> uris.distinctBy(FileUris::key) }, if (isShared) null else iterations[FileUris.key(spellings.of(document))] ?: IterationNames.DEFAULT)
    }

    /** The nearest folder of the document, or above it, that is a repository of git; null when the folders cannot be listed. */
    private suspend fun rootOfGit(): Place? {
        val start = uriOf(home)
        if (!start.startsWith("file:")) return null
        return generateSequence(home) { it.parent }.takeWhile { it.segments.isNotEmpty() }.firstOrNull { folder ->
            host.directories.entries(LoaderDocumentReader.loaderLocation(uriOf(folder)).trimEnd('/') + "/").orEmpty().any { it.name == ".git" }
        }
    }

    /** Adds the iteration [uri] and its contract, and gives its use cases. */
    private suspend fun iteration(uri: String, names: IterationNames?): List<String> {
        add(SourceKind.ITERATION, uri)
        val file = files[SourceKind.ITERATION]?.singleOrNull() ?: return emptyList()
        names?.let { spellings.of(resolve(uri, encoded(it.contract))) }?.let { contract ->
            (read(contract) as? ClosedRead.Text)?.let { if (!isFull(contract)) keep(SourceKind.VERIFICATION_CONTRACT, contract, it.text) }
        }
        return ProjectMarkdown.linksOfIteration(file.source.content).mapNotNull { linked(uri, it) }.filter { it.isA(".md") }.map { spellings.of(it) }.distinctBy(FileUris::key).filter { read(it) is ClosedRead.Text }
    }

    /** By kind, and in each kind the files in the order of [found], then the ones that others name. */
    private fun ordered(found: List<String>): List<DossierFile> {
        val roots = found.mapNotNull { read[it] }
        fun namedBy(kind: SourceKind, by: List<String>) = files[kind].orEmpty().map { it.uri }.toSet().let { uris -> by.filter { it in uris } }.flatMap { named[it].orEmpty() }
        val useCases = roots + namedBy(SourceKind.USE_CASE, roots)
        // The models of the flows go before the ones that a use case names, and those before the others.
        val order = mapOf(SourceKind.ZDL to namedBy(SourceKind.ZFL, useCases) + namedBy(SourceKind.USE_CASE, roots) + namedBy(SourceKind.EVENT_MODEL, useCases) + roots)
        return KINDS.flatMap { kind ->
            val position = (order[kind] ?: useCases).withIndex().reversed().associate { it.value to it.index }
            files[kind].orEmpty().sortedBy { position[it.uri] ?: Int.MAX_VALUE }
        }
    }

    /** The files of the workspace folder in a fixed order: those on disk, or the ones the client found, and those open, also when not saved. */
    private suspend fun present(candidates: List<String>?, open: List<String>): List<String> =
        ((candidates?.map { spellings.of(it) } ?: listed()) + open).distinctBy(FileUris::key).filter { covers(Place.of(it)) }.sortedBy(::pathOf)

    private suspend fun listed(): List<String> {
        if (folder == null) return emptyList()
        if (!folder.startsWith("file:") || host.directories.entries(LoaderDocumentReader.loaderLocation(folder).trimEnd('/') + "/") == null) {
            problem(DossierProblemKind.SOURCE, "the folders cannot be listed here, so only the files that are open or that others name are found")
            return emptyList()
        }
        val scanner = WorkspaceScanner(host.directories, EXTENSIONS, { name, _ -> skips(name) }, MAX_FOLDERS)
        return scanner.scan(folder, ::breathe).also {
            if (scanner.stopped) problem(DossierProblemKind.SOURCE, "only the first $MAX_FOLDERS folders of the workspace folder were looked at: name the files in the spec block of docs/project.md")
        }
    }

    private fun covers(place: Place): Boolean = root != null && place.isInside(root) && place.segments.drop(root.segments.size).dropLast(1).none(::skips)

    private fun skips(directory: String) = WorkspaceFileRules.skipsDirectory(directory) || directory == "dist"

    /** A long search does not keep the only thread of the JS server. */
    private suspend fun breathe() {
        if (slice.elapsedNow() < SLICE) return
        yieldToEventLoop()
        slice = TimeSource.Monotonic.markNow()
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
    private suspend fun addModelsOfEventModels(zdls: List<String>, own: Set<String>) {
        val eventModels = files[SourceKind.EVENT_MODEL].orEmpty().toList()
        if (eventModels.isEmpty()) return
        val texts = files[SourceKind.ZDL].orEmpty().associateTo(linkedMapOf()) { it.uri to it.source.content }
        for (uri in zdls.map { spellings.of(it) }) if (FileUris.key(uri) !in seen && texts.size < maxFiles) (read(uri) as? ClosedRead.Text)?.let { texts[uri] = it.text }
        val uris = texts.keys.associateBy(::pathOf)
        val models = texts.map { (uri, text) -> ZdlFile(pathOf(uri), text, isOfProject = FileUris.key(uri) in own) }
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

    /** Reads a file that was found, and gives its links; when that is not possible it is a problem. */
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
    private suspend fun compared(since: DossierSince, present: Map<String, SourceKind>): DossierSince {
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
                source(present[pathOf(uri)] ?: if (file.kind == SourceKind.USE_CASE) markdownKind(uri, file.content) else file.kind, uri, file.content.removePrefix(BOM))
            },
            since.missing.map { pathOf(sinceUri(it)) } + others,
        )
    }

    private suspend fun sinceUri(path: String): String = if (ResourceReferenceResolver.hasScheme(path)) canonical(path) else spellings.of(resolve(document, encoded(path)))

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

    /** The path of a file from the folder of the document, or its address when there is none: another scheme, host or drive. */
    private fun pathOf(uri: String): String {
        val place = Place.of(uri)
        return if (place.root == home.root) place.path(home).joinToString("/") else uri
    }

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
        private const val DOCS = "docs"
        private const val PROJECT = "project.md"
        private val EXTENSIONS = setOf(".zfl", ".zdl", ".md")
        private val KINDS = listOf(SourceKind.PROJECT, SourceKind.ITERATION, SourceKind.USE_CASE, SourceKind.VERIFICATION_CONTRACT, SourceKind.EVENT_MODEL, SourceKind.ZFL, SourceKind.ZDL, SourceKind.ADR, SourceKind.GLOSSARY)
        private val READ = mapOf(SpecFileKind.USE_CASES to ".md", SpecFileKind.EVENT_MODELS to ".md", SpecFileKind.ZFL to ".zfl", SpecFileKind.ZDL to ".zdl", SpecFileKind.GLOSSARY to ".md", SpecFileKind.ADRS to ".md")
        private val LINK = Regex("\\]\\([^)\\s]*\\)")
        private val ZDL = Regex("@zdl\\s*\\(")

        /** The one of [workspaceFolders] that holds [uri], the innermost, or null when none does. */
        fun folderOf(uri: String, workspaceFolders: List<String>): String? =
            workspaceFolders.filter { Place.of(uri).isInside(Place.of(it)) }.maxByOrNull { Place.of(it).segments.size }
    }
}
