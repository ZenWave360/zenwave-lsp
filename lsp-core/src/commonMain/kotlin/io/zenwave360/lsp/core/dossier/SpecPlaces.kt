package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.eventmodeling.project.SpecEntry
import io.zenwave360.language.eventmodeling.project.SpecFile
import io.zenwave360.lsp.core.config.ResourceReferenceResolver
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.DirectoryEntry
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.zfl.resolveZdlUri

/** Finds the files that the `spec` block of [project] names (spec:flows/project-spec#ps-r3). [read] and [breathe] are those of the one who asks. */
internal class SpecPlaces(
    private val project: String,
    private val host: DossierHost,
    private val spellings: FileSpellings,
    private val read: suspend (String) -> ClosedRead,
    private val breathe: suspend () -> Unit,
) {
    private val root = repositoryOf(project)

    /** The files that were found, and the place that has them as the block writes it, null for the repository itself. */
    class Found(val from: String?, val uris: List<String>)

    /** The files of [file] in the first place of [entry] that has one, null when none has. [known] are the ones open or that the client found. */
    suspend fun find(entry: SpecEntry, file: SpecFile, known: List<String>): Found? {
        for (from in entry.from.ifEmpty { listOf(".") }) {
            if (ResourceReferenceResolver.hasScheme(from)) {
                val uri = from + "/" + encoded(file.segments.joinToString("/"))
                if (file.isPattern) continue
                host.namedBySpec(uri)
                if (read(uri) is ClosedRead.Text) return Found(from, listOf(uri))
                continue
            }
            val place = Place.of(resolve(uriOf(root.child(NAME)), encoded(from) + "/" + NAME)).parent
            val open = known.filter { uri -> Place.of(uri).let { it.isInside(place) && file.matches(it.segments.drop(place.segments.size)) } }
            val uris = if (file.isPattern) (listed(place, file) + open).map { spellings.of(it) }.distinctBy(FileUris::key).sortedBy { Place.of(it).segments.joinToString("/") }
                else open.ifEmpty { listOf(spellings.of(uriOf(file.segments.fold(place, Place::child)))).filter { read(it) is ClosedRead.Text } }
            if (uris.isNotEmpty()) return Found(from.takeIf { it != "." }, uris)
        }
        return null
    }

    /** The files on disk that [file], which has a `*`, names from [place]: only the folders of its path are listed. */
    private suspend fun listed(place: Place, file: SpecFile): List<String> {
        var folders = listOf(place)
        for (index in file.segments.indices) {
            val isLast = index == file.segments.lastIndex
            if (file.isAnyFolders(index)) {
                folders = withFolders(folders, file, index)
                continue
            }
            folders = if ('*' !in file.segments[index]) folders.map { it.child(file.segments[index]) } else folders.flatMap { folder ->
                entries(folder).filter { it.isDirectory != isLast && file.matches(index, it.name) }.map { folder.child(it.name) }
            }
        }
        return folders.map(::uriOf).filter { '*' !in file.segments.last() && read(it) is ClosedRead.Text || '*' in file.segments.last() }
    }

    /** [folders] and the ones below them that the `**` at [index] goes through. A link that goes back to one of them ends at [MAX_DEPTH]. */
    private suspend fun withFolders(folders: List<Place>, file: SpecFile, index: Int): List<Place> {
        val all = folders.toMutableList()
        var level = folders
        repeat(MAX_DEPTH) {
            level = level.flatMap { folder -> entries(folder).filter { it.isDirectory && file.matches(index, it.name) }.map { folder.child(it.name) } }
            all += level
        }
        return all.distinctBy(::uriOf)
    }

    /** The Markdown files of [folder], without the ones of its folders. */
    suspend fun markdownIn(folder: Place, known: List<String>): List<String> =
        (entries(folder).filter { !it.isDirectory }.map { folder.child(it.name) } + known.map(Place::of).filter { it.parent == folder })
            .filter { it.segments.last().endsWith(".md", ignoreCase = true) }.map { spellings.of(uriOf(it)) }.distinctBy(FileUris::key)

    private suspend fun entries(folder: Place): List<DirectoryEntry> {
        breathe()
        val uri = uriOf(folder)
        return if (uri.startsWith("file:")) host.directories.entries(LoaderDocumentReader.loaderLocation(uri).trimEnd('/') + "/").orEmpty() else emptyList()
    }

    private companion object {
        const val NAME = "project.md"
        const val MAX_DEPTH = 12
    }
}

/** The root of the repository of `docs/project.md`. */
internal fun repositoryOf(project: String): Place = Place.of(project).parent.let { if (it.segments.lastOrNull() == "docs") it.parent else it }

internal fun uriOf(place: Place): String = canonical(place.root + "/" + place.segments.joinToString("/", transform = FileUris::encodeSegment))

internal fun encoded(path: String): String = path.split('/', '\\').joinToString("/", transform = FileUris::encodeSegment)

internal fun resolve(base: String, reference: String): String = canonical(resolveZdlUri(base, reference))

/** One way to write an address, whatever the client or a model wrote. */
internal fun canonical(uri: String): String = if (uri.startsWith("file:", ignoreCase = true)) FileUris.key(uri) else uri
