package io.zenwave360.lsp.jvm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ZenwaveInitializationOptionsTest {

    @Test
    fun parsesZenwaveInitializationOptionsFromNestedMap() {
        val options = parseZenwaveInitializationOptions(
            mapOf(
                "zenwave" to mapOf(
                    "projectManifestUri" to "git://github.com/acme/my-docs?ref=main#zenwave-architecture.yml",
                )
            )
        )

        assertEquals(
            "git://github.com/acme/my-docs?ref=main#zenwave-architecture.yml",
            options?.projectManifestUri
        )
    }

    @Test
    fun parsesZenwaveInitializationOptionsFromTheJsonLsp4jReadsOffTheWire() {
        val options = parseZenwaveInitializationOptions(
            com.google.gson.JsonParser.parseString(
                """{"zenwave":{"projectManifestUri":"file:///workspace/zenwave-architecture.yml"}}"""
            )
        )

        assertEquals("file:///workspace/zenwave-architecture.yml", options?.projectManifestUri)
    }

    @Test
    fun parsesTheCredentialRequestCapabilityAndDefaultsToOff() {
        val on = parseZenwaveInitializationOptions(
            com.google.gson.JsonParser.parseString("""{"zenwave":{"clientCapabilities":{"credentialRequest":true}}}""")
        )
        assertEquals(true, on?.credentialRequest)
        val off = parseZenwaveInitializationOptions(
            com.google.gson.JsonParser.parseString("""{"zenwave":{"projectManifestUri":"file:///a.yml","clientCapabilities":{"credentialRequest":"yes"}}}""")
        )
        assertEquals(false, off?.credentialRequest)
    }

    @Test
    fun returnsNullWhenZenwaveInitializationOptionsAreAbsent() {
        assertNull(parseZenwaveInitializationOptions(emptyMap<String, Any?>()))
    }

    @Test
    fun parsesRemoteManifestNameAndAllowedDomains() {
        val options = parseZenwaveInitializationOptions(
            com.google.gson.JsonParser.parseString(
                """{"zenwave":{"remoteManifestName":"architecture.yml","allowedDomains":["github.com","*.githubusercontent.com"]}}"""
            )
        )

        assertEquals("architecture.yml", options?.remoteManifestName)
        assertEquals(listOf("github.com", "*.githubusercontent.com"), options?.allowedDomains)
        assertNull(options?.remoteManifestNameWarning)

        val invalid = parseZenwaveInitializationOptions(
            mapOf(
                "zenwave" to mapOf(
                    "remoteManifestName" to "../secret.yml",
                    "allowedDomains" to listOf("GitHub.com"),
                )
            )
        )
        assertEquals(".zenwave-manifest.yml", invalid?.remoteManifestName)
        assertEquals(listOf("GitHub.com"), invalid?.allowedDomains)
        assertNotNull(invalid?.remoteManifestNameWarning)
    }

    @Test
    fun parsesManifestSourceAndFallbackAndDefaultsToToday() {
        val options = parseZenwaveInitializationOptions(
            com.google.gson.JsonParser.parseString(
                """{"zenwave":{"manifestSource":"git","manifestSourceFallback":false}}"""
            )
        )
        assertEquals("git", options?.manifestSource)
        assertEquals(false, options?.manifestSourceFallback)

        val defaults = parseZenwaveInitializationOptions(
            mapOf("zenwave" to mapOf("projectManifestUri" to "file:///m.yml", "manifestSourceFallback" to "no"))
        )
        assertNull(defaults?.manifestSource)
        assertEquals(true, defaults?.manifestSourceFallback)
    }
}
