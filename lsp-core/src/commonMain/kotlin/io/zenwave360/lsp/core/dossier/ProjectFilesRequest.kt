package io.zenwave360.lsp.core.dossier

import io.zenwave360.language.docs.ProjectMarkdown
import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.project.IterationNames
import io.zenwave360.language.eventmodeling.project.ProjectSpec
import io.zenwave360.language.eventmodeling.project.SpecFileKind
import io.zenwave360.lsp.core.config.ResourceReferenceResolver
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

/**
 * `zenwave/projectFiles` (spec:flows/project-spec#ps-r7): the files that the `spec` block of a `docs/project.md` names, each with its title
 * and its place. The iterations go with what is beside them and what is written there (spec:flows/project-spec#ps-r14, ps-r15), and the open
 * questions with what they stop (spec:flows/project-spec#ps-r18).
 */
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
        val iterations = mutableListOf<IterationFile>()
        for (entry in spec?.let { it.entries + it.defaults }.orEmpty()) for (file in entry.files) {
            val found = places.find(entry, file, known)
            if (found == null && !file.isDefault) missing += buildJsonObject {
                put("kind", file.kind.key)
                put("path", file.path)
                put("line", file.line)
                put("tried", buildJsonArray { entry.from.forEach { add(it) } })
            }
            for (uri in found?.uris.orEmpty()) {
                if (!seen.add(file.kind to FileUris.key(uri))) continue
                val path = pathOf(uri, root)
                val content = (read(uri) as? ClosedRead.Text)?.text
                if (file.kind == SpecFileKind.EVENT_MODELS && content != null && !eventModeling.isEventModel(uri, content)) {
                    problems += file.line to "$path is not an event model of a known format"
                    continue
                }
                file.names?.let { iterations += IterationFile(uri, path, content.orEmpty(), found?.from, it) }
                if (file.kind == SpecFileKind.ITERATIONS) continue
                files += buildJsonObject {
                    put("kind", file.kind.key)
                    put("path", path)
                    put("uri", uri)
                    put("title", content?.let { SpecTitles.of(file.kind, uri, it) } ?: SpecTitles.nameOf(uri))
                    found?.from?.let { put("from", it) }
                    if (file.kind == SpecFileKind.USE_CASES) content?.let(ProjectMarkdown::actorOf)?.let { put("actor", SpecTitles.plain(it)) }
                }
            }
        }
        val listed = seen.groupBy({ it.first }, { it.second })
        val useCases = listed[SpecFileKind.USE_CASES].orEmpty().toSet()
        val own = listed.values.flatten().toSet()
        val inFolder = iterations.groupingBy { it.folder }.eachCount()

        /** The file called [name] beside [iteration], with its text; null when it is not there. */
        suspend fun beside(iteration: IterationFile, name: String): Pair<String, String>? {
            val uri = if (iteration.uri.startsWith("http")) resolve(iteration.uri, encoded(name)).also(host::namedBySpec) else spellings.of(uriOf(iteration.folder.child(name)))
            return (read(uri) as? ClosedRead.Text)?.let { uri to it.text }
        }
        suspend fun useCasesIn(from: String, links: List<String>): List<String> =
            links.filter { !ResourceReferenceResolver.hasScheme(it) }.map { spellings.of(resolve(from, it)) }.distinctBy(FileUris::key).filter { FileUris.key(it) in useCases }
        /** The iterations that are not released, with the keys of their use cases. */
        val pending = mutableListOf<Pair<String, Set<String>>>()
        suspend fun answerOf(iteration: IterationFile): JsonObject {
            val isShared = inFolder.getValue(iteration.folder) > 1
            val contract = if (isShared) null else beside(iteration, iteration.names.contract)
            val report = if (isShared) null else beside(iteration, iteration.names.report)
            val named = own + listOfNotNull(contract, report).map { FileUris.key(it.first) }
            val others = if (isShared) emptyList() else places.markdownIn(iteration.folder, known).filter { FileUris.key(it) !in named }.sortedWith(compareBy(NaturalOrder) { it })
            val ownUseCases = useCasesIn(iteration.uri, ProjectMarkdown.linksOfIteration(iteration.text))
            if (report?.second?.let(ProjectMarkdown::releaseOf)?.date == null) pending += iteration.uri to ownUseCases.map(FileUris::key).toSet()
            return buildJsonObject {
                put("path", iteration.path)
                put("uri", iteration.uri)
                put("title", SpecTitles.heading(iteration.text) ?: SpecTitles.nameOf(iteration.uri))
                iteration.from?.let { put("from", it) }
                put("shared", isShared)
                put("useCases", buildJsonArray { ownUseCases.forEach { add(it) } })
                contract?.let { (uri, text) ->
                    put("contract", buildJsonObject { put("uri", uri); ProjectMarkdown.approvalOf(text)?.let { put("approved", it.date.orEmpty()) } })
                }
                report?.let { (uri, text) ->
                    put("report", buildJsonObject {
                        put("uri", uri)
                        ProjectMarkdown.resultOf(text)?.let { put("result", SpecTitles.plain(it)) }
                        ProjectMarkdown.releaseOf(text)?.let { put("released", if (it.isNo) "no" else it.date.orEmpty()) }
                    })
                }
                put("others", buildJsonArray {
                    for (uri in others) add(buildJsonObject { put("uri", uri); put("title", (read(uri) as? ClosedRead.Text)?.text?.let(SpecTitles::heading) ?: SpecTitles.nameOf(uri)) })
                })
            }
        }
        val iterationAnswers = iterations.sortedWith(compareByDescending(NaturalOrder) { it.path }).map { answerOf(it) }
        suspend fun questionOf(uri: String, text: String): JsonObject {
            val blocks = ProjectMarkdown.blocksOf(text)
            val own = blocks?.links.orEmpty().map { it to useCasesIn(uri, listOf(it)).firstOrNull() }
            val keys = own.mapNotNull { it.second }.map(FileUris::key)
            return buildJsonObject {
                put("path", pathOf(uri, root))
                put("uri", uri)
                put("title", SpecTitles.heading(text) ?: SpecTitles.nameOf(uri))
                put("all", blocks?.isAll == true)
                put("useCases", buildJsonArray { own.mapNotNull { it.second }.distinctBy(FileUris::key).forEach { add(it) } })
                put("tasks", buildJsonArray { blocks?.tasks.orEmpty().forEach { add(it) } })
                put("iterations", buildJsonArray { pending.filter { (_, has) -> blocks?.isAll == true || keys.any { it in has } }.forEach { add(it.first) } })
                // It is no error of the project: the question goes with the ones that stop something.
                when {
                    blocks == null || blocks.written.isEmpty() -> "It does not say what it blocks"
                    blocks.isWrong -> "What it blocks cannot be read: ${SpecTitles.plain(blocks.written)}"
                    else -> own.firstOrNull { it.second == null }?.let { "It blocks ${it.first}, which is no use case of the project" }
                }?.let { put("problem", it) }
            }
        }
        val questions = if (spec == null) emptyList() else places.markdownIn(root.child("docs").child("questions"), known).filter { QUESTION.containsMatchIn(SpecTitles.nameOf(it)) }
            .sortedWith(compareBy(NaturalOrder) { it }).mapNotNull { uri -> (read(uri) as? ClosedRead.Text)?.let { questionOf(uri, it.text) } }
        // Of the repository of project.md, also when the iterations are in another one.
        val boards = iterations.distinctBy { it.names.board }.mapNotNull { (_, _, _, _, names) ->
            if (names.isBoardAddress) names.board to names.board
            else spellings.of(uriOf(names.board.split('/').filter { it.isNotEmpty() && it != "." }.fold(root, Place::child))).takeIf { read(it) is ClosedRead.Text }?.let { names.board to it }
        }
        return buildJsonObject {
            put("hasSpec", spec != null)
            put("title", SpecTitles.heading(text))
            put("summary", SpecTitles.paragraph(text))
            put("files", buildJsonArray { files.forEach { add(it) } })
            put("iterations", buildJsonArray { iterationAnswers.forEach { add(it) } })
            put("boards", buildJsonArray { for ((path, uri) in boards) add(buildJsonObject { put("path", path); put("uri", uri) }) })
            put("questions", buildJsonArray { questions.forEach { add(it) } })
            put("missing", buildJsonArray { missing.forEach { add(it) } })
            put("problems", buildJsonArray { problems.sortedBy { it.first }.forEach { (line, message) -> add(buildJsonObject { put("line", JsonPrimitive(line)); put("message", message) }) } })
        }.toString()
    }

    private data class IterationFile(val uri: String, val path: String, val text: String, val from: String?, val names: IterationNames) {
        val folder: Place get() = Place.of(uri).parent
    }

    private fun pathOf(uri: String, root: Place): String = Place.of(uri).let { if (it.root == root.root) it.path(root).joinToString("/") else uri }

    private companion object {
        val eventModeling = EventModeling()
        val QUESTION = Regex("^Q-\\d+(?!\\d).*\\.md$", RegexOption.IGNORE_CASE)
    }
}

/** By name, with the numbers as numbers: `9-b` goes before `10-a` (spec:flows/project-spec#ps-r9). */
internal object NaturalOrder : Comparator<String> {
    private val PART = Regex("\\d+|\\D+")

    override fun compare(a: String, b: String): Int {
        val (one, other) = listOf(a, b).map { text -> PART.findAll(text).map { it.value }.toList() }
        for ((x, y) in one.zip(other)) {
            val order = if (x[0].isDigit() && y[0].isDigit()) x.trimStart('0').let { n -> y.trimStart('0').let { m -> compareValuesBy(n, m, { it.length }, { it }) } } else x.compareTo(y, ignoreCase = true)
            if (order != 0) return order
        }
        return if (one.size != other.size) one.size - other.size else a.compareTo(b)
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
        SpecFileKind.USE_CASES, SpecFileKind.EVENT_MODELS, SpecFileKind.ITERATIONS, SpecFileKind.GLOSSARY, SpecFileKind.ADRS -> if (uri.endsWith(".md", ignoreCase = true)) heading(text) else null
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

    fun plain(text: String) = text.replace(LINK) { it.groupValues[1] }.replace(MARKS, "").trim()
}
