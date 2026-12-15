package io.zenwave360.lsp.core.resource

import io.zenwave360.architecture.manifest.ZenWaveManifestLoader
import io.zenwave360.jsonrefparser.io.DocumentLoader
import io.zenwave360.jsonrefparser.model.AuthenticationType
import io.zenwave360.jsonrefparser.model.AuthenticationValue
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** spec:flows/architecture-resources#ar-r6 and #ar-r7, spec:decisions/0008. No network: a scripted HTTP site. */
class CredentialRequestTest {
    private val secret = "s3cr3t-token-9f2c"

    private class Reply(val status: Int, val body: String = "", val location: String? = null)

    private class Sent(val url: String, val headers: Map<String, String>)

    /** What the library's HttpLoader does: header values on every hop that matches, query values on the first URL, up to ten redirects. */
    private class Site(val handler: (url: String, headers: Map<String, String>) -> Reply) {
        val sent = mutableListOf<Sent>()

        fun loader(auth: List<AuthenticationValue>) = object : DocumentLoader {
            override fun canLoad(uri: String) = true

            override suspend fun load(uri: String): String {
                var url = uri + auth.filter { it.type == AuthenticationType.QUERY && it.matches(uri) }
                    .joinToString("") { (if ('?' in uri) "&" else "?") + "${it.key}=${it.value}" }
                repeat(10) {
                    val headers = auth.filter { it.type == AuthenticationType.HEADER && it.matches(url) }.associate { it.key to it.value }
                    sent += Sent(url, headers)
                    val reply = handler(url, headers)
                    when {
                        reply.location != null -> url = reply.location
                        reply.status >= 400 -> error("HTTP ${reply.status}: $url")
                        else -> return reply.body
                    }
                }
                error("Too many redirects for: $uri")
            }
        }
    }

    private class Asked(val answers: MutableList<Credential?>) : CredentialProvider {
        val requests = mutableListOf<CredentialRequest>()
        override suspend fun ask(request: CredentialRequest): Credential? {
            requests += request
            return if (answers.isEmpty()) null else answers.removeAt(0)
        }
    }

    private val manifestUri = "https://git.example.org/arcadia/raw/.zenwave-manifest.yml"
    private val manifestText = """
        config:
          contentResolution: [workspace, git]
          sources:
            git:
              provider: generic
              server: https://git.example.org
              contentUrlExpression: "${'$'}{server}/${'$'}{owner.id}/raw/${'$'}{content.path}"
        domains:
          sales:
            services:
              orders:
                id: sales.orders
                version: 1.0.0
                artifacts:
                  - { type: openapi, path: openapi.yml, version: 0.1.0 }
    """.trimIndent()
    private val address = "zenwave:/sales.orders/0.1.0/openapi.yml"
    private val url = "https://git.example.org/sales.orders/raw/openapi.yml"

    private fun header(value: String = secret) = Credential(CredentialType.HEADER, "Authorization", "Bearer $value")

    private suspend fun service(site: Site, provider: CredentialProvider?): ZenwaveResourceService {
        val loader = ZenWaveManifestLoader(listOf(site.loader(emptyList())), null)
        return ZenwaveResourceService(
            manifestUri,
            loader.parse(manifestUri, manifestText),
            loader,
            credentials = provider,
            credentialLoader = { auth -> ZenWaveManifestLoader(listOf(site.loader(auth)), null) },
        )
    }

    private fun privateSite(status: Int, accepted: Credential = header()) = Site { _, headers ->
        if (headers[accepted.key] == accepted.value) Reply(200, "openapi: 3.0.0") else Reply(status)
    }

    @Test
    fun aRefusalIsAskedOnceAndTheContentIsReturnedFromOneRetry() = runTest {
        for (status in listOf(401, 403, 404)) {
            val site = privateSite(status)
            val asked = Asked(mutableListOf(header()))

            val read = service(site, asked).read(address)

            assertEquals("openapi: 3.0.0", read.content, "status $status")
            assertEquals(1, asked.requests.size)
            assertEquals(
                CredentialRequest(url, "https://git.example.org", CredentialAttempt.INITIAL, status),
                asked.requests.single(),
            )
            assertEquals(listOf(emptyMap(), mapOf("Authorization" to "Bearer $secret")), site.sent.map { it.headers }, "fetch without, then once with")
        }
    }

