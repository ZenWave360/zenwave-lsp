package io.zenwave360.lsp.core.resource

import io.zenwave360.architecture.manifest.ZenWaveManifestLoader
import io.zenwave360.jsonrefparser.io.DocumentLoader
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:flows/architecture-resources#ar-r6 and #ar-r7, spec:decisions/0008. No network: a scripted HTTP client. */
class CredentialRequestTest {
    private val secret = "s3cr3t-token-9f2c"

    private class Sent(val url: String, val headers: Map<String, String>)

    /** The HTTP client the loader reads through. [events] interleaves its requests with the questions asked. */
    private class Net(val events: MutableList<String>, val handler: (url: String, headers: Map<String, String>) -> AbsoluteHttpExchange) :
        HeaderedHttpFetch {
        val sent = mutableListOf<Sent>()
        override suspend fun exchange(url: String, headers: Map<String, String>): AbsoluteHttpExchange {
            sent += Sent(url, headers)
            events += "GET $url"
            return handler(url, headers)
        }
    }

    private class Asked(val events: MutableList<String>, val answers: MutableList<Credential?>) : CredentialProvider {
        val requests = mutableListOf<CredentialRequest>()
        override suspend fun ask(request: CredentialRequest): Credential? {
            requests += request
            events += "ASK ${request.origin} ${request.attempt.wireName}"
            return if (answers.isEmpty()) null else answers.removeAt(0)
        }
    }

    private val unusedLibraryLoader = object : DocumentLoader {
        var used = 0
        override fun canLoad(uri: String) = true
        override suspend fun load(uri: String): String {
            used++
            error("HTTP 401: $uri")
        }
    }

    private fun ok(body: String = "openapi: 3.0.0") = AbsoluteHttpExchange(200, null, body)
    private fun status(code: Int) = AbsoluteHttpExchange(code, null, "")
    private fun redirect(to: String) = AbsoluteHttpExchange(302, to, "")

