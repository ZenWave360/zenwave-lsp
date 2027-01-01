package io.zenwave360.lsp.core.platform

import io.zenwave360.language.docs.DossierSelection
import io.zenwave360.lsp.core.catalogue.PluginCatalogues
import io.zenwave360.lsp.core.dossier.DossierFinder
import io.zenwave360.lsp.core.dossier.DossierHost
import io.zenwave360.lsp.core.dossier.DossierRequest
import io.zenwave360.lsp.core.dossier.FileSpellings
import io.zenwave360.lsp.core.dossier.ProjectFilesRequest
import io.zenwave360.lsp.core.contracts.CodeAction
import io.zenwave360.lsp.core.contracts.CompletionItem
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.HierarchyNode
import io.zenwave360.lsp.core.contracts.HoverResult
import io.zenwave360.lsp.core.contracts.LanguageCapabilities
import io.zenwave360.lsp.core.contracts.LanguageModule
import io.zenwave360.lsp.core.contracts.NavigationTarget
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.DocumentSymbolRef
import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.architecture.ArchitectureConceptRef
import io.zenwave360.lsp.core.architecture.ArchitectureConceptSearchResult
import io.zenwave360.lsp.core.architecture.WorkspaceArchitecturePlane
import io.zenwave360.lsp.core.resource.AbsoluteCredentials
import io.zenwave360.lsp.core.resource.AbsoluteHttpFetch
import io.zenwave360.lsp.core.resource.AbsoluteHttpReads
import io.zenwave360.lsp.core.resource.AbsoluteUriNotAllowed
import io.zenwave360.lsp.core.resource.AbsoluteUriPolicy
import io.zenwave360.lsp.core.resource.ResourceContent
import io.zenwave360.lsp.core.resource.ResourceFailureKind
import io.zenwave360.lsp.core.resource.ResourceRequestException
import io.zenwave360.lsp.core.resource.ResourceStat
import io.zenwave360.lsp.core.resource.DocumentImport
import io.zenwave360.lsp.core.resource.DocumentImports
import io.zenwave360.lsp.core.resource.ZenwaveResourceService
import io.zenwave360.lsp.core.resource.ZenwaveResourceSettings
import io.zenwave360.lsp.core.resource.ZenwaveResources
import io.zenwave360.lsp.core.resource.HeaderedHttpFetch
import io.zenwave360.lsp.core.resource.platformAbsoluteHttpFetch
import io.zenwave360.lsp.core.resource.platformHeaderedHttpFetch
import io.zenwave360.lsp.core.resource.readOfSpec
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.KnownDocuments
import io.zenwave360.lsp.core.contracts.RelatedDocuments
import io.zenwave360.lsp.core.contracts.Range
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import io.zenwave360.lsp.core.visualization.SavedPoint
import io.zenwave360.lsp.core.visualization.DocumentFailureKind
import io.zenwave360.lsp.core.visualization.DocumentRequestException
import io.zenwave360.lsp.core.resource.CredentialRelay
import io.zenwave360.language.eventflow.view.FlowLanes
import io.zenwave360.lsp.core.visualization.EventFlowViews
import io.zenwave360.lsp.core.visualization.InvalidRequestParamsException
import io.zenwave360.lsp.core.visualization.ModelVisualizations
import io.zenwave360.lsp.core.visualization.PreviewResult
import io.zenwave360.lsp.core.visualization.VisualizedDocument
import io.zenwave360.lsp.core.zfl.parseOrganizeMode
import io.zenwave360.lsp.core.zfl.preventsReading
import io.zenwave360.lsp.core.xref.CrossReferenceContribution
import io.zenwave360.lsp.core.xref.CrossReferenceIndex
import io.zenwave360.lsp.core.xref.toForwardTarget
import io.zenwave360.lsp.core.eventmodel.EventModelHost
import io.zenwave360.lsp.core.eventmodel.EventModels
import io.zenwave360.lsp.core.eventmodel.NavigationMapRequest
import io.zenwave360.lsp.core.eventmodel.ProjectSourcesFinder
import io.zenwave360.lsp.core.index.BackgroundIndexSettings
import io.zenwave360.lsp.core.index.BackgroundReferenceIndexer
import io.zenwave360.lsp.core.index.ClosedFileIndexing
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.IndexStatus
import io.zenwave360.lsp.core.index.PreparedClosedIndex
import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.index.WorkspaceFileRules
import io.zenwave360.lsp.core.index.platformWorkspaceDirectories
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlin.concurrent.Volatile
import kotlin.time.Duration
import kotlin.time.TimeSource

