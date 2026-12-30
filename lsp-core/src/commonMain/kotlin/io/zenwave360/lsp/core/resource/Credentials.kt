package io.zenwave360.lsp.core.resource

import io.zenwave360.jsonrefparser.io.DocumentLoader
import io.zenwave360.jsonrefparser.io.defaultLoaders
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile

/** Where `zenwave/credential` puts the value: a request header or a query parameter. */
enum class CredentialType { HEADER, QUERY }

/** Why the server asks (decision 0008): the first time for an origin, or after the credential it was given was refused. */
enum class CredentialAttempt(val wireName: String) {
    INITIAL("initial"),
    REJECTED("rejected"),
}

/** `zenwave/credential` params. [uri] has its credentials removed; [origin] is `scheme://host[:port]`. */
data class CredentialRequest(
    val uri: String,
    val origin: String,
    val attempt: CredentialAttempt,
    /** The status that refused the fetch, when the server knows it. */
    val status: Int? = null,
)

/** `zenwave/credential` result. [toString] never shows the value. */
class Credential(val type: CredentialType, val key: String, val value: String) {
    override fun toString(): String = "Credential(type=$type, key=$key, value=<redacted>)"
}

/**
 * Asks the client for a credential for one origin (AR-R7, decision 0008). A null answer means the client declined.
 * An implementation must not cache, log or keep what it returns.
 */
interface CredentialProvider {
    /** False when the client did not opt in; the server then never asks and never retries a refused fetch. */
    val enabled: Boolean get() = true

    suspend fun ask(request: CredentialRequest): Credential?
}

/**
 * The seam the transports fill once `initializationOptions.zenwave.clientCapabilities.credentialRequest` is true.
 * Until then [enabled] is false, so nothing is asked.
 */
class CredentialRelay : CredentialProvider {
    @Volatile
    var delegate: CredentialProvider? = null

    override val enabled: Boolean get() = delegate?.enabled == true

    override suspend fun ask(request: CredentialRequest): Credential? = delegate?.ask(request)
}

/**
 * One HTTP GET that does not follow redirects and can carry request headers. The JVM and JS actuals of
 * [AbsoluteHttpFetch] also implement it, so a credentialed read goes through the same bounded client.
 */
interface HeaderedHttpFetch {
    suspend fun exchange(url: String, headers: Map<String, String>): AbsoluteHttpExchange
}

expect fun platformHeaderedHttpFetch(): HeaderedHttpFetch

/** A header name or value that could split a request is refused before anything is sent. */
internal fun requireSafeHeaders(headers: Map<String, String>) {
    for ((name, value) in headers) {
        require(name.isNotEmpty() && name.none { it.isISOControl() || it == ':' || it == ' ' }) { "invalid header name" }
        require(value.none { it == '\r' || it == '\n' }) { "invalid header value" }
    }
}

internal object CredentialOrigins {
    private val URL = Regex("""^(https?)://(?:[^/?#@\\]*@)?(\[[0-9a-fA-F:.]+\]|[^/?#:@\\\[\]]+)(?::(\d+))?(?:[/?#].*)?$""", RegexOption.IGNORE_CASE)
    private val LABEL = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$")
    private val DOTTED_QUAD = Regex("^(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}$")

    /**
     * `scheme://host[:port]` of an `http(s)` URL, lowercased, without user info and without the default port.
     * Null for anything not in one canonical form: a backslash (clients and servers read it differently), a number that
     * is not a dotted quad (`127.1`, `0x7f.1`, `2130706433`), a percent-escape, a non-ASCII host (IDN is not converted),
     * an empty label or a trailing dot. Null never equals anything, so such a host is never given a credential, even
     * when it is the same host as a canonical one (fail closed).
     */
    fun of(url: String): String? {
        val match = URL.matchEntire(url.trim()) ?: return null
        val scheme = match.groupValues[1].lowercase()
        val host = match.groupValues[2].lowercase()
        if (!canonicalHost(host)) return null
        val port = match.groupValues[3].toIntOrNull()?.takeUnless { it == if (scheme == "https") 443 else 80 }
        return "$scheme://$host" + (port?.let { ":$it" } ?: "")
    }