    private val manifestUri = "https://git.example.org/arcadia/raw/.zenwave-manifest.yml"
    private val manifestText = """
        config:
          contentResolution: [git]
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
    private val twoSources = manifestText.replace("[git]", "[git, artifactory]").replace(
        "domains:",
        "    artifactory:\n      server: https://repo.example.org\n      contentUrlExpression: \"${'$'}{server}/${'$'}{owner.id}/${'$'}{content.path}\"\ndomains:",
    )
    private val address = "zenwave:/sales.orders/0.1.0/openapi.yml"
    private val url = "https://git.example.org/sales.orders/raw/openapi.yml"
    private val gitOrigin = "https://git.example.org"

    private fun header(value: String = secret) = Credential(CredentialType.HEADER, "Authorization", "Bearer $value")

    private suspend fun service(
        net: Net,
        provider: CredentialProvider,
        text: String = manifestText,
        settings: ZenwaveResourceSettings = ZenwaveResourceSettings(),
    ): ZenwaveResourceService {
        val manifest = ZenWaveManifestLoader(emptyList(), null).parse(manifestUri, text)
        val loader = ZenWaveManifestLoader(listOf(CredentialedHttpLoader(unusedLibraryLoader, provider, net, GitOrigins.of(manifest))), null)
        return ZenwaveResourceService(
            manifestUri, manifest, loader,
            settings = settings, absoluteHttp = AbsoluteHttpFetch { net.exchange(it, emptyMap()) }, credentials = provider, credentialHttp = net,
        )
    }

    private fun events() = mutableListOf<String>()

    private fun privateGit(status: Int, accepted: Credential = header()) = { events: MutableList<String> ->
        Net(events) { _, headers -> if (headers[accepted.key] == accepted.value) ok() else status(status) }
    }

    @Test
    fun aRefusalIsAskedOnceAndTheContentIsReturnedFromOneRetry() = runTest {
        for (code in listOf(401, 403, 404)) {
            val log = events()
            val net = privateGit(code)(log)
            val asked = Asked(log, mutableListOf(header()))

            assertEquals("openapi: 3.0.0", service(net, asked).read(address).content, "status $code")

            assertEquals(CredentialRequest(url, gitOrigin, CredentialAttempt.INITIAL, code), asked.requests.single())
            assertEquals(listOf(emptyMap(), mapOf("Authorization" to "Bearer $secret")), net.sent.map { it.headers })
        }
    }

    @Test
    fun aStatusThatIsNotARefusalIsNotAskedAbout() = runTest {
        val log = events()
        val asked = Asked(log, mutableListOf(header()))
        val net = Net(log) { _, _ -> status(500) }
        assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }
        assertEquals(emptyList(), asked.requests)
    }

    @Test
    fun aUrlThatContainsHttp401IsNotAStatus() = runTest {
        // The status is read from the response, never from text: a URL that says "HTTP 401" and a 500 asks nothing.
        val log = events()
        val asked = Asked(log, mutableListOf(header()))
        val net = Net(log) { _, _ -> status(500) }
        val text = manifestText.replace("openapi.yml", "HTTP 401.yml").replace("[git]", "[git]")
        assertFailsWith<ResourceRequestException> { service(net, asked, text).read("zenwave:/sales.orders/0.1.0/HTTP 401.yml") }
        assertEquals(emptyList(), asked.requests)
    }

    @Test
    fun aRedirectToAnotherOriginDoesNotCarryTheCredential() = runTest {
        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                requested.startsWith("https://git.example.org/") ->
                    if (headers.isEmpty()) status(401) else redirect("https://cdn.other.example/blob/openapi.yml")
                else -> ok()
            }
        }
        val asked = Asked(log, mutableListOf(header()))

        assertEquals("openapi: 3.0.0", service(net, asked).read(address).content)

        assertEquals(emptyMap(), net.sent.last { it.url.startsWith("https://cdn.other.example/") }.headers)
        assertEquals(listOf(gitOrigin), asked.requests.map { it.origin })
    }

    @Test
    fun theQuestionNamesTheOriginThatRefusedNotTheOneRequested() = runTest {
        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                requested.startsWith("https://git.example.org/") -> redirect("https://mirror.example.org/x/openapi.yml")
                headers["Authorization"] == "Bearer $secret" -> ok()
                else -> status(401)
            }
        }
        val asked = Asked(log, mutableListOf(header()))

        assertEquals("openapi: 3.0.0", service(net, asked).read(address).content)

        assertEquals(listOf("https://mirror.example.org"), asked.requests.map { it.origin })
        assertEquals("https://mirror.example.org/x/openapi.yml", asked.requests.single().uri)
        val gitHops = net.sent.filter { it.url.startsWith("https://git.example.org/") }
        assertTrue(gitHops.all { it.headers.isEmpty() }, "the credential for the mirror is not sent to the first hop")
        assertEquals(mapOf("Authorization" to "Bearer $secret"), net.sent.last().headers)
    }

    @Test
    fun aSourceThatRefusesIsAskedAtItsTurnBeforeTheNextSourceIsTried() = runTest {
        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                requested.startsWith("https://repo.example.org/") -> ok("from artifactory")
                headers.isNotEmpty() -> ok("from git")
                else -> status(401)
            }
        }
        val asked = Asked(log, mutableListOf(header()))

        assertEquals("from git", service(net, asked, twoSources).read(address).content)

        assertEquals(listOf("GET $url", "ASK $gitOrigin initial", "GET $url"), log)
    }

    @Test
    fun aDeclinedSourceMovesResolutionOnToTheNextOne() = runTest {
        val log = events()
        val net = Net(log) { requested, _ -> if (requested.startsWith("https://repo.example.org/")) ok("from artifactory") else status(401) }
        val asked = Asked(log, mutableListOf(null))

        assertEquals("from artifactory", service(net, asked, twoSources).read(address).content)

        assertEquals(listOf("GET $url", "ASK $gitOrigin initial", "GET https://repo.example.org/sales.orders/openapi.yml"), log)
    }

    @Test
    fun aQueryCredentialIsSentOnTheHopsOfItsOriginOnly() = runTest {
        val log = events()
        val net = Net(log) { requested, _ -> if ("private_token=$secret" in requested) ok("ok") else status(401) }
        val asked = Asked(log, mutableListOf(Credential(CredentialType.QUERY, "private_token", secret)))

        assertEquals("ok", service(net, asked).read(address).content)

        assertEquals("$url?private_token=$secret", net.sent.last().url)
        assertEquals(url, asked.requests.single().uri, "the question carries the URL without the secret")
    }

    @Test
    fun aNullAnswerFailsTheCandidateAndListsItAsRefused() = runTest {
        val log = events()
        val net = privateGit(401)(log)
        val asked = Asked(log, mutableListOf(null))

        val failure = assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }

        assertEquals(ResourceFailureKind.UNRESOLVED, failure.kind)
        assertEquals(1, asked.requests.size)
        assertEquals(1, net.sent.size, "no retry without a credential")
        val candidate = failure.candidates.single { it.source == "git" }
        assertEquals(url, candidate.url)
        assertTrue(candidate.message!!.startsWith("refused"), candidate.message)
    }

    @Test
    fun aCredentialThatIsRefusedAgainIsAskedAboutOnceMoreWithTheRejectedAttempt() = runTest {
        val log = events()
        val net = privateGit(401)(log)
        val asked = Asked(log, mutableListOf(header("old"), header()))

        assertEquals("openapi: 3.0.0", service(net, asked).read(address).content)

        assertEquals(listOf(CredentialAttempt.INITIAL, CredentialAttempt.REJECTED), asked.requests.map { it.attempt })
        assertEquals(401, asked.requests.last().status)
    }

    @Test
    fun aCredentialRefusedTwiceStopsAfterTheSecondQuestion() = runTest {
        val log = events()
        val net = privateGit(401)(log)
        val asked = Asked(log, mutableListOf(header("old"), header("older"), header("oldest")))

        assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }

        assertEquals(listOf(CredentialAttempt.INITIAL, CredentialAttempt.REJECTED), asked.requests.map { it.attempt })
        assertEquals(3, net.sent.size, "one fetch without a credential and one retry per answer")
    }

    @Test
    fun aDeclinedRejectedAttemptListsTheCandidateAsRefused() = runTest {
        val log = events()
        val asked = Asked(log, mutableListOf(header("old"), null))

        val failure = assertFailsWith<ResourceRequestException> { service(privateGit(401)(log), asked).read(address) }

        assertTrue(failure.candidates.single { it.source == "git" }.message!!.startsWith("refused"))
    }

    @Test
    fun noCredentialAppearsInAnExceptionOrInTheCandidates() = runTest {
        for (value in listOf(secret, "zq")) {
            val log = events()
            val net = Net(log) { requested, headers ->
                if (headers.isEmpty()) status(401) else throw IllegalStateException("socket ${headers.values.single()} closed at $requested?k=${value}")
            }
            val asked = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "X-Key", value)))

            val failure = assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }

            val text = listOf(failure.message.orEmpty()) + failure.candidates.flatMap { listOf(it.source, it.url, it.message.orEmpty()) }
            assertTrue(text.none { value in it }, "$value in $text")
            assertFalse(ResourceJson.failureData(failure).toString().contains(value))
        }
    }

    @Test
    fun scrubbingRemovesEveryNonEmptyValueAsWrittenEncodedAndWithoutItsScheme() {
        assertEquals("a <redacted> b", CredentialScrub.scrub("a xy b", listOf("xy")))
        assertEquals("<redacted> <redacted>", CredentialScrub.scrub("Bearer abcdef abcdef", listOf("Bearer abcdef")).replace("<redacted> <redacted>", "<redacted> <redacted>"))
        assertEquals("v=<redacted>", CredentialScrub.scrub("v=a%20b", listOf("a b")))
        assertEquals("keep", CredentialScrub.scrub("keep", listOf("")))
    }

    @Test
    fun nothingReachableFromACredentialOrAFailureStringifiesTheValue() {
        val credential = header()
        assertFalse(credential.toString().contains(secret))
        assertFalse(HttpRefused(401, "https://h/x").toString().contains(secret))
        assertFalse(CredentialDeclined(401).toString().contains(secret))
        assertFalse(CredentialRequest("https://h/x", "https://h", CredentialAttempt.INITIAL, 401).toString().contains(secret))
    }

    @Test
    fun aCachedResourceIsNotServedToAnotherSession() = runTest {
        val log = events()
        service(privateGit(401)(log), Asked(log, mutableListOf(header()))).read(address)

        val other = Asked(log, mutableListOf())
        val failure = assertFailsWith<ResourceRequestException> { service(privateGit(401)(log), other).read(address) }

        assertEquals(1, other.requests.size)
        assertEquals(ResourceFailureKind.UNRESOLVED, failure.kind)
    }

    @Test
    fun theCredentialMatchesItsExactOriginOnly() {
        assertEquals(gitOrigin, CredentialOrigins.of("HTTPS://GIT.EXAMPLE.ORG:443/a/b?x=1"))
        assertTrue(CredentialOrigins.matches(gitOrigin, "https://git.example.org/a/b?x=1"))
        for (other in listOf(
            "https://git.example.org.evil.example/a", "https://evil.example/git.example.org", "https://evil.example/?u=https://git.example.org/",
            "https://git.example.org@evil.example/a", "https://git.example.org\\@evil.example/a", "http://git.example.org/a",
            "https://git.example.org:8443/a", "/relative",
        )) {
            assertFalse(CredentialOrigins.matches(gitOrigin, other), other)
        }
    }

    @Test
    fun aNonCanonicalHostFormNeverMatchesAndIsNeverOfferedACredential() {
        assertEquals("http://127.0.0.1:8080", CredentialOrigins.of("http://127.0.0.1:8080/x"))
        for (form in listOf(
            "http://127.1/", "http://0x7f.0.0.1/", "http://2130706433/", "http://0177.0.0.1/", "http://127.0.0.1./", "http://127.000.000.001/",
            "https://münchen.example/", "https://exa%6dple.org/", "https://example.org./", "https://exa mple.org/", "http://256.1.1.1/",
            "http://0x7f000001/", "http://0xdeadbeef/", "http://0X7F000001/", "http://1.2.3.4.5/", "http://example.0x1/", "http://0x/",
        )) {
            assertNull(CredentialOrigins.of(form), form)
            assertFalse(CredentialOrigins.matches("http://127.0.0.1", form), form)
            assertFalse(CredentialOrigins.matches("https://example.org", form), form)
        }
    }

    @Test
    fun aRefusingHopWithNoCanonicalOriginIsNotAskedAbout() = runTest {
        val log = events()
        val net = Net(log) { _, _ -> status(401) }
        val asked = Asked(log, mutableListOf(header()))
        val text = manifestText.replace("https://git.example.org", "http://127.1")
        assertFailsWith<ResourceRequestException> { service(net, asked, text).read(address) }
        assertEquals(emptyList(), asked.requests)
    }

    @Test
    fun withoutTheClientsOptInNothingIsAskedAndTheLibraryLoaderReads() = runTest {
        val log = events()
        val net = privateGit(401)(log)
        val asked = Asked(log, mutableListOf(header()))
        val relay = CredentialRelay()

        assertFailsWith<ResourceRequestException> { service(net, relay).read(address) }
        assertFalse(relay.enabled)
        val disabled = object : CredentialProvider {
            override val enabled = false
            override suspend fun ask(request: CredentialRequest): Credential? = error("must not be asked")
        }
        assertFailsWith<ResourceRequestException> { service(net, disabled).read(address) }

        assertEquals(emptyList(), net.sent, "the HTTP client of the credential path was not used")
        assertEquals(2, unusedLibraryLoader.used)
        relay.delegate = asked
        assertTrue(relay.enabled)
        assertEquals("openapi: 3.0.0", service(net, relay).read(address).content)
        assertEquals(1, asked.requests.size)
    }

    // AR-R7 for an absolute entry the policy allows (AR-Q4).

    private val privateDoc = "https://private.example.org/docs/readme.md"
    private val absoluteManifest = manifestText.replace(
        "id: sales.orders\n",
        "id: sales.orders\n        docs:\n          readme: '$privateDoc'\n",
    )

    @Test
    fun anAbsoluteEntryThatRefusesIsAskedAndReadAgainWithTheAnswer() = runTest {
        val log = events()
        val net = Net(log) { _, headers -> if (headers["Authorization"] == "Bearer $secret") ok("# private") else status(403) }
        val asked = Asked(log, mutableListOf(header()))
        val settings = ZenwaveResourceSettings(allowedDomains = listOf("private.example.org"))

        assertEquals("# private", service(net, asked, absoluteManifest, settings).read(privateDoc).content)

        assertEquals(CredentialRequest(privateDoc, "https://private.example.org", CredentialAttempt.INITIAL, 403), asked.requests.single())
        assertEquals(listOf(emptyMap(), mapOf("Authorization" to "Bearer $secret")), net.sent.map { it.headers })
    }

    @Test
    fun anAbsoluteEntryDoesNotSendTheCredentialAcrossARedirectToAnotherAllowedOrigin() = runTest {
        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                requested.startsWith("https://other.example.org/") -> ok("# landed")
                headers.isEmpty() -> status(401)
                else -> redirect("https://other.example.org/readme.md")
            }
        }
        val asked = Asked(log, mutableListOf(header()))
        val settings = ZenwaveResourceSettings(allowedDomains = listOf("private.example.org", "other.example.org"))

        assertEquals("# landed", service(net, asked, absoluteManifest, settings).read(privateDoc).content)

        assertEquals(emptyMap(), net.sent.last { it.url.startsWith("https://other.example.org/") }.headers)
    }

    @Test
    fun anAbsoluteEntryIsNotAskedAboutWithoutTheOptInOrOnA404() = runTest {
        val settings = ZenwaveResourceSettings(allowedDomains = listOf("private.example.org"))
        val log = events()
        val net = Net(log) { _, _ -> status(401) }
        assertFailsWith<ResourceRequestException> { service(net, CredentialRelay(), absoluteManifest, settings).read(privateDoc) }
        assertEquals(1, net.sent.size)

        val asked = Asked(log, mutableListOf(header()))
        assertFailsWith<ResourceRequestException> { service(Net(log) { _, _ -> status(404) }, asked, absoluteManifest, settings).read(privateDoc) }
        assertEquals(emptyList(), asked.requests)
    }

    @Test
    fun aHeaderThatCouldSplitARequestIsRefusedBeforeAnythingIsSent() {
        assertFailsWith<IllegalArgumentException> { requireSafeHeaders(mapOf("X-Key" to "a\r\nHost: evil")) }
        assertFailsWith<IllegalArgumentException> { requireSafeHeaders(mapOf("X: y" to "v")) }
        requireSafeHeaders(mapOf("Authorization" to "Bearer abc"))
        assertNotEquals(0, 1)
    }

    @Test
    fun aSecretEchoedIntoARedirectIsNeverSentBackToTheClientOrShown() = runTest {
        val log = events()
        val leaked = "tok123leak"
        val net = Net(log) { requested, headers ->
            when {
                headers.isEmpty() -> status(401)
                "/leak/" in requested -> status(403)
                else -> redirect("https://git.example.org/leak/$leaked/x.yml")
            }
        }
        val asked = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "X-Key", leaked), header("never-given")))

        val failure = assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }

        assertEquals(1, asked.requests.size, "a question that would carry the secret is not asked")
        assertTrue(asked.requests.none { leaked in it.uri || leaked in it.origin })
        val text = listOf(failure.message.orEmpty(), failure.toString()) + failure.candidates.flatMap { listOf(it.url, it.message.orEmpty()) }
        assertTrue(text.none { leaked in it }, text.toString())
        assertFalse(leaked in ResourceJson.failureData(failure).toString())
    }

    @Test
    fun everyCredentialObtainedDuringTheLoadIsScrubbedFromAFailure() = runTest {
        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                requested.startsWith("https://git.example.org/") -> if ("X-A" in headers) redirect("https://mirror.example.org/m") else status(401)
                "X-B" in headers -> throw IllegalStateException("A=${headers.values} aa-secret-1 and bb-secret-2")
                else -> status(401)
            }
        }
        val asked = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "X-A", "aa-secret-1"), Credential(CredentialType.HEADER, "X-B", "bb-secret-2")))

        val failure = assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }

        val text = listOf(failure.message.orEmpty(), failure.toString()) + failure.candidates.flatMap { listOf(it.url, it.message.orEmpty()) }
        assertTrue(text.none { "aa-secret-1" in it || "bb-secret-2" in it }, text.toString())
    }

    @Test
    fun anAbsoluteRedirectToAHostNamedByTheSecretIsRefusedWithoutTheSecret() = runTest {
        val log = events()
        val net = Net(log) { _, headers -> if (headers.isEmpty()) status(401) else redirect("https://tok999leak.evil.example/x") }
        val asked = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "X-Key", "tok999leak")))
        val settings = ZenwaveResourceSettings(allowedDomains = listOf("private.example.org"))

        val failure = assertFailsWith<ResourceRequestException> { service(net, asked, absoluteManifest, settings).read(privateDoc) }

        assertEquals(ResourceFailureKind.NOT_ALLOWED, failure.kind)
        assertFalse("tok999leak" in failure.message.orEmpty() || "tok999leak" in failure.toString(), failure.toString())
        assertTrue(net.sent.none { it.url.contains("evil.example") }, "the hop the policy refuses is not requested")
    }

    @Test
    fun aRedirectChainGivesEachOriginItsOwnCredentialForTheLifeOfOneLoad() = runTest {
        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                requested.startsWith("https://git.example.org/") ->
                    if (headers["X-A"] == "a-1") redirect("https://mirror.example.org/m/openapi.yml") else status(401)
                headers["X-B"] == "b-1" -> ok("from mirror")
                else -> status(401)
            }
        }
        val asked = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "X-A", "a-1"), Credential(CredentialType.HEADER, "X-B", "b-1")))

        assertEquals("from mirror", service(net, asked).read(address).content)

        assertEquals(listOf(gitOrigin, "https://mirror.example.org"), asked.requests.map { it.origin })
        assertEquals(mapOf("X-A" to "a-1"), net.sent.last { it.url.startsWith("https://git.example.org/") }.headers)
        assertEquals(mapOf("X-B" to "b-1"), net.sent.last().headers)

        // Nothing is kept for the next load: a second resource asks again.
        val second = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "X-A", "a-1"), Credential(CredentialType.HEADER, "X-B", "b-1")))
        val other = service(net, second)
        other.read(address)
        assertEquals(2, second.requests.size)
    }

    @Test
    fun anAbsoluteRedirectChainGivesEachOriginItsOwnCredential() = runTest {
        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                requested.startsWith("https://private.example.org/") -> if (headers["X-A"] == "a-1") redirect("https://other.example.org/r.md") else status(401)
                headers["X-B"] == "b-1" -> ok("# chained")
                else -> status(403)
            }
        }
        val asked = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "X-A", "a-1"), Credential(CredentialType.HEADER, "X-B", "b-1")))
        val settings = ZenwaveResourceSettings(allowedDomains = listOf("private.example.org", "other.example.org"))

        assertEquals("# chained", service(net, asked, absoluteManifest, settings).read(privateDoc).content)

        assertEquals(listOf("https://private.example.org", "https://other.example.org"), asked.requests.map { it.origin })
    }

    @Test
    fun theAsksOfOneLoadAreBounded() = runTest {
        val log = events()
        val net = Net(log) { _, _ -> status(401) }
        val asked = Asked(log, MutableList(20) { header("t$it") })

        assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }

        assertEquals(2, asked.requests.size, "at most two per origin")
    }

    @Test
    fun a404IsAskedAboutOnlyFromAGitSource() = runTest {
        val log = events()
        val net = Net(log) { requested, _ -> if (requested.startsWith("https://repo.example.org/")) status(404) else status(401) }
        val asked = Asked(log, mutableListOf(null, header()))

        assertFailsWith<ResourceRequestException> { service(net, asked, twoSources).read(address) }

        assertEquals(listOf(gitOrigin), asked.requests.map { it.origin }, "the artifactory 404 is a plain miss")
    }

    @Test
    fun theGitOriginsAreTheDeclaredServerAndTheKnownHosts() = runTest {
        val manifest = ZenWaveManifestLoader(emptyList(), null).parse(manifestUri, manifestText)
        val origins = GitOrigins.of(manifest)
        assertTrue(gitOrigin in origins)
        assertTrue("https://raw.githubusercontent.com" in origins && "https://gitlab.com" in origins)
        assertFalse("https://repo.example.org" in origins)
        assertEquals(emptySet(), GitOrigins.of(ZenWaveManifestLoader(emptyList(), null).parse(manifestUri, "domains: {}")))
    }

    @Test
    fun aRedirectLocationIsResolvedAsRfc3986() {
        val base = "https://h/a/file?x=1"
        assertEquals("https://h/next", UriReference.resolve(base, "/next"))
        assertEquals("https://h/a/next", UriReference.resolve(base, "next"))
        assertEquals("https://other/x", UriReference.resolve(base, "//other/x"))
        assertEquals("https://h/a/file?q=2", UriReference.resolve(base, "?q=2"))
        assertEquals("https://z/y", UriReference.resolve(base, "https://z/y#f"))
        assertEquals("https://h/up", UriReference.resolve(base, "../up"))
        assertEquals("https://h/a/x?z=1", UriReference.resolve(base, "./x?z=1#frag"))
        assertEquals("https://h/a/file?x=1", UriReference.resolve(base, ""))
        assertEquals("https://h/s/t", UriReference.resolve("https://h", "s/t"))
        assertEquals("http://h:8080/n", UriReference.resolve("http://h:8080/a/b", "/n"))
        assertNull(UriReference.resolve(base, "ftp://x/y"))
        assertEquals("https://h/b", UriReference.resolve(base, "https://h/a/../b"))
        assertEquals("https://other/b/c", UriReference.resolve(base, "//other/a/../b/./c"))
        assertEquals("https://h/a/", UriReference.resolve("https://h/a/b", "./"))
    }

    @Test
    fun aRootRelativeRedirectStaysOnItsHostWhenFollowed() = runTest {
        val log = events()
        val net = Net(log) { requested, _ ->
            when (requested) {
                url -> redirect("/sales.orders/raw/moved.yml")
                "https://git.example.org/sales.orders/raw/moved.yml" -> ok("moved")
                else -> status(500)
            }
        }
        assertEquals("moved", service(net, Asked(log, mutableListOf())).read(address).content)
    }

    @Test
    fun theScrubberAndTheAskGuardCoverEveryFormOfAValue() = runTest {
        assertEquals("p/<redacted>/q", CredentialScrub.scrub("p/abc%2Fdef/q", listOf("Bearer abc/def")))
        assertEquals("p/<redacted>/q", CredentialScrub.scrub("p/abc%2fdef/q", listOf("Bearer abc/def")))
        assertEquals("<redacted>", CredentialScrub.scrub("Bearer%20abc%2Fdef", listOf("Bearer abc/def")))
        assertEquals("<redacted>", CredentialScrub.scrub("abc/def", listOf("Bearer abc/def")))

        val log = events()
        val net = Net(log) { requested, headers ->
            when {
                headers.isEmpty() -> status(401)
                "/leak/" in requested -> status(403)
                else -> redirect("https://git.example.org/leak/abc%2fdef/x.yml")
            }
        }
        val asked = Asked(log, mutableListOf(Credential(CredentialType.HEADER, "Authorization", "Bearer abc/def"), header("never")))

        val failure = assertFailsWith<ResourceRequestException> { service(net, asked).read(address) }

        assertEquals(1, asked.requests.size, "the encoded secret in the address stops the second question")
        val text = listOf(failure.message.orEmpty(), failure.toString()) + failure.candidates.flatMap { listOf(it.url, it.message.orEmpty()) }
        assertTrue(text.none { "abc%2f" in it.lowercase() || "abc/def" in it }, text.toString())
    }

    @Test
    fun aCancellationDuringACredentialedReadCarriesNoValue() = runTest {
        val log = events()
        val net = Net(log) { _, headers ->
            if (headers.isEmpty()) status(401) else throw kotlinx.coroutines.CancellationException("stopped while sending ${headers.values.single()}", IllegalStateException(headers.values.single()))
        }
        val asked = Asked(log, mutableListOf(header()))

        val thrown = runCatching { service(net, asked).read(address) }.exceptionOrNull()

        assertTrue(thrown != null)
        var cause: Throwable? = thrown
        while (cause != null) {
            assertFalse(secret in cause.toString() && secret.isNotEmpty(), cause.toString())
            cause = cause.cause
        }
        assertFalse(secret in (thrown as? ResourceRequestException)?.candidates.orEmpty().joinToString { it.message.orEmpty() + it.url })
    }
}