class ZenwaveLanguageServer(
    private val modules: List<LanguageModule>,
    private val sessionStore: DocumentSessionStore,
    private val crossReferenceIndex: CrossReferenceIndex,
    architecturePlane: WorkspaceArchitecturePlane? = null,
    /** AR-R7: filled by the transport when the client opts in to `zenwave/credential`; empty, nothing is ever asked. */
    val credentials: CredentialRelay = CredentialRelay(),
    private val workspaceOpener: suspend (String, ZenwaveResourceSettings) -> WorkspaceArchitecturePlane = { manifestUri, settings ->
        WorkspaceArchitecturePlane.open(manifestUri, resourceSettings = settings, credentials = credentials)
    },
    /** Reads documents that are not open, for conceptualHierarchy. Absolute `http(s)` URIs do not use this. */
    private val documentReader: DocumentReader = LoaderDocumentReader(),
    /** Absolute `http(s)` reads for hierarchy, its dependencies and imports. Does not follow redirects. */
    private val absoluteHttp: AbsoluteHttpFetch = platformAbsoluteHttpFetch(),
    /**
     * Where a failed workspace open is reported. The line is already redacted. The JS and JVM servers point
     * this at the client log; a test collects the line by passing its own.
     */
    var log: (String) -> Unit = {},
    /** Lists local directories for the background reference index (NAV-R20) and the files of a dossier. */
    private val workspaceDirectories: WorkspaceDirectories = platformWorkspaceDirectories(),
    /** Where the background reference index runs. */
    indexScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    indexSettings: BackgroundIndexSettings = BackgroundIndexSettings(),
    /** What the delay of the checks of the links is measured with. */
    timeSource: TimeSource = TimeSource.Monotonic,
    /** As [absoluteHttp], for the addresses that may carry a credential. */
    private val credentialHttp: HeaderedHttpFetch = platformHeaderedHttpFetch(),
) {
    /** The addresses that the `spec` block of a project names, the only direct ones that a credential is asked for. */
    private val specAddresses = mutableSetOf<String>()

    private val lock = PlatformReadWriteLock()
    private var resourceSettings = ZenwaveResourceSettings()
    private val parsedCache = linkedMapOf<String, DocumentCacheEntry>()
    private var architecturePlane: WorkspaceArchitecturePlane? = architecturePlane
    private var workspaceStatus = if (architecturePlane == null) {
        WorkspaceStatus(WorkspaceState.NONE)
    } else {
        WorkspaceStatus(WorkspaceState.READY)
    }

    /**
     * Completed with the project manifest text when [openWorkspace] finishes, or with null when it fails.
     * Hierarchy of that URI waits on this while the manifest is still loading.
     */
    private var manifestOpening: CompletableDeferred<String?>? = null
    /** The newest open that was asked for. An open that finishes and is no longer this one is stale and is dropped. */
    private var openRevision = 0L
    /** True while the newest revision came from [expectProjectManifest] and no [openWorkspace] has claimed it yet. */
    private var revisionUnclaimed = false
    /** The documents each open `zenwave:` document imports, and the diagnostics last found for them (AR-R9). */
    private val importedBy = mutableMapOf<String, Set<String>>()
    private val importedDiagnostics = mutableMapOf<String, List<Diagnostic>>()
    private val importRuns = mutableMapOf<String, Int>()
    private var importRunCounter = 0
    private val pluginCatalogues = PluginCatalogues()
    private val visualizations = ModelVisualizations(pluginCatalogues)

    private val indexer = BackgroundReferenceIndexer(
        scope = indexScope,
        directories = workspaceDirectories,
        extensions = modules.flatMap { it.capabilities.extensions }.map { it.lowercase() }.toSet(),
        host = object : ClosedFileIndexing {
            override fun isOpen(uri: String) = sessionStore.get(uri) != null

            override suspend fun read(uri: String) = readClosedFile(uri)

            override fun prepare(uri: String, text: String) = prepareClosedDocument(uri, text)

            override fun forget(uri: String) = forgetContributions(uri)

            override fun scanned() = refreshAllLinked()

            override fun gone(uri: String) = refreshLinkedTo(uri)
        },
        settings = indexSettings,
    )

    /** NAV-R9: a location a ZFL `@zdl` lists is known when open, or a local file the index has seen on disk. */
    private val knownDocuments = KnownDocuments { uri -> sessionStore.get(uri) != null || (uri.startsWith("file:") && indexer.knows(uri)) }

    /** The ZFL documents that list a location in their `@zdl`, by location key: they are contributed again when it appears or goes. */
    private val linkedBy = mutableMapOf<String, MutableSet<String>>()

    /** For each such document, the locations it lists and whether each was known when it was contributed. */
    private val linkState = mutableMapOf<String, Pair<List<String>, List<Boolean>>>()
    private val linkLock = PlatformReadWriteLock()

    private val linkChecks = LinkChecks(timeSource)

    private val eventModelHost = object : EventModelHost {
        override val directories get() = workspaceDirectories

        override val files get() = dossierHost

        override fun workspaceFolders() = this@ZenwaveLanguageServer.workspaceFolders

        override fun openDocuments() = sessionStore.getAll()

        override suspend fun read(uri: String) = readClosedFile(uri)

        override fun log(message: String) = this@ZenwaveLanguageServer.log(message)
    }
    private val eventModels = EventModels(eventModelHost, indexSettings)

    /** The client agreed to tell of the ZDLs and ZFLs that change in the workspace folders, so what was read of them can be kept between two requests. */
    @Volatile
    var watchesFiles: Boolean = false

    /** The open documents whose diagnostics as event models a client has. */
    private val shownEventModels = mutableSetOf<String>()

    /** A `zenwave:` document is none: what is published for it are the problems of its imports (AR-R9). */
    private fun mayBeEventModel(uri: String) = !uri.startsWith(ZENWAVE_SCHEME) && eventModels.mayBe(uri)

    private fun isOpenEventModel(uri: String) = mayBeEventModel(uri) && sessionStore.get(uri)?.let(::getOrBuildCacheEntry)?.eventModel == true

    private fun openEventModels(): List<String> = sessionStore.getAll().map { it.ref.uri }.filter(::isOpenEventModel)

    /** A local ZDL, which the event models of the workspace may say something of (spec:flows/navigation-map#nav-r17). */
    private fun isComparedZdl(uri: String) = uri.startsWith("file:") && uri.endsWith(".zdl")

    /** Whether some open document is checked with the files that [eventModels] keeps. */
    private fun usesEventModels() = sessionStore.getAll().any { isComparedZdl(it.ref.uri) } || openEventModels().isNotEmpty()

    /** The quick fixes of an open ZDL, by its key, and the text that they were worked out for. */
    private class ConflictFixes(val text: String, val actions: List<CodeAction>)

    private val conflictFixes = mutableMapOf<String, ConflictFixes>()

    /** What a document contributes and the locations it lists, with whether each was known when it was worked out. */
    private class Contributed(val contributions: List<CrossReferenceContribution>, val links: List<String>, val flags: List<Boolean>)

    private fun recordLinks(uri: String, contributed: Contributed) {
        val links = contributed.links
        val flags = contributed.flags
        linkLock.write {
            linkedBy.values.forEach { it.remove(uri) }
            linkState.remove(uri)
            if (links.isNotEmpty()) linkState[uri] = links to flags
            links.forEach { linkedBy.getOrPut(FileUris.key(it)) { mutableSetOf() } += uri }
            linkedBy.values.removeAll { it.isEmpty() }
        }
    }

    /** The document no longer contributes: neither its references nor its links are kept. */
    private fun forgetContributions(uri: String) {
        crossReferenceIndex.remove(uri)
        linkLock.write {
            linkedBy.values.forEach { it.remove(uri) }
            linkedBy.values.removeAll { it.isEmpty() }
            linkState.remove(uri)
        }
    }

    /** The documents that list [uri] are contributed again, if what is known of their locations changed. */
    private fun refreshLinkedTo(uri: String) =
        refreshLinks(linkLock.read { linkedBy[FileUris.key(uri)]?.toList().orEmpty() })

    private fun refreshAllLinked() =
        refreshLinks(linkLock.read { linkState.keys.toList() })

    private fun refreshLinks(documents: List<String>) {
        for (document in documents) {
            val (links, flags) = linkLock.read { linkState[document] } ?: continue
            if (links.map { knownDocuments.isKnown(it) } == flags) continue
            if (sessionStore.get(document) != null) rebuildCache(document) else indexer.refresh(document)
        }
    }

    private fun contributionsOf(module: LanguageModule, snapshot: DocumentSnapshot, parsedArtifact: Any?): Contributed {
        val links = module.linkDependencies(snapshot, parsedArtifact)
        val flags = links.map { knownDocuments.isKnown(it) }
        return Contributed(module.crossReferenceContributions(snapshot, parsedArtifact, knownDocuments), links, flags)
    }

    fun capabilities(): List<LanguageCapabilities> =
        modules.map { it.capabilities }

    fun open(snapshot: DocumentSnapshot) {
        sessionStore.open(snapshot)
        linkChecks.edited(snapshot.ref.uri, snapshot.text)
        rebuildCache(snapshot.ref.uri)
        // The index has nothing to say about an event model, nor about any other Markdown.
        if (!mayBeEventModel(snapshot.ref.uri)) indexer.opened(snapshot.ref.uri)
        refreshLinkedTo(snapshot.ref.uri)
    }

    fun change(uri: String, text: String, version: Int) {
        sessionStore.change(uri, text, version)
        sessionStore.get(uri)
            ?.takeIf { it.ref.version == version }
            ?.let {
                linkChecks.edited(uri, it.text)
                rebuildCache(it.ref.uri)
                // It stopped being an event model: a check of what it was publishes nothing.
                if (mayBeEventModel(uri) && !isOpenEventModel(uri)) linkChecks.closed(uri)
            }
    }

    fun close(uri: String) {
        sessionStore.close(uri)
        linkChecks.closed(uri)
        modules.forEach { it.closed(uri) }
        lock.write {
            parsedCache.remove(FileUris.key(uri))
            importRuns.remove(uri)
            shownEventModels.remove(FileUris.key(uri))
            conflictFixes.remove(FileUris.key(uri))
            zflsOfProjects.remove(FileUris.key(uri))
        }
        eventModels.closed(uri)
        if ((mayBeEventModel(uri) || isComparedZdl(uri)) && !usesEventModels()) eventModels.clear()
        if (mayBeEventModel(uri)) return
        // NAV-R20: a closed local file keeps the references it contributes; the file on disk is read again for
        // whatever the editor discarded. Any other address (zenwave:, a virtual file system) is dropped as before.
        if (uri.startsWith("file:")) indexer.closed(uri) else forgetContributions(uri)
        // No longer open: a location that is not on disk stops being known.
        refreshLinkedTo(uri)
    }

    /**
     * Starts indexing the local files under [workspaceFolders] in the background (NAV-R20, NAV-Q11): files of the
     * supported languages, skipping dot-directories, `node_modules`, `target` and `build`; at most
     * [BackgroundIndexSettings.maxFiles] in the first pass. Returns at once. Open documents index themselves.
     */
    fun startBackgroundIndex(workspaceFolders: List<String>) {
        this.workspaceFolders = workspaceFolders
        indexer.start(workspaceFolders)
    }

    /** The folders the client opened, as it named them. */
    @Volatile
    private var workspaceFolders: List<String> = emptyList()

    /**
     * Files created, changed or deleted on disk, from `workspace/didChangeWatchedFiles`. An open document is never
     * re-read, but a deletion is remembered so its references leave the index when it is closed.
     * Returns the open documents that link a changed file, whose link diagnostics are to be published again.
     */
    fun workspaceFilesChanged(changes: List<WatchedFileChange>): List<String> {
        for (change in changes) {
            when (change.kind) {
                WatchedFileChangeKind.DELETED -> indexer.deletedOnDisk(change.uri)
                else -> indexer.changedOnDisk(change.uri)
            }
            if (change.kind != WatchedFileChangeKind.CHANGED) refreshLinkedTo(change.uri)
        }
        eventModels.changedOnDisk(changes.associate { it.uri to (it.kind != WatchedFileChangeKind.DELETED) })
        // FV-R2: what a file on disk says changed, so the open documents that link it are to be checked again (an open file is not re-read)
        // A file that a `spec` block names may be there now, or not any more.
        val projects = if (changes.all { it.kind == WatchedFileChangeKind.CHANGED }) emptyList() else sessionStore.getAll().map { it.ref.uri }.filter(ProjectSourcesFinder::isProject)
        return (openDocumentsLinking(changes.map { it.uri }.filter { sessionStore.get(it) == null }) + projects).distinct()
    }

    /** Whether the reference index is still being built, and whether it is partial (`zenwave/indexStatus`). */
    fun indexStatus(): IndexStatus = indexer.status()

    /**
     * Works out the references of [uri] from [text], read from disk, without the server's lock and without keeping
     * what the parse produced. Null when no module handles it; throws when the document cannot be processed.
     * The result is put into the index under the write lock, unless an editor opened the file meanwhile.
     */
    private fun prepareClosedDocument(uri: String, text: String): PreparedClosedIndex? {
        val snapshot = DocumentSnapshot(DocumentRef(uri, "", UNOPENED_VERSION), text)
        val entry = buildCacheEntry(snapshot)
        val module = entry.module ?: return null
        entry.processingFailure?.let { throw IllegalStateException(it) }
        val contributed = contributionsOf(module, snapshot, entry.parsedArtifact)
        val contributions = contributed.contributions
        return PreparedClosedIndex(contributions.map { it.targetUri }.distinct()) {
            lock.write {
                // An editor may have opened the file since it was read: its snapshot indexes it, and keeps its own links.
                if (sessionStore.get(uri) != null) return@write false
                forgetContributions(uri)
                if (contributions.isNotEmpty()) crossReferenceIndex.index(contributions)
                recordLinks(uri, contributed)
                true
            }
        }
    }

    fun canHandle(snapshot: DocumentSnapshot): Boolean =
        getOrBuildCacheEntry(snapshot).module != null

    fun canHandle(uri: String): Boolean =
        sessionStore.get(uri)?.let(::getOrBuildCacheEntry)?.module != null

    /** The reason the latest version of an open document could not be processed, if any. */
    fun processingFailure(uri: String): String? =
        withEntry(uri) { entry, _ -> entry.processingFailure }

    fun diagnostics(uri: String): List<Diagnostic> =
        withEntry(uri) { entry, _ -> entry.diagnostics } ?: emptyList()

    /**
     * What to publish for a document as soon as it opens or changes, before its links are checked again: its [diagnostics] and what the
     * last check of its links found, on the lines that did not change since. A finding on a line that did is left out, so none is
     * shown at a wrong place.
     */
    fun diagnosticsBeforeLinkCheck(uri: String): List<Diagnostic> = diagnostics(uri) + linkChecks.shown(uri)

    /**
     * [diagnosticsBeforeLinkCheck], or null when nothing is to be published: a document no module handles that another server may
     * have diagnostics for, and one that could be an event model and is not, once it was told that it has none.
     */
    fun diagnosticsAtOnce(uri: String): List<Diagnostic>? {
        val snapshot = sessionStore.get(uri) ?: return null
        val entry = getOrBuildCacheEntry(snapshot)
        if (mayBeEventModel(uri)) {
            val key = FileUris.key(uri)
            if (entry.eventModel) lock.write { shownEventModels += key } else if (!lock.write { shownEventModels.remove(key) }) return null
        } else if (entry.module == null && OTHERS_FILES.any(uri::endsWith)) {
            return null
        }
        return diagnosticsBeforeLinkCheck(uri)
    }

    /** Whether some diagnostics of the open document [uri] come from other documents: they are found by [publishDiagnosticsWithLinks]. */
    fun hasLinkCheck(uri: String): Boolean = uri.endsWith(".zfl") || isComparedZdl(uri) || isOpenEventModel(uri) || ProjectSourcesFinder.isProject(uri)

    fun hover(uri: String, position: Position): HoverResult? =
        withEntry(uri) { entry, snapshot ->
            entry.module?.takeUnless { entry.processingFailure != null }?.hover(snapshot, position, entry.parsedArtifact)
        }

    /** Definition with the other documents it draws on taken from the open ones only; [definitionReading] also reads. */
    fun definition(uri: String, position: Position): List<NavigationTarget> =
        withEntry(uri) { entry, snapshot ->
            val module = entry.module?.takeUnless { entry.processingFailure != null } ?: return@withEntry null
            val related = module.definitionDependencies(snapshot, position, entry.parsedArtifact).distinct().filter { it != uri }
                .mapNotNull { dependency -> sessionStore.get(dependency)?.let { dependency to it } }.toMap()
            module.definition(snapshot, position, entry.parsedArtifact, RelatedDocuments(related))
        } ?: emptyList()

    /**
     * Definition for `textDocument/definition`: the documents it draws on (the ZDL a ZFL command belongs to) come from
     * the editor when open and are otherwise read, as for [conceptualHierarchy]. One that cannot be reached is absent.
     */
    suspend fun definitionReading(uri: String, position: Position): List<NavigationTarget> {
        val snapshot = sessionStore.get(uri) ?: return emptyList()
        val entry = getOrBuildCacheEntry(snapshot)
        val module = entry.module?.takeUnless { entry.processingFailure != null } ?: return emptyList()
        val related = module.definitionDependencies(snapshot, position, entry.parsedArtifact).distinct().filter { it != uri }
            .mapNotNull { dependency ->
                val document = sessionStore.get(dependency)
                    ?: readUnopened(dependency)?.let { DocumentSnapshot(DocumentRef(dependency, "", UNOPENED_VERSION), it) }
                document?.let { dependency to it }
            }.toMap()
        return module.definition(snapshot, position, entry.parsedArtifact, withThoseOfTheProject(uri, related))
    }

    /**
     * Starts a check of the links of [uri] and returns its number: a check that is no longer the latest of its document, because
     * the document or a ZDL it links changed or it was closed, publishes nothing. Call it when the check is scheduled, not when it runs.
     */
    fun beginLinkCheck(uri: String): Int = linkChecks.begin(uri)

    /**
     * The diagnostics of an open document with those for its links to other documents: a ZFL `@zdl` naming a missing ZDL
     * (NAV-R7) and what the reachable ZDLs say about its flows, from the cross-file linter, the walk and the explorer
     * (FV-R1, FX-R9); or those of an event model against the ZDLs and ZFLs there are (EM-R12), and what the event models say of a ZDL (NAV-R17). Always the whole list, possibly
     * with no link findings, so that a client drops what a fix removed. Null
     * when the document is not open, cannot answer, or [check] was superseded by a later one while this one was reading.
     * Reading is why this is apart from [diagnostics], which answers at once.
     */
    suspend fun diagnosticsWithLinks(uri: String, check: Int = beginLinkCheck(uri)): List<Diagnostic>? {
        var result: List<Diagnostic>? = null
        checkLinks(uri, check, Duration.ZERO) { diagnostics, _ -> result = diagnostics }
        return result
    }

    /**
     * [diagnosticsWithLinks], given to [publish] while nothing can supersede [check]: once an edit or a close of the document is
     * handled, no earlier check publishes. [publish] is not called when there is nothing to publish. A [pause] first lets a burst of
     * edits be checked once; it is cut short for a document that has gone without a result for long, whose user never stops typing.
     * A ZDL that the event models have nothing to say of, now or before, has what [diagnosticsAtOnce] gave, so nothing is published.
     */
    suspend fun publishDiagnosticsWithLinks(uri: String, check: Int = beginLinkCheck(uri), pause: Duration = Duration.ZERO, publish: (List<Diagnostic>) -> Unit) =
        checkLinks(uri, check, pause) { diagnostics, isNews -> if (isNews) publish(diagnostics) }

    private suspend fun checkLinks(uri: String, check: Int, pause: Duration, publish: (List<Diagnostic>, isNews: Boolean) -> Unit) {
        delay(linkChecks.shortened(pause, uri))
        // A `zenwave:` document publishes its diagnostics together with its import problems (AR-R9), which this would replace.
        if (uri.startsWith(ZENWAVE_SCHEME)) return
        val snapshot = sessionStore.get(uri) ?: return
        if (!linkChecks.isLatest(uri, check)) return
        val entry = getOrBuildCacheEntry(snapshot)
        if (ProjectSourcesFinder.isProject(uri) && !entry.eventModel) {
            val found = eventModels.projectDiagnostics(snapshot)
            val before = linkChecks.shown(uri)
            linkChecks.publish(uri, check, snapshot.text, found, now = { sessionStore.get(uri)?.text }) { publish(it, before.isNotEmpty() || it.isNotEmpty()) }
            return
        }
        if (entry.eventModel) {
            val sources = eventModels.sources(uri)
            if (!linkChecks.isLatest(uri, check)) return
            val found = eventModels.diagnostics(snapshot, sources)
            linkChecks.publish(uri, check, snapshot.text, found, now = { sessionStore.get(uri)?.text }) { publish(it, true) }
            return
        }
        val module = entry.module?.takeUnless { entry.processingFailure != null } ?: return
        if (isComparedZdl(uri)) {
            // While it is being typed what was found stays with its lines, instead of going and coming back.
            if (entry.diagnostics.any { it.code == "syntax" || it.code == "parser" }) return
            val conflicts = eventModels.conflicts(snapshot) { linkChecks.isLatest(uri, check) } ?: return
            val before = linkChecks.shown(uri)
            linkChecks.publish(uri, check, snapshot.text, conflicts.map { it.diagnostic }, now = { sessionStore.get(uri)?.text }) { found ->
                lock.write { conflictFixes[FileUris.key(uri)] = ConflictFixes(snapshot.text, conflicts.mapNotNull { it.fix }) }
                publish(diagnostics(uri) + found, before.isNotEmpty() || found.isNotEmpty())
            }
            return
        }
        val related = relatedDocuments(uri, module.linkDependencies(snapshot, entry.parsedArtifact))
        if (!linkChecks.isLatest(uri, check)) return
        val links = module.keptWhileOpen(uri) { module.linkDiagnostics(snapshot, entry.parsedArtifact, related) }
        linkChecks.publish(uri, check, snapshot.text, links, now = { sessionStore.get(uri)?.text }) { publish(diagnostics(uri) + it, true) }
    }

    /** What [work] made the module keep for a document is dropped if it was closed meanwhile. */
    private inline fun <T> LanguageModule.keptWhileOpen(uri: String, work: () -> T): T =
        try {
            work()
        } finally {
            if (sessionStore.get(uri) == null) closed(uri)
        }

    /** The documents [dependencies] name, from the editor when open and otherwise read; what cannot be reached is absent. */
    private suspend fun relatedDocuments(uri: String, dependencies: List<String>): RelatedDocuments {
        val others = dependencies.distinct().filter { it != uri }
        return withThoseOfTheProject(uri, others.mapNotNull { dependency ->
            val document = sessionStore.get(dependency)
                ?: readUnopened(dependency)?.let { DocumentSnapshot(DocumentRef(dependency, "", UNOPENED_VERSION), it) }
            document?.let { dependency to it }
        }.toMap())
    }

    /** The open ZFLs of a project with a `spec` block: any ZDL of it may be the one of their systems. */
    private val zflsOfProjects = mutableSetOf<String>()

    /** [found], what [uri] draws on, where a ZFL has the ZDLs of its project instead of other copies of them (spec:flows/project-spec#ps-r5). */
    private suspend fun withThoseOfTheProject(uri: String, found: Map<String, DocumentSnapshot>): RelatedDocuments {
        if (!uri.endsWith(".zfl") || uri.startsWith(ZENWAVE_SCHEME)) return RelatedDocuments(found)
        val instead = eventModels.zdlsInstead(uri, found.filterKeys { it.endsWith(".zdl") }.mapValues { it.value.text })
        lock.write { if (instead == null || sessionStore.get(uri) == null) zflsOfProjects -= FileUris.key(uri) else zflsOfProjects += FileUris.key(uri) }
        if (instead.isNullOrEmpty()) return RelatedDocuments(found)
        val own = instead.values.associate { (zdl, text) -> zdl to (sessionStore.get(zdl) ?: DocumentSnapshot(DocumentRef(zdl, "", UNOPENED_VERSION), text)) }
        return RelatedDocuments(found + own, instead.mapValues { it.value.first })
    }

    /**
     * The open documents to check again because [uri] opened, changed or closed (FV-R2): those that link it as the winner of one of
     * their alternatives, or as a location that outranks the first one known to exist, which it may become. A fallback behind
     * the winner does not change what they say. Closed documents are not. A ZDL or a ZFL may be the one of any event model (EM-R12),
     * and an event model, or any ZDL or ZFL beside it, may change what is said of any other ZDL (NAV-R17).
     */
    fun openDocumentsLinking(uri: String): List<String> = openDocumentsLinking(listOf(uri))

    /** Those of all of [uris]: they may be thousands, so what is the same for many is looked for once. */
    private fun openDocumentsLinking(uris: List<String>): List<String> {
        val models = if (uris.any { eventModels.reads(it) || ProjectSourcesFinder.isProject(it) }) openEventModels() else emptyList()
        // A ZDL is not checked again because of itself, so two of them are enough to know.
        val changing = uris.asSequence().filter(::changesMaps).map(FileUris::key).distinct().take(2).toList()
        val zdls = if (changing.isEmpty()) emptyList() else sessionStore.getAll().map { it.ref.uri }.filter { zdl -> isComparedZdl(zdl) && changing.any { it != FileUris.key(zdl) } }
        val isOfProject = uris.any { it.endsWith(".zdl") || ProjectSourcesFinder.isProject(it) }
        val zfls = when {
            !isOfProject -> emptyList()
            uris.any(ProjectSourcesFinder::isProject) -> sessionStore.getAll().map { it.ref.uri }.filter { it.endsWith(".zfl") }
            else -> lock.read { zflsOfProjects.toSet() }.mapNotNull { sessionStore.get(it)?.ref?.uri }
        }
        return (models + zdls + uris.flatMap(::linking) + zfls).distinct()
    }

    private fun changesMaps(uri: String) =
        eventModels.reads(uri) || ProjectSourcesFinder.isProject(uri) || mayBeEventModel(uri) && (sessionStore.get(uri) == null || isOpenEventModel(uri) || eventModels.wasEventModel(uri))

    /** The ones that link [uri], when it matters to them. */
    private fun linking(uri: String): List<String> {
        val key = FileUris.key(uri)
        val candidates = linkLock.read { linkedBy[key]?.toList().orEmpty() }.filter { it != uri }
        return candidates.filter { document ->
            val snapshot = sessionStore.get(document) ?: return@filter false
            val entry = getOrBuildCacheEntry(snapshot)
            val module = entry.module?.takeUnless { entry.processingFailure != null } ?: return@filter false
            module.linkAlternatives(snapshot, entry.parsedArtifact).any { group ->
                val known = group.indexOfFirst { knownDocuments.isKnown(it) }
                (if (known < 0) group else group.take(known + 1)).any { FileUris.key(it) == key }
            }
        }
    }

    /**
     * The exploration of a flow of an open ZFL document as the JSON of FX-R7 (`zenwave/flowExploration`): [flow] is the one to explore (the
     * only flow of the document when null), [semantics] the switches to change from their defaults, by name and spec value
     * (FX-R3), and [checks] the checks to run: all when null, none when empty. The ZDLs are those the document's systems
     * win (NAV-R9), from the editor when open and otherwise read.
     *
     * @throws DocumentRequestException when the document is not open, not ZFL, or cannot be read
     * @throws InvalidRequestParamsException for an unknown flow, switch, value or check
     */
    suspend fun flowExploration(uri: String, flow: String? = null, semantics: Map<String, String>? = null, checks: List<String>? = null): String =
        explored(uri, flow, semantics, checks).exploration.toJson()

    /**
     * The state graph of one start of a flow of an open ZFL as the JSON of FX-R11 (`zenwave/flowStateGraph`). [start] is required when
     * the flow has several. The other parameters are those of [flowExploration], whose exploration it reuses when nothing changed.
     */
    suspend fun flowStateGraph(uri: String, flow: String? = null, start: String? = null, semantics: Map<String, String>? = null, checks: List<String>? = null): String =
        io.zenwave360.lsp.core.zfl.ZflExplorationViews.graph(explored(uri, flow, semantics, checks), start)

    /**
     * `{mermaid, start, trace}` of a trace of one start (`zenwave/flowTrace`): that of a [finding] with its last step marked with the
     * check, or the shortest one to [stateId], unmarked (FX-R12). One of the two is required.
     * @throws InvalidRequestParamsException for an unknown finding or state, or both or neither given
     */
    suspend fun flowTrace(
        uri: String, flow: String? = null, start: String? = null,
        finding: io.zenwave360.lsp.core.visualization.FlowFindingRef? = null, stateId: String? = null,
        semantics: Map<String, String>? = null, checks: List<String>? = null,
    ): String =
        io.zenwave360.lsp.core.zfl.ZflExplorationViews.trace(explored(uri, flow, semantics, checks), start, finding, stateId)

    private suspend fun explored(uri: String, flow: String?, semantics: Map<String, String>?, checks: List<String>?): io.zenwave360.lsp.core.zfl.ZflExplored {
        val inputs = zflForFlowRequest(uri)
        return inputs.module.keptWhileOpen(uri) { inputs.module.explore(inputs.snapshot, inputs.entry.parsedArtifact, inputs.related, flow, semantics, checks) }
    }

    /**
     * The walk of a flow of an open ZFL as the JSON of FV-R8 and FV-R9 (`zenwave/flowWalk`): its variants, with their findings, and what
     * each `end` line's members reach. [flow] is the first one of the document when null, the one the EventFlow views show; the ZDLs are those of [flowExploration].
     *
     * @throws DocumentRequestException when the document is not open, not ZFL, or cannot be read
     * @throws InvalidRequestParamsException for an unknown flow
     */
    suspend fun flowWalk(uri: String, flow: String? = null): String {
        val inputs = zflForFlowRequest(uri)
        return io.zenwave360.lsp.core.zfl.ZflWalkViews.toJson(inputs.module.keptWhileOpen(uri) { inputs.module.walk(inputs.snapshot, inputs.entry.parsedArtifact, inputs.related, flow) })
    }

    /**
     * `zenwave/dossier` (spec:flows/dossier#dos-r24): the selection, the outline and the document of a dossier file, which may not
     * exist yet, with the files they come from. [params] and the answer are the JSON of the request; nothing is kept of either.
     *
     * @throws InvalidRequestParamsException for malformed params, a selection that cannot be read included
     * @throws DocumentRequestException when the request has no selection and the dossier file cannot be read
     */
    suspend fun dossier(params: String): String {
        val request = DossierRequest(params)
        val uri = request.uri
        if (!uri.substringBefore('#').endsWith(".dossier.json")) {
            throw DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, "$uri is not a .dossier.json file")
        }
        val selection = request.selection ?: savedDossier(uri)
        val spellings = FileSpellings(workspaceDirectories)
        val dossier = spellings.inFolder(uri)
        val folder = DossierFinder.folderOf(dossier, workspaceFolders.map { spellings.of(it) })
        val files = DossierFinder(dossier, folder, dossierHost, spellings).find(selection.files, request.candidates, request.since, selection.from)
        return request.answer(files, selection)
    }

    /**
     * `zenwave/navigationMap` (spec:flows/navigation-map#nav-r13): `{graph, mermaid, problems}` of the event models in the folder of one
     * of them, open or not, also when that one is gone, or of the ones of a project when it is its `docs/project.md`. [params] and the answer are the JSON of the request.
     *
     * @throws InvalidRequestParamsException for malformed params
     * @throws DocumentRequestException when the document is not a file of an event model, or no event model is left in its folder
     */
    suspend fun navigationMap(params: String): String {
        val request = NavigationMapRequest(params)
        if (ProjectSourcesFinder.isProject(request.uri)) {
            val spellings = FileSpellings(workspaceDirectories)
            val project = spellings.of(request.uri)
            val folder = DossierFinder.folderOf(project, workspaceFolders.map { spellings.of(it) })
            return request.answer(DossierFinder(project, folder, dossierHost, spellings).find(emptyList(), request.candidates, null, from = "project.md"))
        }
        if (!mayBeEventModel(request.uri)) {
            throw DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, "${request.uri} is not a file of an event model")
        }
        // Whether somebody tells what changes on disk from here to the next request, which is only for the workspace folders.
        val watched = watchesFiles && workspaceFolders.any { WorkspaceFileRules.relativePath(it, request.uri) != null }
        return request.answer(eventModels, eventModelHost, watched)
    }

    /**
     * `zenwave/projectFiles` (spec:flows/project-spec#ps-r7): `{hasSpec, title, summary, files, iterations, boards, missing, problems}` of a `docs/project.md`,
     * open or not. [params] and the answer are the JSON of the request.
     *
     * @throws InvalidRequestParamsException for malformed params
     * @throws DocumentRequestException when the document is not a `docs/project.md`, or cannot be read
     */
    suspend fun projectFiles(params: String): String {
        val request = ProjectFilesRequest(params)
        if (!ProjectSourcesFinder.isProject(request.uri)) throw DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, "${request.uri} is not a docs/project.md")
        return request.answer(dossierHost, FileSpellings(workspaceDirectories))
    }

    /**
     * `zenwave/specTour` (spec:flows/spec-walkthrough#walk-r14): `{project, folder, tour, sources, context?}` of a use case of a project, or
     * of one of the files of its tour. [params] and the answer are the JSON of the request.
     *
     * @throws InvalidRequestParamsException for malformed params
     * @throws DocumentRequestException when the document is no use case of a project, nor a file of the tour of one
     */
    suspend fun specTour(params: String): String =
        io.zenwave360.lsp.core.dossier.SpecTourRequest(params).answer(dossierHost, FileSpellings(workspaceDirectories), workspaceFolders.toList())

    /** The selection a dossier file has; the default one when it does not exist or is empty. */
    private suspend fun savedDossier(uri: String): DossierSelection {
        fun unreadable(reason: String): Nothing = throw DocumentRequestException(DocumentFailureKind.DOCUMENT_UNREADABLE, "$uri cannot be read: $reason")
        val text = when (val read = dossierHost.read(uri)) {
            is ClosedRead.Text -> read.text.removePrefix(DossierFinder.BOM)
            // Not the default when the file may be there: a client would write it over what the file has.
            ClosedRead.Missing -> if (isAbsent(uri)) "" else unreadable("it is not certain that it does not exist")
            ClosedRead.Failed -> unreadable("it is not open and the server cannot open it")
        }
        if (text.isBlank()) return DossierSelection()
        return try {
            DossierRequest.selection(text)
        } catch (e: IllegalArgumentException) {
            unreadable(DossierRequest.firstLine(e))
        }
    }

    /** The nearest folder above it that can be listed does not have it, or not the folder it would be in. */
    private suspend fun isAbsent(uri: String): Boolean {
        var path = LoaderDocumentReader.loaderLocation(uri)
        while ('/' in path) {
            val name = path.substringAfterLast('/')
            val entries = workspaceDirectories.entries(path.removeSuffix(name))
            if (entries != null) return entries.none { it.name.equals(name, ignoreCase = true) }
            path = path.substringBeforeLast('/')
        }
        return false
    }

    private val dossierHost = object : DossierHost {
        override val directories get() = workspaceDirectories

        override fun openDocuments() = sessionStore.getAll().map { it.ref.uri }

        override suspend fun read(uri: String): ClosedRead = sessionStore.get(uri)?.let { ClosedRead.Text(it.text) }
            // A `@zdl` may name a `zenwave:` or an allowed `http(s)` address, read as for the other requests about a flow.
            ?: if (uri.startsWith("file:")) readClosedFile(uri) else readUnopened(uri)?.let { ClosedRead.Text(it) } ?: ClosedRead.Failed

        override fun namedBySpec(uri: String) {
            AbsoluteUriPolicy.parse(uri)?.let { lock.write { specAddresses += it.url } }
        }

        override fun zdlAlternatives(uri: String, text: String): List<List<String>> {
            val snapshot = sessionStore.get(uri)
            val entry = if (snapshot != null) getOrBuildCacheEntry(snapshot) else buildCacheEntry(DocumentSnapshot(DocumentRef(uri, "", UNOPENED_VERSION), text))
            if (entry.processingFailure != null) return emptyList()
            return entry.module?.linkAlternatives(snapshot ?: DocumentSnapshot(DocumentRef(uri, "", UNOPENED_VERSION), text), entry.parsedArtifact).orEmpty()
        }
    }

    private class FlowRequestInputs(
        val module: io.zenwave360.lsp.core.zfl.ZflLanguageModule,
        val snapshot: DocumentSnapshot,
        val entry: DocumentCacheEntry,
        val related: RelatedDocuments,
    )

    private suspend fun zflForFlowRequest(uri: String): FlowRequestInputs {
        val snapshot = sessionStore.get(uri)
            ?: throw DocumentRequestException(DocumentFailureKind.DOCUMENT_NOT_FOUND, "$uri is not open")
        val entry = getOrBuildCacheEntry(snapshot)
        entry.processingFailure?.let { failure ->
            throw DocumentRequestException(DocumentFailureKind.DOCUMENT_UNREADABLE, "$uri could not be processed: $failure", entry.diagnostics)
        }
        val module = entry.module as? io.zenwave360.lsp.core.zfl.ZflLanguageModule
            ?: throw DocumentRequestException(DocumentFailureKind.UNSUPPORTED_DOCUMENT, "$uri is not a ZFL document")
        if (entry.diagnostics.any { it.preventsReading() }) {
            throw DocumentRequestException(DocumentFailureKind.DOCUMENT_UNREADABLE, "$uri has errors", entry.diagnostics)
        }
        return FlowRequestInputs(module, snapshot, entry, relatedDocuments(uri, module.linkDependencies(snapshot, entry.parsedArtifact)))
    }

    fun completion(uri: String, position: Position): List<CompletionItem> =
        withEntry(uri) { entry, snapshot ->
            entry.module?.takeUnless { entry.processingFailure != null || !it.capabilities.supportsCompletion }
                ?.completion(snapshot, position, entry.parsedArtifact)
        } ?: emptyList()

    /** The inlay hints of an open document inside [range] (all when null), from the ZDLs it links, open or read. */
    suspend fun inlayHints(uri: String, range: Range? = null): List<io.zenwave360.lsp.core.contracts.InlayHint> {
        val snapshot = sessionStore.get(uri) ?: return emptyList()
        val entry = getOrBuildCacheEntry(snapshot)
        val module = entry.module?.takeUnless { entry.processingFailure != null } ?: return emptyList()
        val related = relatedDocuments(uri, module.linkDependencies(snapshot, entry.parsedArtifact))
        return module.keptWhileOpen(uri) { module.inlayHints(snapshot, entry.parsedArtifact, related) }.filter { hint ->
            range == null || (hint.position.line in range.start.line..range.end.line)
        }
    }

    /** The code actions for the diagnostics of an open document that touch [range]. */
    fun codeActions(uri: String, range: Range): List<CodeAction> =
        withEntry(uri) { entry, snapshot ->
            val touching = entry.diagnostics.filter { it.range.touches(range) }
            if (touching.isEmpty()) return@withEntry emptyList()
            entry.module?.takeUnless { entry.processingFailure != null || !it.capabilities.supportsCodeActions }
                ?.codeActions(snapshot, touching, entry.parsedArtifact)
        }.orEmpty() + conflictFixes(uri).filter { fix -> fix.diagnostics.any { it.range.touches(range) } }

    /** None when they were worked out for another text than the one of now: their edits would go to other places. */
    private fun conflictFixes(uri: String): List<CodeAction> =
        lock.read { conflictFixes[FileUris.key(uri)] }?.takeIf { it.text == sessionStore.get(uri)?.text }?.actions.orEmpty()

    private fun Range.touches(other: Range): Boolean {
        fun Position.after(o: Position) = line > o.line || (line == o.line && character > o.character)
        return !start.after(other.end) && !other.start.after(end)
    }

    fun hierarchy(uri: String): List<HierarchyNode> =
        withEntry(uri) { entry, snapshot ->
            getOrComputeHierarchy(entry, snapshot)
        } ?: emptyList()

    /**
     * The conceptual hierarchy of a document for `zenwave/hierarchy`, open or not.
     *
     * An open document is answered from the editor's content; any other document the server reads itself
     * through its [DocumentReader]. Nodes may point at other documents the hierarchy draws on (a ZFL system's
     * services in the ZDL it annotates); those too come from the editor when open and are otherwise read, and a
     * related document that cannot be reached leaves its nodes where the requested document declares them.
     *
     * A document no language module builds hierarchies for answers with an empty list, without being read.
     *
     * @throws DocumentRequestException `documentNotFound` when the document is not open and cannot be read
     */
    suspend fun conceptualHierarchy(uri: String): List<HierarchyNode> {
        val open = sessionStore.get(uri)
        val snapshot: DocumentSnapshot
        val entry: DocumentCacheEntry
        if (open != null) {
            snapshot = open
            entry = getOrBuildCacheEntry(open)
        } else {
            if (!mayHaveHierarchy(uri)) return emptyList()
            val text = readUnopened(uri) ?: throw DocumentRequestException(
                DocumentFailureKind.DOCUMENT_NOT_FOUND,
                unopenedFailure(uri),
            )
            snapshot = DocumentSnapshot(DocumentRef(uri, "", UNOPENED_VERSION), text)
            entry = buildCacheEntry(snapshot)
        }
        val module = entry.module?.takeUnless { entry.processingFailure != null } ?: return emptyList()
        if (!module.capabilities.supportsHierarchy) return emptyList()
        val dependencies = module.hierarchyDependencies(snapshot, entry.parsedArtifact).distinct().filter { it != uri }
        if (dependencies.isEmpty()) {
            return if (open != null) getOrComputeHierarchy(entry, snapshot) else module.hierarchy(snapshot, entry.parsedArtifact)
        }
        // A `zenwave:` document draws only on what it imports (AR-R9); the others are read as any unopened document.
        val fromZenwave = uri.startsWith(ZENWAVE_SCHEME)
        val imported = if (fromZenwave) readImports(snapshot) else emptyMap()
        val related = dependencies.mapNotNull { dependency ->
            val document = sessionStore.get(dependency)
                ?: (if (fromZenwave) imported[ZenwaveResources.parse(dependency)?.address ?: dependency] else readUnopened(dependency))
                    ?.let { DocumentSnapshot(DocumentRef(dependency, "", UNOPENED_VERSION), it) }
            document?.let { dependency to it }
        }.toMap()
        // Not cached: the result depends on documents whose changes this entry does not track.
        return module.hierarchy(snapshot, entry.parsedArtifact, if (fromZenwave) RelatedDocuments(related) else withThoseOfTheProject(uri, related))
    }

    /**
     * The symbol declared or referenced at a position of an open document (`zenwave/symbolAt`), as the
     * `(uri, semanticId)` pair `forwardReferences` and `reverseReferences` take; null when there is none.
     *
     * The language module's symbol at the position (what hover reports) is used when the cross-reference index
     * records nothing around the position, records that same symbol, or records only something enclosing it;
     * otherwise the innermost cross-reference recorded at the position is used, so the id is one the reference
     * requests know.
     *
     * @throws DocumentRequestException `documentNotFound` when the document is not open
     */
    fun symbolAt(uri: String, position: Position): SymbolAtPosition? {
        val snapshot = sessionStore.get(uri)
            ?: throw DocumentRequestException(DocumentFailureKind.DOCUMENT_NOT_FOUND, "$uri is not open")
        val entry = getOrBuildCacheEntry(snapshot)
        val hover = entry.module?.takeUnless { entry.processingFailure != null }?.hover(snapshot, position, entry.parsedArtifact)
        val indexed = getOrComputeCrossReferenceContributions(entry, snapshot)
            .filter { it.sourceUri == uri && it.sourceRange?.contains(position) == true }
            .minByOrNull { it.sourceRange!!.size() }
        val preferHover = hover != null && (
            indexed == null ||
                hover.documentSymbol.referenceId == indexed.sourceSemanticId ||
                hover.range?.let { indexed.sourceRange!!.encloses(it) && it != indexed.sourceRange } == true
            )
        return when {
            preferHover -> SymbolAtPosition(uri = uri, semanticId = hover!!.documentSymbol.referenceId, range = hover.range)
            indexed != null -> SymbolAtPosition(uri = uri, semanticId = indexed.sourceSemanticId, range = indexed.sourceRange)
            else -> null
        }
    }

    private fun mayHaveHierarchy(uri: String): Boolean {
        if (uri.startsWith(ZENWAVE_SCHEME) && !DocumentImports.isModelDocument(uri)) return false
        val path = uri.substringBefore('#').substringBefore('?')
        return modules.any { module ->
            module.capabilities.supportsHierarchy && module.capabilities.extensions.any { path.endsWith(it) }
        }
    }

    /** A closed local file as the background index reads it: its text, or whether it is missing or unreadable. */
    private suspend fun readClosedFile(uri: String): ClosedRead =
        try {
            ClosedRead.Text(documentReader.read(uri))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is Error && e !is NotImplementedError) throw e
            if (isMissingFile(e)) ClosedRead.Missing else ClosedRead.Failed
        }

    /** The content of a document that is not open, or null when it cannot be reached. */
    private suspend fun readUnopened(uri: String): String? =
        try {
            when {
                // AR-R9: a `zenwave:` address is read by the server itself, through the declared-only check and the cache.
                uri.startsWith(ZENWAVE_SCHEME) -> resources().read(uri).content
                // The same allow-list as stat/read, including every redirect. A refusal returns null and fetches nothing.
                // The one exception is the project manifest itself: the client named that address, and openWorkspace
                // already loaded it. Hierarchy uses that text, so an empty allow-list does not hide the open manifest.
                AbsoluteUriPolicy.isAbsoluteHttp(uri) -> {
                    openedProjectManifest(uri) ?: run {
                        val canonical = AbsoluteUriPolicy.parse(uri) ?: throw AbsoluteUriNotAllowed(uri, null)
                        val mayAsk = credentials.enabled && lock.read { canonical.url in specAddresses }
                        if (mayAsk) AbsoluteCredentials(credentials, credentialHttp).readOfSpec(resourceSettings.allowedDomains, canonical)
                        else AbsoluteHttpReads.read(absoluteHttp, resourceSettings.allowedDomains, canonical)
                    }
                }
                // A file: URI whose path is an http(s) URL is not a file and is not fetched, even when the host is allowed.
                LoaderDocumentReader.refusesHttp(uri) -> throw DocumentUnreachableException(
                    ZenwaveResourceService.redact(LoaderDocumentReader.displayUri(uri)),
                    "an http(s) URL is not read as a file",
                )
                else -> documentReader.read(uri)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } catch (e: Throwable) {
            // Kotlin/JS: a JavaScript error thrown by a loader (no fs, a failed fetch) is not an Exception.
            if (e is Error && e !is NotImplementedError) throw e
            null
        }

    /** A missing document. A disguised `http(s)` URL is decoded once before redaction, so an encoded user info or query does not survive. */
    private fun unopenedFailure(uri: String): String {
        val shown = if (LoaderDocumentReader.refusesHttp(uri)) LoaderDocumentReader.displayUri(uri) else uri
        return ZenwaveResourceService.redact("$shown is not open and cannot be read")
    }

    private class ImportRun {
        var reads = 0
        val visited = mutableSetOf<String>()

        /** The documents read or about to be read, counted against the cap before anything is read. */
        val reserved = mutableSetOf<String>()
        val failures = mutableMapOf<String, Throwable>()
    }

    private class Followed(val import: DocumentImport, val content: ResourceContent?, val failure: Throwable?)

    private class Followings(val followed: List<Followed>, val skipped: DocumentImport?)

    private suspend fun <T> orNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Kotlin/JS: a JavaScript error thrown by a loader is not an Exception.
            if (e is Error && e !is NotImplementedError) throw e
            null
        }

    /**
     * Reads the imports written in [text], the content the server itself read for [base] (never the editor's text:
     * AR-R3 opens its door only for content already read). A reference is read once per document, and no more than
     * [MAX_IMPORTS_PER_DOCUMENT] per document, [MAX_IMPORT_READS] per [run] and [MAX_IMPORTED_DOCUMENTS] documents:
     * the caps are checked before anything is read, and the first import left alone is reported in `skipped`. A
     * failure is remembered for the run, so a target that failed is not asked for again by another document.
     */
    private suspend fun follow(base: String, text: String, run: ImportRun): Followings {
        run.reserved += base
        val seen = mutableSetOf<String>()
        val followed = mutableListOf<Followed>()
        var skipped: DocumentImport? = null
        var perDocument = 0
        for (import in DocumentImports.inText(text)) {
            if (!DocumentImports.isModelDocument(import.reference) || !seen.add(import.reference)) continue
            val target = ZenwaveResources.resolveReference(base, import.reference)
            if (target != null && target in run.visited) continue
            if (perDocument >= MAX_IMPORTS_PER_DOCUMENT || run.reads >= MAX_IMPORT_READS || run.reserved.size >= MAX_IMPORTED_DOCUMENTS) {
                if (skipped == null) skipped = import
                continue
            }
            val key = target ?: "$base ${import.reference}"
            run.failures[key]?.let {
                followed += Followed(import, null, it)
                continue
            }
            perDocument += 1
            run.reads += 1
            if (target != null) run.reserved += target
            try {
                if (AbsoluteUriPolicy.isAbsoluteHttp(import.reference)) {
                    throw absoluteImportRefusal(import.reference)
                }
                followed += Followed(import, resources().readImport(base, import.reference), null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (e is Error && e !is NotImplementedError) throw e
                run.failures[key] = e
                followed += Followed(import, null, e)
            }
        }
        return Followings(followed, skipped)
    }

    /** The texts of the documents [snapshot] imports, by normalised address; one that cannot be read is left out. */
    private suspend fun readImports(snapshot: DocumentSnapshot): Map<String, String> {
        val base = snapshot.ref.uri
        val text = orNull { resources().read(base).content } ?: return emptyMap()
        return follow(base, text, ImportRun()).followed.mapNotNull { followed ->
            followed.content?.let { (ZenwaveResources.parse(it.uri)?.address ?: it.uri) to it.content }
        }.toMap()
    }

    /**
     * The diagnostics of a `zenwave:` document with the documents it imports, directly or not (AR-R9).
     *
     * The imports are those of the content the server read for the document, not of the editor's text. Each is read
     * by the server itself through [ZenwaveResourceService.readImport]: the importing document is the base of the
     * reference, and the declared-only check and the cache are those of `zenwave/readResource`. An import that is
     * not allowed, or cannot be read, is a diagnostic on the import; so is the first import left unread by a limit.
     * Only `zdl`, `zfl` and `zw` imports are read and processed (AR-R8).
     *
     * The result holds the full list for [uri] (its own diagnostics and the import problems), and the list of each
     * imported document the client has not opened, which the client shows as the documents' own.
     * [ImportDiagnostics.cleared] holds the documents an earlier result listed that no open document imports any more.
     * Empty for another scheme, for a document that is not open, and when a newer run or change superseded this one.
     */
    suspend fun importDiagnostics(uri: String): ImportDiagnostics = computeImportDiagnostics(uri, null)

    /**
     * As [importDiagnostics], handing the result to [publish] while it is still the latest for [uri], so that two
     * runs never publish out of order. [publish] must not call back into the server.
     */
    suspend fun publishImportDiagnostics(uri: String, publish: (ImportDiagnostics) -> Unit) {
        computeImportDiagnostics(uri, publish)
    }

    private suspend fun computeImportDiagnostics(uri: String, publish: ((ImportDiagnostics) -> Unit)?): ImportDiagnostics {
        // A document that is not a model document is neither read nor processed (AR-R8).
        if (!uri.startsWith(ZENWAVE_SCHEME) || !DocumentImports.isModelDocument(uri)) return ImportDiagnostics()
        val root = sessionStore.get(uri) ?: return ImportDiagnostics()
        val version = root.ref.version
        val token = lock.write {
            importRunCounter += 1
            importRuns[uri] = importRunCounter
            importRunCounter
        }
        fun current() = lock.read { importRuns[uri] == token } && sessionStore.get(uri)?.ref?.version == version

        val run = ImportRun().also { it.visited += uri }
        val all = linkedMapOf<String, List<Diagnostic>>()
        val queue = ArrayDeque<Triple<DocumentSnapshot, DocumentCacheEntry, String?>>()
        queue.add(Triple(root, getOrBuildCacheEntry(root), orNull { resources().read(uri).content }))
        while (queue.isNotEmpty()) {
            if (!current()) return ImportDiagnostics()
            val (snapshot, entry, text) = queue.removeFirst()
            val problems = mutableListOf<Diagnostic>()
            if (text != null && entry.module != null && entry.processingFailure == null) {
                val followings = follow(snapshot.ref.uri, text, run)
                for (item in followings.followed) {
                    val content = item.content
                    if (content == null) {
                        problems += importProblem(snapshot.ref.uri, item.import, item.failure!!)
                        continue
                    }
                    if (!run.visited.add(content.uri)) continue
                    val open = sessionStore.get(content.uri)
                    val imported = open ?: DocumentSnapshot(DocumentRef(content.uri, "", UNOPENED_VERSION), content.content)
                    queue.add(Triple(imported, if (open != null) getOrBuildCacheEntry(open) else buildCacheEntry(imported), content.content))
                }
                followings.skipped?.let { problems += limitProblem(snapshot.ref.uri, it) }
            }
            all[snapshot.ref.uri] = entry.diagnostics + problems
        }
        return lock.write {
            if (importRuns[uri] != token || sessionStore.get(uri)?.ref?.version != version) return@write ImportDiagnostics()
            val now = all.keys - uri
            val before = importedBy[uri].orEmpty()
            importedBy[uri] = now
            now.forEach { importedDiagnostics[it] = all.getValue(it) }
            // Another root's retained copy of this document is refreshed by this document's own reading.
            if (importedBy.values.any { uri in it }) importedDiagnostics[uri] = all.getValue(uri)
            val cleared = (before - now).filterTo(linkedSetOf()) { releasable(it) }
            val published = linkedMapOf<String, List<Diagnostic>>()
            all.forEach { (address, diagnostics) -> if (address == uri || sessionStore.get(address) == null) published[address] = diagnostics }
            ImportDiagnostics(published, cleared).also { publish?.invoke(it) }
        }
    }

    /** True when no open document imports [address] any more and the client has not opened it: it is forgotten. Under the lock. */
    private fun releasable(address: String): Boolean {
        if (importedBy.values.any { address in it } || sessionStore.get(address) != null) return false
        importedDiagnostics.remove(address)
        return true
    }

    /**
     * Ends the imports of [uri] when it closes, so that nothing leaks and a run still in flight is dropped. Returns the
     * imported documents to clear: those no other open document imports and the client has not opened.
     */
    fun releaseImports(uri: String): Set<String> =
        lock.write {
            importRuns.remove(uri)
            importedBy.remove(uri).orEmpty().filterTo(linkedSetOf()) { releasable(it) }
        }

    /**
     * What an open document still imports of [uri] says about it: the diagnostics to show for [uri] when the client
     * closes it, instead of clearing them. Null when no open document imports it.
     */
    fun importedDiagnosticsFor(uri: String): List<Diagnostic>? =
        lock.read { if (importedBy.values.any { uri in it }) importedDiagnostics[uri] else null }

    /**
     * An import whose reference is an absolute `http(s)` URI. Owner-relative imports never fetch one. A reference
     * the policy rejects is `resourceNotAllowed` and is not requested; one it accepts is still not an owner-relative
     * path, so it stays `resourceNotDeclared` and is not requested either.
     */
    private fun absoluteImportRefusal(reference: String): ResourceRequestException {
        val canonical = AbsoluteUriPolicy.parse(reference)
        if (canonical == null || !AbsoluteUriPolicy.allows(resourceSettings.allowedDomains, canonical)) {
            val host = canonical?.host ?: "(none)"
            return ResourceRequestException(
                ResourceFailureKind.NOT_ALLOWED,
                "The absolute URI is not served: host '$host' is not an allowed domain",
            )
        }
        return ResourceRequestException(
            ResourceFailureKind.NOT_DECLARED,
            "The address is not served: the reference leaves the owner's content",
        )
    }

    private fun limitProblem(uri: String, import: DocumentImport) = Diagnostic(
        uri = uri,
        range = Range(Position(import.line, import.start), Position(import.line, import.end)),
        severity = io.zenwave360.lsp.core.contracts.DiagnosticSeverity.WARNING,
        message = "Further imports were not followed: at most $MAX_IMPORTS_PER_DOCUMENT per document, " +
            "$MAX_IMPORT_READS per reading and $MAX_IMPORTED_DOCUMENTS documents",
        code = "import-limit",
    )

    private fun importProblem(uri: String, import: DocumentImport, error: Throwable): Diagnostic {
        val denied = (error as? ResourceRequestException)?.kind == ResourceFailureKind.NOT_DECLARED
        val reason = error.message ?: error::class.simpleName.orEmpty()
        return Diagnostic(
            uri = uri,
            range = Range(Position(import.line, import.start), Position(import.line, import.end)),
            severity = io.zenwave360.lsp.core.contracts.DiagnosticSeverity.ERROR,
            // The reference is client-written text and may carry user info or a token: redact the whole message.
            message = ZenwaveResourceService.redact(
                if (denied) "Import ${import.reference} is not allowed: $reason" else "Import ${import.reference} cannot be read: $reason",
            ),
            code = if (denied) "import-not-declared" else "import-unreadable",
        )
    }

    fun format(uri: String): String? =
        withEntry(uri) { entry, snapshot -> entry.module?.takeUnless { entry.processingFailure != null }?.format(snapshot) }

    /**
     * Rewrites the systems block of an open ZFL document (`zenwave/organizeZflServices`).
     *
     * [mode] is `full` (the default, including when it is absent) or `additive`.
     * Null when the document is not open, is not ZFL, or has errors.
     *
     * @throws io.zenwave360.lsp.core.visualization.InvalidRequestParamsException for an unknown mode
     */
    fun organizeZflServices(uri: String, mode: String? = null): String? {
        val organizationMode = parseOrganizeMode(mode)
        return withEntry(uri) { entry, snapshot ->
            (entry.module.takeUnless { entry.processingFailure != null } as? io.zenwave360.lsp.core.zfl.ZflLanguageModule)
                ?.organizeServices(snapshot, entry.parsedArtifact, organizationMode)
        }
    }

    /**
     * The ordered preview representations of an open ZDL or ZFL document (`zenwave/preview`).
     *
     * @throws DocumentRequestException when the document is not open, not ZDL or ZFL, or cannot be read
     * @throws io.zenwave360.lsp.core.visualization.InvalidRequestParamsException for an unknown sequence render mode
     */
    fun preview(uri: String, sequenceRenderMode: String? = null, mode: String? = null, sequenceTree: Boolean = false, representationId: String? = null): PreviewResult {
        ModelVisualizations.parseSequenceRenderMode(sequenceRenderMode)
        ModelVisualizations.parsePreviewMode(mode)
        return visualizations.preview(visualizedDocument(uri), sequenceRenderMode, mode, sequenceTree, representationId)
    }

    /**
     * Makes the plugin catalogue in [catalogueJson] the one `.zw` previews describe plugins with (MP-R16); previews are
     * not cached, so the next one uses it.
     *
     * @throws IllegalArgumentException when it is not a plugin catalogue; the current one is kept
     */
    fun replacePluginCatalogue(catalogueJson: String) = pluginCatalogues.replace(catalogueJson)

    /**
     * The laid-out flow and service view models of an open ZFL document (`zenwave/eventFlowViews`).
     *
     * @throws DocumentRequestException when the document is not open, not ZFL, or cannot be read
     */
    suspend fun eventFlowViews(uri: String, variant: String? = null, positions: Map<String, SavedPoint>? = null, lanes: String? = null): EventFlowViews =
        visualizations.eventFlowViews(visualizedDocument(uri), variant, positions, lanes?.let {
            FlowLanes.fromWire(it) ?: throw InvalidRequestParamsException("unknown lanes: $it")
        })

    private fun visualizedDocument(uri: String): VisualizedDocument {
        val snapshot = sessionStore.get(uri)
            ?: throw DocumentRequestException(DocumentFailureKind.DOCUMENT_NOT_FOUND, "$uri is not open")
        val entry = getOrBuildCacheEntry(snapshot)
        entry.processingFailure?.let { failure ->
            throw DocumentRequestException(
                DocumentFailureKind.DOCUMENT_UNREADABLE,
                "$uri could not be processed: $failure",
                entry.diagnostics,
            )
        }
        return VisualizedDocument(snapshot, entry.module?.languageId, entry.diagnostics)
    }

    /**
     * What the symbol references. Each result carries the place in its document when it is known: recorded with
     * the reference, or declared in the target document when that is open.
     */
    fun forwardReferences(uri: String, semanticId: String): List<NavigationTarget> {
        val snapshot = sessionStore.get(uri) ?: return crossReferenceIndex.forwardReferences(uri, semanticId)
        val entry = getOrBuildCacheEntry(snapshot)
        return getOrComputeCrossReferenceContributions(entry, snapshot)
            .filter { it.sourceUri == uri && it.sourceSemanticId == semanticId }
            .map { it.toForwardTarget(it.targetRange ?: declaredTargetRange(it)) }
    }

    private fun declaredTargetRange(contribution: CrossReferenceContribution): Range? {
        val semanticId = contribution.targetSemanticId ?: return null
        val target = sessionStore.get(contribution.targetUri) ?: return null
        val entry = getOrBuildCacheEntry(target)
        return entry.module?.takeUnless { entry.processingFailure != null }?.declarationRange(target, entry.parsedArtifact, semanticId)
    }

    fun reverseReferences(uri: String, semanticId: String): List<NavigationTarget> =
        crossReferenceIndex.reverseReferences(uri, semanticId)

    fun attachWorkspace(workspace: WorkspaceArchitecturePlane) {
        lock.write {
            architecturePlane = workspace
            workspaceStatus = WorkspaceStatus(WorkspaceState.READY, workspaceStatus.manifestUri)
        }
    }

    /** The remote manifest name and allowed domains from `initializationOptions.zenwave` (AR-Q1, AR-Q4). */
    fun applyResourceSettings(settings: ZenwaveResourceSettings) {
        resourceSettings = settings
    }

    /**
     * Records [manifestUri] before [openWorkspace] runs.
     *
     * `initialize` starts the open and returns without waiting, and `zenwave/hierarchy` of that same address
     * can arrive while the fetch is still in flight. The hierarchy waits for the text the open produces.
     */
    fun expectProjectManifest(manifestUri: String): Long =
        lock.write {
            workspaceStatus = WorkspaceStatus(WorkspaceState.BUILDING, manifestUri)
            val opening = manifestOpening
            if (opening == null || opening.isCompleted) manifestOpening = CompletableDeferred()
            revisionUnclaimed = true
            ++openRevision
        }

    /**
     * Opens the project manifest. Opens are revision-gated: the latest one asked for wins, and an open that
     * finishes after a newer one was asked for changes nothing and returns the status as it stands.
     * [revision] is what [expectProjectManifest] returned; without it, the open claims the revision a pending
     * expectation made, or asks for a new one.
     */
    suspend fun openWorkspace(manifestUri: String, revision: Long? = null): WorkspaceStatus {
        val settings = resourceSettings
        var mine = 0L
        val opening = lock.write {
            mine = when {
                revision != null -> revision
                revisionUnclaimed -> openRevision
                else -> ++openRevision
            }
            if (mine == openRevision) revisionUnclaimed = false
            workspaceStatus = WorkspaceStatus(WorkspaceState.BUILDING, manifestUri)
            val current = manifestOpening
            if (current != null && !current.isCompleted) current
            else CompletableDeferred<String?>().also { manifestOpening = it }
        }
        return try {
            val workspace = workspaceOpener(manifestUri, settings)
            val text = workspace.resources?.openedManifestText(manifestUri)
            val installed = lock.write {
                if (mine != openRevision) return@write null
                architecturePlane = workspace
                workspaceStatus = WorkspaceStatus(WorkspaceState.READY, manifestUri)
                workspaceStatus
            }
            if (installed == null) lock.read { workspaceStatus } else installed.also { opening.complete(text) }
        } catch (error: CancellationException) {
            if (lock.read { mine == openRevision }) opening.complete(null)
            throw error
        } catch (error: Throwable) {
            // Throwable: a failed fetch in JavaScript is not an Exception, and must not leave the status BUILDING.
            // The reason is redacted before it is stored or logged: an http(s) manifest URL can carry user info.
            val reason = ZenwaveResourceService.redact(
                error.message ?: error::class.simpleName ?: "the workspace could not be opened",
            )
            val status = lock.write {
                if (mine != openRevision) return@write null
                architecturePlane = null
                workspaceStatus = WorkspaceStatus(
                    state = WorkspaceState.FAILED,
                    manifestUri = manifestUri,
                    message = reason,
                )
                workspaceStatus
            }
            if (status == null) {
                lock.read { workspaceStatus }
            } else {
                opening.complete(null)
                log("Could not open the workspace manifest: $reason")
                status
            }
        }
    }

    /**
     * The text [openWorkspace] loaded for the project manifest, when [uri] is that address.
     * Any other absolute URL stays on the allow-list. The document reader never fetches this URL.
     */
    private suspend fun openedProjectManifest(uri: String): String? {
        val (status, opening) = lock.read { workspaceStatus to manifestOpening }
        val manifest = status.manifestUri ?: return null
        if (!isProjectManifest(uri, manifest)) return null
        return when (status.state) {
            WorkspaceState.READY -> lock.read { architecturePlane }?.resources?.openedManifestText(uri)
            WorkspaceState.BUILDING -> opening?.await()
            else -> null
        }
    }

    private fun isProjectManifest(uri: String, manifest: String): Boolean {
        if (uri == manifest) return true
        val asked = AbsoluteUriPolicy.identity(uri) ?: return false
        val opened = AbsoluteUriPolicy.identity(manifest) ?: return false
        return asked == opened
    }

    /**
     * The manifest address to open again when one of [changes] touches the project manifest in use, else null.
     * A manifest at an `http(s)` address is never touched by a file change.
     */
    fun manifestTouchedBy(changes: List<WatchedFileChange>): String? {
        val manifest = lock.read { workspaceStatus.manifestUri } ?: return null
        if (!manifest.startsWith("file:")) return null
        return manifest.takeIf { changes.any { isProjectManifest(it.uri, manifest) } }
    }

    /**
     * Builds the architecture again from [manifestUri], or from the manifest in use when null, the way `initialize`
     * does: the status goes BUILDING, then READY or FAILED. Returns the open documents, whose diagnostics are to be
     * published again. Does nothing when there is no manifest to open.
     */
    suspend fun reloadWorkspace(manifestUri: String? = null, revision: Long? = null): List<DocumentSnapshot> {
        val target = manifestUri ?: lock.read { workspaceStatus.manifestUri } ?: return emptyList()
        // A newer reload was asked for while this one waited: it publishes the diagnostics, this one is dropped.
        if (revision != null && lock.read { revision != openRevision }) return emptyList()
        openWorkspace(target, revision)
        return if (revision != null && lock.read { revision != openRevision }) emptyList() else sessionStore.getAll()
    }

    /**
     * `workspace/didChangeConfiguration`: the manifest address the settings carry, when it is new, else null.
     * The caller then calls [reloadWorkspace] with it.
     */
    fun manifestSwitchedBy(settingsManifestUri: String?): String? {
        val wanted = settingsManifestUri?.takeIf { it.isNotBlank() } ?: return null
        val current = lock.read { workspaceStatus.manifestUri }
        return wanted.takeUnless { current != null && isProjectManifest(wanted, current) }
    }

    fun workspaceStatus(): WorkspaceStatus = lock.read { workspaceStatus }

    /** `zenwave/statResource` (AR-R4). With no manifest open, nothing is declared, so every address is refused. */
    suspend fun statResource(uri: String): ResourceStat = resources().stat(uri)

    /** `zenwave/readResource` (AR-R5). */
    suspend fun readResource(uri: String): ResourceContent = resources().read(uri)

    private fun resources(): ZenwaveResourceService {
        val (plane, status) = lock.read { architecturePlane to workspaceStatus }
        return plane?.resources ?: throw ResourceRequestException(
            ResourceFailureKind.NOT_DECLARED,
            closedManifestMessage(status),
        )
    }

    /**
     * The refusal used when no manifest is open. A failed open appends its redacted reason, so the client
     * sees why `file:///c%3A/...` did not open instead of only "no architecture manifest is open".
     */
    private fun closedManifestMessage(status: WorkspaceStatus): String {
        val base = "The address is not served: no architecture manifest is open"
        val reason = status.message?.takeIf { status.state == WorkspaceState.FAILED && it.isNotBlank() }
        return if (reason == null) base else "$base: $reason"
    }

    suspend fun conceptsAt(documentSymbol: DocumentSymbolRef): List<ArchitectureConceptRef> =
        conceptSearch(documentSymbol).elements

    suspend fun conceptsAt(uri: String, position: Position): List<ArchitectureConceptRef> =
        conceptAt(uri, null, position).concepts

    private suspend fun conceptSearch(documentSymbol: DocumentSymbolRef): ArchitectureConceptSearchResult =
        lock.read { architecturePlane }?.conceptsAt(documentSymbol) ?: ArchitectureConceptSearchResult(emptyList(), false)

    /**
     * `zenwave/conceptAt`: the concepts of the resolved architecture at a semantic path or a position, whether the
     * list was cut by the limit, and whether an architecture is resolved at all (spec:flows/lsp-visualization-requests).
     */
    suspend fun conceptAt(uri: String, semanticPath: String?, position: Position?): ConceptAtResult {
        val plane = lock.read { architecturePlane }
        val resolved = plane != null
        val symbol = when {
            semanticPath != null -> DocumentSymbolRef(uri = uri, semanticPath = semanticPath)
            position != null -> hover(uri, position)?.documentSymbol
            else -> null
        }
        val search = symbol?.let { plane?.conceptsAt(it) } ?: ArchitectureConceptSearchResult(emptyList(), false)
        return ConceptAtResult(search.elements, search.truncated, resolved)
    }

    private fun rebuildCache(uri: String) {
        val snapshot = sessionStore.get(uri) ?: return
        val entry = getOrBuildCacheEntry(snapshot, forceRefresh = true)
        forgetContributions(uri)
        val contributions = getOrComputeCrossReferenceContributions(entry, snapshot)
        if (contributions.isNotEmpty()) {
            crossReferenceIndex.index(contributions)
        }
    }

    private fun <T> withEntry(uri: String, block: (DocumentCacheEntry, DocumentSnapshot) -> T): T? {
        val snapshot = sessionStore.get(uri) ?: return null
        val entry = getOrBuildCacheEntry(snapshot)
        return block(entry, snapshot)
    }

    private fun resolveModule(snapshot: DocumentSnapshot): LanguageModule? {
        val byLanguageId = modules.firstOrNull { it.languageId == snapshot.ref.languageId }
        if (byLanguageId != null) return byLanguageId

        return modules
            .mapIndexedNotNull { index, module ->
                if (!module.canHandle(snapshot.ref.uri, snapshot.text)) return@mapIndexedNotNull null
                val specificity = module.capabilities.extensions
                    .filter { snapshot.ref.uri.endsWith(it) }
                    .maxOfOrNull { it.length }
                    ?: 0
                Triple(specificity, -index, module)
            }
            .sortedWith(compareByDescending<Triple<Int, Int, LanguageModule>> { it.first }.thenByDescending { it.second })
            .firstOrNull()
            ?.third
    }

    private fun getOrBuildCacheEntry(snapshot: DocumentSnapshot, forceRefresh: Boolean = false): DocumentCacheEntry =
        run {
            if (!forceRefresh) {
                lock.read {
                    parsedCache[FileUris.key(snapshot.ref.uri)]
                        ?.takeIf { it.version == snapshot.ref.version }
                }?.let { return it }
            }
            lock.write {
                if (!forceRefresh) {
                    parsedCache[FileUris.key(snapshot.ref.uri)]
                        ?.takeIf { it.version == snapshot.ref.version }
                        ?.let { return@write it }
                }
                buildCacheEntry(snapshot).also { parsedCache[FileUris.key(snapshot.ref.uri)] = it }
            }
        }

    private fun buildCacheEntry(snapshot: DocumentSnapshot): DocumentCacheEntry {
        // AR-R8: only zdl, zfl and zw documents under the scheme are model documents; OpenAPI, AsyncAPI and Markdown
        // are never parsed (LVR-R15: an OpenAPI file once stalled lsp-js).
        if (snapshot.ref.uri.startsWith(ZENWAVE_SCHEME) && !DocumentImports.isModelDocument(snapshot.ref.uri)) {
            return DocumentCacheEntry(snapshot.ref.uri, snapshot.ref.version, null, emptyList(), null)
        }
        // Whatever its text looks like, or the language the editor gives it, no module answers for one that may be an event model.
        if (mayBeEventModel(snapshot.ref.uri)) {
            val eventModel = eventModels.isEventModel(snapshot.ref.uri, snapshot.text)
            return DocumentCacheEntry(snapshot.ref.uri, snapshot.ref.version, null, emptyList(), null, eventModel = eventModel)
        }
        val module = try {
            resolveModule(snapshot)
        } catch (error: Throwable) {
            return failedCacheEntry(snapshot, null, error)
        }
        val parsed = try {
            module?.parse(snapshot)
        } catch (error: Throwable) {
            return failedCacheEntry(snapshot, module, error)
        }
        return DocumentCacheEntry(snapshot.ref.uri, snapshot.ref.version, module, parsed?.diagnostics.orEmpty(), parsed?.model)
    }

    private fun failedCacheEntry(
        snapshot: DocumentSnapshot,
        module: LanguageModule?,
        error: Throwable,
    ): DocumentCacheEntry {
        if (error is CancellationException) throw error
        val reason = error.message ?: "unexpected processing error"
        return DocumentCacheEntry(
            uri = snapshot.ref.uri,
            version = snapshot.ref.version,
            module = module,
            diagnostics = listOf(
                Diagnostic(
                    uri = snapshot.ref.uri,
                    range = Range(Position(0, 0), Position(0, 0)),
                    severity = io.zenwave360.lsp.core.contracts.DiagnosticSeverity.ERROR,
                    message = "Could not process this document: $reason",
                    code = "document-processing-failed",
                    data = mapOf("language" to snapshot.ref.languageId),
                )
            ),
            parsedArtifact = null,
            processingFailure = reason,
        )
    }

    private companion object {
        const val UNOPENED_VERSION = 0
        const val ZENWAVE_SCHEME = "zenwave:"

        /** Files of which only some are ours. */
        val OTHERS_FILES = listOf(".json", ".yml", ".yaml")
        const val MAX_IMPORTED_DOCUMENTS = 50
        const val MAX_IMPORTS_PER_DOCUMENT = 20
        const val MAX_IMPORT_READS = 100
    }

    private fun getOrComputeHierarchy(entry: DocumentCacheEntry, snapshot: DocumentSnapshot): List<HierarchyNode> =
        run {
            lock.read { entry.hierarchy }?.let { return it }
            lock.write {
                entry.hierarchy ?: entry.module?.takeUnless { entry.processingFailure != null }?.hierarchy(snapshot, entry.parsedArtifact).orEmpty().also {
                    entry.hierarchy = it
                }
            }
        }

    private fun getOrComputeCrossReferenceContributions(
        entry: DocumentCacheEntry,
        snapshot: DocumentSnapshot
    ): List<CrossReferenceContribution> =
        run {
            lock.read { entry.xrefContributions }?.let { return it }
            lock.write {
                entry.xrefContributions ?: entry.module?.takeUnless { entry.processingFailure != null }?.let { contributionsOf(it, snapshot, entry.parsedArtifact).also { contributed -> recordLinks(snapshot.ref.uri, contributed) }.contributions }.orEmpty().also {
                    entry.xrefContributions = it
                }
            }
        }
}

