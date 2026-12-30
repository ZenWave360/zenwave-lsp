package io.zenwave360.lsp.core.dossier

import io.zenwave360.lsp.core.xref.InMemoryCrossReferenceIndex
import io.zenwave360.lsp.core.platform.InMemoryDocumentSessionStore
import io.zenwave360.lsp.core.platform.DocumentReader
import io.zenwave360.lsp.core.platform.ZenwaveLanguageServer
import io.zenwave360.lsp.core.resource.AbsoluteHttpExchange
import io.zenwave360.lsp.core.resource.Credential
import io.zenwave360.lsp.core.resource.CredentialAttempt
import io.zenwave360.lsp.core.resource.CredentialProvider
import io.zenwave360.lsp.core.resource.CredentialRequest
import io.zenwave360.lsp.core.resource.CredentialType
import io.zenwave360.lsp.core.resource.HeaderedHttpFetch
import io.zenwave360.lsp.core.resource.ZenwaveResourceSettings
import io.zenwave360.lsp.core.zdl.ZdlLanguageModule
import io.zenwave360.lsp.core.zfl.ZflLanguageModule
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** spec:flows/project-spec#ps-r10. No network: a scripted HTTP client. */
class SpecCredentialsTest {
    private val project = "file:///ws/shop/docs/project.md"
    private val raw = "https://raw.githubusercontent.com"
    private val address = "$raw/acme/orders/main/orders.zdl"
    private val secret = "s3cr3t-token-9f2c"
    private val zdl = "config {\n  title \"Private Orders\"\n}\nentity Order {}\n"

    private class Net(val answer: (url: String, headers: Map<String, String>) -> AbsoluteHttpExchange) : HeaderedHttpFetch {
        val sent = mutableListOf<Pair<String, Map<String, String>>>()

        override suspend fun exchange(url: String, headers: Map<String, String>) = answer(url, headers).also { sent += url to headers }
    }

    private class Asked(val authorised: Map<String, Credential>) : CredentialProvider {
        val requests = mutableListOf<CredentialRequest>()

        override suspend fun ask(request: CredentialRequest): Credential? = authorised[request.origin].also { requests += request }
    }

    private fun status(code: Int, location: String? = null) = AbsoluteHttpExchange(code, location, "")
    private fun token(value: String = secret) = Credential(CredentialType.HEADER, "Authorization", "Bearer $value")
    private fun isPrivate(code: Int) = Net { _, headers -> if (headers["Authorization"] == "Bearer $secret") AbsoluteHttpExchange(200, null, zdl) else status(code) }

    private fun server(net: Net, asked: Asked?, spec: String = "  - from: $raw/acme/orders/main\n    zdl: orders.zdl\n", allowed: List<String> = listOf("raw.githubusercontent.com"), files: Map<String, String> = emptyMap()) = ZenwaveLanguageServer(
        modules = listOf(ZdlLanguageModule(), ZflLanguageModule()),
        sessionStore = InMemoryDocumentSessionStore(),
        crossReferenceIndex = InMemoryCrossReferenceIndex(),
        documentReader = object : DocumentReader {
            override suspend fun read(uri: String) = (files + (project to "---\nspec:\n$spec---\n# Shop\n"))[uri] ?: throw IllegalStateException("$uri does not exist")
        },
        absoluteHttp = { net.exchange(it, emptyMap()) },
        credentialHttp = net,
    ).also {
        it.credentials.delegate = asked
        it.applyResourceSettings(ZenwaveResourceSettings(allowedDomains = allowed))
    }

    private suspend fun ZenwaveLanguageServer.titles(): List<String> {
        val answer = projectFiles("""{"textDocument":{"uri":"$project"}}""")
        assertFalse(secret in answer)
        return Json.parseToJsonElement(answer).jsonObject.getValue("files").jsonArray.map { it.jsonObject.getValue("title").jsonPrimitive.content }
    }