    private fun canonicalHost(host: String): Boolean {
        if (host.startsWith("[")) return true
        if (host.any { it.code > 127 || it == '%' }) return false
        val labels = host.split('.')
        if (!labels.all { LABEL.matches(it) }) return false
        // A host whose last label is a number (decimal, or 0x-hex such as 0x7f000001 or 0xdeadbeef) is an IPv4 address to
        // the WHATWG URL parser, in a form other clients read differently. Only a canonical dotted quad passes.
        val last = labels.last()
        val numeric = last.all { it.isDigit() } || (last.startsWith("0x") && last.drop(2).all { it.isDigit() || it in 'a'..'f' })
        return !numeric || (labels.size == 4 && DOTTED_QUAD.matches(host) && labels.all { it.toInt() <= 255 })
    }

    /** True when [url] is on exactly [origin]. A URL whose origin has no canonical form never matches. */
    fun matches(origin: String, url: String): Boolean = of(url) == origin

    /** [url] with [credential] applied when it is a QUERY credential, and a HEADER credential as headers. */
    fun addQuery(url: String, credential: Credential): String {
        val pair = urlEncode(credential.key) + "=" + urlEncode(credential.value)
        val fragment = url.indexOf('#').let { if (it < 0) "" else url.substring(it) }
        val base = url.substringBefore('#')
        return base + (if ('?' in base) "&" else "?") + pair + fragment
    }

    fun urlEncode(value: String): String = buildString {
        for (byte in value.encodeToByteArray()) {
            val c = byte.toInt() and 0xff
            if (c < 128 && (c.toChar().isLetterOrDigit() || c.toChar() in "-._~")) append(c.toChar())
            else append('%').append(c.toString(16).uppercase().padStart(2, '0'))
        }
    }
}

/** Removes credential values from text. Every non-empty value is removed, however short: over-scrubbing is accepted. */
internal object CredentialScrub {
    /**
     * Every form of each value: as written, without its scheme word (`Bearer x` gives `x`), and each of those
     * percent-encoded. The encoded forms match in either case of their hex digits.
     */
    fun scrub(text: String, secrets: List<String>): String {
        val raw = secrets.flatMap { listOf(it, it.substringAfterLast(' ')) }.filter { it.isNotEmpty() }.distinct()
        val encoded = raw.map { CredentialOrigins.urlEncode(it) }.filter { it.isNotEmpty() }.distinct()
        val forms = raw.map { it to false } + encoded.map { it to true }
        return forms.sortedByDescending { it.first.length }.fold(text) { acc, (form, ignoreCase) ->
            if (ignoreCase) acc.replace(Regex(Regex.escape(form), RegexOption.IGNORE_CASE), "<redacted>") else acc.replace(form, "<redacted>")
        }
    }
}

/** A source refused a fetch with 401, 403 or 404. [url] is the hop that refused, without any credential. */
internal class HttpRefused(val status: Int, val url: String) : RuntimeException("HTTP $status: $url")

/** The client had no credential to give. Listed as a refused candidate (AR-R6). */
internal class CredentialDeclined(status: Int) : RuntimeException("refused: no credential was supplied (HTTP $status)")

internal val CREDENTIAL_STATUSES = setOf(401, 403, 404)

/**
 * The credentials of one load (AR-R7), kept per exact origin for as long as [withCredentials] runs and no longer.
 * A redirect chain A, B asks A and B each once, and the next pass sends A its credential and B its own. At most two asks
 * per origin and [MAX_ASKS] in all.
 */
internal class LoadCredentials(private val provider: CredentialProvider) {
    private val granted = linkedMapOf<String, Credential>()
    private val asksPerOrigin = mutableMapOf<String, Int>()
    private val obtained = mutableListOf<String>()
    private var asks = 0

