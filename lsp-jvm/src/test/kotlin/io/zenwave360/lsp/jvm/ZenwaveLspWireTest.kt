package io.zenwave360.lsp.jvm

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.zenwave360.lsp.core.visualization.ZenwaveCustomRequests as CustomRequestMethods
import org.eclipse.lsp4j.jsonrpc.services.JsonRequest
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * lsp-jvm over a real wire: the server runs behind LSP4J's launcher on a TCP socket, as `Main` runs it on
 * stdio, and the test speaks raw JSON-RPC to it. Results are read back as the JSON the server wrote, not as
 * the Kotlin objects it returned, so a serialisation problem (a recursive DTO, a Kotlin class Gson cannot
 * write, a null that disappears) fails here rather than in a client.
 */
class ZenwaveLspWireTest {

    /**
     * A JSON-RPC client that frames and parses messages itself, so what the tests inspect is exactly the JSON
     * the server wrote to the socket.
     */
    private class RawJsonRpcClient(private val socket: Socket) {
        private val output = socket.getOutputStream()
        private val nextId = AtomicInteger(1)
        private val pending = ConcurrentHashMap<Int, CompletableFuture<JsonObject>>()
        val notifications = LinkedBlockingQueue<JsonObject>()
        /** The requests the server sent to the client (`client/registerCapability`), which this client answers with null. */
        val serverRequests = LinkedBlockingQueue<JsonObject>()
        /** What the client answers to a request of the server, by method; the default is null. */
        @Volatile var answerToServer: (JsonObject) -> JsonElement = { com.google.gson.JsonNull.INSTANCE }
        private val reader = Thread(::readLoop, "raw-json-rpc-reader").apply { isDaemon = true; start() }

        fun send(message: JsonObject) {
            val body = message.toString().toByteArray(Charsets.UTF_8)
            synchronized(output) {
                output.write("Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.write(body)
                output.flush()
            }
        }

        fun request(method: String, params: JsonElement): JsonObject {
            val id = nextId.getAndIncrement()
            val response = CompletableFuture<JsonObject>().also { pending[id] = it }
            send(JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                addProperty("id", id)
                addProperty("method", method)
                add("params", params)
            })
            return response.get(60, TimeUnit.SECONDS)
        }

        fun notify(method: String, params: JsonElement) {
            send(JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                addProperty("method", method)
                add("params", params)
            })
        }

