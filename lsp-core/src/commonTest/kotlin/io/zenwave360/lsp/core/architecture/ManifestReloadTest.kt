package io.zenwave360.lsp.core.architecture

import io.zenwave360.architecture.graph.ArchitectureConfidence
import io.zenwave360.architecture.graph.ArchitectureEdge
import io.zenwave360.architecture.graph.ArchitectureEvidence
import io.zenwave360.architecture.graph.ArchitectureEdgeKind
import io.zenwave360.architecture.graph.ArchitectureGraph
import io.zenwave360.architecture.graph.ArchitectureGraphResult
import io.zenwave360.architecture.graph.ArchitectureNode
import io.zenwave360.architecture.graph.ArchitectureNodeKind
import io.zenwave360.architecture.graph.ArchitectureSource
import io.zenwave360.architecture.workspace.DefaultWorkspaceQueryApi
import io.zenwave360.lsp.core.contracts.DocumentRef
import io.zenwave360.lsp.core.contracts.DocumentSnapshot
import io.zenwave360.lsp.core.contracts.DocumentSymbolRef
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.WatchedFileChange
import io.zenwave360.lsp.core.platform.WatchedFileChangeKind
import io.zenwave360.lsp.core.platform.WorkspaceState
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ManifestReloadTest {
    private val manifest = "file:///workspace/arch/.zenwave-manifest.yml"
    private val model = "file:///workspace/orders/model.zdl"
    private val symbol = DocumentSymbolRef(model, "events.OrderPlaced")

    /** A plane whose only concept is named [label]: the label stands for what the manifest said when it was read. */
    private fun plane(label: String): WorkspaceArchitecturePlane {
        val source = ArchitectureSource(uri = model, semanticPath = "events.OrderPlaced")
        val representation = ArchitectureNode("zw:sales/orders/zdl-event/OrderPlaced", ArchitectureNodeKind.ZDL_EVENT, "OrderPlaced", source = source)
        val concept = ArchitectureNode(
            "zw:sales/$label/event/OrderPlaced", ArchitectureNodeKind.EVENT, "OrderPlaced",
            evidence = listOf(ArchitectureEvidence("zdl", source, ArchitectureConfidence.DECLARED)),
        )
        val edge = ArchitectureEdge("e", ArchitectureEdgeKind.REPRESENTS, representation.id, concept.id)
        return WorkspaceArchitecturePlane(
            DefaultWorkspaceQueryApi(ArchitectureGraphResult(ArchitectureGraph(listOf(representation, concept), listOf(edge)))),
        )
    }

    private val opened = mutableListOf<String>()
    private var label = "first"
    private val sessions = InMemoryDocumentSessionStore()
    private val server = ZenwaveLanguageServer(
        modules = emptyList(),
        sessionStore = sessions,
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        workspaceOpener = { uri, _ ->
            opened += uri
            plane(label)
        },
    )

    private fun change(uri: String) = listOf(WatchedFileChange(uri, WatchedFileChangeKind.CHANGED))

    @Test
    fun aManifestEditedOnDiskIsBuiltAgain() = runTest {
        server.expectProjectManifest(manifest)
        server.openWorkspace(manifest)
        assertEquals(listOf("zw:sales/first/event/OrderPlaced"), server.conceptsAt(symbol).map { it.id })

        label = "second"
        val touched = server.manifestTouchedBy(change(manifest))
        assertEquals(manifest, touched)
        server.reloadWorkspace(touched)

        assertEquals(listOf("zw:sales/second/event/OrderPlaced"), server.conceptsAt(symbol).map { it.id })
        assertEquals(WorkspaceState.READY, server.workspaceStatus().state)
        assertEquals(listOf(manifest, manifest), opened)
    }

    @Test
    fun otherFilesDoNotTouchTheManifest() = runTest {
        server.expectProjectManifest(manifest)
        server.openWorkspace(manifest)
        assertNull(server.manifestTouchedBy(change(model)))
        assertNull(ZenwaveLanguageServer(emptyList(), sessions, InMemoryCrossReferenceIndex()).manifestTouchedBy(change(manifest)))
    }

    @Test
    fun theOpenDocumentsComeBackToHavePublishedAgain() = runTest {
        server.expectProjectManifest(manifest)
        server.openWorkspace(manifest)
        val snapshot = DocumentSnapshot(DocumentRef(model, "zdl", 1), "")
        sessions.open(snapshot)
        assertEquals(listOf(snapshot), server.reloadWorkspace())
    }

    @Test
    fun aSettingWithANewManifestSwitchesToIt() = runTest {
        server.expectProjectManifest(manifest)
        server.openWorkspace(manifest)
        assertNull(server.manifestSwitchedBy(null))
        assertNull(server.manifestSwitchedBy(" "))
        assertNull(server.manifestSwitchedBy(manifest))

        val other = "file:///workspace/other/.zenwave-manifest.yml"
        label = "other"
        val wanted = server.manifestSwitchedBy(other)
        assertEquals(other, wanted)
        server.reloadWorkspace(wanted)

        assertEquals(other, server.workspaceStatus().manifestUri)
        assertEquals(listOf("zw:sales/other/event/OrderPlaced"), server.conceptsAt(symbol).map { it.id })
    }

    @Test
    fun theLatestReloadWinsWhenAnOlderOneFinishesLast() = runTest {
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val labels = mutableListOf<String>()
        val racing = ZenwaveLanguageServer(
            modules = emptyList(),
            sessionStore = sessions,
            crossReferenceIndex = InMemoryCrossReferenceIndex(),
            workspaceOpener = { _, _ ->
                val gate = CompletableDeferred<Unit>().also { gates += it }
                val mine = "load${gates.size}"
                gate.await()
                labels += mine
                plane(mine)
            },
        )
        val older = racing.expectProjectManifest(manifest)
        val first = launch { racing.reloadWorkspace(manifest, older) }
        testScheduler.runCurrent()
        val newer = racing.expectProjectManifest(manifest)
        val second = launch { racing.reloadWorkspace(manifest, newer) }
        testScheduler.runCurrent()
        assertEquals(2, gates.size)

        gates[1].complete(Unit)
        second.join()
        gates[0].complete(Unit)
        first.join()

        assertEquals(listOf("zw:sales/load2/event/OrderPlaced"), racing.conceptsAt(symbol).map { it.id })
        assertEquals(WorkspaceState.READY, racing.workspaceStatus().state)
    }

    @Test
    fun aReloadAskedForAfterANewerOneIsNotStartedAtAll() = runTest {
        server.expectProjectManifest(manifest)
        server.openWorkspace(manifest)
        val stale = server.expectProjectManifest(manifest)
        server.expectProjectManifest(manifest)
        assertEquals(emptyList(), server.reloadWorkspace(manifest, stale))
        assertEquals(listOf(manifest), opened)
    }
}
