package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.navigation.DestinationConflict
import io.zenwave360.language.eventmodeling.navigation.EventModelFile
import io.zenwave360.language.eventmodeling.navigation.NavigationMaps
import io.zenwave360.language.eventmodeling.navigation.NavigationPlace
import io.zenwave360.language.eventmodeling.navigation.NavigationProblem
import io.zenwave360.language.eventmodeling.navigation.NavigationResultKind
import io.zenwave360.language.eventmodeling.project.SpecFileKind
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.lsp.core.contracts.CodeAction
import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentEdit
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.contracts.RelatedInformation
import io.zenwave360.lsp.core.dossier.DossierHost
import io.zenwave360.lsp.core.index.BackgroundIndexSettings
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.index.WorkspaceFileRules
import io.zenwave360.lsp.core.index.WorkspaceScanner
import io.zenwave360.lsp.core.index.yieldToEventLoop
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.platform.PlatformReadWriteLock
import io.zenwave360.lsp.core.rules.codePointsToUtf16
import kotlin.concurrent.Volatile
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the event models ask of the language server. */
internal interface EventModelHost {
    val directories: WorkspaceDirectories

    /** For the files of a project, which may be anywhere. */
    val files: DossierHost

    fun workspaceFolders(): List<String>

    fun openDocuments(): List<DocumentSnapshot>

    /** The text of a file that is not open, or why there is none. */
    suspend fun read(uri: String): ClosedRead

    fun log(message: String)
}

/**
 * The ZDLs and ZFLs to check an event model against. Unless they are [complete], there may be others that the server cannot find.
 * [unreadable] are the ones that are there and could not be read, and [problems] what is wrong in the `spec` block that names them.
 */
internal class EventModelSources(val zdls: List<ZdlFile>, val zfls: List<ZflFile>, val complete: Boolean, val unreadable: List<String>, val problems: List<NavigationProblem> = emptyList())

/** A command of an open ZDL that goes to another screen than an event model, and the quick fix that corrects it when there is one. */
internal class ConflictFinding(val diagnostic: Diagnostic, val fix: CodeAction?)

/**
 * The diagnostics of event models (spec:flows/event-modeling#em-r12), and what they say of a ZDL (spec:flows/navigation-map#nav-r17).
 * What is an event model and what is wrong is for [EventModeling] and [NavigationMaps] to say; this finds the files, each one with the
 * others it is checked against, and turns the findings into diagnostics. The files are looked for at the first check, so a server
 * without event models or ZDLs does nothing, and kept until the last one is closed.
 */
