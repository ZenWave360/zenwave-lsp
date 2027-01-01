package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.navigation.EventModelFile
import io.zenwave360.language.eventmodeling.navigation.NavigationMaps
import io.zenwave360.language.eventmodeling.navigation.NavigationProblem
import io.zenwave360.language.eventmodeling.navigation.NavigationReading
import io.zenwave360.language.eventmodeling.navigation.toJson
import io.zenwave360.language.eventmodeling.navigation.toMermaid
import io.zenwave360.lsp.core.dossier.DossierFiles
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.yieldToEventLoop
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.RequestParams
import io.zenwave360.lsp.core.visualization.RequestParams.boolean
import io.zenwave360.lsp.core.visualization.RequestParams.orNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put

/**
 * `zenwave/navigationMap` (spec:flows/navigation-map#nav-r13): finds and reads the files of the map of a folder. Everything in the map
 * is for [NavigationMaps] to say; the files in it are URIs, written as [FileUris.key] does.
 *
 * Of `docs/project.md` it is the map of the event models of the project, and with `only` it is the one of the file asked for alone
 * (spec:flows/navigation-map#nav-r22).
 */
internal class NavigationMapRequest(params: String) {
    val uri: String

    /** The files the client found, which go instead of listing the folders: a web client's server cannot list them. */
    val candidates: List<String>?
    private val only: Boolean

    init {
        val all = RequestParams.parse(params)
        uri = RequestParams.textDocumentUri(all)
        candidates = all["candidates"].orNull()?.let { RequestParams.strings(it, "candidates") }
        only = all.boolean(null, "only") ?: false
    }

    /** The JSON of the answer. A [DocumentRequestException] says why there is none: neither [uri] nor any other file of its folder has an event model. [watched] as in [EventModels.sources]. */
    suspend fun answer(eventModels: EventModels, host: EventModelHost, watched: Boolean): String {
        val asked = FileUris.key(uri)
        val open = host.openDocuments().associate { FileUris.key(it.ref.uri) to it.text }
        val own = open[asked]?.let { ClosedRead.Text(it) } ?: host.read(asked)
        val problems = mutableListOf<NavigationProblem>()
        val found = candidates?.map(FileUris::key) ?: listed(asked, host, problems)
        // By their path in lower case, as the library compares them: the editor may not write it as the disk does.
        val files = (listOf(asked) + (found + open.keys).filter { maps.isInMap(it, asked) }).associateBy { it.lowercase() }.values
        val models = files.mapNotNull { file ->
            val read = open[file]?.let { ClosedRead.Text(it) } ?: if (file.equals(asked, ignoreCase = true)) own else host.read(file)
            if (read is ClosedRead.Failed) problems += unreadable(file)
            // One that is gone since it was found is no problem.
            (read as? ClosedRead.Text)?.let { EventModelFile(file, it.text.removePrefix(BOM)) }
        }
        // The map is of the folder: it is there while one of its files has an event model.
        if (own !is ClosedRead.Failed && models.none { eventModels.isEventModel(it.path, it.text) }) {
            val others = "and no other file of its folder has an event model"
            throw if (own is ClosedRead.Missing) DocumentRequestException(DocumentFailureKind.DOCUMENT_NOT_FOUND, "$uri does not exist, $others")
            else DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, "$uri has no event model, $others")
        }
        val sources = eventModels.sources(uri, candidates, watched)
        problems += sources.problems + sources.unreadable.map(::unreadable)
        // The only thread of the JS server attends to others before the models are read.
        yieldToEventLoop()
        return written(maps.read(models, sources.zdls, sources.zfls, if (only) asked else null), problems)
    }

    /** The JSON of the answer for `project.md`, whose files are [found]. */
    suspend fun answer(found: DossierFiles): String {
        fun of(kind: SourceKind) = found.files.filter { it.source.kind == kind }.map { FileUris.key(it.uri) to it.source.content }
        val models = of(SourceKind.EVENT_MODEL).map { (path, text) -> EventModelFile(path, text) }
        if (models.isEmpty()) {
            val why = found.problems.firstOrNull()?.let { ": ${it.message}" }.orEmpty()
            throw DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, "$uri names no event model$why")
        }
        yieldToEventLoop()
        val zdls = of(SourceKind.ZDL).map { (path, text) -> ZdlFile(path, text, isOfProject = path in found.own) }
        val zfls = of(SourceKind.ZFL).map { (path, text) -> ZflFile(path, text) }
        val uris = found.files.associate { it.source.path to FileUris.key(it.uri) }
        // What a dossier says of the rest of its files is not of the map.
        val problems = found.problems.filter { it.kind == DossierProblemKind.SOURCE || it.kind == DossierProblemKind.UNREADABLE }
            .map { NavigationProblem(uris[it.source] ?: FileUris.key(uri), it.message) }
        return written(maps.read(models, zdls, zfls), problems)
    }

    private fun written(reading: NavigationReading, problems: List<NavigationProblem>): String {
        val all = buildJsonArray {
            (problems + reading.problems).sortedBy { it.file }.forEach {
                addJsonObject {
                    put("file", it.file)
                    put("message", it.message)
                }
            }
        }
        return """{"graph":${reading.graph.toJson()},"mermaid":${JsonPrimitive(reading.graph.toMermaid())},"problems":$all}"""
    }

    /** What is directly in the folder of [model]. */
    private suspend fun listed(model: String, host: EventModelHost, problems: MutableList<NavigationProblem>): List<String> {
        if ('/' !in model) return emptyList()
        val folder = model.substringBeforeLast('/')
        val entries = if (folder.startsWith("file:")) host.directories.entries(LoaderDocumentReader.loaderLocation("$folder/")) else null
        if (entries == null) problems += NavigationProblem(folder, "The folder cannot be listed, so the map has only the event models that are open")
        return entries.orEmpty().filterNot { it.isDirectory }.map { "$folder/${FileUris.encodeSegment(it.name)}" }
    }

    private fun unreadable(file: String) = NavigationProblem(file, "The file is not open and cannot be read")

    private companion object {
        const val BOM = "\uFEFF"
        val maps = NavigationMaps()
    }
}