    @Test
    fun aPrivateAddressOfTheBlockIsReadWithTheCredentialOfItsOrigin() = runTest {
        for (code in listOf(401, 403, 404)) {
            val net = isPrivate(code)
            val asked = Asked(mapOf(raw to token()))
            assertEquals(listOf("Private Orders"), server(net, asked).titles(), "status $code")
            assertEquals(listOf(CredentialRequest(address, raw, CredentialAttempt.INITIAL, code)), asked.requests)
            assertEquals(listOf(emptyMap(), mapOf("Authorization" to "Bearer $secret")), net.sent.map { it.second })
        }
    }

    @Test
    fun aPublicOneIsReadWithoutAsking() = runTest {
        val asked = Asked(mapOf(raw to token()))
        assertEquals(listOf("Private Orders"), server(Net { _, _ -> AbsoluteHttpExchange(200, null, zdl) }, asked).titles())
        assertEquals(emptyList(), asked.requests)
    }

    @Test
    fun anOriginThatTheUserDidNotAuthoriseGetsNothing() = runTest {
        val net = isPrivate(401)
        assertEquals(emptyList(), server(net, Asked(emptyMap())).titles())
        assertEquals(listOf(address to emptyMap()), net.sent)
        // A client that cannot be asked is read as before.
        assertEquals(emptyList(), server(isPrivate(401), null).titles())
    }

    @Test
    fun aDomainThatIsNotAllowedIsNeitherReadNorAskedAbout() = runTest {
        val net = isPrivate(401)
        val asked = Asked(mapOf(raw to token()))
        assertEquals(emptyList(), server(net, asked, allowed = listOf("example.com")).titles())
        assertEquals(emptyList(), net.sent)
        assertEquals(emptyList(), asked.requests)
    }

    @Test
    fun aRefusedCredentialIsNotAskedForAgainAndAFileThatIsNotThereIsNotARefusal() = runTest {
        for (code in listOf(401, 403, 404)) {
            val net = Net { _, _ -> status(code) }
            val asked = Asked(mapOf(raw to token("old")))
            assertEquals(emptyList(), server(net, asked).titles())
            assertEquals(listOf(CredentialAttempt.INITIAL), asked.requests.map { it.attempt }, "status $code")
            assertEquals(2, net.sent.size)
        }
        // Only a Git host hides what is private behind a 404.
        val other = Asked(mapOf("https://example.com" to token()))
        assertEquals(emptyList(), server(Net { _, _ -> status(404) }, other, "  - from: https://example.com/api\n    zdl: orders.zdl\n", listOf("example.com")).titles())
        assertEquals(emptyList(), other.requests)
    }

    @Test
    fun theCredentialDoesNotFollowARedirectToAnotherOrigin() = runTest {
        val net = Net { url, headers ->
            if (url.startsWith("https://cdn.example.com/")) AbsoluteHttpExchange(200, null, zdl)
            else if (headers.isEmpty()) status(401) else status(302, "https://cdn.example.com/orders.zdl")
        }
        assertEquals(listOf("Private Orders"), server(net, Asked(mapOf(raw to token())), allowed = listOf("raw.githubusercontent.com", "cdn.example.com")).titles())
        assertEquals(emptyMap(), net.sent.single { "cdn." in it.first }.second)
    }

    @Test
    fun anAddressThatOnlyAZdlOfAFlowNamesIsReadWithoutCredentials() = runTest {
        val zfl = "file:///ws/shop/flows/buy.zfl"
        val flow = "systems {\n  @zdl(\"$address\")\n  Orders { service OrderService { commands: placeOrder } }\n}\nflow Buy {\n  start Purchase { sku String }\n  when Purchase do placeOrder { service Orders.OrderService }\n}\n"
        val net = isPrivate(401)
        val asked = Asked(mapOf(raw to token()))
        val server = server(net, asked, "  - zfl: flows/buy.zfl\n", files = mapOf(zfl to flow, "file:///ws/shop/shop.dossier.json" to "{}"))
        server.dossier("""{"textDocument":{"uri":"file:///ws/shop/shop.dossier.json"},"selection":{"from":"docs/project.md"},"candidates":["$zfl","$project"]}""")
        assertEquals(setOf(address to emptyMap()), net.sent.toSet())
        assertEquals(emptyList(), asked.requests)
    }
}
