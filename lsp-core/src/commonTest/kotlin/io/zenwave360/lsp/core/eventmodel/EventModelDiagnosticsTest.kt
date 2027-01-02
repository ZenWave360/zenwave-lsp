package io.zenwave360.lsp.core.eventmodel

import io.zenwave360.lsp.core.contracts.Diagnostic
import io.zenwave360.lsp.core.contracts.DiagnosticSeverity
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.Position
import io.zenwave360.lsp.core.contracts.Range
import io.zenwave360.lsp.core.dossier.DossierHost
import io.zenwave360.lsp.core.index.BackgroundIndexSettings
import io.zenwave360.lsp.core.index.ClosedRead
import io.zenwave360.lsp.core.index.DirectoryEntry
import io.zenwave360.lsp.core.index.WorkspaceDirectories
import io.zenwave360.lsp.core.platform.DocumentReader
import io.zenwave360.lsp.core.platform.FileUris
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.LoaderDocumentReader
import io.zenwave360.lsp.core.platform.WatchedFileChange
import io.zenwave360.lsp.core.platform.WatchedFileChangeKind
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.spec.asyncapi.AsyncApiLanguageModule
import io.zenwave360.lsp.core.spec.openapi.OpenApiLanguageModule
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield

/** `file:///c%3A/my work/shop`, as VS Code writes it. */
private const val WS = "file:///c%3A/my%20work/shop"
private const val MODEL = "$WS/docs/order.md"
private const val ZDL = "$WS/docs/models/shop%20model.zdl"

private fun zdl(command: String = "placeOrder", id: String = "urn:acme:shop") = """
config { id "$id" }

@aggregate
entity Order { sku String }

input OrderInput { sku String }

service OrderService for (Order) {
    $command(OrderInput) Order withEvents OrderPlaced
}

event OrderPlaced { sku String }
"""

private fun fence(command: String = "placeOrder", event: String = "OrderPlaced") =
    "```mermaid\neventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.$command\ntf 03 evt Shop.$event\n```\n"

private val TWO_FENCES = "# Order\n\n## Good\n\n${fence()}\n## Bad\n\n${fence(command = "placeOrders")}"

internal class Disk(vararg files: Pair<String, String>) : WorkspaceDirectories, DocumentReader {
    val texts = files.associateTo(linkedMapOf()) { (uri, text) -> FileUris.key(uri) to text }
    val read = mutableListOf<String>()
    var listed = 0

    var onRead: suspend (String) -> Unit = {}

    override suspend fun entries(path: String): List<DirectoryEntry>? {
        listed++
        val prefix = path.replace('\\', '/').trimEnd('/').lowercase() + "/"
        val below = texts.keys.map { LoaderDocumentReader.loaderLocation(it).replace('\\', '/') }.filter { it.lowercase().startsWith(prefix) }.map { it.drop(prefix.length) }
        return below.map { it.substringBefore('/') }.distinct().map { name -> DirectoryEntry(name, below.any { it.startsWith("$name/") }) }.ifEmpty { null }
    }

    override suspend fun read(uri: String): String {
        read += uri
        onRead(uri)
        return texts[FileUris.key(uri)] ?: throw IllegalStateException("$uri does not exist")
    }
}

