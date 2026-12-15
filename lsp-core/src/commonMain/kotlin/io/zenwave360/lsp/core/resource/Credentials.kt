package io.zenwave360.lsp.core.resource

import io.zenwave360.jsonrefparser.io.DocumentLoader
import io.zenwave360.jsonrefparser.model.AuthenticationType
import io.zenwave360.jsonrefparser.model.AuthenticationValue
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

internal object CredentialOrigins {
    private val URL = Regex("""^(https?)://(?:[^/?#@\\]*@)?(\[[^\]/?#\\]+\]|[^/?#:@\\\[\]]+)(?::(\d+))?(?:[/?#].*)?$""", RegexOption.IGNORE_CASE)

    /**
     * `scheme://host[:port]` of an `http(s)` URL, lowercased, without user info and without the default port.
     * Null for anything else, including a URL with a backslash, which clients read differently from servers.
     */
    fun of(url: String): String? {
        val match = URL.matchEntire(url.trim()) ?: return null
        val scheme = match.groupValues[1].lowercase()
        val host = match.groupValues[2].lowercase()
        val port = match.groupValues[3].toIntOrNull()?.takeUnless { it == if (scheme == "https") 443 else 80 }
        return "$scheme://$host" + (port?.let { ":$it" } ?: "")
    }

    /** The credential applied to requests whose exact origin is [origin], including each redirect hop. */
    fun authentication(origin: String, credential: Credential) = AuthenticationValue(
        key = credential.key,
        value = credential.value,
        type = if (credential.type == CredentialType.QUERY) AuthenticationType.QUERY else AuthenticationType.HEADER,
        urlMatcher = { url -> of(url) == origin },
    )
}

/** The platform loaders with [auth] applied to the URLs it matches, without ever following a redirect with it elsewhere. */
internal expect fun credentialedLoaders(auth: List<AuthenticationValue>): List<DocumentLoader>