    /** The credential granted during this load for the exact origin of [url], if any. */
    fun credentialFor(url: String): Credential? = CredentialOrigins.of(url)?.let { granted[it] }

    /** Removes every value obtained during this load from [text]. */
    fun scrub(text: String): String = CredentialScrub.scrub(text, obtained)

    /** Asks for the origin that refused. Returns when a credential was granted; throws when the fetch must stop. */
    suspend fun answer(refused: HttpRefused) {
        val origin = CredentialOrigins.of(refused.url) ?: throw refused
        val uri = ZenwaveResourceService.redact(refused.url)
        // A secret echoed into the address is never handed to the client as part of a question.
        if (scrub(uri) != uri || scrub(origin) != origin) throw refused
        val before = asksPerOrigin[origin] ?: 0
        if (before >= 2 || asks >= MAX_ASKS) throw refused
        asksPerOrigin[origin] = before + 1
        asks++
        val attempt = if (origin in granted) CredentialAttempt.REJECTED else CredentialAttempt.INITIAL
        val credential = provider.ask(CredentialRequest(uri, origin, attempt, refused.status))
        if (credential == null) {
            granted.remove(origin)
            throw CredentialDeclined(refused.status)
        }
        granted[origin] = credential
        obtained += credential.value
    }

    /** The failure as the caller may see it: the same kind, with every credential value removed from its text. */
    fun sanitize(error: Throwable): Throwable = when (error) {
        is HttpRefused -> HttpRefused(error.status, scrub(error.url))
        is AbsoluteUriNotAllowed -> AbsoluteUriNotAllowed(scrub(error.uri), error.host?.let(::scrub), scrub(error.message.orEmpty()))
        is CredentialDeclined -> error
        else -> RuntimeException(scrub(error.message ?: error::class.simpleName.orEmpty()))
    }

    companion object {
        const val MAX_ASKS = 6
    }
}

/**
 * AR-R7. Runs [attempt]; when a source refuses it ([HttpRefused]) asks for the origin that refused and runs it again with
 * everything granted so far, each credential on its exact origin only. Nothing outlives this call.
 */
internal suspend fun <T> withCredentials(provider: CredentialProvider, attempt: suspend (LoadCredentials) -> T): T {
    val session = LoadCredentials(provider)
    try {
        while (true) {
            try {
                return attempt(session)
            } catch (refused: HttpRefused) {
                session.answer(refused)
            }
        }
    } catch (cancelled: CancellationException) {
        // A fresh exception: the original may carry a message or a cause that holds a credential, and callers copy it.
        throw CancellationException("The credentialed read was cancelled")
    } catch (error: Throwable) {
        throw session.sanitize(error)
    }
}

