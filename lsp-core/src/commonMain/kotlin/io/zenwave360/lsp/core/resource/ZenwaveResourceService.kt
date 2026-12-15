package io.zenwave360.lsp.core.resource

import io.zenwave360.architecture.manifest.ManifestResourceLoadResult
import io.zenwave360.architecture.manifest.ZenWaveManifest
import io.zenwave360.architecture.manifest.ZenWaveManifestLoader
import io.zenwave360.jsonrefparser.model.AuthenticationValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Why a `zenwave:` resource request failed; [wireName] is the `data.kind` sent to the client. */
enum class ResourceFailureKind(val wireName: String) {
    /** AR-R2: refused before any request was made. */
    NOT_DECLARED("resourceNotDeclared"),

    /** AR-R6: allowed, but no source could produce the content. */
    UNRESOLVED("resourceUnresolved"),

    /** AR-Q4: an absolute URI the policy refuses. That URL is not requested. */
    NOT_ALLOWED("resourceNotAllowed"),
}

/** One source the library tried, in order (AR-R6). [url] has its credentials removed. */
data class ResourceCandidate(val source: String, val url: String, val message: String? = null)

/**
 * A `zenwave:` request failed. Servers send it as a JSON-RPC error with code `-32803` and [ResourceJson.failureData]
 * as `data`. [message] and [candidates] hold no credential, header or query secret.
 */
class ResourceRequestException(
    val kind: ResourceFailureKind,
    message: String,
    val candidates: List<ResourceCandidate> = emptyList(),
) : RuntimeException(message)

/** Where the bytes came from: the name of the `contentResolution` source, and, for `workspace`, the file. */
data class ResourceSource(val kind: String, val fileUri: String? = null)

/** The answer of `zenwave/statResource` (AR-R4): always a file, always read-only. */
data class ResourceStat(val uri: String, val size: Int, val source: ResourceSource)

/** The answer of `zenwave/readResource` (AR-R5). */
data class ResourceContent(val uri: String, val encoding: String, val content: String)

/** The source kind of the remote manifest itself (AR-R11). */
const val MANIFEST_SOURCE_KIND = "manifest"

/**
 * `zenwave/statResource` and `zenwave/readResource` (AR-R4, AR-R5, AR-R6, AR-R10) over one open manifest.
 *
 * Every request goes through [ZenwaveResources] (declared entries, and references found in content already read), never
 * through a broad read. Content is fetched when first asked for and kept for the life of the session, keyed by address;
 * a failure is not kept. Nothing here fetches until a request arrives.
 */
