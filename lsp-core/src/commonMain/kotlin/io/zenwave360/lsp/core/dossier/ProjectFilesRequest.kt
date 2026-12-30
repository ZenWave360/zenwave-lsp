package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.project.ProjectSpec
import io.zenwave360.language.eventmodeling.project.SpecFileKind
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.yieldToEventLoop
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.visualization.RequestParams
import io.zenwave360.lsp.core.visualization.RequestParams.orNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** `zenwave/projectFiles` (spec:flows/project-spec#ps-r7): the files that the `spec` block of a `docs/project.md` names, each with its title and its place. */
internal class ProjectFilesRequest(params: String) {
    val uri: String

    /** The files the client found, for a server that cannot list the folders, as on the web. */
    private val candidates: List<String>

    init {
        val all = RequestParams.parse(params)
        uri = RequestParams.textDocumentUri(all)
        candidates = all["candidates"].orNull()?.let { RequestParams.strings(it, "candidates") }.orEmpty()
    }

    suspend fun answer(host: DossierHost, spellings: FileSpellings): String {
        val project = spellings.of(uri)
        val texts = mutableMapOf<String, ClosedRead>()
        val openAs = host.openDocuments().associateBy { spellings.of(it) }
        suspend fun read(uri: String): ClosedRead = texts.getOrPut(uri) {
            yieldToEventLoop()
            host.read(openAs[uri] ?: uri).let { if (it is ClosedRead.Text) ClosedRead.Text(it.text.removePrefix(DossierFinder.BOM)) else it }
        }
        val text = when (val own = read(project)) {
            is ClosedRead.Text -> own.text
            ClosedRead.Missing -> throw DocumentRequestException(DocumentFailureKind.DOCUMENT_NOT_FOUND, "$uri does not exist")
            ClosedRead.Failed -> throw DocumentRequestException(DocumentFailureKind.DOCUMENT_UNREADABLE, "$uri cannot be read")
        }
        val spec = ProjectSpec.read(text)
        val files = mutableListOf<JsonObject>()
        val missing = mutableListOf<JsonObject>()
        val problems = spec?.problems.orEmpty().map { it.line to it.message }.toMutableList()
        val root = repositoryOf(project)
        val known = (candidates + openAs.keys).map { spellings.of(it) }.distinctBy(FileUris::key)
        val places = SpecPlaces(project, host, spellings, ::read, ::yieldToEventLoop)
        val seen = mutableSetOf<Pair<SpecFileKind, String>>()
        for (entry in spec?.entries.orEmpty()) for (file in entry.files) {
            val found = places.find(entry, file, known)
            if (found == null) missing += buildJsonObject {
                put("kind", file.kind.key)
                put("path", file.path)
                put("line", file.line)
                put("tried", buildJsonArray { entry.from.forEach { add(it) } })
            }
            for (uri in found?.uris.orEmpty()) {
                if (!seen.add(file.kind to FileUris.key(uri))) continue
                val place = Place.of(uri)
                val path = if (place.root == root.root) place.path(root).joinToString("/") else uri
                val content = (read(uri) as? ClosedRead.Text)?.text
                if (file.kind == SpecFileKind.EVENT_MODELS && content != null && !eventModeling.isEventModel(uri, content)) {
                    problems += file.line to "$path is not an event model of a known format"
                    continue
                }
                files += buildJsonObject {
                    put("kind", file.kind.key)
                    put("path", path)
                    put("uri", uri)
                    put("title", content?.let { SpecTitles.of(file.kind, uri, it) } ?: SpecTitles.nameOf(uri))
                    found?.from?.let { put("from", it) }
                }
            }
        }
        return buildJsonObject {
            put("hasSpec", spec != null)
            put("title", SpecTitles.heading(text))
            put("summary", SpecTitles.paragraph(text))
            put("files", buildJsonArray { files.forEach { add(it) } })
            put("missing", buildJsonArray { missing.forEach { add(it) } })
            put("problems", buildJsonArray { problems.sortedBy { it.first }.forEach { (line, message) -> add(buildJsonObject { put("line", JsonPrimitive(line)); put("message", message) }) } })
        }.toString()
    }

    private companion object {
        val eventModeling = EventModeling()
    }
}

/** What a file of a spec calls itself, read from its text so that one with errors has its title too. */
internal object SpecTitles {
    private val FRONT_MATTER = Regex("^---[ \\t]*\\r?\\n[\\s\\S]*?\\r?\\n---[ \\t]*(?:\\r?\\n|$)")
    private val LINK = Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)")
    private val MARKS = Regex("[*`]|(?<![A-Za-z0-9])_|_(?![A-Za-z0-9])")
    private val CONFIG = Regex("(?:^|\\n)\\s*config\\s*\\{([^}]*)")
    private val ZDL_TITLE = Regex("(?:^|\\n|\\{)\\s*title\\s+(?:\"([^\"\\n]*)\"|'([^'\\n]*)')")
    private val FLOW = Regex("(?:^|\\n)[ \\t]*flow[ \\t]+([A-Za-z_][A-Za-z0-9_]*)")
    private val YAML_INFO = Regex("(?:^|\\n)info:[^\\n]*((?:\\n(?:[ \\t][^\\n]*|\\r?))*)")
    private val YAML_TITLE = Regex("\\n[ \\t]+title:[ \\t]*([^\\n]+)")
    private val JSON_TITLE = Regex("\"info\"\\s*:\\s*\\{[^{}]*?\"title\"\\s*:\\s*\"([^\"]*)\"")

    fun of(kind: SpecFileKind, uri: String, text: String): String? = when (kind) {
        SpecFileKind.USE_CASES, SpecFileKind.EVENT_MODELS -> if (uri.endsWith(".md", ignoreCase = true)) heading(text) else null
        SpecFileKind.ZDL -> ("{" + CONFIG.find("\n" + text)?.groupValues?.get(1).orEmpty()).let(ZDL_TITLE::find)?.let { it.groupValues[1] + it.groupValues[2] }
        SpecFileKind.ZFL -> FLOW.findAll(text).map { it.groupValues[1] }.distinct().joinToString(", ")
        SpecFileKind.OPENAPI, SpecFileKind.ASYNCAPI -> JSON_TITLE.find(text)?.groupValues?.get(1)
            ?: YAML_INFO.find(text)?.groupValues?.get(1)?.let(YAML_TITLE::find)?.groupValues?.get(1)?.substringBefore(" #")?.trim()?.trim('"', '\'')
    }?.trim()?.ifEmpty { null }

    fun nameOf(uri: String): String = FileUris.decode(uri.substringBefore('#').substringBefore('?').substringAfterLast('/'))

    /** The first heading of a Markdown document. */
    fun heading(text: String): String? = body(text).firstOrNull { it.startsWith("# ") }?.drop(2)?.trimEnd(' ', '#')?.let(::plain)?.ifEmpty { null }

    /** The first paragraph after the first heading: no list, table, code or quote. */
    fun paragraph(text: String): String? = body(text).dropWhile { !it.startsWith("# ") }.drop(1).dropWhile { it.isBlank() }
        .takeWhile { it.isNotBlank() }.takeIf { lines -> lines.isNotEmpty() && lines.first().trimStart().let { first -> first[0] !in "#|>`-+<" && !first.startsWith("* ") } }?.joinToString(" ") { it.trim() }?.let(::plain)?.ifEmpty { null }

    private fun body(text: String) = text.replace(FRONT_MATTER, "").lines()

    private fun plain(text: String) = text.replace(LINK) { it.groupValues[1] }.replace(MARKS, "").trim()
}