    @Test
    fun aStatusThatIsNotARefusalIsNotAskedAbout() = runTest {
        val asked = Asked(mutableListOf(header()))
        assertFailsWith<ResourceRequestException> { service(Site { _, _ -> Reply(500) }, asked).read(address) }
        assertEquals(emptyList(), asked.requests)
    }

    @Test
    fun theCredentialIsNotKeptAfterTheFetch() = runTest {
        val site = privateSite(401)
        val asked = Asked(mutableListOf(header()))
        val service = service(site, asked)
        service.read(address)
        // Served from the session cache: no second fetch, no second question.
        service.read(address)
        assertEquals(2, site.sent.size)
        assertEquals(1, asked.requests.size)
    }

    @Test
    fun aCachedResourceIsNotServedToAnotherSession() = runTest {
        val site = privateSite(401)
        service(site, Asked(mutableListOf(header()))).read(address)

        val other = Asked(mutableListOf())
        val failure = assertFailsWith<ResourceRequestException> { service(site, other).read(address) }

        assertEquals(1, other.requests.size)
        assertEquals(ResourceFailureKind.UNRESOLVED, failure.kind)
    }

    @Test
    fun theCredentialMatchesItsExactOriginOnly() {
        val auth = CredentialOrigins.authentication("https://git.example.org", header())
        assertTrue(auth.matches("https://git.example.org/a/b?x=1"))
        assertTrue(auth.matches("HTTPS://GIT.EXAMPLE.ORG:443/a"))
        assertFalse(auth.matches("https://git.example.org.evil.example/a"))
        assertFalse(auth.matches("https://evil.example/git.example.org"))
        assertFalse(auth.matches("https://evil.example/?u=https://git.example.org/"))
        assertFalse(auth.matches("https://git.example.org@evil.example/a"))
        assertFalse(auth.matches("https://git.example.org\\@evil.example/a"))
        assertFalse(auth.matches("http://git.example.org/a"))
        assertFalse(auth.matches("https://git.example.org:8443/a"))
        assertFalse(auth.matches("/relative"))
    }

    @Test
    fun aRedirectToAnotherOriginDoesNotCarryTheCredential() = runTest {
        val site = Site { requested, headers ->
            when {
                requested.startsWith("https://git.example.org/") ->
                    if (headers.isEmpty()) Reply(401) else Reply(302, location = "https://cdn.other.example/blob/openapi.yml")
                else -> Reply(200, "openapi: 3.0.0")
            }
        }
        val asked = Asked(mutableListOf(header()))

        assertEquals("openapi: 3.0.0", service(site, asked).read(address).content)

        val hop = site.sent.last { it.url.startsWith("https://cdn.other.example/") }
        assertEquals(emptyMap(), hop.headers)
        assertEquals(setOf("https://git.example.org"), asked.requests.map { it.origin }.toSet())
    }

    @Test
    fun aQueryCredentialIsSentToItsOriginOnly() = runTest {
        val site = Site { requested, _ ->
            if (requested.contains("private_token=$secret")) Reply(200, "ok") else Reply(401)
        }
        val asked = Asked(mutableListOf(Credential(CredentialType.QUERY, "private_token", secret)))
        assertEquals("ok", service(site, asked).read(address).content)
        assertEquals("$url?private_token=$secret", site.sent.last().url)
    }

    @Test
    fun aNullAnswerFailsTheCandidateAndListsItAsRefused() = runTest {
        val site = privateSite(401)
        val asked = Asked(mutableListOf(null))

        val failure = assertFailsWith<ResourceRequestException> { service(site, asked).read(address) }

        assertEquals(ResourceFailureKind.UNRESOLVED, failure.kind)
        assertEquals(1, asked.requests.size)
        assertEquals(1, site.sent.size, "no retry without a credential")
        val candidate = failure.candidates.single { it.source == "git" }
        assertEquals(url, candidate.url)
        assertTrue(candidate.message!!.startsWith("refused"), candidate.message)
    }

    @Test
    fun aCredentialThatIsRefusedAgainIsAskedAboutOnceMoreWithTheRejectedAttempt() = runTest {
        val site = privateSite(401)
        val asked = Asked(mutableListOf(header("old"), header()))

        assertEquals("openapi: 3.0.0", service(site, asked).read(address).content)

        assertEquals(listOf(CredentialAttempt.INITIAL, CredentialAttempt.REJECTED), asked.requests.map { it.attempt })
        assertEquals(401, asked.requests.last().status)
    }

