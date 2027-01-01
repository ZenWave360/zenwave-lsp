package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.SpecTourFile
import io.zenwave360.language.docs.SpecTourInput
import io.zenwave360.language.docs.SpecTours
import io.zenwave360.language.eventmodeling.project.IterationNames
import io.zenwave360.language.eventmodeling.project.ProjectSpec
import io.zenwave360.language.eventmodeling.project.SpecFileKind
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.yieldToEventLoop
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.RequestParams
import io.zenwave360.lsp.core.visualization.RequestParams.boolean
import io.zenwave360.lsp.core.visualization.RequestParams.orNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `zenwave/specTour` (spec:flows/spec-walkthrough#walk-r14): the tour of a use case, asked for with it or with one of the files of the tour. It
 * finds them, in the folder `tour` of an iteration (spec:flows/project-spec#ps-r13) or of `docs`, and what explains the models: the brief, the scope, the ADRs and
 * the verification contracts. The rest are the files of the project.
 */
internal class SpecTourRequest(params: String) {
    val uri: String

    /** The files the client found, for a server that cannot list the folders, as on the web. */
    private val candidates: List<String>?

    /** Whether the answer has the context for the authors of a tour. */
    private val withContext: Boolean

    init {
        val all = RequestParams.parse(params)
        uri = RequestParams.textDocumentUri(all)
        candidates = all["candidates"].orNull()?.let { RequestParams.strings(it, "candidates") }
        withContext = all.boolean(null, "context") ?: false
    }

    suspend fun answer(host: DossierHost, spellings: FileSpellings, workspaceFolders: List<String>): String {
        val asked = spellings.of(uri)
        val openAs = host.openDocuments().associateBy { spellings.of(it) }
        val known = (candidates.orEmpty().map { spellings.of(it) } + openAs.keys).map(Place::of)
        suspend fun text(place: Place): String? = uriOf(place).let { uri -> host.read(openAs[uri] ?: uri) as? ClosedRead.Text }?.text?.removePrefix(DossierFinder.BOM)

        /** The names in a folder: files, or folders. */
        suspend fun names(folder: Place, folders: Boolean): List<String> {
            yieldToEventLoop()
            val uri = uriOf(folder)
            val listed = if (candidates == null && uri.startsWith("file:")) host.directories.entries(LoaderDocumentReader.loaderLocation(uri).trimEnd('/') + "/").orEmpty().filter { it.isDirectory == folders }.map { it.name } else emptyList()
            val depth = folder.segments.size
            return (listed + known.filter { it.isInside(folder) && (it.segments.size > depth + 1) == folders }.map { it.segments[depth] }).distinct().sorted()
        }

        // The use cases may be beside `docs`, and not in it.
        val docs = generateSequence(Place.of(asked).parent) { if (it.segments.isEmpty()) null else it.parent }.map { if (it.segments.lastOrNull() == DOCS) it else it.child(DOCS) }.firstOrNull { text(it.child(PROJECT)) != null }
            ?: throw DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, "$uri is of no project: no folder above it has a docs/project.md")
        val project = uriOf(docs.child(PROJECT))
        val found = DossierFinder(project, DossierFinder.folderOf(project, workspaceFolders.map { spellings.of(it) }), host, spellings).find(emptyList(), candidates, null, from = PROJECT)

        // By convention a folder of `docs/iterations` is one, also before its file is written.
        val spec = text(docs.child(PROJECT))?.let(ProjectSpec::read)
        val places = SpecPlaces(project, host, spellings, { uri -> host.read(openAs[uri] ?: uri) }, ::yieldToEventLoop)
        val named = spec?.entries.orEmpty().flatMap { entry -> entry.files.filter { it.kind == SpecFileKind.ITERATIONS }.map { entry to it } }
        val contracts = (if (named.isEmpty()) names(docs.child(ITERATIONS), folders = true).map { docs.child(ITERATIONS).child(it) to IterationNames.DEFAULT.contract }
            else named.flatMap { (entry, file) -> places.find(entry, file, known.map(::uriOf))?.uris.orEmpty().map { Place.of(it).parent to file.names!!.contract } })
            .distinct().sortedWith(compareByDescending(NaturalOrder) { uriOf(it.first) })
        val iterations = contracts.map { it.first }.distinct()
        val file = FileUris.decode(asked.substringAfterLast('/'))
        val written = TOUR_FILE.matchEntire(file)?.groupValues?.get(1)
        val useCase = found.files.filter { it.source.kind == SourceKind.USE_CASE }.firstOrNull { if (written == null) FileUris.key(it.uri).equals(FileUris.key(asked), ignoreCase = true) else it.uri.substringAfterLast('/').let(FileUris::decode) == "$written.md" }
            ?: throw DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, if (written == null) "$uri is not a use case of $project" else "$project has no use case $written.md")
        val stem = useCase.uri.substringAfterLast('/').let(FileUris::decode).removeSuffix(".md")
        suspend fun ofTour(folder: Place) = names(folder, folders = false).filter { TOUR_FILE.matchEntire(it)?.groupValues?.get(1) == stem }
        // The one of the last iteration, unless another one is asked for.
        val folders = if (written != null) listOf(Place.of(asked).parent) else iterations.map { it.child(TOUR) } + docs.child(TOUR)
        val folder = folders.firstOrNull { ofTour(it).isNotEmpty() } ?: folders.first()

        val sources = found.files.filter { it.source.kind in KINDS }.map { it.uri to it.source }
        suspend fun read(place: Place): Pair<String, SpecTourFile>? = text(place)?.let { uriOf(place) to SpecTourFile(place.path(docs).joinToString("/"), it) }
        val background = BACKGROUND.mapNotNull { read(docs.child(it)) } + found.files.filter { it.source.kind == SourceKind.ADR }.map { it.uri to SpecTourFile(it.source.path, it.source.content) } +
            contracts.mapNotNull { (folder, name) -> read(folder.child(name)) }
        val files = ofTour(folder).mapNotNull { read(folder.child(it)) }
        yieldToEventLoop()
        val input = SpecTourInput(useCase.source.path, sources.map { it.second }, background.map { it.second }, files.map { it.second }, found.base)
        val tour = tours.read(input)
        return buildJsonObject {
            put("project", project)
            put("folder", uriOf(folder))
            put("tour", Json.parseToJsonElement(tour.toJson()))
            put("sources", buildJsonArray {
                for ((path, uri) in sources.map { it.second.path to it.first } + (background + files).map { it.second.path to it.first }) add(buildJsonObject { put("path", path); put("uri", uri) })
            })
            if (withContext) tours.context(input).let { context -> put("context", buildJsonObject { put("text", context.text); put("version", context.version) }) }
        }.toString()
    }

    private companion object {
        const val DOCS = "docs"
        const val PROJECT = "project.md"
        const val ITERATIONS = "iterations"
        const val TOUR = "tour"
        val BACKGROUND = listOf("brief.md", "scope.md")
        val KINDS = setOf(SourceKind.USE_CASE, SourceKind.EVENT_MODEL, SourceKind.ZDL, SourceKind.ZFL)
        val TOUR_FILE = Regex("(.+)\\.(?:stakeholder|architect|doubts)\\.md")
        val tours = SpecTours()
    }
}
