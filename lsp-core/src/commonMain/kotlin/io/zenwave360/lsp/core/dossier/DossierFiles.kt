package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSeverity
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.SourceKind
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

/** The [files] of a dossier. [base] is where the folder of the dossier file is, from the root and not encoded. */
internal class DossierFiles(val base: String, val files: List<DossierFile>, val problems: List<DossierProblem>)

/**
 * Finds and reads the files of the dossier file [dossier] (spec:flows/dossier#dos-r23), by convention in the workspace folder
 * [folder], by the links between them, and those added by hand. Only `.zfl`, `.zdl` and `.md` files are ever read. Without a [folder],
 * for a dossier outside the workspace, only its own folder is looked at, and the `use-cases/` beside it: what is around may be anything.
 *
 * A model that a flow or a use case names and that is not there is not a problem here: `dsl-docs` says it, with the name.
 */
internal class DossierFinder(private val dossier: String, private val folder: String?, private val host: DossierHost, private val spellings: FileSpellings) {
    private val home = Place.of(dossier).parent
    private val root = folder?.let(Place::of)
    private val files = linkedMapOf<SourceKind, MutableList<DossierFile>>()
    private val seen = mutableSetOf<String>()
    private val problems = mutableListOf<DossierProblem>()

    /** The documents that are open with another spelling than the one used here. */
    private val openAs = mutableMapOf<String, String>()
    private var slice = TimeSource.Monotonic.markNow()

    /** [added] are the paths added by hand; [candidates], the files the client found, which go instead of listing the folders. */
    suspend fun find(added: List<String>, candidates: List<String>?): DossierFiles {
        val present = present(candidates)
        val zfl = present.filter { it.isA(".zfl") }
        val markdown = present.filter { it.isA(".md") }
        val useCaseFolders = zfl.map { Place.of(it).parent }.filter { if (root == null) it == home else it.isInside(root) }.map { it.parent.child(USE_CASES) }.toSet()
        val byHand = added.mapNotNull { byHand(it) }
        fun List<String>.of(kind: SourceKind) = filter { markdownKind(it) == kind }

        val linked = mutableListOf<Link>()
        for (uri in markdown.filter { Place.of(it).parent in useCaseFolders }) add(SourceKind.USE_CASE, uri, linked)
        for ((kind, uri) in byHand) if (kind == SourceKind.USE_CASE) add(kind, uri, linked)

        val models = mutableListOf<Link>()
        for (uri in zfl + byHand.of(SourceKind.ZFL)) add(SourceKind.ZFL, uri, models)
        for (link in linked.filter { it.uri.isA(".zfl") }) follow(SourceKind.ZFL, link, models)

        for (link in models + linked.filter { it.uri.isA(".zdl") }) follow(SourceKind.ZDL, link)
        for (uri in byHand.of(SourceKind.ZDL)) add(SourceKind.ZDL, uri)

        for (kind in listOf(SourceKind.ADR, SourceKind.GLOSSARY)) for (uri in markdown.of(kind) + byHand.of(kind)) add(kind, uri)
        return DossierFiles(home.segments.joinToString("/"), ORDER.flatMap { files[it].orEmpty() }, problems)
    }

