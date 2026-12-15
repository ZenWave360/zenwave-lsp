package io.zenwave360.lsp.core.resource

import io.zenwave360.jsonrefparser.io.DocumentLoader
import io.zenwave360.jsonrefparser.model.AuthenticationType
import io.zenwave360.jsonrefparser.model.AuthenticationValue
import io.zenwave360.lsp.core.architecture.DecodingDocumentLoader
import io.zenwave360.lsp.core.platform.documentReaderLoaders
import kotlinx.coroutines.await

@JsName("fetch")
private external fun credentialFetch(url: String, init: dynamic = definedExternally): kotlin.js.Promise<dynamic>

@JsName("encodeURIComponent")
private external fun credentialEncode(value: String): String

/** File loaders, and an HTTP loader that follows redirects itself so a header never reaches another origin. */
internal actual fun credentialedLoaders(auth: List<AuthenticationValue>): List<DocumentLoader> =
    (documentReaderLoaders() + CredentialFetchLoader(auth)).map(::DecodingDocumentLoader)

/**
 * `fetch` with `redirect: "manual"`: `fetch` itself would pass a custom header to the redirect target. Every hop is
 * matched against [auth] again, so a credential for one origin is sent to that origin only. A browser hides the hop
 * (`opaqueredirect`) and the read fails. Query values are added to the first URL only.
 */
internal class CredentialFetchLoader(private val auth: List<AuthenticationValue>) : DocumentLoader {
    override fun canLoad(uri: String): Boolean = uri.startsWith("http://") || uri.startsWith("https://")

    override suspend fun load(uri: String): String {
        var url = withQuery(uri)
        var hops = 0
        while (true) {
            val headers: dynamic = js("({})")
            headers["Accept"] = "application/json, application/yaml, */*"
            for (a in auth) if (a.type == AuthenticationType.HEADER && a.matches(url)) headers[a.key] = a.value
            val init: dynamic = js("({})")
            init["headers"] = headers
            init["redirect"] = "manual"
            val response: dynamic = credentialFetch(url, init).await()
            val status = (response.status as Int)
            if (status in REDIRECTS) {
                val location = (response.headers.get("location") as? String)
                    ?: throw RuntimeException("HTTP $status without a location: ${bare(uri)}")
                if (++hops > MAX_REDIRECTS) throw RuntimeException("Too many redirects for: ${bare(uri)}")
                url = resolve(url, location)
                continue
            }
            if (status == 0) throw RuntimeException("The redirect of ${bare(uri)} was not followed")
            if (status >= 400) throw RuntimeException("HTTP $status loading: ${bare(url)}")
            return (response.text() as kotlin.js.Promise<String>).await()
        }
    }

    private fun withQuery(url: String): String {
        val params = auth.filter { it.type == AuthenticationType.QUERY && it.matches(url) }
            .joinToString("&") { "${credentialEncode(it.key)}=${credentialEncode(it.value)}" }
        if (params.isEmpty()) return url
        return url + (if ('?' in url) "&" else "?") + params
    }

    private fun resolve(base: String, location: String): String =
        if (location.startsWith("http://") || location.startsWith("https://")) location
        else js("new URL(location, base).href") as String

    private fun bare(url: String): String = url.substringBefore('?')

    private companion object {
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        const val MAX_REDIRECTS = 5
    }
}
