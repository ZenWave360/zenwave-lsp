package io.zenwave360.lsp.jvm

import io.zenwave360.lsp.core.resource.Credential
import io.zenwave360.lsp.core.resource.CredentialProvider
import io.zenwave360.lsp.core.resource.CredentialRequest
import io.zenwave360.lsp.core.resource.CredentialType
import kotlinx.coroutines.suspendCancellableCoroutine
import org.eclipse.lsp4j.jsonrpc.Launcher
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import org.eclipse.lsp4j.launch.LSPLauncher
import org.eclipse.lsp4j.services.LanguageClient
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture

/** `zenwave/credential` params (AR-R7, decision 0008). */
data class CredentialRequestDto(
    val uri: String,
    val origin: String,
    val attempt: String,
    val status: Int? = null,
)

/** `zenwave/credential` result: `type` is `HEADER` or `QUERY`. */
data class CredentialDto(
    val type: String? = null,
    val key: String? = null,
    val value: String? = null,
) {
    /** The value is never shown. */
    override fun toString(): String = "CredentialDto(type=$type, key=$key, value=<redacted>)"
}

/** The client side of the connection: the standard client plus the requests the server sends to a ZenWave client. */
interface ZenwaveLanguageClient : LanguageClient {
    /** Server to client. The client matches [CredentialRequestDto.origin], and answers a credential or null. */
    @JsonRequest("zenwave/credential")
    fun credential(params: CredentialRequestDto): CompletableFuture<CredentialDto?>
}

/** As `LSPLauncher.createServerLauncher`, with a remote proxy that can also send `zenwave/credential`. */
fun createZenwaveServerLauncher(server: ZenwaveLspServer, input: InputStream, output: OutputStream): Launcher<ZenwaveLanguageClient> =
    LSPLauncher.Builder<ZenwaveLanguageClient>()
        .setLocalService(server)
        .setRemoteInterface(ZenwaveLanguageClient::class.java)
        .setInput(input)
        .setOutput(output)
        .create()

/** Asks the client; an answer the server cannot read as a credential is treated as a declined one. */
internal class ClientCredentialProvider(private val client: ZenwaveLanguageClient) : CredentialProvider {
    override suspend fun ask(request: CredentialRequest): Credential? {
        val future = client.credential(CredentialRequestDto(request.uri, request.origin, request.attempt.wireName, request.status))
        val answer = suspendCancellableCoroutine<CredentialDto?> { continuation ->
            future.whenComplete { value, error ->
                if (error != null) continuation.resumeWith(Result.failure(error)) else continuation.resumeWith(Result.success(value))
            }
            continuation.invokeOnCancellation { future.cancel(true) }
        } ?: return null
        val type = when (answer.type?.uppercase()) {
            "HEADER" -> CredentialType.HEADER
            "QUERY" -> CredentialType.QUERY
            else -> return null
        }
        val key = answer.key?.takeIf { it.isNotBlank() } ?: return null
        val value = answer.value?.takeIf { it.isNotEmpty() } ?: return null
        return Credential(type, key, value)
    }
}