class ZenwaveResourceService(
    private val manifestUri: String,
    private val manifest: ZenWaveManifest,
    private val loader: ZenWaveManifestLoader,
    /** The text the manifest was opened with; served as is, and read again only if absent (AR-R11). */
    private val manifestText: String? = null,
    /** The remote manifest name and the hosts an absolute URI may be fetched from (AR-Q1, AR-Q4). */
    private val settings: ZenwaveResourceSettings = ZenwaveResourceSettings(),
    /** Absolute `http(s)` reads. Does not follow redirects; [AbsoluteHttpReads] checks each hop. */
    private val absoluteHttp: AbsoluteHttpFetch = platformAbsoluteHttpFetch(),
    /** AR-R7: asked for a credential when a source refuses a fetch. Null, or not [CredentialProvider.enabled], never asks. */
    private val credentials: CredentialProvider? = null,
    /** The loader for one credentialed retry. It is built for that fetch and dropped with it. */
    private val credentialLoader: (List<AuthenticationValue>) -> ZenWaveManifestLoader = {
        ZenWaveManifestLoader(credentialedLoaders(it), archiveEntryLoader = null)
    },
) {
    private class Served(val address: String, val content: String, val source: ResourceSource)

    private val mutex = Mutex()
    private val cache = linkedMapOf<String, Served>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<Served>>()
    private val readReferences = mutableSetOf<String>()

    private val manifestIsRemote = manifestUri.startsWith("http://", true) || manifestUri.startsWith("https://", true)

    /**
     * The text this workspace was opened with, when [uri] is that manifest.
     * Hierarchy of `projectManifestUri` reads this. A second fetch of the same address would depend on
     * [ZenwaveResourceSettings.allowedDomains], which does not have to name the manifest's own host.
     */
    internal fun openedManifestText(uri: String): String? {
        val text = manifestText ?: return null
        if (uri == manifestUri) return text
        val asked = AbsoluteUriPolicy.identity(uri) ?: return null
        val opened = AbsoluteUriPolicy.identity(manifestUri) ?: return null
        return if (asked == opened) text else null
    }

    /** A name that is not a plain file name falls back here too, so the address cannot carry a path. */
    private val remoteManifestAddress =
        ZenwaveResources.remoteManifestAddress(resolveRemoteManifestName(settings.remoteManifestName).name)

    suspend fun stat(uri: String): ResourceStat {
        val served = serve(uri)
        return ResourceStat(served.address, served.content.encodeToByteArray().size, served.source)
    }

    suspend fun read(uri: String): ResourceContent {
        val served = serve(uri)
        // The library loads text only, so the content is always "utf8" (a binary file is not served yet).
        return ResourceContent(served.address, "utf8", served.content)
    }

    /**
     * AR-R9: the document the import [reference], written in the document at [base], names. [base] is the importing
     * document's address and the reference is resolved against it by [ZenwaveResources.checkReference] (AR-R3), so
     * the same owner, the same version and the same declared-only check as a client's `zenwave/readResource` apply,
     * and the content is fetched once, through the same cache.
     */
    suspend fun readImport(base: String, reference: String): ResourceContent {
        val origin = ZenwaveResources.parse(base) ?: throw notDeclared("not a valid zenwave: address")
        val known = mutex.withLock { readReferences.toSet() }
        val allowed = when (val check = ZenwaveResources.checkReference(manifest, origin.address, reference, known)) {
            is ResourceCheck.Allowed -> check
            is ResourceCheck.NotDeclared -> throw notDeclared(check.reason)
        }
        val served = serve(allowed.address.address, allowed)
        return ResourceContent(served.address, "utf8", served.content)
    }

    private fun isRemoteManifest(uri: String): Boolean = uri == remoteManifestAddress

    /**
     * A declared absolute http(s) entry. A URL the policy accepts matches on its canonical form, so the host that
     * is checked is the host that is fetched. A URL the policy rejects matches only itself, and is then refused
     * before any request.
     */
    private fun absoluteEntry(uri: String): DeclaredResource? {
        val entries = ZenwaveResources.declaredResources(manifest).filter { it.flag == DeclaredFlag.ABSOLUTE_URI }
        val identity = AbsoluteUriPolicy.identity(uri)
        if (identity != null) {
            return entries.firstOrNull { AbsoluteUriPolicy.identity(it.path) == identity }
        }
        return entries.firstOrNull { it.path == uri }
    }

    private fun keyOf(uri: String): String {
        if (isRemoteManifest(uri)) {
            if (!manifestIsRemote) throw notDeclared("the manifest is a local file, which is not served")
            return uri
        }
        absoluteEntry(uri)?.let { return it.path }
        return ZenwaveResources.parse(uri)?.address ?: throw notDeclared("not a valid zenwave: address")
    }

    private suspend fun serve(uri: String, preAuthorized: ResourceCheck.Allowed? = null): Served {
        val key = keyOf(uri)
        // A cached entry is served only to a request the check still allows: what the server read for a reference
        // (an import) does not become readable by itself. An absolute entry is checked in [fetchAbsolute].
        if (preAuthorized == null && !isRemoteManifest(key) && absoluteEntry(key) == null) authorize(key)
        while (true) {
            val mine = CompletableDeferred<Served>()
            val other: CompletableDeferred<Served>? = mutex.withLock {
                cache[key]?.let { return it }
                inFlight[key] ?: run { inFlight[key] = mine; null }
            }
            if (other != null) {
                try {
                    return other.await()
                } catch (cancelled: CancellationException) {
                    // The request that was fetching it was cancelled; ask again.
                    continue
                }
            }
            try {
                val served = fetch(key, preAuthorized)
                mutex.withLock {
                    cache[key] = served
                    inFlight.remove(key)
                }
                mine.complete(served)
                return served
            } catch (failure: Throwable) {
                // A failure is not cached (AR-R10).
                mutex.withLock { inFlight.remove(key) }
                mine.completeExceptionally(failure)
                throw failure
            }
        }
    }

    private suspend fun fetch(key: String, preAuthorized: ResourceCheck.Allowed? = null): Served {
        if (isRemoteManifest(key)) return fetchManifest(key)
        absoluteEntry(key)?.let { return fetchAbsolute(it) }
        val allowed = preAuthorized ?: authorize(key)
        val first = ZenwaveResources.load(loader, manifest, allowed, settings.loadOptions)
        val provider = credentials?.takeIf { it.enabled }
        if (first.content != null || provider == null) {
            return servedFrom(allowed.address.address, first, rememberReference = allowed.declared == null)
        }
        val attempt = withCredentials(provider, allowed, first)
        return servedFrom(
            allowed.address.address,
            attempt.result,
            rememberReference = allowed.declared == null,
            declined = attempt.declined,
            secrets = attempt.secrets,
        )
    }

    private class CredentialedLoad(val result: ManifestResourceLoadResult, val declined: Set<Int>, val secrets: List<String>)

    private class Refusal(val index: Int, val origin: String, val uri: String, val status: Int)

    /**
     * AR-R7. The sources that refused [first] with 401, 403 or (a Git source) 404 are each asked once for the credential of
     * their origin. The load is retried once with the answers, each matching its own origin only. An origin that refuses
     * again is asked once more with `attempt: "rejected"`, and the load is retried once if that gave a credential.
     * Nothing answered is stored: the loaders built here and the answers go out of scope when this returns.
     */
    private suspend fun withCredentials(
        provider: CredentialProvider,
        allowed: ResourceCheck.Allowed,
        first: ManifestResourceLoadResult,
    ): CredentialedLoad {
        val granted = linkedMapOf<String, Credential>()
        val declined = mutableSetOf<String>()
        val secrets = mutableListOf<String>()
        var result = first
        var refusals = refusalsOf(first)
        for (attempt in CredentialAttempt.entries) {
            val pending = refusals.filter { it.origin !in declined }
                .filter { if (attempt == CredentialAttempt.INITIAL) it.origin !in granted else it.origin in granted }
                .distinctBy { it.origin }
            if (pending.isEmpty()) break
            var changed = false
            for (refusal in pending) {
                val answer = provider.ask(CredentialRequest(redact(refusal.uri), refusal.origin, attempt, refusal.status))
                if (answer == null) {
                    declined += refusal.origin
                    changed = changed || granted.remove(refusal.origin) != null
                } else {
                    granted[refusal.origin] = answer
                    secrets += answer.value
                    changed = true
                }
            }
            if (!changed || granted.isEmpty()) break
            val loaderWith = credentialLoader(granted.map { (origin, credential) -> CredentialOrigins.authentication(origin, credential) })
            result = try {
                ZenwaveResources.load(loaderWith, manifest, allowed, settings.loadOptions)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                val detail = scrub(error.message ?: error::class.simpleName.orEmpty(), secrets)
                throw ResourceRequestException(ResourceFailureKind.UNRESOLVED, redact("Cannot read ${allowed.address.address}: $detail"))
            }
            if (result.content != null) break
            refusals = refusalsOf(result)
        }
        val declinedIndexes = refusalsOf(result).filter { it.origin in declined }.map { it.index }.toSet()
        return CredentialedLoad(result, declinedIndexes, secrets)
    }

    /** The candidates refused with 401 or 403, or with 404 when the candidate is a Git source (GitHub and GitLab answer 404 for private content). */
    private fun refusalsOf(result: ManifestResourceLoadResult): List<Refusal> =
        result.candidates.mapIndexedNotNull { index, candidate ->
            val message = result.candidateErrors.getOrNull(index) ?: return@mapIndexedNotNull null
            val status = HTTP_STATUS.find(message)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapIndexedNotNull null
            val refused = status == 401 || status == 403 || (status == 404 && candidate.source == "git")
            val origin = CredentialOrigins.of(candidate.uri)
            if (refused && origin != null) Refusal(index, origin, candidate.referenceUri(), status) else null
        }

    /** AR-Q4. The domain check inside [ZenwaveResources.loadAbsolute] runs before the fetch, so a refusal requests nothing. */
    private suspend fun fetchAbsolute(entry: DeclaredResource): Served {
        val result = try {
            ZenwaveResources.loadAbsolute(entry, settings.allowedDomains, absoluteHttp)
        } catch (refused: AbsoluteUriNotAllowed) {
            throw ResourceRequestException(
                ResourceFailureKind.NOT_ALLOWED,
                refused.message ?: "The absolute URI is not served",
            )
        }
        return servedFrom(entry.path, result, rememberReference = false)
    }

    private suspend fun servedFrom(
        address: String,
        result: ManifestResourceLoadResult,
        rememberReference: Boolean,
        /** Candidates whose credential the client declined (AR-R6: listed as refused). */
        declined: Set<Int> = emptySet(),
        /** Credential values to remove from every text, in case a loader echoed one. */
        secrets: List<String> = emptyList(),
    ): Served {
        val content = result.content
        if (content == null) {
            val candidates = result.candidates.mapIndexed { index, candidate ->
                val detail = (
                    result.candidateErrors.getOrNull(index)
                        ?: if (index == result.candidates.lastIndex) result.finalError else null
                    )?.let { redact(scrub(it, secrets)) }
                ResourceCandidate(
                    source = candidate.source,
                    url = redact(scrub(candidate.referenceUri(), secrets)),
                    message = if (index in declined) {
                        "refused: no credential was supplied" + (detail?.let { " ($it)" } ?: "")
                    } else {
                        detail
                    },
                )
            }
            throw ResourceRequestException(
                ResourceFailureKind.UNRESOLVED,
                redact(scrub("Cannot read $address: ${result.errorMessage ?: "no source produced the content"}", secrets)),
                candidates,
            )
        }
        val resource = result.resource
        val source = ResourceSource(
            kind = resource?.source ?: "unknown",
            fileUri = if (resource?.source == "workspace") fileUriOf(resource.uri) else null,
        )
        val served = Served(address, content, source)
        if (rememberReference) mutex.withLock { readReferences += served.address }
        return served
    }

    private suspend fun fetchManifest(key: String): Served {
        val text = manifestText ?: try {
            loader.loadResourceText(manifestUri)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            val detail = error.message ?: error::class.simpleName.orEmpty()
            val message = redact("Cannot read $key: $detail")
            throw ResourceRequestException(
                ResourceFailureKind.UNRESOLVED,
                message,
                listOf(ResourceCandidate(MANIFEST_SOURCE_KIND, redact(manifestUri), redact(detail).ifEmpty { null })),
            )
        }
        return Served(key, text, ResourceSource(MANIFEST_SOURCE_KIND))
    }

    /** AR-R2, then AR-R3: a reference is allowed only when content already read, under the same owner and version, names it. */
    private suspend fun authorize(address: String): ResourceCheck.Allowed {
        val declared = ZenwaveResources.check(manifest, address)
        if (declared is ResourceCheck.Allowed) return declared
        val target = ZenwaveResources.parse(address) ?: throw notDeclared("not a valid zenwave: address")
        val (bases, known) = mutex.withLock { cache.values.toList() to readReferences.toSet() }
        for (base in bases) {
            val origin = ZenwaveResources.parse(base.address) ?: continue
            if (origin.ownerId != target.ownerId || origin.version != target.version) continue
            // Only references actually written in the content are tried, each resolved by the library's own function;
            // the request is allowed only when one of them resolves exactly to the requested address.
            for (reference in referencesIn(base.content)) {
                val check = ZenwaveResources.checkReference(manifest, base.address, reference, known)
                if (check is ResourceCheck.Allowed && check.address.address == target.address) return check
            }
        }
        throw notDeclared((declared as ResourceCheck.NotDeclared).reason)
    }

    private fun notDeclared(reason: String) =
        ResourceRequestException(ResourceFailureKind.NOT_DECLARED, "The address is not served: $reason")

    internal companion object {
        private val HTTP_STATUS = Regex("""\bHTTP (\d{3})\b""")

        /** Removes each credential value, as written, percent-encoded, and without a scheme word (`Bearer x`), from [text]. */
        fun scrub(text: String, secrets: List<String>): String =
            secrets.flatMap { listOf(it, it.substringAfterLast(' ')) }.filter { it.length >= 4 }.distinct()
                .sortedByDescending { it.length }.fold(text) { acc, secret ->
                acc.replace(secret, "<redacted>").replace(percentEncode(secret), "<redacted>")
            }

        private fun percentEncode(value: String): String = buildString {
            for (byte in value.encodeToByteArray()) {
                val c = byte.toInt() and 0xff
                if (c.toChar().isLetterOrDigit() && c < 128 || c.toChar() in "-._~") append(c.toChar())
                else append('%').append(c.toString(16).uppercase().padStart(2, '0'))
            }
        }

        private val REF_VALUE = Regex("""\${'$'}ref["']?\s*:\s*(?:"([^"]*)"|'([^']*)'|([^\s,}"']+))""")
        private val LINK_TARGET = Regex("""\]\(\s*<?([^)\s>]+)""")

        /** The reference strings written in [content]: `$ref` values and Markdown link or image targets. */
        fun referencesIn(content: String): List<String> =
            (
                REF_VALUE.findAll(content).map { it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] } } +
                    LINK_TARGET.findAll(content).map { it.groupValues[1] } +
                    DocumentImports.inText(content).map { it.reference }
                ).filter { it.isNotEmpty() }.distinct().toList()

        /** The `file:` URI of a workspace candidate, whether the library wrote it as a URI or as a path. */
        fun fileUriOf(uri: String): String? = when {
            uri.startsWith("file:", ignoreCase = true) -> uri
            Regex("^[A-Za-z]:[/\\\\]").containsMatchIn(uri) -> "file:///" + uri.replace('\\', '/')
            uri.startsWith("/") -> "file://$uri"
            else -> null
        }

        private val USERINFO = Regex("(://)[^/?#\\s]*@")
        private val QUERY_VALUE = Regex("([?&][^=&#\\s]+)=([^&#\\s]*)")
        private val SCHEME_CREDENTIAL = Regex("\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{6,}", RegexOption.IGNORE_CASE)
        private val HEADER_CREDENTIAL =
            Regex(
                "\\b(authorization|x-api-key|api-key|proxy-authorization|cookie)\\s*[:=]\\s*[^\\s,;]+(\\s+[^\\s,;]+)?",
                RegexOption.IGNORE_CASE,
            )

        /** Removes what could be a credential from a URL or an error text: user info, query values, auth headers. */
        fun redact(text: String): String = text
            .replace(USERINFO, "$1<redacted>@")
            .replace(QUERY_VALUE, "$1=<redacted>")
            .replace(HEADER_CREDENTIAL) { "${it.groupValues[1]}: <redacted>" }
            .replace(SCHEME_CREDENTIAL) { "${it.groupValues[1]} <redacted>" }
    }
}
