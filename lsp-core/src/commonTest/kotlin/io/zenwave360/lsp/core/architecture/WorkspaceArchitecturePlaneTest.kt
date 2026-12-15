package io.zenwave360.lsp.core.architecture

import io.zenwave360.lsp.core.contracts.DocumentSymbolRef
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.WorkspaceState
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.architecture.graph.ArchitectureConfidence
import io.zenwave360.architecture.graph.ArchitectureEdge
import io.zenwave360.architecture.graph.ArchitectureEdgeKind
import io.zenwave360.architecture.graph.ArchitectureEvidence
import io.zenwave360.architecture.graph.ArchitectureGraph
import io.zenwave360.architecture.graph.ArchitectureGraphResult
import io.zenwave360.architecture.graph.ArchitectureNode
import io.zenwave360.architecture.graph.ArchitectureNodeKind
import io.zenwave360.architecture.graph.ArchitectureSource
import io.zenwave360.architecture.workspace.DefaultWorkspaceQueryApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import io.zenwave360.lsp.core.platform.WorkspaceStatus
import io.zenwave360.lsp.core.platform.ConceptAtResult
import io.zenwave360.lsp.core.visualization.ZenwaveCustomRequests
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class WorkspaceArchitecturePlaneTest {
    @Test
    fun resolvesDocumentSymbolsThroughWorkspaceReverseProvenance() = runTest {
        val source = ArchitectureSource(
            uri = "file:///workspace/orders/model.zdl",
            semanticPath = "events.OrderPlaced",
        )
        val representation = ArchitectureNode(
            id = "zw:sales/orders/zdl-event/OrderPlaced",
            kind = ArchitectureNodeKind.ZDL_EVENT,
            label = "OrderPlaced",
            source = source,
        )
        val concept = ArchitectureNode(
            id = "zw:sales/orders/event/OrderPlaced",
            kind = ArchitectureNodeKind.EVENT,
            label = "OrderPlaced",
            evidence = listOf(ArchitectureEvidence("zdl", source, ArchitectureConfidence.DECLARED)),
        )
        val represents = ArchitectureEdge(
            id = "represents",
            kind = ArchitectureEdgeKind.REPRESENTS,
            source = representation.id,
            target = concept.id,
        )
        val plane = WorkspaceArchitecturePlane(
            DefaultWorkspaceQueryApi(
                ArchitectureGraphResult(ArchitectureGraph(listOf(representation, concept), listOf(represents))),
            ),
        )

        val documentSymbol = DocumentSymbolRef(
            uri = source.uri,
            semanticPath = source.semanticPath!!,
        )
        val server = ZenwaveLanguageServer(
            modules = emptyList(),
            sessionStore = InMemoryDocumentSessionStore(),
            crossReferenceIndex = InMemoryCrossReferenceIndex(),
            architecturePlane = plane,
        )

        val result = plane.conceptsAt(documentSymbol)
        val serverConcepts = server.conceptsAt(documentSymbol)

        assertEquals(concept.id, result.elements.single().id)
        assertEquals("event", result.elements.single().kind)
        assertFalse(result.truncated)
        assertEquals(result.elements, serverConcepts)
        assertEquals(WorkspaceState.READY, server.workspaceStatus().state)
    }

    private fun server(withConcept: Boolean): ZenwaveLanguageServer {
        val source = ArchitectureSource(uri = "file:///workspace/orders/model.zdl", semanticPath = "events.OrderPlaced")
        val representation = ArchitectureNode(
            id = "zw:sales/orders/zdl-event/OrderPlaced",
            kind = ArchitectureNodeKind.ZDL_EVENT,
            label = "OrderPlaced",
            source = source,
        )
        val concept = ArchitectureNode(
            id = "zw:sales/orders/event/OrderPlaced",
            kind = ArchitectureNodeKind.EVENT,
            label = "OrderPlaced",
            evidence = listOf(ArchitectureEvidence("zdl", source, ArchitectureConfidence.DECLARED)),
        )
        val represents = ArchitectureEdge("represents", ArchitectureEdgeKind.REPRESENTS, representation.id, concept.id)
        val plane = WorkspaceArchitecturePlane(
            DefaultWorkspaceQueryApi(ArchitectureGraphResult(ArchitectureGraph(listOf(representation, concept), listOf(represents)))),
        )
        return ZenwaveLanguageServer(
            modules = emptyList(),
            sessionStore = InMemoryDocumentSessionStore(),
            crossReferenceIndex = InMemoryCrossReferenceIndex(),
            architecturePlane = if (withConcept) plane else null,
        )
    }

    @Test
    fun conceptAtAnswersAnObjectWithTruncatedAndArchitectureResolved() = runTest {
        val result = server(withConcept = true).conceptAt("file:///workspace/orders/model.zdl", "events.OrderPlaced", null)

        assertEquals("zw:sales/orders/event/OrderPlaced", result.concepts.single().id)
        assertFalse(result.truncated)
        assertTrue(result.architectureResolved)
        val json = Json.parseToJsonElement(ArchitectureRequestsJson.conceptAt(result)).jsonObject
        assertEquals(setOf("concepts", "truncated", "architectureResolved"), json.keys)
        assertEquals("event", json["concepts"]!!.jsonArray.single().jsonObject["kind"]!!.jsonPrimitive.content)
        assertEquals("false", json["truncated"].toString())
        assertEquals("true", json["architectureResolved"].toString())
    }

    @Test
    fun conceptAtWithoutAnArchitectureIsEmptyAndNotResolved() = runTest {
        val result = server(withConcept = false).conceptAt("file:///workspace/orders/model.zdl", "events.OrderPlaced", null)

        assertEquals(ConceptAtResult(emptyList(), truncated = false, architectureResolved = false), result)
        assertEquals(
            """{"concepts":[],"truncated":false,"architectureResolved":false}""",
            ArchitectureRequestsJson.conceptAt(result),
        )
    }

    @Test
    fun workspaceStatusJsonHasALowercaseStateAndOmitsAbsentFields() {
        assertEquals("""{"state":"none"}""", ArchitectureRequestsJson.workspaceStatus(WorkspaceStatus(WorkspaceState.NONE)))
        assertEquals(
            """{"state":"failed","manifestUri":"file:///m.yml","message":"boom"}""",
            ArchitectureRequestsJson.workspaceStatus(WorkspaceStatus(WorkspaceState.FAILED, "file:///m.yml", "boom")),
        )
        assertEquals("zenwave/conceptAt", ZenwaveCustomRequests.CONCEPT_AT)
        assertTrue(ZenwaveCustomRequests.CONCEPT_AT in ZenwaveCustomRequests.ALL && ZenwaveCustomRequests.WORKSPACE_STATUS in ZenwaveCustomRequests.ALL)
    }
}