        private fun readLoop() {
            val input = socket.getInputStream().buffered()
            try {
                while (true) {
                    var contentLength = -1
                    while (true) {
                        val line = readHeaderLine(input) ?: return
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toInt()
                        }
                    }
                    val body = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(body, read, contentLength - read)
                        if (n < 0) return
                        read += n
                    }
                    val message = JsonParser.parseString(String(body, Charsets.UTF_8)).asJsonObject
                    when {
                        message.has("id") && message.has("method") -> send(JsonObject().apply {
                            serverRequests.add(message)
                            addProperty("jsonrpc", "2.0")
                            add("id", message["id"])
                            add("result", answerToServer(message))
                        })
                        message.has("id") -> pending.remove(message["id"].asInt)?.complete(message)
                        else -> notifications.add(message)
                    }
                }
            } catch (_: java.io.IOException) {
                // socket closed
            }
        }

        private fun readHeaderLine(input: java.io.InputStream): String? {
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return null
                if (c == 10) return line.toString().trimEnd(Char(13))
                line.append(c.toChar())
            }
        }
    }

    private val executor = Executors.newCachedThreadPool()
    private lateinit var serverSocket: ServerSocket
    private lateinit var clientSocket: Socket
    private lateinit var client: RawJsonRpcClient

    @BeforeTest
    fun connect() {
        serverSocket = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val accepted = executor.submit<Socket> { serverSocket.accept() }
        clientSocket = Socket(InetAddress.getLoopbackAddress(), serverSocket.localPort)
        val serverSide = accepted.get(10, TimeUnit.SECONDS)

        // As Main starts it, on a socket's streams instead of stdio.
        val lspServer = ZenwaveLspServer(defaultCoreLanguageServer())
        val serverLauncher = createZenwaveServerLauncher(lspServer, serverSide.getInputStream(), serverSide.getOutputStream())
        lspServer.connect(serverLauncher.remoteProxy)
        serverLauncher.startListening()

        client = RawJsonRpcClient(clientSocket)
    }

    @AfterTest
    fun disconnect() {
        clientSocket.close()
        serverSocket.close()
        executor.shutdownNow()
    }

    private fun request(method: String, params: String): JsonElement {
        val response = client.request(method, JsonParser.parseString(params))
        if (response.has("error")) fail("$method failed: ${response["error"]}")
        return response["result"] ?: com.google.gson.JsonNull.INSTANCE
    }

    private fun requestError(method: String, params: String): Pair<Int, JsonElement?> {
        val response = client.request(method, JsonParser.parseString(params))
        val error = response["error"]?.asJsonObject ?: fail("$method answered ${response["result"]} instead of an error")
        return error["code"].asInt to error["data"]
    }

    /** The whole JSON-RPC error object, for a test that checks its message too. */
    private fun errorOf(method: String, params: String): JsonObject {
        val response = client.request(method, JsonParser.parseString(params))
        return response["error"]?.asJsonObject ?: fail("$method answered ${response["result"]} instead of an error")
    }

    private fun notify(method: String, params: String) {
        client.notify(method, JsonParser.parseString(params))
    }

    private fun open(uri: String, languageId: String, text: String): JsonObject {
        val item = JsonObject().apply {
            addProperty("uri", uri)
            addProperty("languageId", languageId)
            addProperty("version", 1)
            addProperty("text", text)
        }
        notify("textDocument/didOpen", JsonObject().apply { add("textDocument", item) }.toString())
        while (true) {
            val notification = client.notifications.poll(30, TimeUnit.SECONDS) ?: fail("no diagnostics published for $uri")
            if (notification["method"].asString != "textDocument/publishDiagnostics") continue
            val published = notification["params"].asJsonObject
            if (published["uri"].asString == uri) return published
        }
    }

    private fun initialize(initializationOptions: String = "null"): JsonObject {
        val result = request("initialize", """{"processId":null,"rootUri":null,"capabilities":{},"initializationOptions":$initializationOptions}""").asJsonObject
        notify("initialized", "{}")
        return result
    }

    @Test
    fun initializeAdvertisesEveryCustomRequestTheServerAnnotates() {
        val result = initialize()

        val advertised = result["capabilities"].asJsonObject["experimental"].asJsonObject["customRequests"].asJsonArray.map { it.asString }
        assertTrue(advertised.containsAll(CustomRequestMethods.ALL), "JVM exposes all shared requests")
        val annotated = ZenwaveCustomRequests::class.java.methods.mapNotNull { it.getAnnotation(JsonRequest::class.java)?.value }
        assertEquals(annotated.toSet(), advertised.toSet(), "customRequests lists exactly the @JsonRequest methods")
        assertEquals("zenwave-lsp", result["serverInfo"].asJsonObject["name"].asString)
        assertEquals(true, result["capabilities"].asJsonObject["experimental"].asJsonObject["previewModes"].asBoolean)
        assertEquals(true, result["capabilities"].asJsonObject["experimental"].asJsonObject["organizeModes"].asBoolean)
        assertEquals(true, result["capabilities"].asJsonObject["experimental"].asJsonObject["flowVariants"].asBoolean)
        assertEquals(true, result["capabilities"].asJsonObject["experimental"].asJsonObject["savedPositions"].asBoolean)
        assertEquals(listOf("none", "systems", "services"), result["capabilities"].asJsonObject["experimental"].asJsonObject["flowLanes"].asJsonArray.map { it.asString })
    }

    @Test
    fun initializeOpensTheManifestNamedInInitializationOptionsAndIgnoresAStaleConfigUri() {
        val manifestUri = "file:///workspace/missing/zenwave-architecture.yml"

        initialize("""{"zenwave":{"configUri":"file:///workspace/.zenwave/config.yml","projectManifestUri":"$manifestUri"}}""")

        val status = request("zenwave/workspaceStatus", "{}").asJsonObject
        assertEquals(manifestUri, status["manifestUri"].asString, "the manifest named by the client is the one opened: $status")
        assertTrue(status["state"].asString != "none", "the workspace was attempted, not left unopened: $status")
    }

    @Test
    fun initializeReadsAManifestServedOverHttpWithTheLibrary() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        http.createContext("/") { exchange ->
            requests += exchange.requestURI.path
            val body = "domains:\n  sales:\n    services:\n      orders:\n        id: orders\n".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.start()
        try {
            val manifestUri = "http://127.0.0.1:${http.address.port}/architecture/.zenwave-manifest.yml"

            initialize("""{"zenwave":{"projectManifestUri":"$manifestUri"}}""")

            val status = request("zenwave/workspaceStatus", "{}").asJsonObject
            assertEquals("ready", status["state"].asString, "the http manifest was read: $status")
            assertEquals(manifestUri, status["manifestUri"].asString)
            assertEquals(listOf("/architecture/.zenwave-manifest.yml"), requests.toList())
        } finally {
            http.stop(0)
        }
    }

    /** A manifest and its content served over local http; every request path is recorded. */
    private fun withResourceServer(block: (origin: String, manifestUri: String, requests: List<String>) -> Unit) {
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val origin = "http://127.0.0.1:${http.address.port}"
        val bodies = mapOf(
            "/arch/.zenwave-manifest.yml" to listOf(
                "config:",
                "  contentResolution: [git]",
                "  sources:",
                "    git:",
                "      provider: generic",
                "      server: $origin",
                "      contentUrlExpression: \"\${server}/\${owner.id}/raw/\${content.path}?token=abc123\"",
                "domains:",
                "  sales:",
                "    services:",
                "      orders:",
                "        id: orders",
                "        version: 1.0.0",
                "        docs: { changelog: CHANGELOG.md }",
                "        artifacts:",
                "          - { type: openapi, path: openapi.yml, version: 0.1.0 }",
                "          - { type: openapi, path: missing.yml, version: 0.1.0 }",
                "",
            ).joinToString("\n"),
            "/orders/raw/openapi.yml" to "components:\n  schemas:\n    A:\n      \$ref: 'schemas/common.yml#/A'\n",
            "/orders/raw/schemas/common.yml" to "A: {}\n",
            "/orders/raw/CHANGELOG.md" to "# é\n",
        )
        http.createContext("/") { exchange ->
            requests += exchange.requestURI.toString()
            val body = bodies[exchange.requestURI.path]
            val bytes = (body ?: "nope").toByteArray()
            exchange.sendResponseHeaders(if (body != null) 200 else 404, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            block(origin, "$origin/arch/.zenwave-manifest.yml", requests)
        } finally {
            http.stop(0)
        }
    }

    private fun resourceParams(uri: String) = """{"uri":"$uri"}"""

    /** AR-R7: a private source answers 401; the server asks over the wire, retries once with the answer, and keeps nothing. */
    private fun withPrivateContent(
        block: (manifestUri: String, contentRequests: MutableList<Pair<String, String?>>) -> Unit,
    ) {
        val contentRequests = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val origin = "http://127.0.0.1:${http.address.port}"
        val manifest = listOf(
            "config:", "  contentResolution: [git]", "  sources:", "    git:", "      provider: generic", "      server: $origin",
            "      contentUrlExpression: \"\${server}/\${owner.id}/raw/\${content.path}\"",
            "domains:", "  sales:", "    services:", "      orders:", "        id: orders", "        version: 1.0.0",
            "        artifacts:", "          - { type: openapi, path: openapi.yml, version: 0.1.0 }", "",
        ).joinToString("\n")
        http.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            val key = exchange.requestHeaders.getFirst("X-Test-Key")
            if (path != "/arch/.zenwave-manifest.yml") contentRequests += path to key
            val (status, body) = when {
                path == "/arch/.zenwave-manifest.yml" -> 200 to manifest
                key == "tok-5e19aa07" -> 200 to "openapi: 3.0.0\n"
                else -> 401 to "no"
            }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            block("$origin/arch/.zenwave-manifest.yml", contentRequests)
        } finally {
            http.stop(0)
        }
    }

    private fun credentialAnswer(): JsonElement = JsonParser.parseString("""{"type":"HEADER","key":"X-Test-Key","value":"tok-5e19aa07"}""")

    private fun credentialRequests() = client.serverRequests.filter { it["method"].asString == "zenwave/credential" }

    @Test
    fun aClientThatOptedInIsAskedForACredentialAndTheContentIsReturned() = withPrivateContent { manifestUri, contentRequests ->
        client.answerToServer = { if (it["method"].asString == "zenwave/credential") credentialAnswer() else com.google.gson.JsonNull.INSTANCE }
        initialize("""{"zenwave":{"projectManifestUri":"$manifestUri","clientCapabilities":{"credentialRequest":true}}}""")

        val content = request("zenwave/readResource", resourceParams("zenwave:/orders/0.1.0/openapi.yml")).asJsonObject

        assertEquals("openapi: 3.0.0\n", content["content"].asString)
        val asked = credentialRequests().single()["params"].asJsonObject
        assertEquals(manifestUri.substringBefore("/arch/"), asked["origin"].asString)
        assertEquals("initial", asked["attempt"].asString)
        assertEquals(401, asked["status"].asInt)
        assertEquals(listOf(null, "tok-5e19aa07"), contentRequests.map { it.second })
    }

    @Test
    fun aClientThatDidNotOptInIsNeverAsked() = withPrivateContent { manifestUri, contentRequests ->
        client.answerToServer = { credentialAnswer() }
        initialize("""{"zenwave":{"projectManifestUri":"$manifestUri"}}""")

        val (code, data) = requestError("zenwave/readResource", resourceParams("zenwave:/orders/0.1.0/openapi.yml"))

        assertEquals(-32803, code)
        assertEquals("resourceUnresolved", data!!.asJsonObject["kind"].asString)
        assertEquals(emptyList(), credentialRequests())
        assertEquals(listOf<String?>(null), contentRequests.map { it.second })
    }

    @Test
    fun aDeclinedCredentialListsTheCandidateAsRefusedAndTheErrorHasNoCredential() = withPrivateContent { manifestUri, _ ->
        initialize("""{"zenwave":{"projectManifestUri":"$manifestUri","clientCapabilities":{"credentialRequest":true}}}""")

        val (_, data) = requestError("zenwave/readResource", resourceParams("zenwave:/orders/0.1.0/openapi.yml"))

        val candidate = data!!.asJsonObject["candidates"].asJsonArray.single().asJsonObject
        assertTrue(candidate["message"].asString.startsWith("refused"), candidate.toString())
        assertEquals(1, credentialRequests().size)
    }

    @Test
    fun statAndReadResourceFetchOnceListCandidatesAndRefuseWhatTheManifestDoesNotDeclare() = withResourceServer { origin, manifestUri, requests ->
        initialize("""{"zenwave":{"projectManifestUri":"$manifestUri"}}""")
        fun contentRequests() = requests.filter { !it.startsWith("/arch/") }
        assertEquals(emptyList(), contentRequests(), "opening the workspace requests no content")
        assertTrue("zenwave/statResource" in CustomRequestMethods.ALL && "zenwave/readResource" in CustomRequestMethods.ALL)

        val address = "zenwave:/orders/0.1.0/openapi.yml"
        val stat = request("zenwave/statResource", resourceParams(address)).asJsonObject
        assertEquals(address, stat["uri"].asString)
        assertEquals("file", stat["type"].asString)
        assertEquals(true, stat["readonly"].asBoolean)
        assertEquals("git", stat["source"].asJsonObject["kind"].asString)
        assertFalse(stat["source"].asJsonObject.has("fileUri"))
        val content = request("zenwave/readResource", resourceParams(address)).asJsonObject
        assertEquals("utf8", content["encoding"].asString)
        assertEquals(content["content"].asString.toByteArray().size, stat["size"].asInt)
        request("zenwave/readResource", resourceParams(address))
        assertEquals(listOf("/orders/raw/openapi.yml?token=abc123"), contentRequests(), "a stat and two reads cost one fetch")

        // A reference found in content already read; the same path from nowhere is refused.
        assertEquals("A: {}\n", request("zenwave/readResource", resourceParams("zenwave:/orders/0.1.0/schemas/common.yml")).asJsonObject["content"].asString)
        val (refusedCode, refused) = requestError("zenwave/readResource", resourceParams("zenwave:/orders/0.1.0/other.yml"))
        assertEquals(-32803, refusedCode)
        assertEquals("resourceNotDeclared", refused!!.asJsonObject["kind"].asString)

        // A failure lists the URLs tried, hides the token, and is not cached.
        val before = contentRequests().size
        repeat(2) {
            val (code, data) = requestError("zenwave/readResource", resourceParams("zenwave:/orders/0.1.0/missing.yml"))
            assertEquals(-32803, code)
            val failure = data!!.asJsonObject
            assertEquals("resourceUnresolved", failure["kind"].asString)
            val candidates = failure["candidates"].asJsonArray.map { it.asJsonObject }
            assertEquals(listOf("git"), candidates.map { it["source"].asString })
            assertEquals("$origin/orders/raw/missing.yml?token=<redacted>", candidates[0]["url"].asString)
            assertFalse("abc123" in failure.toString(), failure.toString())
        }
        assertEquals(2, contentRequests().size - before)

        // Nothing undeclared makes a request.
        val total = requests.size
        listOf(
            "zenwave:/orders/9.9.9/openapi.yml", "zenwave:/orders/0.1.0/internal/secrets.yml", "zenwave:/orders/0.1.0/../x.yml",
            "zenwave:/nobody/0.1.0/openapi.yml", "file:///etc/passwd",
        ).forEach { refusedAddress ->
            assertEquals("resourceNotDeclared", requestError("zenwave/statResource", resourceParams(refusedAddress)).second!!.asJsonObject["kind"].asString, refusedAddress)
        }
        assertEquals(total, requests.size)

        // The remote manifest is served under its own address, from the text the workspace opened with.
        val manifestFetches = requests.count { it.startsWith("/arch/") }
        val manifest = request("zenwave/readResource", resourceParams("zenwave:/.zenwave-manifest.yml")).asJsonObject
        assertTrue("contentResolution" in manifest["content"].asString)
        assertEquals("manifest", request("zenwave/statResource", resourceParams("zenwave:/.zenwave-manifest.yml")).asJsonObject["source"].asJsonObject["kind"].asString)
        assertEquals(manifestFetches, requests.count { it.startsWith("/arch/") }, "serving the manifest does not fetch it again")

        assertEquals(-32602, requestError("zenwave/statResource", "{}").first)
        assertEquals(-32602, requestError("zenwave/statResource", """{"uri":3}""").first, "a number is not coerced to a string")
        assertEquals(-32602, requestError("zenwave/readResource", """{"uri":null}""").first)
    }

    /** AN/2.4, AR-R9: the server reads the ZDL a remote ZFL imports itself, with no request to the client. */
    @Test
    fun aRemoteFlowImportingARemoteZdlIsReadByTheServerAndAnOpenApiUnderTheSchemeIsNeverProcessed() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        val origin = "http://127.0.0.1:${http.address.port}"
        val flow = """
            @import("../../outside.zdl")
            systems {
                @zdl("orders/model.zdl")
                Orders {
                    service OrderService {
                        commands: createOrder
                    }
                }
            }

            flow CheckoutFlow {
                start CheckoutStarted {
                }

                when CheckoutStarted do createOrder {
                    service Orders.OrderService
                    emits OrderCreated
                }

                end {
                    completed: OrderCreated
                }
            }
        """.trimIndent() + "\n"
        val manifest = listOf(
            "config:", "  contentResolution: [git]", "  sources:", "    git:", "      provider: generic", "      server: $origin",
            "      contentUrlExpression: \"\${server}/\${owner.id}/raw/\${content.path}\"",
            "domains:", "  sales:", "    services:", "      flows:", "        id: flows", "        version: 1.0.0", "        artifacts:",
            "          - { type: zfl, path: checkout.zfl, version: 0.1.0 }", "          - { type: openapi, path: openapi.yml, version: 0.1.0 }", "",
        ).joinToString("\n")
        val bodies = mapOf(
            "/arch/.zenwave-manifest.yml" to manifest,
            "/flows/raw/checkout.zfl" to flow,
            "/flows/raw/orders/model.zdl" to "entity Order {\n    total Integer\n",
            "/flows/raw/openapi.yml" to "openapi: 3.0.0\ncomponents:\n  schemas:\n    A:\n      \$ref: '#/components/schemas/A'\n",
        )
        http.createContext("/") { exchange ->
            requests += exchange.requestURI.toString()
            val body = bodies[exchange.requestURI.path]
            val bytes = (body ?: "nope").toByteArray()
            exchange.sendResponseHeaders(if (body != null) 200 else 404, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            initialize("""{"zenwave":{"projectManifestUri":"$origin/arch/.zenwave-manifest.yml"}}""")
            val flowUri = "zenwave:/flows/0.1.0/checkout.zfl"
            val zdlUri = "zenwave:/flows/0.1.0/orders/model.zdl"
            val text = request("zenwave/readResource", resourceParams(flowUri)).asJsonObject["content"].asString
            assertEquals(flow, text)

            val item = JsonObject().apply {
                addProperty("uri", flowUri); addProperty("languageId", "zfl"); addProperty("version", 1); addProperty("text", text)
            }
            notify("textDocument/didOpen", JsonObject().apply { add("textDocument", item) }.toString())
            val published = mutableMapOf<String, JsonArray>()
            fun importsPublished() = zdlUri in published &&
                published[flowUri]?.any { it.asJsonObject["code"]?.asString == "import-not-declared" } == true
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (System.nanoTime() < deadline && !importsPublished()) {
                val notification = client.notifications.poll(1, TimeUnit.SECONDS) ?: continue
                if (notification["method"].asString != "textDocument/publishDiagnostics") continue
                val params = notification["params"].asJsonObject
                published[params["uri"].asString] = params["diagnostics"].asJsonArray
            }
            assertTrue(published.getValue(zdlUri).any { it.asJsonObject["severity"].asInt == 1 }, "the imported ZDL's diagnostics: $published")
            assertTrue(published.getValue(flowUri).any { it.asJsonObject["code"]?.asString == "import-not-declared" }, "the import above the root: $published")
            assertEquals(1, requests.count { it == "/flows/raw/orders/model.zdl" }, "fetched once, by the server: $requests")
            assertFalse(requests.any { it.contains("outside") }, "nothing outside the owner was requested: $requests")

            val hierarchy = request("zenwave/hierarchy", resourceParams(flowUri)).toString()
            assertTrue(hierarchy.contains("\"uri\":\"$zdlUri\""), "the hierarchy draws on the imported ZDL: $hierarchy")
            assertTrue(request("zenwave/preview", """{"textDocument":{"uri":"$flowUri"}}""").asJsonObject.size() > 0, "a preview of the open zenwave: document")

            // An OpenAPI under the scheme is processed by nobody, and the server keeps answering.
            val openapiUri = "zenwave:/flows/0.1.0/openapi.yml"
            val openapi = request("zenwave/readResource", resourceParams(openapiUri)).asJsonObject["content"].asString
            val openItem = JsonObject().apply {
                addProperty("uri", openapiUri); addProperty("languageId", "yaml"); addProperty("version", 1); addProperty("text", openapi)
            }
            notify("textDocument/didOpen", JsonObject().apply { add("textDocument", openItem) }.toString())
            assertEquals(0, request("zenwave/hierarchy", resourceParams(openapiUri)).asJsonArray.size())
            assertTrue(request("zenwave/hierarchy", resourceParams(flowUri)).asJsonArray.size() > 0)
        } finally {
            http.stop(0)
        }
    }

    @Test
    fun aWorkspaceResolvedEntryAnswersWithItsFileUri() {
        val dir = java.nio.file.Files.createTempDirectory("zenwave-resources-")
        java.nio.file.Files.createDirectories(dir.resolve("orders/contracts"))
        java.nio.file.Files.writeString(dir.resolve("orders/contracts/openapi.yml"), "openapi: 3.0.0\n")
        val manifest = dir.resolve("zenwave-architecture.yml")
        java.nio.file.Files.writeString(
            manifest,
            listOf(
                "config:", "  contentResolution: [workspace]", "  sources:", "    workspace:",
                "      basePathExpression: \"\${service.id}\"", "  properties:", "    p: contracts",
                "domains:", "  sales:", "    services:", "      orders:", "        id: orders", "        specs:",
                "          - { type: openapi, path: \"{{p}}/openapi.yml\", version: 0.1.0 }", "",
            ).joinToString("\n"),
        )
        initialize("""{"zenwave":{"projectManifestUri":"${manifest.toUri()}"}}""")

        val hierarchy = request("zenwave/hierarchy", resourceParams(manifest.toUri().toString())).asJsonArray
        val resource = hierarchy.flatMap { flatten(it.asJsonObject) }.single { it["label"].asString == "contracts/openapi.yml" }
        val address = resource["address"].asString
        assertEquals("zenwave:/orders/0.1.0/contracts/openapi.yml", address)
        val stat = request("zenwave/statResource", resourceParams(address)).asJsonObject
        assertEquals("workspace", stat["source"].asJsonObject["kind"].asString)
        val fileUri = stat["source"].asJsonObject["fileUri"].asString
        assertEquals(dir.resolve("orders/contracts/openapi.yml").toFile().canonicalFile, java.io.File(java.net.URI(fileUri)).canonicalFile)
        assertEquals("openapi: 3.0.0\n", request("zenwave/readResource", resourceParams(address)).asJsonObject["content"].asString)
        assertEquals(
            "resourceNotDeclared",
            requestError("zenwave/readResource", resourceParams("zenwave:/.zenwave-manifest.yml")).second!!.asJsonObject["kind"].asString,
            "a local manifest is not served under the scheme",
        )
    }

    /** FX-R9: a flow whose ZDL the manifest did not declare is checked again when the manifest does. */
    @Test
    fun aManifestThatDeclaresTheZdlOfAnOpenFlowClearsItsMissingZdl() {
        val dir = java.nio.file.Files.createTempDirectory("zenwave-reload-")
        java.nio.file.Files.createDirectories(dir.resolve("orders"))
        java.nio.file.Files.writeString(dir.resolve("orders/shop.zdl"), "entity Order {\n    total Integer\n}\n")
        val manifest = dir.resolve("zenwave-architecture.yml")
        fun declare(version: String) = java.nio.file.Files.writeString(
            manifest,
            listOf(
                "config:", "  contentResolution: [workspace]", "  sources:", "    workspace:",
                "      basePathExpression: \"\${service.id}\"",
                "domains:", "  sales:", "    services:", "      orders:", "        id: orders", "        specs:",
                "          - { type: zdl, path: shop.zdl, version: $version }", "",
            ).joinToString("\n"),
        )
        declare("0.0.9")
        initialize("""{"zenwave":{"projectManifestUri":"${manifest.toUri()}"}}""")
        request("zenwave/hierarchy", resourceParams(manifest.toUri().toString()))
        val flowUri = "vscode-vfs://github/acme/shop/order.zfl"
        fun publishedUntil(what: String, wanted: (List<String?>) -> Boolean) {
            while (true) {
                val notification = client.notifications.poll(10, TimeUnit.SECONDS) ?: fail("never published: $what")
                if (notification["method"].asString != "textDocument/publishDiagnostics") continue
                val published = notification["params"].asJsonObject
                if (published["uri"].asString == flowUri && wanted(published["diagnostics"].asJsonArray.map { it.asJsonObject["code"]?.asString })) return
            }
        }
        open(flowUri, "zfl", "systems {\n    @zdl(\"zenwave:/orders/0.1.0/shop.zdl\")\n    Shop {\n    }\n}\n")
        publishedUntil("the missing ZDL") { "zfl.zdl-not-found" in it }

        declare("0.1.0")
        notify("workspace/didChangeWatchedFiles", """{"changes":[{"uri":"${manifest.toUri()}","type":2}]}""")

        publishedUntil("the flow without it") { "zfl.zdl-not-found" !in it }
    }

    /** NAV-R11, NAV-R8, NAV-R22: a ZFL command and a `@zdl` string reach the ZDL, which nobody opened, through the wire. */
    @Test
    fun definitionFromAZflReachesTheZdlItNamesOverTheWire() {
        val dir = java.nio.file.Files.createTempDirectory("zfl-nav")
        val zdl = dir.resolve("orders").also { java.nio.file.Files.createDirectories(it) }.resolve("model.zdl")
        java.nio.file.Files.writeString(zdl, "entity Order {\n    total Integer\n}\n\nservice OrderService for (Order) {\n    createOrder(Order) Order\n}\n")
        val zfl = dir.resolve("checkout.zfl")
        val zdlUri = zdl.toUri().toString()
        val zflUri = zfl.toUri().toString()
        initialize()
        open(zflUri, "zfl", CHECKOUT_ZFL)
        val lines = CHECKOUT_ZFL.lines()
        fun definitionAt(line: Int, character: Int) = request(
            "textDocument/definition",
            """{"textDocument":{"uri":"$zflUri"},"position":{"line":$line,"character":$character}}""",
        ).asJsonArray

        val commandLine = lines.indexOfFirst { "do createOrder" in it }
        val command = definitionAt(commandLine, lines[commandLine].indexOf("createOrder") + 2)
        assertEquals(1, command.size(), "$command")
        assertEquals(zdlUri, command[0].asJsonObject["uri"].asString)
        assertEquals(5, command[0].asJsonObject["range"].asJsonObject["start"].asJsonObject["line"].asInt)

        val stringLine = lines.indexOfFirst { "@zdl(" in it }
        val string = definitionAt(stringLine, lines[stringLine].indexOf("orders/model.zdl") + 3)
        assertEquals(1, string.size(), "$string")
        assertEquals(zdlUri, string[0].asJsonObject["uri"].asString)
        assertEquals(0, string[0].asJsonObject["range"].asJsonObject["start"].asJsonObject["line"].asInt)
    }

    /** NAV-R7: a `@zdl` that names a missing file gets a warning at its string, published after the first diagnostics. */
    @Test
    fun aMissingZdlIsAWarningAtItsLinkOverTheWire() {
        val dir = java.nio.file.Files.createTempDirectory("zfl-missing")
        val zflUri = dir.resolve("checkout.zfl").toUri().toString()
        initialize()
        open(zflUri, "zfl", CHECKOUT_ZFL)

        var link: JsonObject? = null
        while (link == null) {
            val notification = client.notifications.poll(30, TimeUnit.SECONDS) ?: fail("no link diagnostic for $zflUri")
            if (notification["method"].asString != "textDocument/publishDiagnostics") continue
            val published = notification["params"].asJsonObject
            if (published["uri"].asString != zflUri) continue
            link = published["diagnostics"].asJsonArray.map { it.asJsonObject }.firstOrNull { it["code"]?.asString == "zfl.zdl-not-found" }
        }
        assertEquals(2, link["severity"].asInt, "warning")
        assertEquals(1, link["range"].asJsonObject["start"].asJsonObject["line"].asInt, "the line of @zdl")
    }

    /** NAV-R9: a `@zdl` that lists several locations resolves to the first that exists; a click on any string opens it. */
    @Test
    fun aListedZdlResolvesToTheFirstLocationThatExistsOverTheWire() {
        val dir = java.nio.file.Files.createTempDirectory("zfl-list")
        val zdl = dir.resolve("orders").also { java.nio.file.Files.createDirectories(it) }.resolve("model.zdl")
        java.nio.file.Files.writeString(zdl, "entity Order {\n    total Integer\n}\n\nservice OrderService for (Order) {\n    createOrder(Order) Order\n}\n")
        val other = dir.resolve("orders").resolve("other.zdl")
        java.nio.file.Files.writeString(other, "entity Order {\n    total Integer\n}\n")
        val text = CHECKOUT_ZFL.replace("@zdl(\"orders/model.zdl\")", "@zdl(\"orders/nowhere.zdl\", \"orders/model.zdl\", \"orders/other.zdl\")")
        val zflUri = dir.resolve("checkout.zfl").toUri().toString()
        initialize()
        open(zflUri, "zfl", text)
        val lines = text.lines()
        fun definitionAt(line: Int, character: Int) = request(
            "textDocument/definition",
            """{"textDocument":{"uri":"$zflUri"},"position":{"line":$line,"character":$character}}""",
        ).asJsonArray

        val commandLine = lines.indexOfFirst { "do createOrder" in it }
        val command = definitionAt(commandLine, lines[commandLine].indexOf("createOrder") + 2)
        assertEquals(1, command.size(), "$command")
        assertEquals(zdl.toUri().toString(), command[0].asJsonObject["uri"].asString)
        assertEquals(5, command[0].asJsonObject["range"].asJsonObject["start"].asJsonObject["line"].asInt)

        val stringLine = lines.indexOfFirst { "@zdl(" in it }
        val notWinner = definitionAt(stringLine, lines[stringLine].indexOf("orders/other.zdl") + 3)
        assertEquals(1, notWinner.size(), "$notWinner")
        assertEquals(other.toUri().toString(), notWinner[0].asJsonObject["uri"].asString)
    }

    /** NAV-R9: when no listed location resolves, the warning is at the `@zdl` and names every location tried. */
    @Test
    fun aListedZdlThatResolvesNowhereIsOneWarningListingAllOverTheWire() {
        val dir = java.nio.file.Files.createTempDirectory("zfl-list-missing")
        val zflUri = dir.resolve("checkout.zfl").toUri().toString()
        initialize()
        open(zflUri, "zfl", CHECKOUT_ZFL.replace("@zdl(\"orders/model.zdl\")", "@zdl(\"orders/a.zdl\", \"orders/b.zdl\")"))

        var link: JsonObject? = null
        while (link == null) {
            val notification = client.notifications.poll(30, TimeUnit.SECONDS) ?: fail("no link diagnostic for $zflUri")
            if (notification["method"].asString != "textDocument/publishDiagnostics") continue
            val published = notification["params"].asJsonObject
            if (published["uri"].asString != zflUri) continue
            link = published["diagnostics"].asJsonArray.map { it.asJsonObject }.firstOrNull { it["code"]?.asString == "zfl.zdl-not-found" }
        }
        assertEquals("ZDL of system Orders not found: orders/a.zdl, orders/b.zdl", link["message"].asString)
        assertEquals(1, link["range"].asJsonObject["start"].asJsonObject["line"].asInt, "the line of @zdl")
    }

    // ---- FV-R1, FV-R2, FX-R9: the flow checks, as diagnostics and as a request

    /** The diagnostics published for [uri], read until one satisfies [accept]; fails when none does within 30 seconds. */
    private fun awaitDiagnostics(uri: String, accept: (List<JsonObject>) -> Boolean): List<JsonObject> {
        while (true) {
            val notification = client.notifications.poll(30, TimeUnit.SECONDS) ?: fail("no diagnostics matching for $uri")
            if (notification["method"].asString != "textDocument/publishDiagnostics") continue
            val published = notification["params"].asJsonObject
            if (published["uri"].asString != uri) continue
            val diagnostics = published["diagnostics"].asJsonArray.map { it.asJsonObject }
            if (accept(diagnostics)) return diagnostics
        }
    }

    private fun shopOnDisk(prefix: String): Triple<String, String, String> {
        val dir = java.nio.file.Files.createTempDirectory(prefix)
        java.nio.file.Files.writeString(dir.resolve("shop.zdl"), SHOP_ZDL)
        return Triple(dir.toString(), uriOf(dir.resolve("shop.zdl")), uriOf(dir.resolve("order.zfl")))
    }

    @Test
    fun theExplorerWarnsOnAnOpenFlowWithTheTraceAsRelatedInformation() {
        val (_, _, zflUri) = shopOnDisk("flow-checks")
        initialize()
        open(zflUri, "zfl", SHOP_FLOW)

        val diagnostics = awaitDiagnostics(zflUri) { list -> list.any { it["code"]?.asString == "zfl.explore.E1" } }

        val stuck = diagnostics.single { it["code"]?.asString == "zfl.explore.E1" }
        assertEquals(2, stuck["severity"].asInt, "warning")
        assertEquals(SHOP_FLOW.lines().indexOfFirst { "when PaymentDeclined do cancelOrder" in it }, stuck["range"].asJsonObject["start"].asJsonObject["line"].asInt)
        assertTrue(stuck["message"].asString.startsWith("the flow stops with no end reached"), stuck["message"].asString)
        val related = stuck["relatedInformation"].asJsonArray.map { it.asJsonObject }
        assertTrue(related[0]["message"].asString.startsWith("how: ") && related[1]["message"].asString.startsWith("expected: "))
        val trace = related.drop(2)
        assertEquals(listOf("placeOrder", "authorizePayment", "cancelOrder"), trace.drop(1).map { it["message"].asString.substringAfter(": ").substringBefore(" ") })
        assertEquals(zflUri, trace.last()["location"].asJsonObject["uri"].asString)
        assertTrue(trace.last()["message"].asString.endsWith("Order CREATED→CANCELLED"), trace.last().toString())
    }

    @Test
    fun anExplorerFindingWithASubjectCarriesItInDataAndInTheMessage() {
        val (dir, _, zflUri) = shopOnDisk("flow-subject")
        java.nio.file.Files.writeString(java.nio.file.Path.of(dir, "shop.zdl"), SHOP_ZDL.replace("enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED }", "enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED, VOIDED }"))
        initialize()
        open(zflUri, "zfl", SHOP_FLOW)

        val diagnostics = awaitDiagnostics(zflUri) { list -> list.any { it["code"]?.asString == "zfl.explore.E6" } }

        val e6 = diagnostics.first { it["code"]?.asString == "zfl.explore.E6" }
        assertEquals("state:Payment.VOIDED", e6["data"].asJsonObject["subject"].asString)
        assertTrue(e6["message"].asString.endsWith("(E6, flow OrderFlow, subject state:Payment.VOIDED)"), e6["message"].asString)
    }

    @Test
    fun aChangeInALinkedZdlChecksTheOpenFlowAgain() {
        val (_, zdlUri, zflUri) = shopOnDisk("flow-relint")
        initialize()
        open(zflUri, "zfl", SHOP_FLOW)
        awaitDiagnostics(zflUri) { list -> list.any { it["code"]?.asString == "zfl.explore.E1" } }
        open(zdlUri, "zdl", SHOP_ZDL)

        // The ZDL loses capturePayment, so the payment never reaches CAPTURED: the flow warns without being edited.
        val edited = SHOP_ZDL.replace("capturePayment(OrderInput) Payment", "capturePayments(OrderInput) Payment")
        val change = JsonObject().apply {
            add("textDocument", JsonObject().apply { addProperty("uri", zdlUri); addProperty("version", 2) })
            add("contentChanges", JsonArray().apply { add(JsonObject().apply { addProperty("text", edited) }) })
        }
        notify("textDocument/didChange", change.toString())

        val relinted = awaitDiagnostics(zflUri) { list -> list.any { it["code"]?.asString == "zfl.walk" && "expects CAPTURED" in it["message"].asString } }
        assertTrue(relinted.all { it["severity"].asInt in 2..3 })
    }

    @Test
    fun flowExplorationAnswersTheResultOfAFlowAndValidatesItsParams() {
        val (_, _, zflUri) = shopOnDisk("flow-exploration")
        initialize()
        open(zflUri, "zfl", SHOP_FLOW)
        val uri = """"textDocument":{"uri":"$zflUri"}"""

        val result = request("zenwave/flowExploration", """{$uri,"semantics":{"delivery":"atLeastOnce","retryBound":3}}""").asJsonObject
        assertEquals("OrderFlow", result["flow"].asString)
        assertEquals("violations", result["result"].asString)
        assertEquals("atLeastOnce", result["semantics"].asJsonObject["delivery"].asString)
        assertEquals("3", result["semantics"].asJsonObject["retryBound"].asString)
        val finding = result["starts"].asJsonArray[0].asJsonObject["findings"].asJsonArray.map { it.asJsonObject }.first { it["check"].asString == "E1" }
        assertTrue(finding["trace"].asJsonArray.size() > 0)
        val none = request("zenwave/flowExploration", """{$uri,"checks":[]}""").asJsonObject
        assertEquals("explored", none["result"].asString)

        fun invalid(params: String, message: String) {
            val error = errorOf("zenwave/flowExploration", params)
            assertEquals(-32602, error["code"].asInt, params)
            assertEquals(message, error["message"].asString, params)
        }
        invalid("""{$uri,"semantics":{"nope":"x"}}""", "semantics: Unknown or fixed switch 'nope'")
        invalid("""{$uri,"semantics":{"delivery":"sometimes"}}""", "semantics: delivery=sometimes is not one of exactlyOnce, atLeastOnce")
        invalid("""{$uri,"semantics":[]}""", "semantics must be an object")
        invalid("""{$uri,"semantics":{"delivery":{}}}""", "semantics.delivery must be a string, a number or a boolean")
        for (integral in listOf("3", "3.0", "3e0")) {
            assertEquals("3", request("zenwave/flowExploration", """{$uri,"semantics":{"retryBound":$integral}}""").asJsonObject["semantics"].asJsonObject["retryBound"].asString, integral)
        }
        invalid("""{$uri,"semantics":{"retryBound":2.5}}""", "semantics.retryBound must be an integer")
        invalid("""{$uri,"checks":["E9"]}""", "unknown check 'E9', the checks are E1, E2, E3, E4, E5, E6, E7, E8")
        invalid("""{$uri,"checks":"E1"}""", "checks must be an array of strings")
        invalid("""{$uri,"flow":"Other"}""", "unknown flow 'Other', the document has OrderFlow")
        invalid("""{$uri,"flow":7}""", "flow must be a string")
        invalid("""{}""", "textDocument.uri is required")
        val (code, data) = requestError("zenwave/flowExploration", """{"textDocument":{"uri":"file:///workspace/nope.zfl"}}""")
        assertEquals(-32803, code)
        assertEquals("documentNotFound", data!!.asJsonObject["kind"].asString)
    }

    @Test
    fun flowStateGraphAndFlowTraceAnswerForAStartAndValidateTheirParams() {
        val (_, _, zflUri) = shopOnDisk("flow-views")
        initialize()
        open(zflUri, "zfl", SHOP_FLOW)
        val uri = """"textDocument":{"uri":"$zflUri"}"""

        val graph = request("zenwave/flowStateGraph", """{$uri,"start":"PlaceOrder","semantics":{"retryBound":3}}""").asJsonObject
        assertEquals("PlaceOrder", graph["start"].asString)
        assertEquals("3", graph["semantics"].asJsonObject["retryBound"].asString)
        assertTrue(graph["nodes"].asJsonArray.size() > 1 && graph["edges"].asJsonArray.size() > 0)

        val exploration = request("zenwave/flowExploration", """{$uri}""").asJsonObject
        val finding = exploration["starts"].asJsonArray[0].asJsonObject["findings"].asJsonArray.map { it.asJsonObject }.first { it["check"].asString == "E1" }
        val line = finding["range"].asJsonObject["line"].asInt
        val marked = request("zenwave/flowTrace", """{$uri,"finding":{"check":"E1","line":$line}}""").asJsonObject
        assertTrue(marked["mermaid"].asString.startsWith("sequenceDiagram") && "E1" in marked["mermaid"].asString)
        assertEquals(finding["trace"].asJsonArray.size(), marked["trace"].asJsonArray.size())
        val stateId = marked["trace"].asJsonArray.last().asJsonObject["state"].asString
        val unmarked = request("zenwave/flowTrace", """{$uri,"stateId":"$stateId"}""").asJsonObject
        assertFalse("E1" in unmarked["mermaid"].asString)

        fun invalid(method: String, params: String, message: String) {
            val error = errorOf(method, params)
            assertEquals(-32602, error["code"].asInt, params)
            assertEquals(message, error["message"].asString, params)
        }
        invalid("zenwave/flowStateGraph", """{$uri,"start":"Nope"}""", "unknown start 'Nope', the flow has PlaceOrder")
        invalid("zenwave/flowStateGraph", """{$uri,"start":7}""", "start must be a string")
        invalid("zenwave/flowTrace", """{$uri}""", "finding or stateId is required")
        invalid("zenwave/flowTrace", """{$uri,"stateId":"s0","finding":{"check":"E1","line":1}}""", "finding and stateId are exclusive")
        invalid("zenwave/flowTrace", """{$uri,"stateId":"s9999"}""", "unknown state 's9999' of start PlaceOrder")
        invalid("zenwave/flowTrace", """{$uri,"finding":{"check":"E3","line":7}}""", "unknown finding E3 at line 7 of start PlaceOrder")
        invalid("zenwave/flowTrace", """{$uri,"finding":"E1"}""", "finding must be an object")
        invalid("zenwave/flowTrace", """{$uri,"finding":{"check":1,"line":7}}""", "finding.check must be a string")
        invalid("zenwave/flowTrace", """{$uri,"finding":{"check":"E1","line":1.5}}""", "finding.line must be a positive integer")
        invalid("zenwave/flowTrace", """{$uri,"finding":{"check":"E1","line":7,"subject":3}}""", "finding.subject must be a string")
        invalid("zenwave/flowTrace", """{$uri,"stateId":3}""", "stateId must be a string")
        val (code, data) = requestError("zenwave/flowTrace", """{"textDocument":{"uri":"file:///workspace/nope.zfl"},"stateId":"s0"}""")
        assertEquals(-32803, code)
        assertEquals("documentNotFound", data!!.asJsonObject["kind"].asString)
    }

    @Test
    fun theNewSwitchesAreParametersTheGraphAndStoriesAreTheNewJsonAndACallHasAMayFailHint() {
        val dir = java.nio.file.Files.createTempDirectory("fx20")
        java.nio.file.Files.writeString(dir.resolve("stock.zdl"), FX20_STOCK_ZDL)
        java.nio.file.Files.writeString(dir.resolve("pay.zdl"), FX20_PAY_ZDL)
        val zflUri = uriOf(dir.resolve("order.zfl"))
        val capabilities = initialize()["capabilities"].asJsonObject
        assertTrue(capabilities["inlayHintProvider"].asBoolean)
        open(zflUri, "zfl", FX20_FLOW)
        val uri = """"textDocument":{"uri":"$zflUri"}"""

        val result = request("zenwave/flowExploration", """{$uri,"semantics":{"unlessRace":true,"ruleChoice":"perStep","crossContextRead":"stale","joinOrdered":true,"afterAsyncCall":"sameStep"}}""").asJsonObject
        val used = result["semantics"].asJsonObject
        assertEquals("true", used["unlessRace"].asString)
        assertEquals("perStep", used["ruleChoice"].asString)
        assertEquals("stale", used["crossContextRead"].asString)
        assertEquals("true", used["joinOrdered"].asString)
        assertEquals("sameStep", used["afterAsyncCall"].asString)
        val story = result["starts"].asJsonArray.flatMap { start -> start.asJsonObject["findings"]?.asJsonArray?.toList().orEmpty() }.map { it.asJsonObject }.first { it.has("story") }["story"].asJsonObject
        assertEquals(setOf("what", "how", "expected"), story.keySet())

        val graph = request("zenwave/flowStateGraph", """{$uri}""").asJsonObject
        assertEquals(listOf("Reservation", "Payment"), graph["members"].asJsonArray.map { it.asJsonObject["name"].asString })
        assertTrue(graph["members"].asJsonArray.all { it.asJsonObject.has("many") && it.asJsonObject.has("states") })
        assertTrue(graph["edges"].asJsonArray.all { val edge = it.asJsonObject; edge.has("diff") && edge.has("flowNodes") && edge.has("flowEdges") })
        assertEquals("payment owns the end", graph["edges"].asJsonArray.map { it.asJsonObject }.first { it.has("noop") }["noop"].asJsonObject["reason"].asString)

        fun invalid(params: String, message: String) {
            val error = errorOf("zenwave/flowExploration", params)
            assertEquals(-32602, error["code"].asInt, params)
            assertEquals(message, error["message"].asString, params)
        }
        invalid("""{$uri,"semantics":{"unlessRace":"maybe"}}""", "semantics: unlessRace=maybe")
        invalid("""{$uri,"semantics":{"ruleChoice":"never"}}""", "semantics: ruleChoice=never is not one of perTrace, perStep")
        invalid("""{$uri,"semantics":{"crossContextRead":"fresh"}}""", "semantics: crossContextRead=fresh is not one of atomic, stale")
        invalid("""{$uri,"semantics":{"asyncCall":"ownStep"}}""", "semantics: Unknown or fixed switch 'asyncCall'")

        val hints = request("textDocument/inlayHint", """{$uri,"range":{"start":{"line":0,"character":0},"end":{"line":99,"character":0}}}""").asJsonArray
        val callLine = FX20_FLOW.lines().indexOfFirst { "call getPayment returns Payment" in it }
        assertEquals(1, hints.size())
        assertEquals("may fail: PaymentLookupFailed, PaymentGone", hints[0].asJsonObject["label"].asString.trim())
        assertEquals(callLine, hints[0].asJsonObject["position"].asJsonObject["line"].asInt)
    }

    @Test
    fun anUnqualifiedCallToACommandTheFlowDoesNotDeclareIsAnErrorAndTheFlowIsStillExplored() {
        val dir = java.nio.file.Files.createTempDirectory("fx20u")
        java.nio.file.Files.writeString(dir.resolve("stock.zdl"), FX20_STOCK_ZDL)
        java.nio.file.Files.writeString(dir.resolve("pay.zdl"), FX20_PAY_ZDL)
        val zflUri = uriOf(dir.resolve("order.zfl"))
        initialize()
        open(zflUri, "zfl", FX20_FLOW.replace(Regex("""\s*do getPayment \{[^}]*\}"""), ""))

        val error = awaitDiagnostics(zflUri) { list -> list.any { it["severity"].asInt == 1 } }.single { it["severity"].asInt == 1 }

        assertEquals("Action 'expire' calls unknown action 'getPayment'.", error["message"].asString)
        assertEquals("F", request("zenwave/flowExploration", """{"textDocument":{"uri":"$zflUri"}}""").asJsonObject["flow"].asString)
    }

    @Test
    fun aQualifiedCallHasNoFalseDiagnosticsItsUnhandledFailuresAreAnInformationAndTheDefaultsAndVariantIdsHold() {
        val dir = java.nio.file.Files.createTempDirectory("fx20q")
        java.nio.file.Files.writeString(dir.resolve("stock.zdl"), FX20_STOCK_ZDL)
        java.nio.file.Files.writeString(dir.resolve("pay.zdl"), FX20_PAY_ZDL)
        val zflUri = uriOf(dir.resolve("order.zfl"))
        val text = FX20_FLOW.replace("call getPayment returns Payment", "call Pay.PayService.getPayment returns Payment").replace(Regex("""\s*do getPayment \{[^}]*\}"""), "")
        initialize()
        open(zflUri, "zfl", text)
        val uri = """"textDocument":{"uri":"$zflUri"}"""

        val diagnostics = awaitDiagnostics(zflUri) { list -> list.any { "which may fail" in it["message"].asString } }

        assertTrue(diagnostics.none { it["severity"].asInt == 1 }, diagnostics.toString())
        assertTrue(diagnostics.none { "unknown action" in it["message"].asString || "has no service" in it["message"].asString || "which the flow declares" in it["message"].asString })
        val info = diagnostics.single { "which may fail" in it["message"].asString }
        assertEquals(3, info["severity"].asInt)
        assertEquals("'expire' calls 'Pay.PayService.getPayment', which may fail: PaymentLookupFailed, PaymentGone, and no 'on' of the call handles it.", info["message"].asString)
        val hints = request("textDocument/inlayHint", """{$uri,"range":{"start":{"line":0,"character":0},"end":{"line":99,"character":0}}}""").asJsonArray
        assertEquals("may fail: PaymentLookupFailed, PaymentGone", hints.single().asJsonObject["label"].asString.trim())
        assertFalse(request("zenwave/flowExploration", """{$uri}""").asJsonObject["semantics"].asJsonObject.has("unlessRace"), "off by default")
        val viewIds = request("zenwave/eventFlowViews", """{$uri}""").asJsonObject["variants"].asJsonArray.map { it.asJsonObject["id"].asString }
        val walkIds = request("zenwave/flowWalk", """{$uri}""").asJsonObject["variants"].asJsonArray.map { it.asJsonObject["variantId"].asString }
        assertEquals(viewIds.size, viewIds.toSet().size)
        assertTrue(walkIds.all { it in viewIds }, "walk $walkIds, views $viewIds")
    }

    @Test
    fun flowWalkAnswersTheVariantsAndEndLinesOfAFlowAndValidatesItsParams() {
        val (_, _, zflUri) = shopOnDisk("flow-walk")
        val text = SHOP_FLOW.replace("Payment: CAPTURED", "Payment: AUTHORIZED")
        initialize()
        open(zflUri, "zfl", text)
        val uri = """"textDocument":{"uri":"$zflUri"}"""

        val walk = request("zenwave/flowWalk", """{$uri}""").asJsonObject
        assertEquals("OrderFlow", walk["flow"].asString)
        val variants = walk["variants"].asJsonArray.map { it.asJsonObject }
        val failing = variants.single { it["failing"].asBoolean }
        assertFalse(failing["boundReached"].asBoolean)
        assertEquals("end-state-not-expected", failing["findings"].asJsonArray[0].asJsonObject["check"].asString)
        val ids = request("zenwave/eventFlowViews", """{$uri}""").asJsonObject["variants"].asJsonArray.map { it.asJsonObject["id"].asString }
        assertEquals(ids.sorted(), variants.map { it["variantId"].asString }.sorted())
        val endLine = walk["endLines"].asJsonArray.single().asJsonObject
        assertEquals(text.lines().indexOfFirst { "completed: PaymentCaptured" in it } + 1, endLine["line"].asInt)
        assertEquals("completed", endLine["outcome"].asString)
        val payment = endLine["members"].asJsonArray.map { it.asJsonObject }.single { it["member"].asString == "Payment" }
        assertFalse(payment["reachesExpected"].asBoolean)
        assertEquals(listOf(failing["variantId"].asString), payment["failingVariants"].asJsonArray.map { it.asString })
        assertEquals(listOf("CAPTURED"), payment["atRest"].asJsonArray.map { it.asString })

        fun invalid(params: String, message: String) {
            val error = errorOf("zenwave/flowWalk", params)
            assertEquals(-32602, error["code"].asInt, params)
            assertEquals(message, error["message"].asString, params)
        }
        invalid("""{$uri,"flow":"Other"}""", "unknown flow 'Other', the document has OrderFlow")
        invalid("""{$uri,"flow":7}""", "flow must be a string")
        invalid("""{}""", "textDocument.uri is required")
        val (code, data) = requestError("zenwave/flowWalk", """{"textDocument":{"uri":"file:///workspace/nope.zfl"}}""")
        assertEquals(-32803, code)
        assertEquals("documentNotFound", data!!.asJsonObject["kind"].asString)
    }

    /** EM-R12, in folders with spaces and accents, addressed as VS Code does. The same test is in node-ipc.test.mjs. */
    @Test
    fun anEventModelInMarkdownIsCheckedAgainWhenItOrAZdlChangesAndItsDiagnosticsGoWithItsFences() {
        val root = java.nio.file.Files.createTempDirectory("event models espa\u00f1ol")
        fun uri(path: java.nio.file.Path) = path.toUri().toASCIIString().replace(Regex("^file:///([A-Za-z]):/")) { "file:///${it.groupValues[1].lowercase()}%3A/" }.trimEnd('/')
        val workspace = java.nio.file.Files.createDirectories(root.resolve("my shop"))
        val zdl = java.nio.file.Files.createDirectories(workspace.resolve("my models")).resolve("shop.zdl")
        java.nio.file.Files.writeString(zdl, EVENT_MODEL_ZDL)
        request("initialize", """{"processId":null,"rootUri":null,"workspaceFolders":[{"uri":"${uri(workspace)}","name":"shop"}],"capabilities":{}}""")
        fun change(uri: String, version: Int, text: String) = notify("textDocument/didChange", JsonObject().apply {
            add("textDocument", JsonObject().apply { addProperty("uri", uri); addProperty("version", version) })
            add("contentChanges", JsonArray().apply { add(JsonObject().apply { addProperty("text", text) }) })
        }.toString())
        fun errors(list: List<JsonObject>) = list.filter { it["severity"].asInt == 1 }.map { "${it["source"].asString} ${it["code"].asString} ${it["range"].asJsonObject["start"].asJsonObject["line"].asInt}" }
        val model = uri(workspace.resolve("order a piece.md"))
        val line = EVENT_MODEL.lines().indexOf("tf 02 cmd Shop.placeOrders")

        open(model, "markdown", EVENT_MODEL)
        awaitDiagnostics(model) { errors(it) == listOf("zenwave em.command-missing $line") }

        open(uri(zdl), "zdl", EVENT_MODEL_ZDL)
        change(uri(zdl), 2, EVENT_MODEL_ZDL.replace("placeOrder(", "placeOrders("))
        awaitDiagnostics(model) { errors(it) == listOf("zenwave em.command-missing ${EVENT_MODEL.lines().indexOf("tf 02 cmd Shop.placeOrder")}") }
        notify("textDocument/didClose", """{"textDocument":{"uri":"${uri(zdl)}"}}""")
        awaitDiagnostics(model) { errors(it) == listOf("zenwave em.command-missing $line") }
        java.nio.file.Files.writeString(zdl, EVENT_MODEL_ZDL.replace("urn:acme:shop", "urn:acme:other"))
        notify("workspace/didChangeWatchedFiles", """{"changes":[{"uri":"${uri(zdl)}","type":2}]}""")
        awaitDiagnostics(model) { list -> errors(list).any { "em.module-missing" in it } }

        assertTrue(request("textDocument/hover", """{"textDocument":{"uri":"$model"},"position":{"line":$line,"character":14}}""").isJsonNull)
        assertEquals(0, request("textDocument/documentSymbol", """{"textDocument":{"uri":"$model"}}""").asJsonArray.size())
        change(model, 2, "# Order\n")
        awaitDiagnostics(model) { it.isEmpty() }

        // Outside the workspace: the files are those of its own folder.
        java.nio.file.Files.writeString(root.resolve("shop.zdl"), EVENT_MODEL_ZDL)
        val outside = uri(root.resolve("outside.md"))
        open(outside, "markdown", EVENT_MODEL)
        awaitDiagnostics(outside) { errors(it) == listOf("zenwave em.command-missing $line") }
        root.toFile().deleteRecursively()
    }

    /** NAV-R17. The same test is in node-ipc.test.mjs. */
    @Test
    fun aZdlThatGoesToAnotherScreenThanAnEventModelSaysSoWithItsQuickFix() {
        val root = java.nio.file.Files.createTempDirectory("conflicts espa\u00f1ol")
        fun uri(path: java.nio.file.Path) = path.toUri().toASCIIString().replace(Regex("^file:///([A-Za-z]):/")) { "file:///${it.groupValues[1].lowercase()}%3A/" }.trimEnd('/')
        val text = "config { id \"urn:acme:shop\" }\n@aggregate entity Order { sku String }\n@ui(\"/orders\")\nservice OrderService for (Order) {\n" +
            "    @get listOrders() Order[]\n    @get(\"/{id}\") getOrder(id) Order\n    /** \uD83D\uDE80 */ placeOrder(Order) Order withEvents OrderPlaced\n}\nevent OrderPlaced { sku String }\n"
        fun event(view: String) = "# Order\n\n```mermaid\neventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.placeOrder\ntf 03 evt Shop.OrderPlaced\ntf 04 rmo Shop.$view\ntf 05 ui Customer.After\n```\n"
        val model = java.nio.file.Files.createDirectories(root.resolve("my flows")).resolve("order.md")
        java.nio.file.Files.writeString(model, event("listOrders"))
        val zdl = java.nio.file.Files.writeString(root.resolve("shop.zdl"), text)
        request("initialize", """{"processId":null,"rootUri":null,"workspaceFolders":[{"uri":"${uri(root)}","name":"shop"}],"capabilities":{}}""")
        fun conflicts(list: List<JsonObject>) = list.filter { it["code"]?.asString == "nav.destination-conflict" }

        open(uri(zdl), "zdl", text)
        var conflict: JsonObject? = null
        awaitDiagnostics(uri(zdl)) { list -> conflicts(list).singleOrNull().also { conflict = it } != null }
        val range = conflict!!["range"].asJsonObject
        fun character(at: String) = range[at].asJsonObject["character"].asInt
        assertEquals("placeOrder", text.lines()[range["start"].asJsonObject["line"].asInt].substring(character("start"), character("end")))
        assertEquals("zenwave", conflict!!["source"].asString)
        val related = conflict!!["relatedInformation"].asJsonArray.single().asJsonObject["location"].asJsonObject["uri"].asString
        assertEquals(model, java.nio.file.Path.of(java.net.URI(related)))

        // Solved on disk, and back.
        for ((view, count) in listOf("getOrder" to 0, "listOrders" to 1)) {
            java.nio.file.Files.writeString(model, event(view))
            notify("workspace/didChangeWatchedFiles", """{"changes":[{"uri":"${uri(model)}","type":2}]}""")
            awaitDiagnostics(uri(zdl)) { conflicts(it).size == count }
        }

        fun fixes() = request("textDocument/codeAction", """{"textDocument":{"uri":"${uri(zdl)}"},"range":$range,"context":{"diagnostics":[$conflict]}}""").asJsonArray
        val fix = fixes().single().asJsonObject
        assertEquals("quickfix", fix["kind"].asString)
        val edit = fix["edit"].asJsonObject["changes"].asJsonObject[uri(zdl)].asJsonArray.single().asJsonObject
        notify("textDocument/didChange", """{"textDocument":{"uri":"${uri(zdl)}","version":2},"contentChanges":[{"range":${edit["range"]},"text":${edit["newText"]}}]}""")
        awaitDiagnostics(uri(zdl)) { conflicts(it).isEmpty() }
        assertEquals(0, fixes().size())
        root.toFile().deleteRecursively()
    }

    /** NAV-R13, in folders with spaces, accents and `#`, addressed as VS Code does. The same test is in node-ipc.test.mjs. */
    @Test
    fun theNavigationMapOfAFolderHasItsEventModelsAndTheZdlsOpenOrOnDisk() {
        val root = java.nio.file.Files.createTempDirectory("navigation map espa\u00f1ol")
        fun uri(path: java.nio.file.Path) = path.toUri().toASCIIString().replace(Regex("^file:///([A-Za-z]):/")) { "file:///${it.groupValues[1].lowercase()}%3A/" }.trimEnd('/')
        fun write(path: String, text: String) = root.resolve(path).also { java.nio.file.Files.createDirectories(it.parent); java.nio.file.Files.writeString(it, text) }
        val folder = "dise\u00f1o #1"
        val zdl = write("my models/shop.zdl", EVENT_MODEL_ZDL)
        val model = write("$folder/order a piece.md", EVENT_MODEL)
        val other = write("$folder/\u00e1side.mmd", "eventmodeling\n\ntf 01 ui Clerk.Desk\ntf 02 cmd Shop.placeOrder\n")
        write("$folder/copies/order.md", EVENT_MODEL)
        write("$folder/README.md", "# Nothing\n")
        val readme = write("README.md", "# Nothing\n")
        request("initialize", """{"processId":null,"rootUri":null,"workspaceFolders":[{"uri":"${uri(root)}","name":"shop"}],"capabilities":{}}""")
        fun map() = request("zenwave/navigationMap", """{"textDocument":{"uri":"${uri(model)}"}}""").asJsonObject
        fun JsonObject.list(name: String) = this["graph"].asJsonObject[name].asJsonArray.map { it.asJsonObject }
        fun JsonObject.screens() = list("screens").map { it["id"].asString }
        fun path(uri: String) = java.nio.file.Path.of(java.net.URI(uri))

        val answer = map()
        assertEquals(setOf("graph", "mermaid", "problems"), answer.keySet())
        assertEquals(0, answer["problems"].asJsonArray.size(), answer["problems"].toString())
        assertEquals(listOf("Customer.Form", "Clerk.Desk"), answer.screens())
        assertEquals(listOf(model, other), answer.list("files").map { path(it["file"].asString) })
        val place = answer.list("actions").first { it["name"].asString == "placeOrder" }["zdl"].asJsonObject
        assertEquals(zdl, path(place["file"].asString))
        assertTrue(EVENT_MODEL_ZDL.lines()[place["line"].asInt - 1].trim().startsWith("placeOrder("))
        assertTrue(answer.list("actions").first { it["name"].asString == "placeOrders" }["zdl"]?.isJsonNull == true, "a null is there")
        assertTrue(answer["mermaid"].asString.startsWith("flowchart LR\n"))

        open(uri(zdl), "zdl", EVENT_MODEL_ZDL.replace("placeOrder(", "placeOrders("))
        open(uri(model), "markdown", EVENT_MODEL.replace("Customer.Form", "Customer.Basket"))
        val edited = map()
        assertEquals(listOf("Customer.Basket", "Clerk.Desk"), edited.screens())
        assertEquals(listOf("placeOrders"), edited.list("actions").filter { it["isInZdl"].asBoolean }.map { it["name"].asString })

        for ((file, kind) in listOf(readme to "unsupportedDocument", zdl to "unsupportedDocument", root.resolve("gone.mmd") to "documentNotFound")) {
            val (code, data) = requestError("zenwave/navigationMap", """{"textDocument":{"uri":"${uri(file)}"}}""")
            assertEquals(-32803, code)
            assertEquals(kind, data!!.asJsonObject["kind"].asString)
        }
        val invalid = errorOf("zenwave/navigationMap", """{"textDocument":{"uri":"${uri(model)}"},"candidates":"a.md"}""")
        assertEquals(-32602, invalid["code"].asInt)
        assertEquals("candidates must be an array of strings", invalid["message"].asString)
        root.toFile().deleteRecursively()
    }

    /** DOS-R23, DOS-R24, on a copy of Arcadia whose folders have spaces and accents. The same test is in node-ipc.test.mjs. */
    @Test
    fun aDossierIsFoundReadAndAnsweredFromTheFilesOnDisk() {
        val root = java.nio.file.Files.createTempDirectory("dossier espa\u00f1ol")
        java.io.File("../lsp-js/npm/test/fixtures/arcadia-dossier").copyRecursively(root.toFile())
        val architecture = root.resolve("arcadia-editions-architecture")
        // As VS Code writes it: `file:///c%3A/...`, percent-encoded.
        fun uri(path: java.nio.file.Path) = path.toUri().toASCIIString().replace(Regex("^file:///([A-Za-z]):/")) { "file:///${it.groupValues[1].lowercase()}%3A/" }.trimEnd('/')
        request("initialize", """{"processId":null,"rootUri":null,"workspaceFolders":[{"uri":"${uri(architecture)}","name":"architecture"}],"capabilities":{}}""")
        val file = architecture.resolve("arcadia.dossier.json")
        val dossier = """"textDocument":{"uri":"${uri(file)}"}"""

        val answer = request("zenwave/dossier", """{$dossier,"selection":{"preset":"architects"},"date":"2026-12-24"}""").asJsonObject
        val api = "../arcadia-editions-modulith-api"
        assertEquals(
            listOf("use-cases/place-an-order.md", "use-cases/put-a-product-on-sale.md", "business-flows/place-order-flow.zfl") +
                listOf("orders-checkout", "catalog-inventory", "payments-processing", "fulfillment-shipping", "notifications-consumer", "catalog-products").map { "$api/$it-domain-model.zdl" },
            answer["sources"].asJsonArray.map { it.asJsonObject["path"].asString },
        )
        answer["sources"].asJsonArray.forEach { assertTrue(java.nio.file.Files.exists(java.nio.file.Path.of(java.net.URI(it.asJsonObject["uri"].asString))), it.toString()) }
        // The use cases of the fixture do not reach every command (spec:flows/dossier#dos-r27).
        fun problemsOf(of: com.google.gson.JsonObject) = of["outline"].asJsonObject["problems"].asJsonArray.filter { it.asJsonObject["kind"].asString != "UNREACHED" }.map { it.toString() }
        assertEquals(emptyList<String>(), problemsOf(answer))
        assertTrue("startOrderCheckout" in answer["document"].asJsonObject["content"].asString)

        val checked = request("zenwave/dossier", """{$dossier,"document":false,"action":{"check":{"id":"use-cases/place-an-order.md","checked":false}}}""").asJsonObject
        assertFalse(checked.has("document"))
        assertTrue(checked["selection"].asJsonObject.has("items"))

        // What changed since another version, that the client read.
        val zdl = "$api/orders-checkout-domain-model.zdl"
        fun since(change: (String) -> String) = com.google.gson.JsonObject().apply {
            addProperty("label", "v1.0")
            add("files", com.google.gson.JsonArray().apply {
                answer["sources"].asJsonArray.map { it.asJsonObject }.forEach { source ->
                    val text = java.nio.file.Files.readString(java.nio.file.Path.of(java.net.URI(source["uri"].asString)))
                    add(com.google.gson.JsonObject().apply { add("path", source["path"]); addProperty("text", if (source["path"].asString == zdl) change(text) else text) })
                }
            })
        }
        fun compared(change: (String) -> String) =
            request("zenwave/dossier", """{$dossier,"selection":{"preset":"architects"},"since":${since(change)}}""").asJsonObject["document"].asJsonObject["content"].asString
        assertTrue(Regex("## Changes since `v1\\.0`\\s+No changes in the use cases") in compared { it })
        assertTrue("- Removed: `beginOrderCheckout`" in compared { it.replace("startOrderCheckout(", "beginOrderCheckout(") })
        assertEquals("since.files must be an array", errorOf("zenwave/dossier", """{$dossier,"since":{"label":"v1.0"}}""")["message"].asString)

        java.nio.file.Files.writeString(file, "{ not json")
        val (code, data) = requestError("zenwave/dossier", "{$dossier}")
        assertEquals(-32803, code)
        assertEquals("documentUnreadable", data!!.asJsonObject["kind"].asString)
        val invalid = errorOf("zenwave/dossier", """{$dossier,"selection":{"version":2}}""")
        assertEquals(-32602, invalid["code"].asInt)
        assertTrue("version 2" in invalid["message"].asString, invalid.toString())
        assertEquals("textDocument.uri is required", errorOf("zenwave/dossier", "{}")["message"].asString)
        assertEquals(-32602, errorOf("zenwave/dossier", """{$dossier,"selection":${"{\"items\":[".repeat(200)}${"]}".repeat(200)}}""")["code"].asInt)

        // A folder with `#` in its name, a link to a folder above and a link with another case.
        val windows = java.io.File.separatorChar == '\\'
        val odd = architecture.resolve("c#")
        fun write(path: String, text: String) = odd.resolve(path).let { java.nio.file.Files.createDirectories(it.parent); java.nio.file.Files.writeString(it, text) }
        fun zfl(name: String, zdl: String) = """
            systems { @zdl("$zdl") Shop { service OrderService for (Order) { commands: createOrder } } }
            flow $name {
                @actor(C) start Buy { code String }
                when Buy do createOrder { service Shop.OrderService emits OrderCreated }
                end { completed: OrderCreated }
            }
        """.trimIndent()
        write("flows/buy#1.zfl", zfl("BuyFlow", "../models/orders.zdl"))
        write("flows/other.zfl", zfl("OtherFlow", if (windows) "../Models/ORDERS.zdl" else "../models/orders.zdl"))
        write("models/orders.zdl", "@aggregate entity Order { code String }\nservice OrderService for (Order) { createOrder(Order) Order withEvents OrderCreated }\nevent OrderCreated { code String }\n")
        write("a.dossier.json", "\uFEFF{\"preset\":\"architects\"}")
        val loop = odd.resolve("loop")
        if (windows) assertEquals(0, ProcessBuilder("cmd", "/c", "mklink", "/J", loop.toString(), odd.toString()).redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor())
        else java.nio.file.Files.createSymbolicLink(loop, odd)
        try {
            val saved = request("zenwave/dossier", """{"textDocument":{"uri":"${uri(odd.resolve("a.dossier.json"))}"},"document":false}""").asJsonObject
            assertEquals("architects", saved["selection"].asJsonObject["preset"].asString)
            assertEquals(listOf("flows/buy#1.zfl", "flows/other.zfl", "models/orders.zdl"), saved["sources"].asJsonArray.map { it.asJsonObject["path"].asString }.filterNot { it.startsWith("..") })
            assertEquals(emptyList<String>(), problemsOf(saved))
        } finally {
            java.nio.file.Files.delete(loop)
        }
        root.toFile().deleteRecursively()
    }

    @Test
    fun definitionToAnApiDocumentWithNoRangeReachesTheClientAtTheStartOfTheFile() {
        initialize()
        val uri = "file:///workspace/models/orders.zdl"
        val text = """
            apis {
                openapi(provider) default {
                    uri "apis/openapi.yml"
                }
                asyncapi(provider) OrdersAsyncAPI {
                    uri "apis/asyncapi.yml"
                }
            }

            entity Order {
                id String required
            }

            input OrderIn {
                name String
            }

            @rest("/customer")
            service CustomerService for (Order) {
                @get("/{id}")
                @asyncapi({api: OrdersAsyncAPI, channel: "OrderCreatedChannel"})
                getCustomer(OrderIn) Order?
            }
""".trimIndent()
        open(uri, "zdl", text)
        val line = text.lines().indexOfFirst { it.contains("@get") }

        val locations = request("textDocument/definition", """{"textDocument":{"uri":"$uri"},"position":{"line":$line,"character":6}}""").asJsonArray

        assertEquals(1, locations.size(), locations.toString())
        val location = locations.first().asJsonObject
        assertEquals("file:///workspace/models/apis/openapi.yml", location["uri"].asString)
        assertEquals("""{"start":{"line":0,"character":0},"end":{"line":0,"character":0}}""", location["range"].toString())
    }

    /** NAV-R22, ZFL-R11: hover on an annotated rule shows its annotations and javadoc through the wire. */
    @Test
    fun hoverOnAnAnnotatedRuleShowsAnnotationsAndJavadoc() {
        initialize()
        val uri = "file:///workspace/models/rules.zdl"
        val text = """
            rules (Order) {
                /** Seats first */
                @invariant @rule(severity: high)
                noBookingWithoutSeats "no booking without seats"
            }
            entity Order { name String }
        """.trimIndent()
        open(uri, "zdl", text)
        val line = text.lines().indexOfFirst { it.contains("noBookingWithoutSeats") }

        val hover = request("textDocument/hover", """{"textDocument":{"uri":"$uri"},"position":{"line":$line,"character":6}}""").asJsonObject
        val value = hover["contents"].asJsonObject["value"].asString

        assertTrue("`@invariant` `@rule(severity: high)`" in value, value)
        assertTrue("Seats first" in value && "no booking without seats" in value, value)
    }

    @Test
    fun definitionOfAsyncApiAnnotationLandsOnTheChannelOfTheOpenDocument() {
        initialize()
        val uri = "file:///workspace/models/orders.zdl"
        val text = """
            apis {
                openapi(provider) default {
                    uri "apis/openapi.yml"
                }
                asyncapi(provider) OrdersAsyncAPI {
                    uri "apis/asyncapi.yml"
                }
            }

            entity Order {
                id String required
            }

            input OrderIn {
                name String
            }

            @rest("/customer")
            service CustomerService for (Order) {
                @get("/{id}")
                @asyncapi({api: OrdersAsyncAPI, channel: "OrderCreatedChannel"})
                getCustomer(OrderIn) Order?
            }
""".trimIndent()
        open("file:///workspace/models/apis/asyncapi.yml", "yaml", """
            asyncapi: 3.0.0
            info:
              title: Orders
              version: 1.0.0
            channels:
              OrderCreatedChannel:
                address: orders.created
""".trimIndent())
        open(uri, "zdl", text)
        val line = text.lines().indexOfFirst { it.contains("channel:") }
        val col = text.lines()[line].indexOf("channel:") + 3

        val locations = request("textDocument/definition", """{"textDocument":{"uri":"$uri"},"position":{"line":$line,"character":$col}}""").asJsonArray

        val location = locations.single().asJsonObject
        assertEquals("file:///workspace/models/apis/asyncapi.yml", location["uri"].asString)
        assertEquals(6, location["range"].asJsonObject["start"].asJsonObject["line"].asInt)
    }

    @Test
    fun hierarchyNodesSerialiseRecursivelyOverTheWire() {
        initialize()
        open(CHECKOUT_URI, "zfl", CHECKOUT_ZFL)

        val hierarchy = request("zenwave/hierarchy", """{"uri":"$CHECKOUT_URI"}""").asJsonArray

        assertTrue(hierarchy.size() > 0)
        val depth = hierarchy.maxOf { hierarchyDepth(it.asJsonObject) }
        assertTrue(depth >= 4, "systems > system > service > command, got $depth: $hierarchy")
        val system = hierarchy.flatMap { it.asJsonObject["children"].asJsonArray }.map { it.asJsonObject }.first { it["kind"].asString == "system" }
        assertEquals("Orders", system["label"].asString)
        val related = system["relatedResources"].asJsonArray.first().asJsonObject
        assertEquals("declares-domain", related["relationType"].asString)
        assertFalse(related.has("range"), "a null range is omitted, as lsp-js omits it")

        val forward = request("zenwave/forwardReferences", """{"uri":"$CHECKOUT_URI","semanticId":"${system["id"].asString}"}""").asJsonArray
        assertEquals("declares-domain", forward.first().asJsonObject["relationType"].asString)
        assertTrue(request("zenwave/reverseReferences", """{"uri":"$CHECKOUT_URI","semanticId":"${system["id"].asString}"}""").isJsonArray)
        val organized = request("zenwave/organizeZflServices", """{"uri":"$CHECKOUT_URI"}""")
        assertTrue(organized.isJsonNull || organized.asJsonPrimitive.isString)

        val symbols = request("textDocument/documentSymbol", """{"textDocument":{"uri":"$CHECKOUT_URI"}}""").asJsonArray
        assertTrue(symbols.toString().contains("\"name\":\"OrderService\""), symbols.toString())
    }

    @Test
    fun manifestResourceHierarchyFieldsArePresentOnlyWhenDeclared() {
        initialize()
        val uri = "file:///workspace/resources.yml"
        open(uri, "yaml", RESOURCE_MANIFEST)

        val nodes = request("zenwave/hierarchy", resourceParams(uri)).asJsonArray.flatMap { flatten(it.asJsonObject) }
        val artifact = nodes.single { it["label"].asString == "api.yml" }
        assertEquals("artifact", artifact["kind"].asString)
        assertEquals("openapi", artifact["uiHints"].asJsonObject["type"].asString)
        assertEquals("2.0.0", artifact["version"].asString)
        assertEquals("zenwave:/orders/2.0.0/api.yml", artifact["address"].asString)
        assertFalse(artifact.has("disabledReason"), artifact.toString())

        val folder = nodes.single { it["label"].asString == "apis/*.yml" }
        assertEquals("2.1.0", folder["version"].asString)
        assertFalse(folder.has("address"), folder.toString())
        assertEquals("pending (phase 2)", folder["disabledReason"].asString)

        val document = nodes.single { it["label"].asString == "readme" }
        assertEquals("doc", document["kind"].asString)
        assertEquals("readme", document["uiHints"].asJsonObject["key"].asString)
        assertFalse(document.has("version"), document.toString())
        assertEquals("zenwave:/orders/-/README.md", document["address"].asString)
        assertFalse(document.has("disabledReason"), document.toString())
    }

    @Test
    fun organizeZflServicesAcceptsFullAndAdditiveModes() {
        initialize()
        val uri = "file:///workspace/organize-mode.zfl"
        open(
            uri,
            "zfl",
            """
            systems {
                Orders {
                    service OrdersService {
                        commands: createOrder, unusedCommand
                    }
                }
            }

            flow CheckoutFlow {
                when CheckoutStarted do createOrder {
                    service Orders/OrdersService/Order
                    emits OrderCreated
                }

                when OrderCancelled do cancelOrder {
                    service Orders/OrdersService
                    emits OrderCancelled
                }
            }
            """.trimIndent(),
        )

        val omitted = request("zenwave/organizeZflServices", """{"uri":"$uri"}""").asString
        val full = request("zenwave/organizeZflServices", """{"uri":"$uri","mode":"full"}""").asString
        val additive = request("zenwave/organizeZflServices", """{"uri":"$uri","mode":"additive"}""").asString

        assertEquals(full, omitted)
        assertTrue(omitted.contains("cancelOrder"), omitted)
        assertFalse(omitted.contains("unusedCommand"), omitted)
        assertTrue(additive.contains("unusedCommand"), additive)
        assertTrue(additive.contains("cancelOrder"), additive)
        assertEquals(-32602, requestError("zenwave/organizeZflServices", """{"uri":"$uri","mode":"sideways"}""").first)
    }

    @Test
    fun eventFlowViewsAreLaidOutViewModelsNamingTheirSchema() {
        initialize()
        open(CHECKOUT_URI, "zfl", CHECKOUT_ZFL)

        val views = request("zenwave/eventFlowViews", """{"textDocument":{"uri":"$CHECKOUT_URI"}}""").asJsonObject

        assertEquals(setOf("flowGraph", "serviceGraph", "variants", "variantTree"), views.keySet())
        assertEquals(listOf("sequence:completed:0", "sequence:rejected:1"), views["variants"].asJsonArray.map { it.asJsonObject["id"].asString })
        val flowGraph = views["flowGraph"].asJsonObject
        assertEquals("zfl.eventflow.view@1", flowGraph["schema"].asString)
        assertEquals("zfl.services.view@1", views["serviceGraph"].asJsonObject["schema"].asString)
        val nodes = flowGraph["nodes"].asJsonArray.map { it.asJsonObject }
        assertTrue(nodes.isNotEmpty())
        nodes.forEach { node ->
            assertTrue(node["position"].asJsonObject["x"].asJsonPrimitive.isNumber, node.toString())
            assertTrue(node["dimensions"].asJsonObject["width"].asJsonPrimitive.isNumber, node.toString())
            assertTrue(node["sourceRef"].asJsonObject["line"].asInt > 0, node.toString())
        }
        assertTrue(flowGraph["edges"].asJsonArray.size() > 0)
        assertFalse(views.toString().contains("null"), "null properties are omitted")
    }

    @Test
    fun eventFlowViewsAcceptsAVariantAndRejectsInvalidVariants() {
        initialize()
        open(CHECKOUT_URI, "zfl", CHECKOUT_ZFL)

        val full = request("zenwave/eventFlowViews", """{"textDocument":{"uri":"$CHECKOUT_URI"}}""").asJsonObject
        val variant = request("zenwave/eventFlowViews", """{"textDocument":{"uri":"$CHECKOUT_URI"},"variant":"sequence:completed:0"}""").asJsonObject
        assertTrue(variant["flowGraph"].asJsonObject["nodes"].asJsonArray.size() < full["flowGraph"].asJsonObject["nodes"].asJsonArray.size())
        assertEquals(full["serviceGraph"], variant["serviceGraph"])
        val unknown = errorOf("zenwave/eventFlowViews", """{"textDocument":{"uri":"$CHECKOUT_URI"},"variant":"sequence:missing:0"}""")
        assertEquals(-32602, unknown["code"].asInt)
        assertEquals("unknown variant: sequence:missing:0", unknown["message"].asString)
        val nonString = errorOf("zenwave/eventFlowViews", """{"textDocument":{"uri":"$CHECKOUT_URI"},"variant":42}""")
        assertEquals(-32602, nonString["code"].asInt)
        assertEquals("variant must be a string", nonString["message"].asString)
    }

    @Test
    fun eventFlowViewsAppliesSavedPositionsAndReportsWhyNot() {
        initialize()
        open(CHECKOUT_URI, "zfl", CHECKOUT_ZFL)
        val params = """{"textDocument":{"uri":"$CHECKOUT_URI"}"""

        val full = request("zenwave/eventFlowViews", "$params}").asJsonObject
        assertFalse(full.has("savedPositions"))
        val ids = full["flowGraph"].asJsonObject["nodes"].asJsonArray.map { it.asJsonObject["id"].asString }
        val all = ids.joinToString(",") { """"$it":{"x":7,"y":9}""" }

        val applied = request("zenwave/eventFlowViews", "$params,\"positions\":{$all}}").asJsonObject
        assertEquals(true, applied["savedPositions"].asJsonObject["applied"].asBoolean)
        assertTrue(applied["flowGraph"].asJsonObject["nodes"].asJsonArray.all { it.asJsonObject["position"].asJsonObject["x"].asDouble == 7.0 })

        val partial = ids.drop(1).joinToString(",") { """"$it":{"x":7,"y":9}""" }
        val missing = request("zenwave/eventFlowViews", "$params,\"positions\":{$partial}}").asJsonObject["savedPositions"].asJsonObject
        assertEquals(false, missing["applied"].asBoolean)
        assertEquals("missing-nodes", missing["reason"].asString)
        assertEquals(listOf(ids.first()), missing["missing"].asJsonArray.map { it.asString })

        val bad = ids.joinToString(",") { """"$it":{"x":"7","y":9}""" }
        val invalid = request("zenwave/eventFlowViews", "$params,\"positions\":{$bad}}").asJsonObject["savedPositions"].asJsonObject
        assertEquals("invalid", invalid["reason"].asString)

        val nonObject = errorOf("zenwave/eventFlowViews", "$params,\"positions\":[1]}")
        assertEquals(-32602, nonObject["code"].asInt)
        assertEquals("positions must be an object", nonObject["message"].asString)
    }

    @Test
    fun eventFlowViewsDrawsInLanesAndIgnoresSavedPositionsWithThem() {
        initialize()
        open(CHECKOUT_URI, "zfl", LANES_ZFL)
        val params = """{"textDocument":{"uri":"$CHECKOUT_URI"}"""

        val plain = request("zenwave/eventFlowViews", "$params}").asJsonObject
        assertFalse(plain.has("lanes"))
        assertFalse(plain["flowGraph"].asJsonObject.has("lanes"))
        val none = request("zenwave/eventFlowViews", "$params,\"lanes\":\"none\"}").asJsonObject
        assertEquals("none", none["lanes"].asString)
        none.remove("lanes")
        assertEquals(plain, none)

        val systems = request("zenwave/eventFlowViews", "$params,\"lanes\":\"systems\"}").asJsonObject
        assertEquals("systems", systems["lanes"].asString)
        val bands = systems["flowGraph"].asJsonObject["lanes"].asJsonArray
        assertTrue(bands.size() >= 2)
        assertTrue(bands.all { it.asJsonObject["kind"].asString == "system" })
        assertTrue(systems["flowGraph"].asJsonObject["nodes"].asJsonArray.all { it.asJsonObject.has("lane") })
        val services = request("zenwave/eventFlowViews", "$params,\"lanes\":\"services\"}").asJsonObject
        assertTrue(services["flowGraph"].asJsonObject["lanes"].asJsonArray.all { it.asJsonObject["kind"].asString == "service" })

        val variant = request("zenwave/eventFlowViews", "$params,\"variant\":\"sequence:completed:0\",\"lanes\":\"services\"}").asJsonObject
        assertTrue(variant["flowGraph"].asJsonObject["lanes"].asJsonArray.size() > 0)
        assertEquals("services", variant["lanes"].asString)

        val ids = systems["flowGraph"].asJsonObject["nodes"].asJsonArray.map { it.asJsonObject["id"].asString }
        val all = ids.joinToString(",") { """"$it":{"x":7,"y":9}""" }
        val withPositions = request("zenwave/eventFlowViews", "$params,\"lanes\":\"systems\",\"positions\":{$all}}").asJsonObject
        assertEquals(systems["flowGraph"], withPositions["flowGraph"])
        val saved = withPositions["savedPositions"].asJsonObject
        assertEquals(false, saved["applied"].asBoolean)
        assertEquals("lanes", saved["reason"].asString)
        assertEquals(0, saved["missing"].asJsonArray.size())

        val unknown = errorOf("zenwave/eventFlowViews", "$params,\"lanes\":\"teams\"}")
        assertEquals(-32602, unknown["code"].asInt)
        assertEquals("unknown lanes: teams", unknown["message"].asString)
        val nonString = errorOf("zenwave/eventFlowViews", "$params,\"lanes\":3}")
        assertEquals(-32602, nonString["code"].asInt)
        assertEquals("lanes must be a string", nonString["message"].asString)
    }

    @Test
    fun previewReturnsOrderedRepresentationsForZflAndZdl() {
        initialize()
        open(CHECKOUT_URI, "zfl", CHECKOUT_ZFL)
        open(ORDERS_URI, "zdl", ORDERS_ZDL)

        val zfl = request("zenwave/preview", """{"textDocument":{"uri":"$CHECKOUT_URI"}}""").asJsonObject
        val representations = zfl["representations"].asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("flowchart", "sequence:completed:0", "sequence:rejected:1"), representations.map { it["id"].asString })
        assertEquals("sequence:completed:0", zfl["defaultRepresentationId"].asString)
        representations.forEach { representation ->
            val sequence = representation["id"].asString != "flowchart"
            assertEquals(if (sequence) setOf("id", "title", "format", "content", "outcome") else setOf("id", "title", "format", "content"), representation.keySet())
            assertEquals("MERMAID", representation["format"].asString)
        }
        assertEquals(false, zfl.has("sequenceTree"))
        assertEquals("Flowchart", representations.first()["title"].asString)

        val separate = request("zenwave/preview", """{"textDocument":{"uri":"$CHECKOUT_URI"},"sequenceRenderMode":"SEPARATE_VARIANTS"}""")
        assertEquals("flowchart", separate.asJsonObject["representations"].asJsonArray.first().asJsonObject["id"].asString)
        assertEquals(false, separate.asJsonObject.has("sequenceTree"))

        val tree = request("zenwave/preview", """{"textDocument":{"uri":"$CHECKOUT_URI"},"sequenceRenderMode":"SEPARATE_VARIANTS","sequenceTree":true}""").asJsonObject
        assertEquals(listOf("completed", "rejected"), tree["sequenceTree"].asJsonArray.map { it.asJsonObject["outcome"].asString })
        assertEquals("sequence:completed:0", tree["sequenceTree"].asJsonArray.first().asJsonObject["nodes"].asJsonArray.first().asJsonObject["id"].asString)
        val one = request("zenwave/preview", """{"textDocument":{"uri":"$CHECKOUT_URI"},"sequenceRenderMode":"SEPARATE_VARIANTS","representationId":"sequence:rejected:1"}""").asJsonObject
        assertEquals(listOf("sequence:rejected:1"), one["representations"].asJsonArray.map { it.asJsonObject["id"].asString })
        assertEquals(-32602, requestError("zenwave/preview", """{"textDocument":{"uri":"$CHECKOUT_URI"},"sequenceTree":"yes"}""").first)
        assertEquals(-32602, requestError("zenwave/preview", """{"textDocument":{"uri":"$CHECKOUT_URI"},"representationId":3}""").first)
        assertEquals(-32602, requestError("zenwave/preview", """{"textDocument":{"uri":"$CHECKOUT_URI"},"representationId":"nope"}""").first)

        val zdl = request("zenwave/preview", """{"textDocument":{"uri":"$ORDERS_URI"}}""").asJsonObject
        val domain = zdl["representations"].asJsonArray.single().asJsonObject
        assertEquals("domain", domain["id"].asString)
        assertEquals("Domain model", domain["title"].asString)
        assertEquals("MARKDOWN", domain["format"].asString)
        assertTrue(domain["content"].asString.contains("Customer"))
        assertEquals("domain", zdl["defaultRepresentationId"].asString)

        val diagrams = request("zenwave/preview", """{"textDocument":{"uri":"$ORDERS_URI"},"mode":"diagrams"}""").asJsonObject
        val otherEntities = diagrams["representations"].asJsonArray.single().asJsonObject
        assertEquals("other-entities", otherEntities["id"].asString)
        assertEquals("Unused entities and enums", otherEntities["group"].asString)
    }

    @Test
    fun previewNeverServesModelControlledAnnotationTextAsImageOrScript() {
        initialize()
        fun zdlWith(api: String) = listOf(
            "entity Order { name String }",
            "aggregate OrderAggregate(Order) {}",
            "service Orders for (OrderAggregate) {",
            "    @asyncapi(api: \"$api\", channel: \"c\")",
            "    create(Order) Order",
            "}",
            "",
        ).joinToString("\n")
        fun previewOf(uri: String, api: String): String {
            open(uri, "zdl", zdlWith(api))
            val representation = request("zenwave/preview", """{"textDocument":{"uri":"$uri"}}""").asJsonObject["representations"].asJsonArray.first().asJsonObject
            assertEquals("MARKDOWN", representation["format"].asString)
            return representation["content"].asString
        }

        val image = previewOf("file:///workspace/hostile-image.zdl", "![x](https://example.invalid/preview-probe.png)")
        assertFalse(image.contains("![x](https://example.invalid"), image)
        val script = previewOf("file:///workspace/hostile-script.zdl", "<script>alert(1)</script>")
        assertFalse(script.contains("<script"), script)
    }

    private fun catalogueJson(summary: String?, extra: String = "") =
        """{"source":"Test SDK","version":"9.9",$extra"plugins":[""" +
            (summary?.let { """{"name":"ZDLToOpenAPIPlugin","configClassName":"x.ZDLToOpenAPIPlugin","summary":"$it"}""" } ?: "") + "]}"

    private fun zwPage(): String {
        val preview = request("zenwave/preview", """{"textDocument":{"uri":"$SCRIPTS_ZW_URI"}}""").asJsonObject
        return preview["representations"].asJsonArray.single().asJsonObject["content"].asString
    }

    @Test
    fun initializeAdvertisesThePluginCatalogueNotification() {
        val result = initialize()

        val experimental = result["capabilities"].asJsonObject["experimental"].asJsonObject
        assertEquals(listOf("zenwave/pluginCatalogue"), experimental["customNotifications"].asJsonArray.map { it.asString })
        val annotated = ZenwaveCustomRequests::class.java.methods.mapNotNull { it.getAnnotation(org.eclipse.lsp4j.jsonrpc.services.JsonNotification::class.java)?.value }
        assertEquals(annotated, listOf("zenwave/pluginCatalogue"))
    }

    @Test
    fun zwPreviewIsDescribedByTheServersOwnCatalogue() {
        initialize()
        open(SCRIPTS_ZW_URI, "zw", SCRIPTS_ZW)

        val page = zwPage()

        assertTrue(page.contains("### ZDLToOpenAPIPlugin"), page)
        assertTrue(page.contains("Generates a draft OpenAPI"), page)
        assertTrue(page.contains("### TeamOwnPlugin"), page)
    }

    @Test
    fun aCatalogueInInitializationOptionsReplacesTheServersCopy() {
        initialize("""{"pluginCatalogue":${catalogueJson("Summary from the client", """"somethingNew":[1],""")}}""")
        open(SCRIPTS_ZW_URI, "zw", SCRIPTS_ZW)

        val page = zwPage()

        assertTrue(page.contains("Summary from the client"), page)
        assertFalse(page.contains("Generates a draft OpenAPI"), page)
    }

    @Test
    fun aCatalogueNotificationChangesTheNextPreviewAndAMalformedOneKeepsIt() {
        initialize()
        open(SCRIPTS_ZW_URI, "zw", SCRIPTS_ZW)
        assertTrue(zwPage().contains("Generates a draft OpenAPI"))

        notify("zenwave/pluginCatalogue", """{"catalogue":${catalogueJson("First replacement")}}""")
        assertTrue(zwPage().contains("First replacement"))

        notify("zenwave/pluginCatalogue", """{"catalogue":${catalogueJson("Second replacement")}}""")
        val second = zwPage()
        assertTrue(second.contains("Second replacement") && !second.contains("First replacement"), second)

        notify("zenwave/pluginCatalogue", """{"catalogue":{"plugins":"nope"}}""")
        notify("zenwave/pluginCatalogue", """{"catalogue":"text"}""")
        notify("zenwave/pluginCatalogue", """{}""")
        assertTrue(zwPage().contains("Second replacement"), "a malformed catalogue keeps the previous one")
        val logged = generateSequence { client.notifications.poll(5, TimeUnit.SECONDS) }
            .firstOrNull { it["method"].asString == "window/logMessage" }
        assertNotNull(logged, "the ignored catalogue is logged")
        assertEquals(2, logged["params"].asJsonObject["type"].asInt, "a warning")
    }

    @Test
    fun aPluginMissingFromTheReplacementShowsWithoutADescription() {
        initialize("""{"pluginCatalogue":${catalogueJson(null)}}""")
        open(SCRIPTS_ZW_URI, "zw", SCRIPTS_ZW)

        val page = zwPage()

        assertTrue(page.contains("### ZDLToOpenAPIPlugin") && page.contains("targetFile"), page)
        assertFalse(page.contains("Generates a draft OpenAPI"), page)
    }

    @Test
    fun aMalformedCatalogueInInitializationOptionsNeverFailsInitialisation() {
        val result = initialize("""{"pluginCatalogue":"not a catalogue"}""")
        open(SCRIPTS_ZW_URI, "zw", SCRIPTS_ZW)

        assertEquals("zenwave-lsp", result["serverInfo"].asJsonObject["name"].asString)
        assertTrue(zwPage().contains("Generates a draft OpenAPI"), "the server's copy is used")
    }

    @Test
    fun zwDocumentsAreServedAsZdlAndPreviewedAsMarkdown() {
        initialize()
        val broken = open(BROKEN_ZW_URI, "zw", "entity Customer {\n    name String required\n    ) ) )\n}\n")
        assertTrue(broken["diagnostics"].asJsonArray.size() > 0, "ZDL diagnostics reach a .zw document")
        open(ORDERS_ZW_URI, "zw", ORDERS_ZDL)

        val preview = request("zenwave/preview", """{"textDocument":{"uri":"$ORDERS_ZW_URI"}}""").asJsonObject
        val configuration = preview["representations"].asJsonArray.single().asJsonObject
        assertEquals("configuration", configuration["id"].asString)
        assertEquals("Plugin configuration", configuration["title"].asString)
        assertEquals("MARKDOWN", configuration["format"].asString)
        assertEquals("configuration", preview["defaultRepresentationId"].asString)

        val symbols = request("textDocument/documentSymbol", """{"textDocument":{"uri":"$ORDERS_ZW_URI"}}""").asJsonArray
        assertTrue(symbols.toString().contains("CustomerOrder"), symbols.toString())

        val (code, data) = requestError("zenwave/preview", """{"textDocument":{"uri":"$BROKEN_ZW_URI"}}""")
        assertEquals(-32803, code)
        assertEquals("documentUnreadable", data!!.asJsonObject["kind"].asString)

        open(ORDERS_URI, "zdl", ORDERS_ZDL)
        val zdl = request("zenwave/preview", """{"textDocument":{"uri":"$ORDERS_URI"}}""").asJsonObject
        assertEquals("domain", zdl["defaultRepresentationId"].asString)
    }

    @Test
    fun documentsThatCannotAnswerAreErrorsWithAKind() {
        initialize()
        open(BROKEN_ZFL_URI, "zfl", BROKEN_ZFL)
        open(ORDERS_URI, "zdl", ORDERS_ZDL)

        listOf("zenwave/preview", "zenwave/eventFlowViews").forEach { method ->
            val (code, data) = requestError(method, """{"textDocument":{"uri":"$BROKEN_ZFL_URI"}}""")
            assertEquals(-32803, code, method)
            val failure = data!!.asJsonObject
            assertEquals("documentUnreadable", failure["kind"].asString)
            val diagnostic = failure["diagnostics"].asJsonArray.first().asJsonObject
            assertEquals(1, diagnostic["severity"].asInt)
            assertTrue(diagnostic["range"].asJsonObject["start"].asJsonObject["line"].asJsonPrimitive.isNumber)

            val (notFoundCode, notFound) = requestError(method, """{"textDocument":{"uri":"file:///workspace/never-opened.zfl"}}""")
            assertEquals(-32803, notFoundCode)
            assertEquals(JsonParser.parseString("""{"kind":"documentNotFound"}"""), notFound)
        }
        val (unsupportedCode, unsupported) = requestError("zenwave/eventFlowViews", """{"textDocument":{"uri":"$ORDERS_URI"}}""")
        assertEquals(-32803, unsupportedCode)
        assertEquals(JsonParser.parseString("""{"kind":"unsupportedDocument"}"""), unsupported)

        assertEquals(-32602, requestError("zenwave/preview", """{"textDocument":{"uri":"$ORDERS_URI"},"sequenceRenderMode":"SIDEWAYS"}""").first)
        assertEquals(-32602, requestError("zenwave/preview", "{}").first)
        assertEquals(-32601, requestError("zenwave/doesNotExist", """{"uri":"$ORDERS_URI"}""").first)
    }

    @Test
    fun hierarchyIsAnsweredForUnopenedDocumentsAndPointsAtDeclaringDocuments() {
        initialize()
        val workspace = java.nio.file.Files.createTempDirectory("zenwave-wire")
        java.nio.file.Files.createDirectories(workspace.resolve("orders"))
        val zdlPath = workspace.resolve("orders/model.zdl")
        java.nio.file.Files.writeString(zdlPath, MODEL_ZDL)
        val zflPath = workspace.resolve("checkout.zfl")
        java.nio.file.Files.writeString(zflPath, CHECKOUT_ZFL)
        val zdlUri = zdlPath.toUri().toString()
        val zflUri = zflPath.toUri().toString()

        // Neither document is open: the server reads both.
        val hierarchy = request("zenwave/hierarchy", """{"uri":"$zflUri"}""").asJsonArray
        hierarchy.forEach { hierarchyDepth(it.asJsonObject) }
        val nodes = hierarchy.flatMap { flatten(it.asJsonObject) }
        val system = nodes.single { it["kind"].asString == "system" }
        assertEquals(zdlUri, system["sourceUri"].asString)
        val service = nodes.single { it["kind"].asString == "service" && it["label"].asString == "OrderService" }
        assertEquals(zdlUri, service["sourceUri"].asString)
        assertEquals(zflUri, service["relatedResources"].asJsonArray.single().asJsonObject["uri"].asString)
        val command = nodes.single { it["kind"].asString == "command" }
        assertEquals(zdlUri, command["sourceUri"].asString)
        assertEquals("""["command:createOrder"]""", command["viewNodeIds"].toString())

        open(zflUri, "zfl", CHECKOUT_ZFL)
        val views = request("zenwave/eventFlowViews", """{"textDocument":{"uri":"$zflUri"}}""").asJsonObject
        val viewIds = listOf("flowGraph" to "nodes", "serviceGraph" to "nodes", "serviceGraph" to "groups").flatMap { (graph, list) ->
            views[graph].asJsonObject[list].asJsonArray.map { it.asJsonObject["id"].asString }
        }.toSet()
        nodes.flatMap { node -> node["viewNodeIds"].asJsonArray.map { it.asString } }.forEach { assertTrue(it in viewIds, "$it in $viewIds") }

        val zdlHierarchy = request("zenwave/hierarchy", """{"uri":"$zdlUri"}""").asJsonArray
        assertTrue(zdlHierarchy.toString().contains("\"label\":\"createOrder\""), zdlHierarchy.toString())
        val symbols = request("textDocument/documentSymbol", """{"textDocument":{"uri":"$zflUri"}}""").asJsonArray
        assertTrue(symbols.size() > 0)

        val (code, data) = requestError("zenwave/hierarchy", """{"uri":"${workspace.resolve("missing.zdl").toUri()}"}""")
        assertEquals(-32803, code)
        assertEquals(JsonParser.parseString("""{"kind":"documentNotFound"}"""), data)
        assertEquals(0, request("zenwave/hierarchy", """{"uri":"${workspace.resolve("notes.txt").toUri()}"}""").asJsonArray.size())
        assertEquals(-32602, requestError("zenwave/hierarchy", "{}").first)
    }

    @Test
    fun symbolAtResolvesAPositionForTheReferenceRequests() {
        initialize()
        open(CHECKOUT_URI, "zfl", CHECKOUT_ZFL)
        val lines = CHECKOUT_ZFL.lines()

        val system = request("zenwave/symbolAt", position(CHECKOUT_URI, lines.indexOfFirst { it.trim() == "Orders {" }, 6)).asJsonObject
        assertEquals(setOf("uri", "semanticId", "range"), system.keySet())
        assertEquals("$CHECKOUT_URI#systems.Orders", system["semanticId"].asString)
        val forward = request("zenwave/forwardReferences", """{"uri":"${system["uri"].asString}","semanticId":"${system["semanticId"].asString}"}""").asJsonArray
        assertEquals("declares-domain", forward.single().asJsonObject["relationType"].asString)

        val whenLine = lines.indexOfFirst { it.contains("when CheckoutStarted do createOrder") }
        val command = request("zenwave/symbolAt", position(CHECKOUT_URI, whenLine, lines[whenLine].indexOf("createOrder") + 2)).asJsonObject
        assertEquals("$CHECKOUT_URI#flows.CheckoutFlow.commands.createOrder", command["semanticId"].asString)
        val uses = request("zenwave/forwardReferences", """{"uri":"$CHECKOUT_URI","semanticId":"${command["semanticId"].asString}"}""").asJsonArray
        assertEquals("uses", uses.first().asJsonObject["relationType"].asString)

        assertTrue(request("zenwave/symbolAt", position(CHECKOUT_URI, lines.indexOfFirst { it.isBlank() }, 0)).isJsonNull)
        val (code, data) = requestError("zenwave/symbolAt", position("file:///workspace/never-opened.zfl", 0, 0))
        assertEquals(-32803, code)
        assertEquals(JsonParser.parseString("""{"kind":"documentNotFound"}"""), data)
        assertEquals(-32602, requestError("zenwave/symbolAt", """{"textDocument":{"uri":"$CHECKOUT_URI"}}""").first)
    }

    private fun position(uri: String, line: Int, character: Int) =
        """{"textDocument":{"uri":"$uri"},"position":{"line":$line,"character":$character}}"""

    @Test
    fun nonStringModesAreInvalidParamsLikeLspJs() {
        initialize()
        for (method in listOf("zenwave/preview", "zenwave/organizeZflServices")) {
            for (mode in listOf("42", "true", "{}", "[]")) {
                val params = JsonParser.parseString("""{"uri":"$ORDERS_URI","textDocument":{"uri":"$ORDERS_URI"},"mode":$mode}""")
                val error = client.request(method, params)["error"].asJsonObject
                assertEquals(-32602, error["code"].asInt, "$method mode=$mode")
                assertEquals("mode must be a string", error["message"].asString, "$method mode=$mode")
                assertEquals(null, error["data"], "$method mode=$mode")
            }
        }
    }

    private fun flatten(node: JsonObject): List<JsonObject> =
        listOf(node) + node["children"].asJsonArray.flatMap { flatten(it.asJsonObject) }

    private fun hierarchyDepth(node: JsonObject): Int {
        listOf("id", "label", "kind", "language", "sourceUri", "sourceRange", "children", "relatedResources", "uiHints", "viewNodeIds").forEach { key ->
            assertTrue(node.has(key), "hierarchy node has $key: $node")
        }
        val children: JsonArray = node["children"].asJsonArray
        return 1 + (children.maxOfOrNull { hierarchyDepth(it.asJsonObject) } ?: 0)
    }

    private companion object {
        const val ORDERS_URI = "file:///workspace/orders.zdl"
        const val ORDERS_ZW_URI = "file:///workspace/orders.zw"
        const val SCRIPTS_ZW_URI = "file:///workspace/scripts.zw"
        val SCRIPTS_ZW = "config {\n    title \"Orders scripts\"\n    basePackage \"io.example.orders\"\n    plugins {\n        ZDLToOpenAPIPlugin {\n            targetFile \"./openapi.yml\"\n        }\n        TeamOwnPlugin {\n            maxDepth 3\n        }\n    }\n}\n"
        const val BROKEN_ZW_URI = "file:///workspace/broken.zw"
        val ORDERS_ZDL = """
            entity Customer {
                name String required
            }

            entity CustomerOrder {
                customer Customer
                total Integer
            }
        """.trimIndent()

        val FX20_STOCK_ZDL = """
            @aggregate
            @lifecycle(field: status, initial: RESERVED)
            entity Reservation { orderId String required unique  status ReservationStatus }
            enum ReservationStatus { RESERVED, RELEASED }
            input StockInput { orderId String }
            service StockService for (Reservation) {
                @transition(to: RESERVED)
                reserve(StockInput) Reservation
                @transition(from: RESERVED, to: RELEASED)
                release(StockInput) Reservation
                @transition(from: RESERVED, to: RELEASED)
                expire(StockInput) Reservation
            }
        """.trimIndent()

        val FX20_PAY_ZDL = """
            @aggregate
            @lifecycle(field: status, initial: STARTED)
            entity Payment { orderId String required unique  status PaymentStatus }
            enum PaymentStatus { STARTED, DONE }
            input PayInput { orderId String }
            service PayService for (Payment) {
                @transition(to: STARTED)
                pay(PayInput) Payment
                getPayment(PayInput) Payment? | PaymentLookupFailed | PaymentGone
            }
        """.trimIndent()

        val FX20_FLOW = """
            systems {
                @zdl("stock.zdl")
                Stock { service StockService { commands: reserve, release, expire } }
                @zdl("pay.zdl")
                Pay { service PayService { commands: pay, getPayment } }
            }
            flow F {
                view V by Reservation.orderId { Reservation Payment.orderId }
                start Go { orderId String }
                when Go do reserve {
                    service Stock.StockService
                    emits Reserved
                }
                when Reserved do pay {
                    service Pay.PayService
                    emits Paid
                }
                timer after Reserved "10 minutes" do expire {
                    service Stock.StockService
                    call getPayment returns Payment
                    on { Payment: not none } noop("payment owns the end")
                    emits Expired
                }
                do getPayment {
                    service Pay.PayService
                }
                end {
                    paid: Paid { Reservation: RESERVED }
                    expired: Expired { Reservation: RELEASED }
                }
            }
        """.trimIndent()

        val EVENT_MODEL_ZDL = """
            config { id "urn:acme:shop" }
            @aggregate
            entity Order { sku String }
            input OrderInput { sku String }
            service OrderService for (Order) {
                placeOrder(OrderInput) Order withEvents OrderPlaced
            }
            event OrderPlaced { sku String }
        """.trimIndent()

        /** Two fences, the second one with a command that the ZDL lacks. */
        val EVENT_MODEL = listOf("placeOrder", "placeOrders").joinToString("\n") { command ->
            "## With $command\n\n```mermaid\neventmodeling\n\ntf 01 ui Customer.Form\ntf 02 cmd Shop.$command\ntf 03 evt Shop.OrderPlaced\n```\n"
        }

        val SHOP_ZDL = """
            @aggregate
            @lifecycle(field: status, initial: CREATED)
            entity Order {
                orderId String required unique
                status OrderStatus
            }
            enum OrderStatus { CREATED, CONFIRMED, CANCELLED }

            @aggregate
            @lifecycle(field: status, initial: AUTHORIZED)
            entity Payment {
                orderId String required unique
                status PaymentStatus
            }
            enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED }

            input OrderInput { orderId String }

            service OrderService for (Order) {
                @transition(to: CREATED)
                placeOrder(OrderInput) Order
                @transition(from: CREATED, to: CONFIRMED)
                confirmOrder(OrderInput) Order
                @transition(from: [CREATED, CONFIRMED], to: CANCELLED)
                cancelOrder(OrderInput) Order
            }

            service PaymentService for (Payment) {
                @transition(to: [AUTHORIZED, DECLINED])
                authorizePayment(OrderInput) Payment
                @transition(from: AUTHORIZED, to: CAPTURED)
                capturePayment(OrderInput) Payment
            }
        """.trimIndent()

        /** Its cancelled branch has no `end`: the explorer finds a state at rest where no end was reached (E1). */
        val SHOP_FLOW = """
            systems {
                @zdl("shop.zdl")
                Shop {
                    service OrderService { commands: placeOrder, confirmOrder, cancelOrder }
                    service PaymentService { commands: authorizePayment, capturePayment }
                }
            }

            flow OrderFlow {
                view OrderView by Order.orderId {
                    Order
                    Payment.orderId
                }

                start PlaceOrder {
                    orderId String
                }

                when PlaceOrder do placeOrder {
                    service Shop.OrderService
                    emits OrderPlaced
                }

                when OrderPlaced do authorizePayment {
                    service Shop.PaymentService
                    @outcome(authorized)
                    emits PaymentAuthorized
                    @outcome(declined)
                    emits PaymentDeclined
                }

                when PaymentAuthorized do confirmOrder {
                    service Shop.OrderService
                    emits OrderConfirmed
                }

                when OrderConfirmed do capturePayment {
                    service Shop.PaymentService
                    emits PaymentCaptured
                }

                when PaymentDeclined do cancelOrder {
                    service Shop.OrderService
                    emits OrderCancelled
                }

                end {
                    completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }
                }
            }
        """.trimIndent()

        const val CHECKOUT_URI = "file:///workspace/checkout.zfl"
        val CHECKOUT_ZFL = """
            systems {
                @zdl("orders/model.zdl")
                Orders {
                    service OrderService {
                        commands: createOrder
                    }
                }
            }

            flow CheckoutFlow {
                @actor(Customer)
                start CheckoutStarted {
                }

                when CheckoutStarted do createOrder {
                    service Orders.OrderService
                    emits OrderCreated
                    emits OrderRejected
                }

                end {
                    completed: OrderCreated
                    rejected: OrderRejected
                }
            }
        """.trimIndent()

        val LANES_ZFL = """
            systems {
                Orders { service OrderService { commands: createOrder } }
                Payments { service PaymentService { commands: authorizePayment } }
            }

            flow CheckoutFlow {
                start CheckoutStarted {
                }

                when CheckoutStarted do createOrder {
                    service Orders.OrderService
                    emits OrderCreated
                }

                when OrderCreated do authorizePayment {
                    service Payments.PaymentService
                    emits PaymentAuthorized
                    emits PaymentDeclined
                }

                end {
                    completed: PaymentAuthorized
                    cancelled: PaymentDeclined
                }
            }
        """.trimIndent()

        val MODEL_ZDL = """
            entity Order {
                total Integer
            }

            service OrderService for (Order) {
                createOrder(Order) Order
            }
        """.trimIndent()

        val RESOURCE_MANIFEST = """
            domains:
              sales:
                services:
                  orders:
                    id: orders
                    docs:
                      readme: README.md
                    artifacts:
                      - { type: openapi, path: api.yml, version: 2.0.0 }
                      - { type: openapi, path: "apis/*.yml", version: 2.1.0 }
        """.trimIndent()

        const val BROKEN_ZFL_URI = "file:///workspace/broken.zfl"
        val BROKEN_ZFL = """
            flow Broken {
                when {{ do
        """.trimIndent()
    }

    // NAV-R20, NAV-R22: references reach files that are not open, through the wire.

    private val ordersZdl = """
        entity Order {
            total Integer
        }

        service OrderService for (Order) {
            createOrder(Order) Order
            cancelOrder(id) Order
        }
    """.trimIndent() + "\n"

    private val checkoutZfl = """
        systems {
            @zdl("orders/model.zdl")
            Orders {
                service OrderService {
                    commands: createOrder
                }
            }
        }

        flow CheckoutFlow {
            @actor(Customer)
            start CheckoutStarted {
            }

            when CheckoutStarted do createOrder {
                service Orders.OrderService
                emits OrderCreated
            }
        }
    """.trimIndent() + "\n"

    private fun workspaceOnDisk(): java.nio.file.Path {
        val root = java.nio.file.Files.createTempDirectory("zenwave-index")
        fun write(relative: String, text: String) {
            val file = root.resolve(relative)
            java.nio.file.Files.createDirectories(file.parent)
            java.nio.file.Files.writeString(file, text)
        }
        write("orders/model.zdl", ordersZdl)
        write("checkout.zfl", checkoutZfl)
        write(".claude/skills/other.zfl", checkoutZfl)
        write("node_modules/pkg/other.zfl", checkoutZfl)
        return root
    }

    private fun uriOf(path: java.nio.file.Path): String = path.toUri().toString().trimEnd('/')

    private fun initializeWith(folder: java.nio.file.Path, dynamicWatching: Boolean = false) {
        val watching = if (dynamicWatching) """{"workspace":{"didChangeWatchedFiles":{"dynamicRegistration":true}}}""" else "{}"
        request(
            "initialize",
            """{"processId":null,"rootUri":null,"workspaceFolders":[{"uri":"${uriOf(folder)}","name":"ws"}],"capabilities":$watching}""",
        )
        notify("initialized", "{}")
    }

    private fun awaitIndexReady(): JsonObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (System.nanoTime() < deadline) {
            val status = request("zenwave/indexStatus", "{}").asJsonObject
            if (status["state"].asString == "ready") return status
            Thread.sleep(20)
        }
        fail("the index never became ready")
    }

    private fun referencesOfCreateOrder(zdlUri: String): List<String> {
        val line = ordersZdl.lines().indexOfFirst { "createOrder" in it }
        val locations = request(
            "textDocument/references",
            """{"textDocument":{"uri":"$zdlUri"},"position":{"line":$line,"character":6},"context":{"includeDeclaration":false}}""",
        ).asJsonArray
        return locations.map { it.asJsonObject["uri"].asString }
    }

    @Test
    fun referencesIncludeTheUsesInAClosedFileIndexedInTheBackground() {
        val root = workspaceOnDisk()
        initializeWith(root)
        val status = awaitIndexReady()
        assertEquals(2, status["files"].asInt, "dot-directories and node_modules are skipped: $status")
        assertFalse(status["partial"].asBoolean)
        val zdlUri = uriOf(root.resolve("orders/model.zdl"))
        open(zdlUri, "zdl", ordersZdl)

        val uses = referencesOfCreateOrder(zdlUri)

        assertEquals(listOf(uriOf(root.resolve("checkout.zfl"))), uses)
        val symbol = request(
            "zenwave/symbolAt",
            """{"textDocument":{"uri":"$zdlUri"},"position":{"line":${ordersZdl.lines().indexOfFirst { "createOrder" in it }},"character":6}}""",
        ).asJsonObject
        val reverse = request("zenwave/reverseReferences", """{"uri":"$zdlUri","semanticId":${symbol["semanticId"]}}""").asJsonArray
        assertEquals(uses, reverse.map { it.asJsonObject["uri"].asString })
    }

    @Test
    fun closingADocumentKeepsItsUsesAndAFileDeletedOnDiskLosesThem() {
        val root = workspaceOnDisk()
        initializeWith(root)
        awaitIndexReady()
        val zdlUri = uriOf(root.resolve("orders/model.zdl"))
        val flowUri = uriOf(root.resolve("checkout.zfl"))
        open(zdlUri, "zdl", ordersZdl)
        open(flowUri, "zfl", checkoutZfl)
        notify("textDocument/didClose", """{"textDocument":{"uri":"$flowUri"}}""")
        assertEquals(listOf(flowUri), referencesOfCreateOrder(zdlUri), "the closed flow is still found")

        java.nio.file.Files.delete(root.resolve("checkout.zfl"))
        notify("workspace/didChangeWatchedFiles", """{"changes":[{"uri":"$flowUri","type":3}]}""")

        assertEquals(emptyList(), referencesOfCreateOrder(zdlUri))
    }

    @Test
    fun aFileCreatedOnDiskIsIndexedWhenTheClientReportsIt() {
        val root = workspaceOnDisk()
        initializeWith(root)
        awaitIndexReady()
        val zdlUri = uriOf(root.resolve("orders/model.zdl"))
        open(zdlUri, "zdl", ordersZdl)
        java.nio.file.Files.writeString(root.resolve("second.zfl"), checkoutZfl)
        val secondUri = uriOf(root.resolve("second.zfl"))

        notify("workspace/didChangeWatchedFiles", """{"changes":[{"uri":"$secondUri","type":1}]}""")
        awaitIndexReady()

        assertEquals(setOf(uriOf(root.resolve("checkout.zfl")), secondUri), referencesOfCreateOrder(zdlUri).toSet())
    }

    @Test
    fun theServerAsksTheClientToWatchWorkspaceFilesWhenItCan() {
        initializeWith(workspaceOnDisk(), dynamicWatching = true)

        val registration = client.serverRequests.poll(30, TimeUnit.SECONDS) ?: fail("no client/registerCapability request")

        assertEquals("client/registerCapability", registration["method"].asString)
        val registered = registration["params"].asJsonObject["registrations"].asJsonArray[0].asJsonObject
        assertEquals("workspace/didChangeWatchedFiles", registered["method"].asString)
    }
}