/** What [ZenwaveLanguageServer.importDiagnostics] found: diagnostics by document address, and documents to clear. */
data class ImportDiagnostics(
    val documents: Map<String, List<Diagnostic>> = emptyMap(),
    val cleared: Set<String> = emptySet(),
)

enum class WatchedFileChangeKind { CREATED, CHANGED, DELETED }

/** One entry of `workspace/didChangeWatchedFiles`. */
data class WatchedFileChange(val uri: String, val kind: WatchedFileChangeKind)

enum class WorkspaceState { NONE, BUILDING, READY, STALE, FAILED }

/** The answer of `zenwave/conceptAt`. */
data class ConceptAtResult(
    val concepts: List<ArchitectureConceptRef>,
    val truncated: Boolean,
    val architectureResolved: Boolean,
)

data class WorkspaceStatus(
    val state: WorkspaceState,
    val manifestUri: String? = null,
    val message: String? = null,
)

/** A symbol at a position: what `forwardReferences` and `reverseReferences` take, and where it is. */
data class SymbolAtPosition(
    val uri: String,
    val semanticId: String,
    val range: Range?,
)

private fun Range.contains(position: Position): Boolean =
    comparePositions(start, position) <= 0 && comparePositions(position, end) <= 0

private fun Range.encloses(other: Range): Boolean =
    comparePositions(start, other.start) <= 0 && comparePositions(other.end, end) <= 0

private fun Range.size(): Long =
    (end.line - start.line).toLong() * 100_000L + (end.character - start.character)

private fun comparePositions(a: Position, b: Position): Int =
    if (a.line != b.line) a.line.compareTo(b.line) else a.character.compareTo(b.character)

private class DocumentCacheEntry(
    val uri: String,
    val version: Int,
    val module: LanguageModule?,
    val diagnostics: List<Diagnostic>,
    val parsedArtifact: Any?,
    val processingFailure: String? = null,
    /** It is an event model, so its diagnostics are those of [EventModels]. */
    val eventModel: Boolean = false,
    var hierarchy: List<HierarchyNode>? = null,
    var xrefContributions: List<CrossReferenceContribution>? = null,
)
