package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSeverity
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

internal class DossierFiles(val files: List<DossierFile>, val problems: List<DossierProblem>)

/**
 * Finds and reads the files of the dossier file [dossier] (spec:flows/dossier#dos-r23), by convention in the workspace folder
 * [folder], by the links between them, and those added by hand. Only `.zfl`, `.zdl` and `.md` files are ever read.
 *
 * A model that a flow or a use case names and that is not there is not a problem here: `dsl-docs` says it, with the name.
 */
internal class DossierFinder(private val dossier: String, private val folder: String, private val host: DossierHost) {
    private val home = Place.of(dossier).parent
    private val files = linkedMapOf<SourceKind, MutableList<DossierFile>>()
    private val seen = mutableSetOf<String>()
    private val problems = mutableListOf<DossierProblem>()

    /** [added] are the paths added by hand; [candidates], the files the client found, which go instead of listing the folders. */
    suspend fun find(added: List<String>, candidates: List<String>?): DossierFiles {
        val present = present(candidates)
        val zfl = present.filter { it.isA(".zfl") }
        val markdown = present.filter { it.isA(".md") }
        val useCaseFolders = zfl.map { Place.of(it).parent }.filter { it.isInside(Place.of(folder)) }.map { it.parent.child(USE_CASES) }.toSet()
        val byHand = added.mapNotNull(::byHand)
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
        return DossierFiles(ORDER.flatMap { files[it].orEmpty() }, problems)
    }

    private fun List<Pair<SourceKind, String>>.of(kind: SourceKind) = filter { it.first == kind }.map { it.second }

    /** The files of the workspace folder in a fixed order: those on disk, or the ones the client found, and those open, also when not saved. */
    private suspend fun present(candidates: List<String>?): List<String> {
        val listed = candidates ?: if (folder.startsWith("file:") && host.directories.entries(LoaderDocumentReader.loaderLocation(folder)) != null) {
            var slice = TimeSource.Monotonic.markNow()
            WorkspaceScanner(host.directories, setOf(".zfl", ".md"), ::skips).scan(folder) {
                // A folder with many others does not keep the only thread of the JS server.
                if (slice.elapsedNow() >= SLICE) {
                    yieldToEventLoop()
                    slice = TimeSource.Monotonic.markNow()
                }
            }
        } else {
            problem(DossierProblemKind.SOURCE, "the folders cannot be listed here, so only the files that are open, added by hand or named by others are found")
            emptyList()
        }
        val root = Place.of(folder)
        return (listed + host.openDocuments()).map(::canonical).distinctBy(FileUris::key)
            .filter { uri -> Place.of(uri).let { it.isInside(root) && it.segments.drop(root.segments.size).dropLast(1).none(::skips) } }
            .sortedBy(::pathOf)
    }

    private fun skips(directory: String) = WorkspaceFileRules.skipsDirectory(directory) || directory == "dist"