/** RFC 3986 section 5.2: [reference] resolved against the absolute [base], fragment dropped. Null when it is not http(s). */
internal object UriReference {
    private val PARTS = Regex("^([A-Za-z][A-Za-z0-9+.-]*):(?://([^/?#]*))?([^?#]*)(\\?[^#]*)?(#.*)?$")
    private val SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    fun resolve(base: String, reference: String): String? {
        val b = PARTS.matchEntire(base) ?: return null
        val scheme = b.groupValues[1]
        val authority = b.groupValues[2]
        val basePath = b.groupValues[3]
        val baseQuery = b.groupValues[4]
        val ref = reference.substringBefore('#')
        val resolved = when {
            SCHEME.containsMatchIn(ref) -> ref
            ref.startsWith("//") -> "$scheme:$ref"
            else -> {
                val refQuery = ref.indexOf('?').let { if (it < 0) "" else ref.substring(it) }
                val refPath = ref.substringBefore('?')
                val path: String
                val query: String
                when {
                    refPath.isEmpty() -> { path = basePath; query = if (refQuery.isNotEmpty()) refQuery else baseQuery }
                    refPath.startsWith("/") -> { path = removeDotSegments(refPath); query = refQuery }
                    else -> {
                        val merged = if (authority.isNotEmpty() && basePath.isEmpty()) "/$refPath" else basePath.substringBeforeLast('/', "") + "/" + refPath
                        path = removeDotSegments(merged); query = refQuery
                    }
                }
                "$scheme://$authority$path$query"
            }
        }
        // RFC 3986 5.2.2: dot segments are removed in every branch, including an absolute or network-path reference.
        val parts = PARTS.matchEntire(resolved) ?: return null
        val normalized = "${parts.groupValues[1]}:" + (if (parts.groups[2] != null) "//${parts.groupValues[2]}" else "") +
            removeDotSegments(parts.groupValues[3]) + parts.groupValues[4]
        return normalized.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    private fun removeDotSegments(path: String): String {
        val out = ArrayList<String>()
        val segments = path.split('/')
        for ((index, segment) in segments.withIndex()) {
            val last = index == segments.lastIndex
            when (segment) {
                "." -> if (last) out += ""
                ".." -> { if (out.size > 1) out.removeAt(out.lastIndex); if (last) out += "" }
                else -> out += segment
            }
        }
        return out.joinToString("/").let { if (path.startsWith("/") && !it.startsWith("/")) "/$it" else it }
    }
}

/** The origins of the manifest's Git source: the hosts of its declared server and content URL, and the known Git hosts. */
internal object GitOrigins {
    val KNOWN = setOf(
        "https://github.com", "https://api.github.com", "https://raw.githubusercontent.com", "https://gitlab.com",
        "https://bitbucket.org", "https://api.bitbucket.org",
    )

