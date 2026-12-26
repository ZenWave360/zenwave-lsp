package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.navigation.DestinationConflict
import io.zenwave360.language.eventmodeling.navigation.EventModelFile
import io.zenwave360.language.eventmodeling.navigation.NavigationMaps
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.lsp.core.contracts.CodeAction
import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentEdit
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.contracts.RelatedInformation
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

    fun workspaceFolders(): List<String>

    fun openDocuments(): List<DocumentSnapshot>

    /** The text of a file that is not open, or why there is none. */
    suspend fun read(uri: String): ClosedRead

    fun log(message: String)
}

/**
 * The ZDLs and ZFLs to check an event model against. Unless they are [complete], there may be others that the server cannot find.
 * [unreadable] are the ones that are there and could not be read.
 */
internal class EventModelSources(val zdls: List<ZdlFile>, val zfls: List<ZflFile>, val complete: Boolean, val unreadable: List<String>)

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

    /** The file [uri] was created or changed on disk, or with [exists] false deleted. */
    fun changedOnDisk(uri: String, exists: Boolean) {
        if (reads(uri) || mayBe(uri)) kept.changedOnDisk(FileUris.key(uri), exists)
    }

    /** An editor closed [uri]: the file on disk may say something else, and it may be a new one that nobody told of. */
    fun closed(uri: String) {
        if (uri.startsWith("file:")) changedOnDisk(uri, exists = true)
    }

    /** Whether [uri] was an event model the last time that a ZDL was checked. */
    fun wasEventModel(uri: String): Boolean = kept.models.known(FileUris.key(uri))?.isEventModel == true

    /** No event model or ZDL is open: nothing is kept. A check under way ends with what it had. */
    fun clear() {
        kept = Kept()
    }

    /**
     * Those of the open documents and, for the rest, of the files on disk, or of [candidates], the files that the client found instead.
     * [checked] goes as it is, though the editor may have another text by now.
     */
    suspend fun sources(uri: String, candidates: List<String>? = null, checked: DocumentSnapshot? = null): EventModelSources = sources(kept, uri, candidates, checked)

    private suspend fun sources(now: Kept, uri: String, candidates: List<String>?, checked: DocumentSnapshot?): EventModelSources {
        val model = FileUris.key(uri)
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
            val folders = (onDisk.files.filter(::mayBe) + open.keys).associateBy { it.lowercase() }.values
                .mapNotNull { file ->
                    if (!wanted()) return null
                    open[file]?.let { now.models.of(file, it.text) } ?: now.models.read(file, unreadable)
                }
                .filter { it.isEventModel }.map { it.file }.groupBy { folder(it.path) } - unreadable.map(::folder).toSet()
            val lines = zdl.text.lines()
            folders.flatMap { (folder, models) ->
                if (!wanted()) return null
                val sources = sources(now, models.first().path, null, zdl)
                if (sources.zdls.none { it.path.equals(path, ignoreCase = true) }) return@flatMap emptyList()
                now.conflicts(folder, models, sources).filter { it.place.file.equals(path, ignoreCase = true) }
                    .map { conflict -> conflict to models.first { it.path == conflict.eventModel.file } }
            }.groupBy { (conflict) -> conflict.place to (conflict.fix?.edits ?: conflict.message) }.values
                // Several event models may say the same of a command, as the copies in another format do: it is said once.
                .map { same -> finding(zdl.ref.uri, lines, same.first().first, same.map { (conflict, model) -> related(conflict, open[model.path]?.ref?.uri ?: model.path, model.text.lines()) }.distinct()) }
        }
    }

    private fun folder(path: String) = path.substringBeforeLast('/').lowercase()

    private fun related(conflict: DestinationConflict, uri: String, lines: List<String>): RelatedInformation {
        val place = conflict.eventModel
        return RelatedInformation(uri, range(lines, place.line, place.column, place.line, place.endColumn), "The command in the event model")
    }

    private fun finding(uri: String, lines: List<String>, conflict: DestinationConflict, related: List<RelatedInformation>): ConflictFinding {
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
        // The event model may be the one to change, so it is not the preferred action, which an editor applies without asking.
        val fix = conflict.fix?.takeIf { it.file == place.file }?.let { fix ->
            CodeAction(fix.title, "quickfix", fix.edits.map { DocumentEdit(uri, range(lines, it.line, it.column, it.endLine, it.endColumn), it.newText) }, listOf(diagnostic), isPreferred = false)
        }
        return ConflictFinding(diagnostic, fix)
    }

    /** What may be an event model by its name, and whether it is. */
    private class ModelText(val file: EventModelFile, val isEventModel: Boolean)

    /** What a folder of event models said, and of which files. */
    private class Compared(val models: List<EventModelFile>, val sources: EventModelSources, val conflicts: List<DestinationConflict>) {
        fun isOf(models: List<EventModelFile>, sources: EventModelSources) =
            areSame(this.models, models) && areSame(this.sources.zdls, sources.zdls) && areSame(this.sources.zfls, sources.zfls)

        /** A file is another object when its text changes. */
        private fun areSame(a: List<Any>, b: List<Any>) = a.size == b.size && a.indices.all { a[it] === b[it] }
    }

    /** The files found and read while an event model or a ZDL is open. */
    private inner class Kept {
        val zdls = Sources(".zdl") { path, text -> ZdlFile(path, text) }
        val zfls = Sources(".zfl") { path, text -> ZflFile(path, text) }
        val models = Sources("", keepsText = { it.isEventModel }) { path, text ->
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

        fun changedOnDisk(path: String, exists: Boolean) {
            lock.write { if (used) changes[path] = exists }
            zdls.outdated(path)
            zfls.outdated(path)
            models.outdated(path)
        }

        /** The JS server has one thread, which attends to others between two folders. */
        suspend fun conflicts(folder: String, models: List<EventModelFile>, sources: EventModelSources): List<DestinationConflict> {
            compared[folder]?.takeIf { it.isOf(models, sources) }?.let { return it.conflicts }
            yieldToEventLoop()
            return maps.destinationConflicts(models, sources.zdls, sources.zfls).also { compared[folder] = Compared(models, sources, it) }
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
            val (added, removed) = lock.read { changes.keys.partition { changes[it] == true } }
            return Found(listed.roots, listed.files + added.filter { listed.hasRootOf(it) && eventModeling.isOffered(it, model) } - removed.toSet(), listed.complete)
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
        /** Whether to keep the text that a source is of. Without it, the same text gives another source. */
        private val keepsText: (T) -> Boolean = { true },
        private val create: (path: String, text: String) -> T,
    ) {
        private inner class Entry {
            var text: String? = null
            var source: T? = null

            /** How many times the file on disk changed, and at which of them it was read. */
            var changed = 0
            var read = -1
        }

        private val lock = PlatformReadWriteLock()
        private val entries = mutableMapOf<String, Entry>()

        fun outdated(path: String) {
            // Whoever tells of it may write its path with another case.
            lock.write { entries.forEach { (known, entry) -> if (known.equals(path, ignoreCase = true)) entry.changed++ } }
        }

        fun known(path: String): T? = lock.read { entries.entries.firstOrNull { it.key.equals(path, ignoreCase = true) }?.value?.source }

        /** What an editor has: never what was read of the file, as the check that brings it may end after the document was closed. */
        fun of(path: String, text: String): T = lock.write { entry(path).also { it.read = -1 }.with(path, text) }

        /** Null when there is no such file, or it cannot be read and is then one of [unreadable]. */
        suspend fun read(path: String, unreadable: MutableList<String>): T? {
            giveWay()
            val entry = lock.write { entry(path) }
            val (changed, known) = lock.read { entry.changed to (entry.read == entry.changed) }
            if (known) return lock.read { entry.source }
            val read = host.read(path)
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

        private fun entry(path: String) = entries.getOrPut(path) { Entry() }

        private fun Entry.with(path: String, text: String): T {
            source?.let { if (this.text == text) return it }
            return create(path, text).also {
                source = it
                this.text = text.takeIf { _ -> keepsText(it) }
            }
        }
    }

    private companion object {
        val EXTENSIONS = setOf(".zdl", ".zfl")

        /** The findings that a ZDL or a ZFL which the library was not given may explain. */
        val OF_ALL_FILES = setOf("em.module-missing", "em.event-not-emitted", "em.belongs-in-zfl")
    }
}
