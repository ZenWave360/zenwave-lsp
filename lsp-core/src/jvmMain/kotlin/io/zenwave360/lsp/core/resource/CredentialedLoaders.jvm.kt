package io.zenwave360.lsp.core.resource

import io.zenwave360.jsonrefparser.io.DocumentLoader
import io.zenwave360.jsonrefparser.model.AuthenticationValue
import io.zenwave360.lsp.core.architecture.decodingLoaders

/** The library's `HttpLoader` matches an [AuthenticationValue] against every redirect hop, and sends query values on the first URL only. */
internal actual fun credentialedLoaders(auth: List<AuthenticationValue>): List<DocumentLoader> = decodingLoaders(auth)