    fun of(manifest: io.zenwave360.architecture.manifest.ZenWaveManifest): Set<String> {
        val git = manifest.config.sources.git ?: return emptySet()
        val declared = listOfNotNull(
            git.server,
            git.contentUrlExpression?.let { it.replace("${'$'}{server}", git.server.orEmpty()).substringBefore("${'$'}{") },
        ).mapNotNull { CredentialOrigins.of(it) }
        return KNOWN + declared
    }
}

/**
 * The library's HTTP loader, with AR-R7 in front of it when the client opted in: the fetch is made here, without
 * following a redirect on its own, so every hop is matched against the exact origin of a credential granted for it.
 * Without the opt-in the library loader reads as before. A 404 is a refusal only from a Git source ([gitOrigins]), where
 * GitHub and GitLab answer it for private content; 401 and 403 are refusals from any source.
 */
internal class CredentialedHttpLoader(
    private val delegate: DocumentLoader,
    private val provider: CredentialProvider,
    private val http: HeaderedHttpFetch,
    private val gitOrigins: Set<String> = emptySet(),
) : DocumentLoader {
    override fun canLoad(uri: String): Boolean = delegate.canLoad(uri)

    override suspend fun load(uri: String): String {
        if (!provider.enabled) return delegate.load(uri)
        val start = uri.replace("{", "%7B").replace("}", "%7D").replace(" ", "%20")
        return withCredentials(provider) { session -> fetch(start, session) }
    }

    private suspend fun fetch(start: String, session: LoadCredentials): String {
        var url = start
        var hops = 0
        while (true) {
            val credential = session.credentialFor(url)
            val target = if (credential?.type == CredentialType.QUERY) CredentialOrigins.addQuery(url, credential) else url
            val headers = if (credential?.type == CredentialType.HEADER) mapOf(credential.key to credential.value) else emptyMap()
            val exchange = http.exchange(target, headers)
            when (val status = exchange.status) {
                in 200..299 -> return exchange.body
                301, 302, 303, 307, 308 -> {
                    if (++hops > MAX_HOPS) throw RuntimeException("Too many redirects for: $start")
                    val location = exchange.location?.takeIf { it.isNotEmpty() }
                        ?: throw RuntimeException("HTTP $status without a location: $url")
                    url = UriReference.resolve(url, location) ?: throw RuntimeException("HTTP $status to an address that is not http(s): $url")
                }
                401, 403 -> throw HttpRefused(status, url)
                404 -> if (CredentialOrigins.of(url) in gitOrigins) throw HttpRefused(status, url) else throw RuntimeException("HTTP 404: $url")
                else -> throw RuntimeException("HTTP $status: $url")
            }
        }
    }

    private companion object {
        const val MAX_HOPS = 5
    }
}

/** The platform loaders, with the HTTP one replaced by [CredentialedHttpLoader] when [provider] is given. */
internal fun credentialAwareLoaders(provider: CredentialProvider?, gitOrigins: Set<String> = emptySet()): List<DocumentLoader> {
    val loaders = defaultLoaders()
    if (provider == null) return loaders
    val http = platformHeaderedHttpFetch()
    return loaders.map { if (it.canLoad("https://credentials.invalid/x")) CredentialedHttpLoader(it, provider, http, gitOrigins) else it }
}

/**
 * An absolute entry read through [http] (AR-Q4, AR-R7): each hop carries the credential granted for its exact origin, so
 * [AbsoluteHttpReads] still checks every hop against the domain policy. A 401 or 403 is reported as [HttpRefused].
 */
internal class SessionAbsoluteFetch(
    private val http: HeaderedHttpFetch,
    private val session: LoadCredentials,
) : AbsoluteHttpFetch {
    override suspend fun exchange(url: String): AbsoluteHttpExchange {
        val credential = session.credentialFor(url) ?: return http.exchange(url, emptyMap())
        return when (credential.type) {
            CredentialType.HEADER -> http.exchange(url, mapOf(credential.key to credential.value))
            CredentialType.QUERY -> http.exchange(CredentialOrigins.addQuery(url, credential), emptyMap())
        }
    }
}

/**
 * Reads [canonical], whose every hop is in [allowedDomains], asking for a credential when it is refused. [isRefusal] says whether a status
 * is one, for the hop that gave it.
 */
internal suspend fun AbsoluteCredentials.read(
    allowedDomains: List<String>,
    canonical: CanonicalAbsoluteUrl,
    isRefusal: (AbsoluteHttpStatusException, LoadCredentials) -> Boolean = { failed, _ -> failed.status == 401 || failed.status == 403 },
): String = withCredentials(provider) { session ->
    try {
        AbsoluteHttpReads.read(SessionAbsoluteFetch(http, session), allowedDomains, canonical)
    } catch (failed: AbsoluteHttpStatusException) {
        throw if (isRefusal(failed, session)) HttpRefused(failed.status, failed.url) else failed
    }
}

/**
 * As [read], for an address that the `spec` block of a project names (spec:flows/project-spec#ps-r10). These are read without anyone asking,
 * so a credential that is refused is not asked for again, which could open a sign-in dialog for each file. A Git host answers 404 for what
 * is private; with a credential, it is that the file is not there.
 */
internal suspend fun AbsoluteCredentials.readOfSpec(allowedDomains: List<String>, canonical: CanonicalAbsoluteUrl): String {
    val once = object : CredentialProvider {
        override val enabled get() = provider.enabled

        override suspend fun ask(request: CredentialRequest): Credential? = if (request.attempt == CredentialAttempt.REJECTED) null else provider.ask(request)
    }
    return AbsoluteCredentials(once, http).read(allowedDomains, canonical) { failed, session ->
        failed.status == 401 || failed.status == 403 ||
            failed.status == 404 && CredentialOrigins.of(failed.url) in GitOrigins.KNOWN && session.credentialFor(failed.url) == null
    }
}

/** What [ZenwaveResources.loadAbsolute] needs to ask and retry. */
class AbsoluteCredentials internal constructor(internal val provider: CredentialProvider, internal val http: HeaderedHttpFetch)