    @Test
    fun aCredentialRefusedTwiceStopsAfterTheSecondQuestion() = runTest {
        val site = privateSite(401)
        val asked = Asked(mutableListOf(header("old"), header("older"), header("oldest")))

        assertFailsWith<ResourceRequestException> { service(site, asked).read(address) }

        assertEquals(listOf(CredentialAttempt.INITIAL, CredentialAttempt.REJECTED), asked.requests.map { it.attempt })
        assertEquals(3, site.sent.size, "one fetch without a credential and one retry per answer")
    }

    @Test
    fun aDeclinedRejectedAttemptListsTheCandidateAsRefused() = runTest {
        val site = privateSite(401)
        val asked = Asked(mutableListOf(header("old"), null))

        val failure = assertFailsWith<ResourceRequestException> { service(site, asked).read(address) }

        assertTrue(failure.candidates.single { it.source == "git" }.message!!.startsWith("refused"))
    }

    @Test
    fun noCredentialAppearsInAnExceptionOrInTheCandidates() = runTest {
        // A loader that echoes the request, query and headers, into its errors, as an HTTP stack may.
        val site = Site { requested, headers -> Reply(401, "Authorization: ${headers["Authorization"]} for $requested") }
        val echo = object : DocumentLoader {
            override fun canLoad(uri: String) = true
            override suspend fun load(uri: String): String = error("HTTP 401 for $uri Authorization: Bearer $secret token=$secret")
        }
        val loader = ZenWaveManifestLoader(listOf(site.loader(emptyList())), null)
        val service = ZenwaveResourceService(
            manifestUri,
            loader.parse(manifestUri, manifestText),
            loader,
            credentials = Asked(mutableListOf(header(), header())),
            credentialLoader = { ZenWaveManifestLoader(listOf(echo), null) },
        )

        val failure = assertFailsWith<ResourceRequestException> { service.read(address) }

        val text = listOf(failure.message.orEmpty()) + failure.candidates.flatMap { listOf(it.source, it.url, it.message.orEmpty()) }
        assertTrue(text.none { secret in it }, text.toString())
        assertFalse(ResourceJson.failureData(failure).toString().contains(secret))
    }

    @Test
    fun anExceptionRaisedByTheRetryDoesNotCarryTheCredential() = runTest {
        val site = privateSite(401)
        val loader = ZenWaveManifestLoader(listOf(site.loader(emptyList())), null)
        val boom = object : DocumentLoader {
            override fun canLoad(uri: String) = true
            override suspend fun load(uri: String): String = throw IllegalStateException("socket $secret closed")
        }
        val service = ZenwaveResourceService(
            manifestUri,
            loader.parse(manifestUri, manifestText),
            loader,
            credentials = Asked(mutableListOf(header())),
            credentialLoader = { ZenWaveManifestLoader(listOf(boom), null) },
        )

        val failure = assertFailsWith<ResourceRequestException> { service.read(address) }

        assertFalse(failure.message.orEmpty().contains(secret), failure.message)
    }

    @Test
    fun aCredentialNeverShowsItsValue() {
        assertFalse(header().toString().contains(secret))
    }

    @Test
    fun withoutTheClientsOptInNothingIsAskedAndTheRefusalStands() = runTest {
        val site = privateSite(401)
        val relay = CredentialRelay()
        val asked = Asked(mutableListOf(header()))

        // The relay is empty: the capability was not advertised.
        assertFailsWith<ResourceRequestException> { service(site, relay).read(address) }
        assertFalse(relay.enabled)
        // A provider that says it is disabled is not asked either, and neither is no provider at all.
        val disabled = object : CredentialProvider {
            override val enabled = false
            override suspend fun ask(request: CredentialRequest): Credential? = error("must not be asked")
        }
        assertFailsWith<ResourceRequestException> { service(site, disabled).read(address) }
        assertFailsWith<ResourceRequestException> { service(site, null).read(address) }

        assertTrue(site.sent.all { it.headers.isEmpty() })
        assertEquals(emptyList(), asked.requests)
        relay.delegate = asked
        assertTrue(relay.enabled)
        assertEquals("openapi: 3.0.0", service(site, relay).read(address).content)
        assertNotNull(asked.requests.singleOrNull())
    }
}
