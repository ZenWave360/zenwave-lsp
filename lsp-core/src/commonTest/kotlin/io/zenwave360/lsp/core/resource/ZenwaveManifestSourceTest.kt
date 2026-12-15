package io.zenwave360.lsp.core.resource

import io.zenwave360.architecture.manifest.ManifestLoadOptions
import io.zenwave360.architecture.manifest.ZenWaveManifestLoader
import io.zenwave360.jsonrefparser.io.DocumentLoader
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** spec:flows/lsp-visualization-requests#lvr-r16. No network: an in-memory loader records what is read. */
class ZenwaveManifestSourceTest {
    private class Recording(private val documents: Map<String, String>) : DocumentLoader {
        val loaded = mutableListOf<String>()
        override fun canLoad(uri: String) = true
        override suspend fun load(uri: String): String {
            loaded += uri
            return documents[uri] ?: error("HTTP 404 for $uri")
        }
    }

    private val manifestUri = "https://git.example.org/arcadia/raw/.zenwave-manifest.yml"
    private val fromGit = "https://git.example.org/sales.orders/raw/api.yml"
    private val fromArtifactory = "https://artifacts.example.org/sales.orders/api.yml"

    private val manifestText = """
        config:
          contentResolution: [git, artifactory]
          sources:
            git:
              provider: generic
              server: https://git.example.org
              contentUrlExpression: "${'$'}{server}/${'$'}{owner.id}/raw/${'$'}{content.path}"
            artifactory:
              server: https://artifacts.example.org
              contentUrlExpression: "${'$'}{server}/${'$'}{owner.id}/${'$'}{content.path}"
        domains:
          sales:
            services:
              orders:
                id: sales.orders
                artifacts:
                  - { type: openapi, path: api.yml, version: 1.0.0 }
    """.trimIndent()

    private suspend fun read(io: Recording, settings: ZenwaveResourceSettings): String {
        val loader = ZenWaveManifestLoader(listOf(io), null)
        val service = ZenwaveResourceService(manifestUri, loader.parse(manifestUri, manifestText), loader, settings = settings)
        return service.read("zenwave:/sales.orders/1.0.0/api.yml").content
    }

    private val both = mapOf(fromGit to "git", fromArtifactory to "artifactory")

    @Test
    fun noChoiceKeepsTheDeclaredOrderAndTheDefaultLoadOptions() = runTest {
        assertEquals(ManifestLoadOptions(), ZenwaveResourceSettings().loadOptions)
        val io = Recording(both)
        assertEquals("git", read(io, ZenwaveResourceSettings()))
        assertEquals(listOf(fromGit), io.loaded)
    }

    @Test
    fun noChosenSourceKeepsTheDefaultOptionsWhateverTheFallbackSays() {
        assertEquals(ManifestLoadOptions(), ZenwaveResourceSettings(manifestSourceFallback = false).loadOptions)
    }

    @Test
    fun theChosenSourceReachesTheLoaderAndTheOthersAreNotReadWithoutFallback() = runTest {
        val settings = ZenwaveResourceSettings(manifestSource = "artifactory", manifestSourceFallback = false)
        assertEquals(ManifestLoadOptions("artifactory", allowFallback = false), settings.loadOptions)
        val io = Recording(both)
        assertEquals("artifactory", read(io, settings))
        assertEquals(listOf(fromArtifactory), io.loaded)
    }

    @Test
    fun withFallbackTheChosenSourceIsTriedFirstThenTheDeclaredOnes() = runTest {
        val io = Recording(mapOf(fromGit to "git"))
        assertEquals("git", read(io, ZenwaveResourceSettings(manifestSource = "artifactory")))
        assertEquals(listOf(fromArtifactory, fromGit), io.loaded)
    }

    @Test
    fun aSourceTheManifestDoesNotDeclareIsReportedByTheLoaderAndNothingIsRead() = runTest {
        val io = Recording(both)
        val failure = assertFailsWith<ResourceRequestException> {
            read(io, ZenwaveResourceSettings(manifestSource = "maven", manifestSourceFallback = false))
        }
        assertTrue("maven" in failure.message.orEmpty() && "not active" in failure.message.orEmpty(), failure.message)
        assertEquals(emptyList(), io.loaded)
    }
}