class EventModelDiagnosticsTest {
    private fun TestScope.server(disk: Disk, vararg folders: String = arrayOf(WS)) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), AsyncApiLanguageModule(), OpenApiLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        documentReader = disk,
        workspaceDirectories = disk,
        indexScope = backgroundScope,
        // In the virtual time of the test: a slow machine does not make the index give way to the real event loop.
        indexSettings = BackgroundIndexSettings(clock = { 0.0 }, yielder = { yield() }),
    ).also { it.startBackgroundIndex(folders.toList()) }

    private fun ZenwaveLanguageServer.open(uri: String, text: String, languageId: String = "markdown") = open(DocumentSnapshot(DocumentRef(uri, languageId, 1), text))

    /** What a check finds, as `rule line:start-end`; those of the rules about what a view shows are left out. */
    private suspend fun ZenwaveLanguageServer.found(uri: String = MODEL): List<String> =
        assertNotNull(diagnosticsWithLinks(uri)).filter { it.code != "em.input-not-shown" }.map { "${it.code} ${it.range.start.line}:${it.range.start.character}-${it.range.end.character}" }

    @Test
    fun aFindingIsAtItsPlaceInTheMarkdownWithTheRuleAsItsCode() = runTest {
        val server = server(Disk(ZDL to zdl()))
        server.open(MODEL, TWO_FENCES)

        assertTrue(server.hasLinkCheck(MODEL))
        val finding = assertNotNull(server.diagnosticsWithLinks(MODEL)).single { it.severity == DiagnosticSeverity.ERROR }
        val line = TWO_FENCES.lines().indexOf("tf 02 cmd Shop.placeOrders")
        assertEquals("em.command-missing", finding.code)
        assertEquals("zenwave", finding.source)
        assertEquals("mermaid", finding.data["format"])
        assertEquals(MODEL, finding.uri)
        assertEquals(line, finding.range.start.line)
        assertEquals("Shop.placeOrders", TWO_FENCES.lines()[line].substring(finding.range.start.character, finding.range.end.character))
    }

    @Test
    fun aModuleWithoutZdlIsInformationWhileThereIsNoZdlAtAll() = runTest {
        suspend fun severity(vararg files: Pair<String, String>) = server(Disk("$WS/a.txt" to "", *files)).let { server ->
            server.open(MODEL, fence())
            assertNotNull(server.diagnosticsWithLinks(MODEL)).single { it.code == "em.module-missing" }.severity
        }
        assertEquals(DiagnosticSeverity.INFO, severity())
        assertEquals(DiagnosticSeverity.ERROR, severity(ZDL to zdl(id = "urn:acme:other")))
    }

    private fun project(spec: String) = "---\nspec:\n$spec---\n\n# Shop\n"

    /** spec:flows/project-spec#ps-r5 */
    @Test
    fun anEventModelIsCheckedAgainstTheZdlsOfItsProjectAndNoOther() = runTest {
        val project = "$WS/docs/project.md"
        val server = server(Disk(project to project("  - eventModels: docs/*.md\n    zdl: spec/shop.zdl\n"), "$WS/spec/shop.zdl" to zdl(), ZDL to zdl("old")))
        server.open(MODEL, fence())
        assertEquals(emptyList(), server.found())

        // Another block is taken up at once.
        val edited = project("  - eventModels: docs/*.md\n    zdl: docs/models/*.zdl\n")
        server.open(project, edited)
        assertEquals(listOf(MODEL), server.openDocumentsLinking(project))
        assertEquals(listOf("em.command-missing 4:10-25"), server.found())

        // One that names a file that is not there does not say that a module is missing.
        server.change(project, project("  - eventModels: docs/*.md\n    zdl: spec/gone.zdl\n"), 2)
        assertEquals(emptyList(), server.found())
    }

    /** spec:flows/project-spec#ps-r5 */
    @Test
    fun anEventModelOfTheRepositoryNextDoorIsOfTheOpenProjectThatNamesIt() = runTest {
        val model = "file:///c%3A/my%20work/domain/em/order.md"
        val files = arrayOf("$WS/docs/project.md" to project("  - from: ../domain\n    eventModels: em/*.md\n  - zdl: docs/models/*.zdl\n"), ZDL to zdl(), model to fence(), "file:///c%3A/my%20work/domain/.git/HEAD" to "")
        val server = server(Disk(*files))
        server.open(model, fence())
        assertEquals(emptyList(), server.found(model))
        // The block of its own repository, when that one is open too, goes first.
        val own = "file:///c%3A/my%20work/domain"
        val both = server(Disk(*files, "$own/docs/project.md" to project("  - zdl: own.zdl\n"), "$own/own.zdl" to zdl("buy")), WS, own)
        both.open(model, fence())
        assertEquals(listOf("em.command-missing 4:10-25"), both.found(model))
    }

    /** spec:flows/project-spec#ps-r3 */
    @Test
    fun whatIsWrongInTheBlockIsAtItsLineInProjectMd() = runTest {
        val project = "$WS/docs/project.md"
        val text = project("  - from: [../gone, ../other]\n    zdl: [shop.zdl, gone.zdl]\n  - eventModels: docs/*.md\n    models: a.zdl\n    openapi: api.yml\n")
        val other = "file:///c%3A/my%20work/other/shop.zdl"
        val server = server(Disk(project to text, other to zdl(), MODEL to fence(), "$WS/api.yml" to ""))
        server.open(project, text)
        assertTrue(server.hasLinkCheck(project))
        assertEquals(listOf("spec.invalid 5:4-17", "spec.file-missing 3:20-28", "spec.format-unknown 4:17-26"), server.found(project))
        val missing = assertNotNull(server.diagnosticsWithLinks(project)).single { it.code == "spec.file-missing" }
        assertEquals("There is no gone.zdl in ../gone, ../other", missing.message)
        assertEquals(DiagnosticSeverity.ERROR, missing.severity)
        assertEquals(listOf(project), server.workspaceFilesChanged(listOf(WatchedFileChange("$WS/new.zdl", WatchedFileChangeKind.CREATED))))

        server.change(project, project("  - from: [../gone, https://example.org/main]\n    zdl: gone.zdl\n"), 2)
        assertEquals("There is no gone.zdl in ../gone, and https://example.org/main cannot be read: it is not there, it is private and the editor has no credential for it, or its domain is not in the allowed domains of the editor", server.diagnosticsWithLinks(project)!!.single().message)

        // Without a block there is nothing to say, and it is said once.
        server.change(project, "# Shop\n", 3)
        val published = mutableListOf<List<Diagnostic>>()
        repeat(2) { server.publishDiagnosticsWithLinks(project) { published += it } }
        assertTrue(published.flatten().isEmpty() && published.size <= 1)
    }

    /** spec:flows/project-spec#ps-r5 */
    @Test
    fun correctingTheLineOfTheOnlyFindingOfAProjectSaysThatNoneIsLeft() = runTest {
        val project = "$WS/docs/project.md"
        fun text(path: String) = project("  - useCases: $path\n")
        val server = server(Disk(project to text("use-cases/***-*.md"), "$WS/use-cases/a/UC-1.md" to "# One"))
        val published = mutableListOf<List<String>>()
        suspend fun check() = server.publishDiagnosticsWithLinks(project) { found -> published += found.map { it.code!! } }
        server.open(project, text("use-cases/***-*.md"))
        check()
        // Two edits with only the last one checked, as when the user types.
        server.change(project, text("use-cases/**" + "*-*.md "), 2)
        server.change(project, text("use-cases/**" + "/*-*.md"), 3)
        repeat(2) { check() }
        assertEquals(listOf(listOf("spec.invalid"), emptyList()), published)
    }

    @Test
    fun aZflOfAProjectUsesItsZdlInsteadOfAnotherCopyOfTheModule() = runTest {
        val project = "$WS/docs/project.md"
        val zfl = "$WS/flows/billing.zfl"
        val flow = "systems {\n  @zdl(\"copy.zdl\")\n  Shop { service OrderService { commands: placeOrder } }\n}\nflow Billing {\n  start Purchase { sku String }\n  when Purchase do placeOrder { service Shop.OrderService emits OrderPlaced }\n}\n"
        val block = project("  - zfl: flows/*.zfl\n    zdl: spec/shop.zdl\n")
        val server = server(Disk(project to block, zfl to flow, "$WS/flows/copy.zdl" to zdl(), "$WS/spec/shop.zdl" to zdl()))
        server.open(zfl, flow, "zfl")
        suspend fun at(line: Int, name: String) = server.definitionReading(zfl, Position(line, flow.lines()[line].indexOf(name) + 1)).map { FileUris.key(it.uri).substringAfter("/shop/") }
        assertEquals(listOf("spec/shop.zdl"), at(6, "placeOrder"))
        assertEquals(listOf("flows/copy.zdl"), at(1, "copy.zdl"), "the text of the @zdl opens the file that it names")
        assertEquals(listOf(zfl), server.openDocumentsLinking("$WS/spec/shop.zdl"))

        server.open(project, "# Shop\n")
        assertEquals(listOf(zfl), server.openDocumentsLinking(project))
        assertEquals(listOf("flows/copy.zdl"), at(6, "placeOrder"))
    }

    @Test
    fun columnsAreUtf16AndLinesEndInAnyWay() = runTest {
        val server = server(Disk(ZDL to zdl()))
        server.open(MODEL, fence(command = "pay\uD83D\uDE80\uD83D\uDE80").replace("\n", "\r\n"))

        assertEquals(listOf("em.command-missing 4:10-18", "em.syntax 4:18-22"), server.found())
    }

    @Test
    fun anEditThatRemovesTheFencesPublishesAnEmptyListOnceAndThenNothing() = runTest {
        val server = server(Disk(ZDL to zdl()))
        server.open(MODEL, TWO_FENCES)
        assertEquals(emptyList(), server.diagnosticsAtOnce(MODEL))
        val check = server.beginLinkCheck(MODEL)
        assertEquals(1, server.found().size)
        assertEquals(1, server.diagnosticsAtOnce(MODEL)!!.count { it.code == "em.command-missing" })

        server.change(MODEL, "# Order\n", 2)

        assertEquals(false, server.hasLinkCheck(MODEL))
        assertEquals(emptyList<Diagnostic>(), server.diagnosticsAtOnce(MODEL))
        server.change(MODEL, "# Orders\n", 3)
        assertNull(server.diagnosticsAtOnce(MODEL))
        server.publishDiagnosticsWithLinks(MODEL, check) { error("a check of what it was: $it") }
        assertNull(server.diagnosticsWithLinks(MODEL))

        server.change(MODEL, TWO_FENCES, 4)
        assertEquals(1, server.found().size)
    }

    @Test
    fun aMarkdownFileWithoutAnEventModelCostsNothingElse() = runTest {
        val disk = Disk(ZDL to zdl(), MODEL to "# Order\n")
        val server = server(disk)
        testScheduler.runCurrent()
        val (listed, read, status) = Triple(disk.listed, disk.read.size, server.indexStatus())

        server.open(MODEL, "# Order\n\n```mermaid\nflowchart LR\n  a --> b\n```\n")
        assertNull(server.diagnosticsAtOnce(MODEL))
        assertEquals(false, server.hasLinkCheck(MODEL))
        server.open(ZDL, zdl(), "zdl")
        assertEquals(emptyList(), server.openDocumentsLinking(ZDL))
        server.close(ZDL)
        server.close(MODEL)
        testScheduler.runCurrent()

        assertEquals(listed, disk.listed)
        assertEquals(read + 1, disk.read.size, "only the ZDL that was closed")
        assertEquals(status, server.indexStatus())
    }

    @Test
    fun aZdlIsCheckedAsItIsInTheEditorAndOnlyWhatChangedIsReadAgain() = runTest {
        val disk = Disk(ZDL to zdl(), "$WS/docs/models/other.zdl" to zdl(id = "urn:acme:other"))
        val server = server(disk)
        server.open(MODEL, fence())
        assertEquals(emptyList(), server.found())
        disk.read.clear()

        server.open(ZDL, zdl(), "zdl")
        assertEquals(listOf(MODEL), server.openDocumentsLinking(ZDL))
        server.change(ZDL, zdl("buy"), 2)
        assertEquals(listOf("em.command-missing 4:10-25"), server.found())
        assertEquals(emptyList(), disk.read)

        server.close(ZDL)
        assertEquals(listOf(MODEL), server.openDocumentsLinking(ZDL))
        assertEquals(emptyList(), server.found())
    }

    @Test
    fun aZdlChangedCreatedOrDeletedOnDiskIsSeen() = runTest {
        val disk = Disk(ZDL to zdl())
        val server = server(disk)
        server.open(MODEL, fence())
        assertEquals(emptyList(), server.found())
        fun change(kind: WatchedFileChangeKind, uri: String = ZDL) = server.workspaceFilesChanged(listOf(WatchedFileChange(uri, kind)))

        disk.texts[FileUris.key(ZDL)] = zdl("buy")
        assertEquals(listOf(MODEL), change(WatchedFileChangeKind.CHANGED))
        assertEquals(listOf("em.command-missing 4:10-25"), server.found())

        disk.texts.remove(FileUris.key(ZDL))
        change(WatchedFileChangeKind.DELETED)
        assertEquals("em.module-missing", server.found().single().substringBefore(' '))

        val moved = "$WS/shop.zdl"
        disk.texts[FileUris.key(moved)] = zdl()
        change(WatchedFileChangeKind.CREATED, moved)
        assertEquals(emptyList(), server.found())
        // One in a folder that is not offered, and one of another folder, are not seen.
        val copies = listOf("$WS/target/classes/shop.zdl", "$WS-old/shop.zdl")
        copies.forEach { disk.texts[FileUris.key(it)] = zdl("buy") }
        copies.forEach { change(WatchedFileChangeKind.CREATED, it) }
        assertEquals(emptyList(), server.found())
    }

    @Test
    fun copiesInHiddenAndGeneratedFoldersAreOnlyForTheModelsInThem() = runTest {
        val copy = "$WS/.worktrees/a/docs"
        val disk = Disk(ZDL to zdl(), "$copy/shop.zdl" to zdl("buy"), "$WS/target/shop.zdl" to zdl("buy"))
        val server = server(disk)
        server.open(MODEL, fence())
        server.open("$copy/order.md", fence("buy"))
        server.open("$WS/target/shop.zdl", zdl("buy"), "zdl")

        assertEquals(emptyList(), server.found())
        assertEquals(emptyList(), server.found("$copy/order.md"))
    }

    @Test
    fun theSameFileWrittenWithAnotherCaseIsNotAnotherCopy() = runTest {
        val server = server(Disk(ZDL to zdl()))
        server.open(MODEL, fence())
        server.open("file:///C:/My%20Work/shop/docs/models/Shop%20model.zdl", zdl("buy"), "zdl")

        assertEquals(listOf("em.command-missing 4:10-25"), server.found())
    }

    @Test
    fun anEditThatWasDiscardedDoesNotComeBackWithACheckThatEndsLate() = runTest {
        val slow = "$WS/a.zdl"
        val disk = Disk(ZDL to zdl(), slow to zdl(id = "urn:acme:other"))
        val server = server(disk)
        server.open(MODEL, fence())
        assertEquals(emptyList(), server.found())
        server.open(ZDL, zdl("buy"), "zdl")
        server.workspaceFilesChanged(listOf(WatchedFileChange(slow, WatchedFileChangeKind.CHANGED)))
        val resumed = CompletableDeferred<Unit>()
        var first = true
        disk.onRead = { if (it == FileUris.key(slow) && first) { first = false; resumed.await() } }

        // It has the open texts and is reading the other file.
        val late = launch { server.diagnosticsWithLinks(MODEL) }
        testScheduler.runCurrent()
        server.close(ZDL)
        assertEquals(emptyList(), server.found())
        resumed.complete(Unit)
        late.join()

        assertEquals(emptyList(), server.found())
    }

    @Test
    fun anOpenZdlOfAnotherProjectIsNotOfferedAndAnUntitledOneIs() = runTest {
        val server = server(Disk(ZDL to zdl()))
        server.open(MODEL, fence())
        server.open("file:///d%3A/other/shop.zdl", zdl("buy", id = "urn:other:shop"), "zdl")
        assertEquals(emptyList(), server.found())

        server.open("untitled:bank.zdl", zdl("pay", id = "urn:acme:bank"), "zdl")
        server.change(MODEL, fence() + "\n" + fence("pay").replace("Shop.", "Bank."), 2)
        assertEquals(emptyList(), server.found())
    }

    @Test
    fun aZdlCreatedInTheEditorOutsideTheWorkspaceIsStillThereOnceClosed() = runTest {
        val disk = Disk("$WS/a.txt" to "", "file:///d:/repo/.git/HEAD" to "")
        val server = server(disk)
        val model = "file:///d%3A/repo/docs/order.md"
        val created = "file:///d%3A/repo/models/shop.zdl"
        server.open(model, fence())
        assertEquals("em.module-missing", server.found(model).single().substringBefore(' '))

        server.open(created, zdl(), "zdl")
        assertEquals(emptyList(), server.found(model))
        disk.texts[FileUris.key(created)] = zdl()
        server.close(created)
        assertEquals(emptyList(), server.found(model))

        // One that was never saved is gone.
        server.open("file:///d%3A/repo/models/copy.zdl", zdl(), "zdl")
        server.close("file:///d%3A/repo/models/copy.zdl")
        assertEquals(emptyList(), server.found(model))
    }

    @Test
    fun aProjectOutsideTheWorkspaceWithTooManyFoldersIsSaidOnce() = runTest {
        val disk = Disk("file:///d:/repo/.git/HEAD" to "", "file:///d:/repo/a/a.zdl" to zdl(), "file:///d:/repo/b/b.zdl" to zdl(id = "urn:acme:other"))
        val logged = mutableListOf<String>()
        val models = eventModels(disk, maxFoldersOutside = 2) { logged += it }

        assertEquals(listOf("file:///d:/repo/a/a.zdl"), models.sources("file:///d%3A/repo/order.md").zdls.map { it.path })
        models.clear()
        models.sources("file:///d%3A/repo/docs/order.md")

        assertEquals(1, logged.size, logged.toString())
        assertTrue("first 2 folders of file:///d:/repo " in logged.single(), logged.single())
    }

    @Test
    fun outsideTheWorkspaceTheFilesAreThoseOfItsRepositoryOrElseOfItsFolder() = runTest {
        val disk = Disk("$WS/a.txt" to "", "file:///d:/repo/.git/HEAD" to "", "file:///d:/repo/models/shop.zdl" to zdl(), "file:///d:/repo.zdl" to zdl("buy"), "file:///d:/loose/shop.zdl" to zdl())
        val server = server(disk)
        val models = listOf("file:///d%3A/repo/docs/flows/order.md", "file:///d%3A/loose/order.mmd")
        server.open(models[0], fence())
        server.open(models[1], fence().lines().filterNot { it.startsWith("```") }.joinToString("\n"), "mermaid")

        assertEquals(listOf(emptyList(), emptyList()), models.map { server.found(it) })
        server.open("untitled:Untitled-1.md", fence())
        assertEquals("em.module-missing", server.found("untitled:Untitled-1.md").single().substringBefore(' '))
    }

    @Test
    fun aServerWithoutFilesChecksAgainstTheOpenDocuments() = runTest {
        val server = server(Disk(), "vscode-vfs://github/acme/shop")
        val model = "vscode-vfs://github/acme/shop/order.md"
        server.open(model, fence("buy"))
        assertEquals(emptyList(), server.found(model))

        server.open("vscode-vfs://github/acme/shop/shop.zdl", zdl(), "zdl")

        assertEquals(listOf("em.command-missing 4:10-18"), server.found(model))
    }

    /** One finding for each rule that a file which is not here may explain, and one that none can. */
    private val unexplained = "${fence()}\n```mermaid\neventmodeling\n\n" + listOf(
        "ui Customer.Form", "cmd Auto.start", "evt Auto.Paid",
        "ui Customer.Form", "cmd Auto.start", "evt Auto.Started",
        "pcr Robot.One", "cmd Auto.first", "evt Auto.First",
        "pcr Robot.Two", "cmd Auto.second", "evt Auto.Second",
        "ui Customer.Form", "cmd Auto.nothing",
    ).mapIndexed { index, frame -> "tf ${"${index + 1}".padStart(2, '0')} $frame\n" }.joinToString("") + "```\n"

    private val auto = """
        config { id "urn:acme:auto" }
        @aggregate entity Job { name String }
        service JobService for (Job) {
            start(id) Job withEvents Started
            pay(id) Job withEvents Paid
            first(id) Job withEvents First
            second(id) Job withEvents Second
        }
        event Started { jobId String }
        event Paid { jobId String }
        event First { jobId String }
        event Second { jobId String }
    """
    private val always = listOf("em.command-missing")
    private val onlyComplete = listOf("em.belongs-in-zfl", "em.command-missing", "em.event-not-emitted", "em.module-missing")

    private suspend fun ZenwaveLanguageServer.rules(uri: String) = found(uri).map { it.substringBefore(' ') }.distinct().sorted()

    @Test
    fun whatAFileThatIsNotThereWouldExplainIsAFindingWhenAllTheFilesAreKnown() = runTest {
        val outside = "file:///d%3A/repo/order.md"
        val untitled = "untitled:order.md"
        val server = server(Disk("$WS/auto.zdl" to auto, "file:///d:/repo/.git/HEAD" to "", "file:///d:/repo/auto.zdl" to auto))
        for (model in listOf(MODEL, outside, untitled)) {
            server.open(model, unexplained)
            assertEquals(onlyComplete, server.rules(model), model)
        }
    }

    @Test
    fun itIsNotWhenThereIsNoLocalFolderToList() = runTest {
        for ((folders, model) in listOf(
            listOf("vscode-test-web://mount") to "vscode-test-web://mount/order.md",
            emptyList<String>() to "untitled:order.md",
            // Some folders can be listed and the one of the model, or another one, cannot.
            listOf(WS) to "vscode-vfs://github/acme/order.md",
            listOf(WS, "vscode-vfs://github/acme") to MODEL,
        )) {
            val server = server(Disk("$WS/a.txt" to ""), *folders.toTypedArray())
            server.open(model, unexplained)
            server.open(if (model == MODEL) "$WS/auto.zdl" else "${model.substringBeforeLast("order.md")}auto.zdl", auto, "zdl")
            assertEquals(always, server.rules(model), "$folders $model")
        }
    }

    @Test
    fun itIsNotWhenAFolderCannotBeListed() = runTest {
        val gone = "file:///e:/gone"
        val server = server(Disk("$WS/auto.zdl" to auto), WS, gone)
        server.open(MODEL, unexplained)

        assertEquals(always, server.rules(MODEL))
    }

    @Test
    fun itIsNotWhenTheSearchStoppedAtItsLimit() = runTest {
        val disk = Disk("file:///d:/repo/.git/HEAD" to "", "file:///d:/repo/a/auto.zdl" to auto, "file:///d:/repo/b/b.zdl" to zdl(id = "urn:acme:other"))
        val model = DocumentSnapshot(DocumentRef("file:///d%3A/repo/order.md", "markdown", 1), unexplained)
        suspend fun rules(most: Int) = eventModels(disk, most).let { it.diagnostics(model, it.sources(model.ref.uri)) }.map { it.code!! }.distinct().sorted() - "em.input-not-shown"

        assertEquals(always, rules(2))
        assertEquals(onlyComplete, rules(3))
    }

    private fun eventModels(disk: Disk, maxFoldersOutside: Int, log: (String) -> Unit = {}) = EventModels(
        object : EventModelHost {
            override val directories = disk
            override val files = object : DossierHost {
                override val directories = disk
                override fun openDocuments() = emptyList<String>()
                override suspend fun read(uri: String) = ClosedRead.Text(disk.read(uri))
                override fun zdlAlternatives(uri: String, text: String) = emptyList<List<String>>()
            }
            override fun workspaceFolders() = emptyList<String>()
            override fun openDocuments() = emptyList<DocumentSnapshot>()
            override suspend fun read(uri: String) = ClosedRead.Text(disk.read(uri))
            override fun log(message: String) = log(message)
        },
        BackgroundIndexSettings(),
        maxFoldersOutside,
    )

    @Test
    fun anEmlangFileIsNothingElseAndOneThatIsNotSaysSo() = runTest {
        val server = server(Disk(ZDL to zdl()))
        val uri = "$WS/docs/order.em.yaml"
        server.open(uri, "openapi: 3.0.0\ninfo: { title: a, version: '1' }\npaths: {}\n", "yaml")

        assertEquals(listOf("em.format-unknown 0:0-1"), server.found(uri))
        assertEquals(false, server.canHandle(uri))
        // Any other YAML is still the business of whoever knows it.
        server.open("$WS/ci.yaml", "a: 1\n", "yaml")
        assertNull(server.diagnosticsAtOnce("$WS/ci.yaml"))
    }

    @Test
    fun noOtherFeatureAnswersForThem() = runTest {
        val server = server(Disk(ZDL to zdl()))
        val at = Position(4, 12)
        // Even when the editor says that it is a ZDL.
        for ((uri, language) in listOf(MODEL to "markdown", "$WS/a.mmd" to "mermaid", "$WS/a.em.yaml" to "openapi", "$WS/b.md" to "zdl")) {
            server.open(uri, TWO_FENCES, language)
            assertNull(server.hover(uri, at))
            assertEquals(emptyList(), server.definitionReading(uri, at))
            assertEquals(emptyList(), server.completion(uri, at))
            assertEquals(emptyList(), server.hierarchy(uri))
            assertEquals(emptyList(), server.codeActions(uri, Range(Position(0, 0), at)))
            assertEquals(emptyList(), server.inlayHints(uri, null))
            assertEquals(emptyList(), server.diagnostics(uri))
            assertNull(server.format(uri))
            assertNull(server.symbolAt(uri, at))
            assertNull(server.processingFailure(uri))
        }
    }

    @Test
    fun nothingIsKeptOnceTheLastEventModelIsClosed() = runTest {
        val disk = Disk(ZDL to zdl())
        val server = server(disk)
        server.open(MODEL, fence())
        assertEquals(emptyList(), server.found())
        server.close(MODEL)
        // Not told of it: nobody watches when nothing is open.
        disk.texts[FileUris.key(ZDL)] = zdl("buy")

        server.open(MODEL, fence())
        assertEquals(listOf("em.command-missing 4:10-25"), server.found())
    }
}
