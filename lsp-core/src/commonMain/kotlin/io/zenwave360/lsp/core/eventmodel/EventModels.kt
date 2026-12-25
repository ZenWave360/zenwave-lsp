package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.index.BackgroundIndexSettings
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.index.WorkspaceFileRules
import io.zenwave360.lsp.core.index.WorkspaceScanner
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

/**
 * The diagnostics of event models (spec:flows/event-modeling#em-r12). What is an event model and what is wrong in it is for
 * [EventModeling] to say; this finds the ZDLs and ZFLs it is checked against and turns its findings into diagnostics. The files are
 * looked for at the first check, so a server without event models does nothing, and kept until the last one is closed.
 */
internal class EventModels(
    private val host: EventModelHost,
    private val settings: BackgroundIndexSettings,
    /** How many folders are looked at for a model outside the workspace. */
    private val maxFoldersOutside: Int = 2000,
) {
    private val eventModeling = EventModeling()

    /** The folders outside the workspace that were said to be too large. */
    private val tooLarge = mutableSetOf<String>()
    private val tooLargeLock = PlatformReadWriteLock()

    @Volatile
    private var kept = Kept()

    /** Whether a document with this address may be an event model: it is then nothing else for this server. */
    fun mayBe(uri: String): Boolean = eventModeling.isEventModel(uri)

    fun isEventModel(uri: String, text: String): Boolean = eventModeling.isEventModel(uri, text)

    /** Whether an event model is checked against files with this name. */
    fun reads(uri: String): Boolean = WorkspaceFileRules.hasSupportedExtension(uri, EXTENSIONS)

    /** The file [uri] was created or changed on disk, or with [exists] false deleted. */
    fun changedOnDisk(uri: String, exists: Boolean) {
        if (reads(uri)) kept.changedOnDisk(FileUris.key(uri), exists)
    }

    /** An editor closed [uri]: the file on disk may say something else, and it may be a new one that nobody told of. */
    fun closed(uri: String) {
        if (uri.startsWith("file:")) changedOnDisk(uri, exists = true)
    }

    /** No event model is open: nothing is kept. A check under way ends with what it had. */
    fun clear() {
        kept = Kept()
    }

    /** Those of the open documents and, for the rest, of the files on disk, or of [candidates], the files that the client found instead. */
    suspend fun sources(uri: String, candidates: List<String>? = null): EventModelSources {
        val now = kept
        val model = FileUris.key(uri)
        val onDisk = if (candidates == null) now.files(model) else found(candidates, model)
        val open = host.openDocuments().filter { reads(it.ref.uri) }.associateBy { FileUris.key(it.ref.uri) }.filterKeys { path ->
            // An open file of another project is not one that this model could be checked against if it were closed.
            (!model.startsWith("file:") || path.startsWith("untitled:") || onDisk.hasRootOf(path)) && eventModeling.isOffered(path, model)
        }
        // By their path in lower case, as the library compares them: the editor may not write it as the disk does.
        val files = (onDisk.files + open.keys).associateBy { it.lowercase() }.values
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

    private fun diagnostic(uri: String, lines: List<String>, finding: EventModelFinding): Diagnostic {
        val line = finding.sourceRef.line - 1
        val text = lines.getOrNull(line).orEmpty()
        return Diagnostic(
            uri = uri,
            range = Range(Position(line, codePointsToUtf16(text, finding.sourceRef.column - 1)), Position(line, codePointsToUtf16(text, finding.endColumn - 1))),
            severity = when (finding.severity) {
                Severity.ERROR -> DiagnosticSeverity.ERROR
                Severity.WARNING -> DiagnosticSeverity.WARNING
                Severity.INFO -> DiagnosticSeverity.INFO
            },
            message = finding.message,
            code = finding.ruleId,
            source = "zenwave",
            data = mapOf("language" to "eventmodel", "format" to finding.format),
        )
    }

    /** The files found and read while an event model is open. */
    private inner class Kept {
        val zdls = Sources(".zdl") { path, text -> ZdlFile(path, text) }
        val zfls = Sources(".zfl") { path, text -> ZflFile(path, text) }
        private val lock = PlatformReadWriteLock()
        private val scanning = Mutex()

        /** What is on disk for the event models of a folder: those of one folder are offered the same files. */
        private val found = mutableMapOf<String, Found>()

        /** What was created and deleted on disk since, which may be while a folder was being listed. */
        private val changes = mutableMapOf<String, Boolean>()
        private var used = false

        fun changedOnDisk(path: String, exists: Boolean) {
            lock.write { if (used) changes[path] = exists }
            zdls.outdated(path)
            zfls.outdated(path)
        }

        suspend fun files(model: String): Found {
            val folder = model.substringBeforeLast('/')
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
            var slice = settings.clock()
            val scanner = WorkspaceScanner(host.directories, EXTENSIONS, { _, uri -> !eventModeling.isOffered(uri, model) }, most)
            val files = scanner.scan(folder) {
                if (settings.clock() - slice >= settings.sliceMillis) {
                    settings.yielder()
                    slice = settings.clock()
                }
            }.mapTo(mutableSetOf()) { FileUris.key(it) }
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
    private inner class Sources<T : Any>(val extension: String, private val create: (path: String, text: String) -> T) {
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

        /** What an editor has: never what was read of the file, as the check that brings it may end after the document was closed. */
        fun of(path: String, text: String): T = lock.write { entry(path).also { it.read = -1 }.with(path, text) }

        /** Null when there is no such file, or it cannot be read and is then one of [unreadable]. */
        suspend fun read(path: String, unreadable: MutableList<String>): T? {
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
            this.text = text
            return create(path, text).also { source = it }
        }
    }

    private companion object {
        val EXTENSIONS = setOf(".zdl", ".zfl")

        /** The findings that a ZDL or a ZFL which the library was not given may explain. */
        val OF_ALL_FILES = setOf("em.module-missing", "em.event-not-emitted", "em.belongs-in-zfl")
    }
}