internal class EventModels(
    private val host: EventModelHost,
    private val settings: BackgroundIndexSettings,
    /** How many folders are looked at for a model outside the workspace. */
    private val maxFoldersOutside: Int = 2000,
) {
    private val eventModeling = EventModeling()
    private val maps = NavigationMaps(eventModeling)

    /** The folders outside the workspace that were said to be too large. */
    private val tooLarge = mutableSetOf<String>()
    private val tooLargeLock = PlatformReadWriteLock()

    @Volatile
    private var kept = Kept()

    @Volatile
    private var slice = 0.0

    /** Listing and reading may take seconds the first time, and the JS server has one thread: others have their turn between two files. */
    private suspend fun giveWay() {
        if (settings.clock() - slice < settings.sliceMillis) return
        settings.yielder()
        slice = settings.clock()
    }

    /** Whether a document with this address may be an event model: it is then nothing else for this server. */
    fun mayBe(uri: String): Boolean = eventModeling.isEventModel(uri)

    fun isEventModel(uri: String, text: String): Boolean = eventModeling.isEventModel(uri, text)

    /** Whether an event model is checked against files with this name. */
    fun reads(uri: String): Boolean = WorkspaceFileRules.hasSupportedExtension(uri, EXTENSIONS)

    /** Each file was created or changed on disk, or when it is false deleted. A `git checkout` gives thousands of them. */
    fun changedOnDisk(changes: Map<String, Boolean>) {
        kept.changedOnDisk(changes.filterKeys { reads(it) || mayBe(it) }.mapKeys { FileUris.key(it.key) })
    }

    /** An editor closed [uri]: the file on disk may say something else, and it may be a new one that nobody told of. */
    fun closed(uri: String) {
        if (uri.startsWith("file:")) changedOnDisk(mapOf(uri to true))
    }

    /** Whether [uri] was an event model the last time that a ZDL was checked. */
    fun wasEventModel(uri: String): Boolean = kept.models.known(FileUris.key(uri))?.isEventModel == true

    /** No event model or ZDL is open: nothing is kept. A check under way ends with what it had. */
    fun clear() {
        kept = Kept()
    }

    /**
     * Those of the `spec` block of its project (spec:flows/project-spec#ps-r5). Without one, those of the open documents and, for the
     * rest, of the files on disk, or of [candidates], the files that the client found instead.
     * Unless they are [watched], nobody tells what changes on disk, so they are read now and not kept.
     */
    suspend fun sources(uri: String, candidates: List<String>? = null, watched: Boolean = true): EventModelSources = sources(if (watched) kept else Kept(), uri, candidates, null)

    /** [checked] goes as it is, though the editor may have another text by now. */

    private suspend fun sources(now: Kept, uri: String, candidates: List<String>?, checked: DocumentSnapshot?): EventModelSources {
        val model = FileUris.key(uri)
        ofProject(now, model, candidates, checked)?.let { return it }
        val onDisk = if (candidates == null) now.files(model) else found(candidates, model)
        val open = (host.openDocuments() + listOfNotNull(checked)).filter { reads(it.ref.uri) }.associateBy { FileUris.key(it.ref.uri) }.filterKeys { path ->
            // An open file of another project is not one that this model could be checked against if it were closed.
            (!model.startsWith("file:") || path.startsWith("untitled:") || onDisk.hasRootOf(path)) && eventModeling.isOffered(path, model)
        }
        // By their path in lower case, as the library compares them: the editor may not write it as the disk does.
        val files = (onDisk.files.filter(::reads) + open.keys).associateBy { it.lowercase() }.values
        val unreadable = mutableListOf<String>()
        suspend fun <T : Any> of(sources: Sources<T>) = files.filter { it.endsWith(sources.extension, ignoreCase = true) }.mapNotNull { path ->
            open[path]?.let { sources.of(path, it.text) } ?: sources.read(path, unreadable)
        }
        return EventModelSources(of(now.zdls), of(now.zfls), onDisk.complete, unreadable)
    }

    private suspend fun ofProject(now: Kept, model: String, candidates: List<String>?, checked: DocumentSnapshot?): EventModelSources? {
        val open = texts(checked)
        val project = unlessKnownWithout(now, model, candidates, open) { finder(now, candidates, open).of(model, SpecFileKind.EVENT_MODELS) } ?: return null
        val unreadable = mutableListOf<String>()
        suspend fun <T : Any> of(sources: Sources<T>, paths: List<String>): List<T> {
            sources.outdated(paths.filterNot(::isWatched))
            return paths.mapNotNull { path -> open[path.lowercase()]?.let { sources.of(path, it) } ?: sources.read(path, unreadable) }
        }
        return EventModelSources(of(now.ownZdls, project.own) + of(now.zdls, project.others), of(now.zfls, project.zfls), project.complete, unreadable, project.problems)
    }

    /** The text of the open documents, by their key in lower case. */
    private fun texts(checked: DocumentSnapshot? = null): Map<String, String> =
        (host.openDocuments() + listOfNotNull(checked)).associate { FileUris.key(it.ref.uri).lowercase() to it.text }

    private fun finder(now: Kept, candidates: List<String>?, open: Map<String, String>) =
        ProjectSourcesFinder(host.files, host.workspaceFolders(), candidates, { open[FileUris.key(it).lowercase()]?.let(ClosedRead::Text) ?: now.readAnywhere(it) }, now::zdlsOf, ::giveWay)

    /** Nobody tells what changes on disk out of the workspace folders. */
    private fun isWatched(path: String) =
        !path.startsWith("file:") || host.workspaceFolders().any { WorkspaceFileRules.relativePath(FileUris.key(it).lowercase(), path.lowercase()) != null }

    /**
     * What [find] gives of the project of [file]. When there was none it is not looked for at each key: until somebody tells of a new
     * one or, where nobody does, for a while.
     */
    private suspend fun <T : Any> unlessKnownWithout(now: Kept, file: String, candidates: List<String>?, open: Map<String, String>, find: suspend () -> T?): T? {
        // The one that is open may not be on disk.
        val isKept = candidates == null && file.startsWith("file:") && open.keys.none(ProjectSourcesFinder::isProject)
        if (isKept && now.isWithoutProject(file, isWatched(file))) return null
        return find() ?: null.also { if (isKept) now.withoutProject(file) }
    }

    /**
     * The ZDLs of the project of the ZFL [zfl] that go instead of those of [used], which are other copies of the same module
     * (spec:flows/project-spec#ps-r5): by the address of each one of [used], the address and the text of the one of the project. Null
     * when the ZFL is of no project.
     */
    suspend fun zdlsInstead(zfl: String, used: Map<String, String>): Map<String, Pair<String, String>>? {
        val now = kept
        val open = texts()
        val file = FileUris.key(zfl)
        val project = unlessKnownWithout(now, file, null, open) { finder(now, null, open).of(file, SpecFileKind.ZFL) } ?: return null
        val named = project.own.map { it.lowercase() }.toSet()
        val others = used.filterKeys { FileUris.key(it).lowercase() !in named }.mapNotNull { (uri, text) -> ZdlParser().readId(text)?.let { uri to it } }
        if (others.isEmpty()) return emptyMap()
        val own = project.own.mapNotNull { uri -> (open[uri.lowercase()] ?: (now.readAnywhere(uri) as? ClosedRead.Text)?.text)?.let { text -> ZdlParser().readId(text)?.let { it to (uri to text) } } }
            // Two of the project with the same one: which is meant is not known.
            .groupBy({ it.first }) { it.second }.mapNotNull { (id, copies) -> copies.singleOrNull()?.let { id to it } }.toMap()
        return others.mapNotNull { (uri, id) -> own[id]?.let { uri to it } }.toMap()
    }

    /** What is wrong in the `spec` block of an open `project.md` (spec:flows/project-spec#ps-r3), at what is written there. */
    suspend fun projectDiagnostics(snapshot: DocumentSnapshot): List<Diagnostic> {
        val lines = snapshot.text.lines()
        return finder(kept, null, texts()).problems(snapshot.ref.uri, snapshot.text, eventModeling::isEventModel).map { finding ->
            val written = lines.getOrNull(finding.line - 1).orEmpty()
            val at = finding.path?.let { path -> written.indexOf(path).takeIf { it >= 0 } }
            val from = at ?: written.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
            Diagnostic(
                uri = snapshot.ref.uri,
                range = Range(Position(finding.line - 1, from), Position(finding.line - 1, if (at == null) written.trimEnd().length else at + finding.path.length)),
                severity = DiagnosticSeverity.ERROR,
                message = finding.message,
                code = finding.code,
                source = "zenwave",
                data = mapOf("language" to "project"),
            )
        }
    }

    private fun found(candidates: List<String>, model: String) = Found(
        host.workspaceFolders() + model.substringBeforeLast('/'),
        candidates.filter(::reads).map(FileUris::key).filterTo(mutableSetOf()) { eventModeling.isOffered(it, model) },
        complete = false,
    )

    /** What is not known gives no finding (spec:flows/event-modeling#em-r8): a file that the server cannot find is not a missing one. */
    fun diagnostics(snapshot: DocumentSnapshot, sources: EventModelSources): List<Diagnostic> {
        val findings = eventModeling.check(FileUris.key(snapshot.ref.uri), snapshot.text, sources.zdls, sources.zfls).findings
            .filter { sources.complete || it.ruleId !in OF_ALL_FILES }
        val lines = snapshot.text.lines()
        return findings.map { diagnostic(snapshot.ref.uri, lines, it) }
    }

    private fun diagnostic(uri: String, lines: List<String>, finding: EventModelFinding) = Diagnostic(
        uri = uri,
        range = range(lines, finding.sourceRef.line, finding.sourceRef.column, finding.sourceRef.line, finding.endColumn),
        severity = severity(finding.severity),
        message = finding.message,
        code = finding.ruleId,
        source = "zenwave",
        data = mapOf("language" to "eventmodel", "format" to finding.format),
    )

    private fun severity(severity: Severity) = when (severity) {
        Severity.ERROR -> DiagnosticSeverity.ERROR
        Severity.WARNING -> DiagnosticSeverity.WARNING
        Severity.INFO -> DiagnosticSeverity.INFO
    }

    /** The library counts lines and characters from 1, and the editor lines and UTF-16 units from 0. */
    private fun range(lines: List<String>, line: Int, column: Int, endLine: Int, endColumn: Int): Range {
        fun position(line: Int, column: Int) = Position(line - 1, codePointsToUtf16(lines.getOrNull(line - 1).orEmpty(), column - 1))
        return Range(position(line, column), position(endLine, endColumn))
    }

    /**
     * What the event models of each folder that uses the open ZDL [zdl] say of it (spec:flows/navigation-map#nav-r17). None when
     * some files cannot be found, as one of them could change where a command leads; for the same reason a folder with an event model
     * that cannot be read says nothing. Null when it is not [wanted] any more. What did not change since the last check is not worked out again.
     */
    suspend fun conflicts(zdl: DocumentSnapshot, wanted: () -> Boolean): List<ConflictFinding>? {
        val now = kept
        val path = FileUris.key(zdl.ref.uri)
        return now.comparing.withLock {
            if (!wanted()) return null
            val onDisk = now.files(path)
            if (!onDisk.complete) return emptyList()
            val open = host.openDocuments().filter { mayBe(it.ref.uri) }.associateBy { FileUris.key(it.ref.uri) }
                .filterKeys { onDisk.hasRootOf(it) && eventModeling.isOffered(it, path) }
            val unreadable = mutableListOf<String>()
            val inEditor = texts(zdl)
            // Those of the project may be in a repository that is not open.
            val ofProject = unlessKnownWithout(now, path, null, inEditor) { finder(now, null, inEditor).eventModelsOf(path).ifEmpty { null } }.orEmpty()
            now.models.outdated(ofProject.filterNot(::isWatched))
            val folders = (onDisk.files.filter(::mayBe) + open.keys + ofProject).associateBy { it.lowercase() }.values
                .mapNotNull { file ->
                    if (!wanted()) return null
                    open[file]?.let { now.models.of(file, it.text) } ?: now.models.read(file, unreadable)
                }
                .filter { it.isEventModel }.map { it.file }.groupBy { folder(it.path) } - unreadable.map(::folder).toSet()
            val compared = folders.mapNotNull { (folder, models) ->
                if (!wanted()) return null
                val sources = sources(now, models.first().path, null, zdl)
                if (!sources.complete || sources.zdls.none { it.path.equals(path, ignoreCase = true) }) return@mapNotNull null
                now.compared(folder, models, sources)
            }
            val said = said(compared.flatMap { of -> of.conflicts.filter { it.place.file.equals(path, ignoreCase = true) }.map { of to it } }, compared, zdl.text.lines(), wanted) ?: return null
            val texts = folders.values.flatten().associate { it.path to it.text.lines() }
            val uris = open.entries.associate { (key, document) -> key.lowercase() to document.ref.uri }
            said.map { conflict ->
                finding(zdl, conflict, conflict.eventModels.map { place ->
                    RelatedInformation(uris[place.file.lowercase()] ?: place.file, range(texts[place.file].orEmpty(), place.line, place.column, place.line, place.endColumn), "The command in the event model")
                })
            }
        }
    }

    /**
     * [conflicts], what each folder says of the ZDL with these [lines], as one. When several say the same of a command, as the copies in
     * another format do, it is said once. A fix that another folder does not agree with is not one: the library says why, as it does for
     * the event models of one folder. Null when it is not [wanted] any more.
     */
    private suspend fun said(conflicts: List<Pair<Compared, DestinationConflict>>, compared: List<Compared>, lines: List<String>, wanted: () -> Boolean): List<DestinationConflict>? {
        val groups = conflicts.groupBy({ (_, conflict) -> conflict.place to (conflict.fix?.edits ?: conflict.message) }) { it }.values
        val folders = mutableSetOf<Compared>()
        val disputed = mutableSetOf<NavigationPlace>()
        for (same in groups) {
            val place = same.first().second.place
            if (same.first().second.fix == null) continue
            val agreeing = same.map { it.first }.toSet()
            val name = range(lines, place.line, place.column, place.line, place.endColumn).let { lines[it.start.line].substring(it.start.character, it.end.character) }
            val others = (compared - agreeing).filter { other ->
                conflicts.any { (of, conflict) -> of === other && conflict.place == place } || other.models.any { name in it.text } && other.leadsSomewhere(place)
            }
            if (others.isEmpty()) continue
            disputed += place
            folders += agreeing + others
        }
        val merged = groups.map { same -> same.first().second.copy(eventModels = same.flatMap { it.second.eventModels }.distinct()) }
        if (disputed.isEmpty()) return merged
        giveWay()
        if (!wanted()) return null
        val sources = folders.first().sources
        val together = maps.destinationConflicts(folders.flatMap { it.models }, sources.zdls, sources.zfls).filter { it.place in disputed }
        val settled = together.map { it.place }.toSet()
        // The same screen may have other views in each folder, and together they are no conflict.
        return merged.filter { it.place !in settled }
            .map { if (it.place in disputed && it.fix != null) it.copy(fix = null, message = "${it.message} There is no quick fix, as the event models of another folder do not agree.") else it } + together
    }

    private fun folder(path: String) = path.substringBeforeLast('/').lowercase()

    private fun finding(zdl: DocumentSnapshot, conflict: DestinationConflict, related: List<RelatedInformation>): ConflictFinding {
        val uri = zdl.ref.uri
        val lines = zdl.text.lines()
        val place = conflict.place
        val diagnostic = Diagnostic(
            uri = uri,
            range = range(lines, place.line, place.column, place.line, place.endColumn),
            severity = severity(conflict.severity),
            message = conflict.message,
            code = conflict.ruleId,
            source = "zenwave",
            data = mapOf("language" to "zdl"),
            relatedInformation = related,
        )
        // An editor ends a line at a lone CR and the library does not: the edits would go to another line.
        val isSameForBoth = !LONE_CR.containsMatchIn(zdl.text)
        // The event model may be the one to change, so it is not the preferred action, which an editor applies without asking.
        val fix = conflict.fix?.takeIf { it.file == place.file && isSameForBoth }?.let { fix ->
            CodeAction(fix.title, "quickfix", fix.edits.map { DocumentEdit(uri, range(lines, it.line, it.column, it.endLine, it.endColumn), it.newText) }, listOf(diagnostic), isPreferred = false)
        }
        return ConflictFinding(diagnostic, fix)
    }

    /** What may be an event model by its name, and whether it is. */
    private class ModelText(val file: EventModelFile, val isEventModel: Boolean)

    /** What a folder of event models said, and of which files. */
    private inner class Compared(val models: List<EventModelFile>, val sources: EventModelSources, val conflicts: List<DestinationConflict>) {
        private val actions by lazy { maps.read(models, sources.zdls, sources.zfls).graph.actions }

        /** Whether an event model has the command at [place] of a ZDL, and a screen after it. */
        fun leadsSomewhere(place: NavigationPlace) = actions.any { action -> action.zdl == place && action.results.any { it.kind == NavigationResultKind.EVENT && it.to != null } }

        fun isOf(models: List<EventModelFile>, sources: EventModelSources) =
            areSame(this.models, models) && areSame(this.sources.zdls, sources.zdls) && areSame(this.sources.zfls, sources.zfls)

        /** A file is another object when its text changes. */
        private fun areSame(a: List<Any>, b: List<Any>) = a.size == b.size && a.indices.all { a[it] === b[it] }
    }

    /** The files found and read while an event model or a ZDL is open. */
    private inner class Kept {
        val zdls = Sources(".zdl", ::readAnywhere) { path, text -> ZdlFile(path, text) }

        /** The ones that a project names, which go before the others with their `id`. */
        val ownZdls = Sources(".zdl", ::readAnywhere) { path, text -> ZdlFile(path, text, isOfProject = true) }
        val zfls = Sources(".zfl", ::readAnywhere) { path, text -> ZflFile(path, text) }
        val models = Sources("", ::readAnywhere, keepsText = { it.isEventModel }) { path, text ->
            val isEventModel = eventModeling.isEventModel(path, text)
            ModelText(EventModelFile(path, if (isEventModel) text.removePrefix("\uFEFF") else ""), isEventModel)
        }

        /** Several ZDLs are checked at the same time: the first one reads the files and the others use them. */
        val comparing = Mutex()

        /** By the folder of the event models. Only while [comparing]. */
        private val compared = mutableMapOf<String, Compared>()
        private val lock = PlatformReadWriteLock()
        private val scanning = Mutex()

        /** What is on disk for the files of a folder, which are offered the same ones; those of the workspace share theirs. */
        private val found = mutableMapOf<String, Found>()

        /** What was created and deleted on disk since, which may be while a folder was being listed. */
        private val changes = mutableMapOf<String, Boolean>()
        private var used = false

        /** [changes], and what [files] gave with them, by the folder that [listing] says. */
        private val current = mutableMapOf<String, Found>()

        /** What the addresses that a project names gave: they are not asked at each key. One that failed is asked again when something changes. */
        private val fetched = mutableMapOf<String, ClosedRead>()

        /** By the ZFL, the text that its `@zdl` were read from. */
        private val named = mutableMapOf<String, Pair<String, List<List<String>>>>()

        /** The files that are of no project with a block, and when that was seen. */
        private val alone = mutableMapOf<String, Double>()

        fun isWithoutProject(file: String, isWatched: Boolean): Boolean = lock.read { alone[file]?.let { isWatched || settings.clock() - it < UNWATCHED_MILLIS } ?: false }

        fun withoutProject(file: String) {
            lock.write { alone[file] = settings.clock() }
        }

        suspend fun readAnywhere(uri: String): ClosedRead {
            if (uri.startsWith("file:")) return host.read(uri)
            return lock.read { fetched[uri] } ?: host.files.read(uri).also { lock.write { fetched[uri] = it } }
        }

        fun zdlsOf(uri: String, text: String): List<List<String>> {
            lock.read { named[uri] }?.let { (before, zdls) -> if (before == text) return zdls }
            return host.files.zdlAlternatives(uri, text).also { lock.write { named[uri] = text to it } }
        }

        fun changedOnDisk(paths: Map<String, Boolean>) {
            lock.write {
                if (used) changes += paths
                current.clear()
                if (paths.keys.any(ProjectSourcesFinder::isProject)) alone.clear()
                fetched.filterValues { it !is ClosedRead.Text }.keys.toList().forEach(fetched::remove)
            }
            listOf(zdls, ownZdls, zfls, models).forEach { it.outdated(paths.keys) }
        }

        /** The JS server has one thread, which attends to others between two folders. */
        suspend fun compared(folder: String, models: List<EventModelFile>, sources: EventModelSources): Compared {
            compared[folder]?.takeIf { it.isOf(models, sources) }?.let { return it }
            yieldToEventLoop()
            return Compared(models, sources, maps.destinationConflicts(models, sources.zdls, sources.zfls)).also { compared[folder] = it }
        }

        /** What is offered to a file depends on its folder only when it is in a hidden or generated one, or outside the workspace. */
        private fun listing(folder: String): String {
            val folders = host.workspaceFolders().filter { it.startsWith("file:") }
            val shared = folders.any { WorkspaceFileRules.relativePath(it, "$folder/a") != null } && folders.all { eventModeling.isOffered(folder, "$it/a") }
            return if (shared) "" else folder
        }

        suspend fun files(model: String): Found {
            val folder = listing(model.substringBeforeLast('/'))
            val listed = scanning.withLock {
                lock.write {
                    used = true
                    found[folder]
                } ?: list(model).also { lock.write { found[folder] = it } }
            }
            return lock.write {
                current.getOrPut(folder) {
                    val (added, removed) = changes.keys.partition { changes[it] == true }
                    val new = added.filter { it !in listed.files && listed.hasRootOf(it) && eventModeling.isOffered(it, model) }
                    Found(listed.roots, listed.files + new - removed.toSet(), listed.complete)
                }
            }
        }

        private suspend fun list(model: String): Found {
            val (folders, others) = host.workspaceFolders().partition { it.startsWith("file:") }
            val outside = model.startsWith("file:") && folders.none { WorkspaceFileRules.relativePath(it, model) != null }
            val project = if (outside) projectOf(model.substringBeforeLast('/')) else null
            val scans = folders.map { scan(it, model, Int.MAX_VALUE) } + listOfNotNull(project?.let { scan(it, model, maxFoldersOutside) })
            // Only local folders can be listed: neither those of a virtual file system nor the one of a model in it.
            val local = others.isEmpty() && (model.startsWith("file:") || model.startsWith("untitled:"))
            return Found(folders + listOfNotNull(project), scans.flatMapTo(mutableSetOf()) { it.files }, local && scans.isNotEmpty() && scans.all { it.complete })
        }

        private suspend fun scan(folder: String, model: String, most: Int): Found {
            val scanner = WorkspaceScanner(host.directories, EXTENSIONS, { _, uri -> !eventModeling.isOffered(uri, model) }, most) { reads(it) || mayBe(it) }
            val files = scanner.scan(folder) { giveWay() }.mapTo(mutableSetOf()) { FileUris.key(it) }
            if (scanner.stopped && tooLargeLock.write { tooLarge.add(folder) }) {
                host.log("Only the first $most folders of $folder were searched for the ZDLs and ZFLs of the event models in it, which are outside the workspace folders")
            }
            return Found(listOf(folder), files, complete = !scanner.stopped && !scanner.unlisted)
        }

        /** Nobody said which folder a file outside the workspace belongs to: the repository it is in, or else its own [folder]. */
        private suspend fun projectOf(folder: String): String {
            var above = folder
            while (above.removePrefix("file:///").isNotEmpty() && above.startsWith("file:///")) {
                if (host.directories.entries(LoaderDocumentReader.loaderLocation(above))?.any { it.name == ".git" } == true) return above
                above = above.substringBeforeLast('/')
            }
            return folder
        }
    }

    /** [files] on disk, whether they are all, and the folders where one created later belongs to them. */
    private class Found(val roots: List<String>, val files: Set<String>, val complete: Boolean) {
        /** Whatever the case: the editor may not write the folder as the client did. */
        fun hasRootOf(path: String) = roots.any { WorkspaceFileRules.relativePath(it.lowercase(), path.lowercase()) != null }
    }

    /**
     * The files of a kind as the library takes them. It keeps in each object what it parsed, so an object is used until the text is
     * another one.
     */
    private inner class Sources<T : Any>(
        val extension: String,
        /** Reads a file that is not open. */
        private val readClosed: suspend (String) -> ClosedRead,
        /** Whether to keep the text that a source is of. Without it, the same text gives another source. */
        private val keepsText: (T) -> Boolean = { true },
        private val create: (path: String, text: String) -> T,
    ) {
        private inner class Entry {
            var path: String? = null
            var text: String? = null
            var source: T? = null

            /** How many times the file on disk changed, and at which of them it was read. */
            var changed = 0
            var read = -1
        }

        private val lock = PlatformReadWriteLock()

        /** By their path in lower case: whoever tells of a change may write it with another one. */
        private val entries = mutableMapOf<String, Entry>()

        fun outdated(paths: Collection<String>) = lock.write { paths.forEach { path -> entries[path.lowercase()]?.let { it.changed++ } } }

        fun known(path: String): T? = lock.read { entries[path.lowercase()]?.source }

        /** What an editor has: never what was read of the file, as the check that brings it may end after the document was closed. */
        fun of(path: String, text: String): T = lock.write { entry(path).also { it.read = -1 }.with(path, text) }

        /** Null when there is no such file, or it cannot be read and is then one of [unreadable]. */
        suspend fun read(path: String, unreadable: MutableList<String>): T? {
            giveWay()
            val entry = lock.write { entry(path) }
            val (changed, known) = lock.read { entry.changed to (entry.read == entry.changed) }
            if (known) return lock.read { entry.source }
            val read = readClosed(path)
            if (read is ClosedRead.Failed) unreadable += path
            return lock.write {
                // One that a later read overtook leaves what that one found.
                if (changed < entry.read) return@write entry.source
                if (read !is ClosedRead.Failed) entry.read = changed
                when (read) {
                    is ClosedRead.Text -> entry.with(path, read.text)
                    else -> {
                        entry.text = null
                        entry.source = null
                        null
                    }
                }
            }
        }

        private fun entry(path: String) = entries.getOrPut(path.lowercase()) { Entry() }

        private fun Entry.with(path: String, text: String): T {
            source?.let { if (this.text == text && this.path == path) return it }
            return create(path, text).also {
                source = it
                this.path = path
                this.text = text.takeIf { _ -> keepsText(it) }
            }
        }
    }

    private companion object {
        val EXTENSIONS = setOf(".zdl", ".zfl")
        const val UNWATCHED_MILLIS = 10_000.0
        val LONE_CR = Regex("\r(?!\n)")

        /** The findings that a ZDL or a ZFL which the library was not given may explain. */
        val OF_ALL_FILES = setOf("em.module-missing", "em.event-not-emitted", "em.belongs-in-zfl")
    }
}
