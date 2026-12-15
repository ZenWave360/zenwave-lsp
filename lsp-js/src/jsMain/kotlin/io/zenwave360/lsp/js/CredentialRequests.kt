package io.zenwave360.lsp.js

import io.zenwave360.lsp.core.resource.Credential
import io.zenwave360.lsp.core.resource.CredentialProvider
import io.zenwave360.lsp.core.resource.CredentialRequest
import io.zenwave360.lsp.core.resource.CredentialType
import kotlinx.coroutines.await
import kotlin.js.Promise

/** Sends `zenwave/credential` (AR-R7, decision 0008) on a `vscode-languageserver` connection. Keeps nothing it is given. */
internal class ConnectionCredentialProvider(private val connection: dynamic) : CredentialProvider {
    override suspend fun ask(request: CredentialRequest): Credential? {
        val params = jsonObject(
            "uri" to request.uri,
            "origin" to request.origin,
            "attempt" to request.attempt.wireName,
            "status" to request.status,
        )
        val answer: dynamic = (connection.sendRequest("zenwave/credential", params) as Promise<dynamic>).await()
        if (!isPresent(answer) || jsTypeOf(answer) != "object") return null
        val type = when (stringOrNull(answer.type)?.uppercase()) {
            "HEADER" -> CredentialType.HEADER
            "QUERY" -> CredentialType.QUERY
            else -> return null
        }
        val key = stringOrNull(answer.key)?.takeIf { it.isNotBlank() } ?: return null
        val value = stringOrNull(answer.value)?.takeIf { it.isNotEmpty() } ?: return null
        return Credential(type, key, value)
    }
}