    private fun List<Pair<SourceKind, String>>.of(kind: SourceKind) = filter { it.first == kind }.map { it.second }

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
            val alone = WorkspaceScanner(host.directories, EXTENSIONS, skips = { true })
            return alone.scan(start, ::breathe) + alone.scan(start.substringBeforeLast('/') + "/$USE_CASES", ::breathe)
        }
        val scanner = WorkspaceScanner(host.directories, EXTENSIONS, ::skips, MAX_FOLDERS)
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
            uri.isA(".md") -> markdownKind(uri) ?: SourceKind.USE_CASE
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

    /** A file named in another one. */
    private class Link(val uri: String, val fallbacks: List<String> = emptyList())

    /** Reads a file that was found or added by hand; when that is not possible it is a problem. */
    private suspend fun add(kind: SourceKind, found: String, links: MutableList<Link>? = null) {
        val uri = spellings.of(found)
        if (FileUris.key(uri) in seen || isFull()) return
        when (val read = read(uri)) {
            is ClosedRead.Text -> keep(kind, uri, read.text, links)
            ClosedRead.Missing -> problem(DossierProblemKind.SOURCE, "the file does not exist", pathOf(uri))
            ClosedRead.Failed -> problem(DossierProblemKind.UNREADABLE, "the file cannot be read", pathOf(uri))
        }
    }

    /** Reads the first location of [link] that can be read, as a flow does with its `@zdl` (NAV-R9). */
    private suspend fun follow(kind: SourceKind, link: Link, links: MutableList<Link>? = null) {
        for (uri in listOf(link.uri) + link.fallbacks) {
            if (FileUris.key(uri) !in seen) {
                if (isFull()) return
                keep(kind, uri, (read(uri) as? ClosedRead.Text ?: continue).text, links)
            }
            return
        }
    }

    private suspend fun read(uri: String): ClosedRead {
        breathe()
        val read = host.read(openAs[uri] ?: uri)
        return if (read is ClosedRead.Text) ClosedRead.Text(read.text.removePrefix(BOM)) else read
    }

    private fun isFull(): Boolean {
        if (files.values.sumOf { it.size } < MAX_FILES) return false
        problem(DossierProblemKind.SOURCE, "only the first $MAX_FILES files were read: put the dossier file in a smaller workspace folder")
        return true
    }

    private suspend fun keep(kind: SourceKind, uri: String, text: String, links: MutableList<Link>?) {
        seen += FileUris.key(uri)
        files.getOrPut(kind) { mutableListOf() } += DossierFile(uri, source(kind, uri, text))
        when (kind) {
            SourceKind.USE_CASE -> LINK.findAll(text).mapNotNull { linked(uri, it.groupValues[1]) }.toList().forEach { links?.add(Link(spellings.of(it))) }
            SourceKind.ZFL -> host.zdlAlternatives(uri, text).map { group -> group.filter { it.isA(".zdl") }.map { spellings.of(canonical(it)) } }.filter { it.isNotEmpty() }
                .forEach { links?.add(Link(it.first(), it.drop(1))) }
            else -> {}
        }
    }

    /** The model that a use case, [uri], links with [href]. */
    private fun linked(uri: String, href: String): String? =
        if ("://" in href) null else resolve(uri, encoded(FileUris.decode(href.substringBefore('#')))).takeIf { it.isA(".zfl") || it.isA(".zdl") }

    /** `dsl-docs` finds a file by its exact path, so a link with another spelling of the file is given with the one of the source. */
    private suspend fun source(kind: SourceKind, uri: String, text: String) = DocsSource(
        kind, pathOf(uri),
        when (kind) {
            SourceKind.USE_CASE -> respelled(uri, text, LINK) { linked(uri, it) }
            SourceKind.ZFL -> respelled(uri, text, QUOTED) { reference -> resolve(uri, reference).takeIf { it.isA(".zdl") } }
            else -> text
        },
    )

    /** The version to compare with, by the paths of the sources. It is not of the disk: [since] has the text of each file. */
    suspend fun since(since: DossierSince): DossierSince = DossierSince(
        since.label,
        since.sources.map { file ->
            breathe()
            val uri = sinceUri(file.path)
            source(if (file.kind == SourceKind.USE_CASE) markdownKind(uri) ?: file.kind else file.kind, uri, file.content.removePrefix(BOM))
        },
        since.missing.map { pathOf(sinceUri(it)) },
    )

    private suspend fun sinceUri(path: String): String = if (ResourceReferenceResolver.hasScheme(path)) canonical(path) else spellings.of(resolve(dossier, encoded(path)))

    /** [text], of the file [uri], where what [reference] captures and [target] resolves is written with the spelling of its file. */
    private suspend fun respelled(uri: String, text: String, reference: Regex, target: (String) -> String?): String {
        val result = StringBuilder()
        var end = 0
        for (match in reference.findAll(text)) {
            val written = match.groupValues[1]
            val named = target(written) ?: continue
            val file = spellings.of(named).takeIf { it != named } ?: continue
            val start = match.range.first + match.value.indexOf(written)
            val path = encoded(Place.of(file).path(Place.of(uri).parent).joinToString("/")).replace("(", "%28").replace(")", "%29")
            result.append(text, end, start).append(path)
            end = start + written.substringBefore('#').length
        }
        return if (end == 0) text else result.append(text, end, text.length).toString()
    }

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
        private val EXTENSIONS = setOf(".zfl", ".md")
        private val ORDER = listOf(SourceKind.USE_CASE, SourceKind.ZFL, SourceKind.ZDL, SourceKind.ADR, SourceKind.GLOSSARY)
        private val LINK = Regex("\\]\\(([^)\\s]*)\\)")
        private val QUOTED = Regex("[\"']([^\"'\\n]*)[\"']")

        /** The one of [workspaceFolders] that holds [uri], the innermost, or null when none does. */
        fun folderOf(uri: String, workspaceFolders: List<String>): String? =
            workspaceFolders.filter { Place.of(uri).isInside(Place.of(it)) }.maxByOrNull { Place.of(it).segments.size }
    }
}