    private fun byHand(path: String): Pair<SourceKind, String>? {
        val uri = if (ResourceReferenceResolver.hasScheme(path)) null else resolve(dossier, path.split('/', '\\').joinToString("/", transform = FileUris::encodeSegment))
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

    /** A file named in another one, [from]. */
    private class Link(val from: String, val uri: String, val fallbacks: List<String> = emptyList())

    /** Reads a file that was found or added by hand; when that is not possible it is a problem. */
    private suspend fun add(kind: SourceKind, uri: String, links: MutableList<Link>? = null) {
        if (FileUris.key(uri) in seen) return
        when (val read = host.read(uri)) {
            is ClosedRead.Text -> keep(kind, uri, read.text, links)
            ClosedRead.Missing -> problem(DossierProblemKind.SOURCE, "the file does not exist", pathOf(uri))
            ClosedRead.Failed -> problem(DossierProblemKind.UNREADABLE, "the file cannot be read", pathOf(uri))
        }
    }

    /** Reads the first location of [link] that can be read, as a flow does with its `@zdl` (NAV-R9). */
    private suspend fun follow(kind: SourceKind, link: Link, links: MutableList<Link>? = null) {
        for (uri in listOf(link.uri) + link.fallbacks) {
            if (FileUris.key(uri) !in seen) keep(kind, uri, (host.read(uri) as? ClosedRead.Text ?: continue).text, links)
            return checkWayBack(link.from, uri)
        }
    }

    private fun keep(kind: SourceKind, uri: String, text: String, links: MutableList<Link>?) {
        seen += FileUris.key(uri)
        val content = if (kind == SourceKind.USE_CASE) plainLinks(text) else text
        files.getOrPut(kind) { mutableListOf() } += DossierFile(uri, DocsSource(kind, pathOf(uri), content))
        when (kind) {
            SourceKind.USE_CASE -> LINK.findAll(text).map { it.groupValues[2] }.filterNot { "://" in it }.forEach { href ->
                val target = resolve(uri, FileUris.decode(href.substringBefore('#')).split('/', '\\').joinToString("/", transform = FileUris::encodeSegment))
                if (target.isA(".zfl") || target.isA(".zdl")) links?.add(Link(uri, target))
            }
            SourceKind.ZFL -> host.zdlAlternatives(uri, text).map { group -> group.filter { it.isA(".zdl") }.map(::canonical) }.filter { it.isNotEmpty() }
                .forEach { links?.add(Link(uri, it.first(), it.drop(1))) }
            else -> {}
        }
    }

    /**
     * `dsl-docs` resolves a link from the paths alone, so one that leaves the folder of the dossier file and comes back into it,
     * as `../flows/a.zfl` when that folder is `flows`, does not lead to `a.zfl` there.
     */
    private fun checkWayBack(from: String, to: String) {
        val target = Place.of(to)
        if (target.shared(home) > target.shared(Place.of(from).parent)) {
            problem(DossierProblemKind.LINK, "its link to ${pathOf(to)} comes back into the folder of the dossier file, which is not followed: put the dossier file in a folder above", pathOf(from))
        }
    }

    private fun problem(kind: DossierProblemKind, message: String, source: String? = null) {
        val problem = DossierProblem(DossierSeverity.WARNING, kind, message, source)
        if (problem !in problems) problems += problem
    }

    /** The path of a file from the folder of the dossier file, or its address when there is none: another scheme, host or drive. */
    private fun pathOf(uri: String): String {
        val place = Place.of(uri)
        if (place.root != home.root) return uri
        val shared = place.shared(home)
        return (List(home.segments.size - shared) { ".." } + place.segments.drop(shared)).joinToString("/")
    }

    private fun resolve(base: String, reference: String): String = canonical(resolveZdlUri(base, reference))

    /** One spelling for a file, whatever the client or a model wrote. */
    private fun canonical(uri: String): String = if (uri.startsWith("file:", ignoreCase = true)) FileUris.key(uri) else uri

    /** The extension of the file that a read of this address would open: a `file:` address ends at `#`, and is decoded. */
    private fun String.isA(extension: String): Boolean {
        val file = if (startsWith("file:", ignoreCase = true)) LoaderDocumentReader.loaderLocation(this) else substringBefore('#').substringBefore('?')
        return file.endsWith(extension, ignoreCase = true)
    }

    companion object {
        private val SLICE = 4.milliseconds
        private const val USE_CASES = "use-cases"
        private val ORDER = listOf(SourceKind.USE_CASE, SourceKind.ZFL, SourceKind.ZDL, SourceKind.ADR, SourceKind.GLOSSARY)
        private val LINK = Regex("(\\]\\()([^)\\s]*)(?=\\))")

        /** The workspace folder that holds [uri], the innermost one; its own folder when none does. */
        fun folderOf(uri: String, workspaceFolders: List<String>): String =
            workspaceFolders.filter { Place.of(uri).isInside(Place.of(it)) }.maxByOrNull { Place.of(it).segments.size } ?: uri.substringBeforeLast('/')

        /** The links of a use case as `dsl-docs` reads them: it decodes `%20` only. */
        private fun plainLinks(text: String): String = LINK.replace(text) { match ->
            val href = match.groupValues[2]
            val path = FileUris.decode(href.substringBefore('#'))
            val plain = "://" !in href && path.none { it in "()#%" || it < ' ' }
            if (plain) match.groupValues[1] + path.replace(" ", "%20") + href.substring(href.substringBefore('#').length) else match.value
        }
    }
}

/** Where a URI is: its scheme and host, and the decoded segments of its path. */
private data class Place(val root: String, val segments: List<String>) {
    val parent: Place get() = copy(segments = segments.dropLast(1))

    fun child(name: String) = copy(segments = segments + name)

    fun isInside(other: Place) = root == other.root && segments.size > other.segments.size && shared(other) == other.segments.size

    /** How many folders both have from the root. */
    fun shared(other: Place): Int = if (root != other.root) 0 else segments.zip(other.segments).takeWhile { (a, b) -> a == b }.size

    companion object {
        fun of(uri: String): Place {
            val address = FileUris.key(uri).substringBefore('#').substringBefore('?')
            val path = address.substringAfter("://")
            val host = path.substringBefore('/')
            return Place(address.substringBefore("://") + "://" + host, path.drop(host.length).split('/').filter { it.isNotEmpty() }.map(FileUris::decode))
        }
    }
}
