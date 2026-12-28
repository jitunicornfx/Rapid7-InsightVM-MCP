package com.jitunicornfx.insightvm.mcp

import com.jitunicornfx.insightvm.mcp.catalog.CatalogTools
import com.jitunicornfx.insightvm.mcp.testutil.testConfig
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.application.install
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readLine
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * The `--http` transport as it really runs: a bound socket, the real guard and the real MCP routes
 * that [buildHttpRuntime] mounts. The guard has its own unit tests; these show how it and the SDK's
 * routes behave together, which no test of either alone can.
 */
class HttpRuntimeTest {

    private val token = "0123456789abcdef0123456789abcdef"

    /** One API tool (the Root tag's), so building a server per session costs little. */
    private val config = testConfig(filter = ToolFilter(tags = setOf("Root")))
        .copy(httpAuthToken = token, httpAllowedOrigins = listOf("https://ui.example"))

    private val initialize =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"t","version":"0"}}}"""

    private var runtime: HttpRuntime? = null
    private val http = HttpClient(OkHttp) { expectSuccess = false }

    @BeforeTest
    fun freshStatus() {
        UpdateStatus.reset()
    }

    @AfterTest
    fun stop() {
        runtime?.let { it.engine.stop(100, 500); it.shutdown() }
        http.close()
        UpdateStatus.reset()
    }

    /** When set, console calls wait for it, so a tool call stays in progress for as long as a test needs. */
    @Volatile
    private var consoleGate: CompletableDeferred<Unit>? = null

    /** Console calls that have reached the (mock) console. */
    private val consoleCalls = Channel<Unit>(Channel.UNLIMITED)

    private fun mockClient(config: Config) = Rapid7Client(
        config,
        consoleEngine = MockEngine {
            consoleCalls.trySend(Unit)
            consoleGate?.await()
            respond("""{"ok":true}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        },
        cloudEngine = MockEngine { respond("""{"ok":true}""", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) },
    )

    /** [update] is what the update check reports: no GitHub call from a unit test. */
    private fun checkReporting(update: UpdateChecker.Result?): CoroutineScope.(Config) -> Deferred<UpdateChecker.Result>? =
        { update?.let { CompletableDeferred(it) } }

    /** Run [block] with stderr silenced: the runtime logs its startup there. */
    private fun <T> quietly(block: () -> T): T {
        val realErr = System.err
        System.setErr(PrintStream(ByteArrayOutputStream(), true, "UTF-8"))
        return try {
            block()
        } finally {
            System.setErr(realErr)
        }
    }

    /** Start on an ephemeral loopback port and return its base URL. */
    private fun start(
        update: UpdateChecker.Result? = null,
        notifyGraceMillis: Long = HTTP_NOTIFY_GRACE_MILLIS,
        maxLiveSessions: Int = HTTP_MAX_LIVE_SESSIONS,
    ): String = runBlocking {
        val built = quietly {
            buildHttpRuntime(mockClient(config), config, "127.0.0.1", 0, checkReporting(update), notifyGraceMillis, maxLiveSessions)
        }
        runtime = built
        built.engine.start(wait = false)
        val port = withTimeout(10_000) { built.engine.engine.resolvedConnectors().first().port }
        "http://127.0.0.1:$port"
    }

    private fun HttpRequestBuilder.mcpHeaders(session: String? = null, origin: String? = null) {
        header(HttpHeaders.Authorization, "Bearer $token")
        header(HttpHeaders.Accept, "application/json, text/event-stream")
        session?.let { header("Mcp-Session-Id", it) }
        origin?.let { header(HttpHeaders.Origin, it) }
    }

    /** Initialize a Streamable HTTP session, say `initialized`, and return the session id. */
    private suspend fun openSession(base: String): String {
        val init = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders()
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        assertEquals(HttpStatusCode.OK, init.status, init.bodyAsText())
        val session = assertNotNull(init.headers["Mcp-Session-Id"])
        init.bodyAsText()
        http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders(session)
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        }.bodyAsText()
        return session
    }

    /** Send one JSON-RPC request on [session]; returns the status and the body. */
    private suspend fun rpc(base: String, session: String, body: String): Pair<HttpStatusCode, String> {
        val response = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders(session)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return response.status to response.bodyAsText()
    }

    private suspend fun listToolsStatus(base: String, session: String): HttpStatusCode =
        rpc(base, session, """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""").first

    /** Poll [probe] until it returns [expected] or [timeoutMillis] passes; returns the last value seen. */
    private suspend fun <T> eventually(expected: T, timeoutMillis: Long = 10_000, probe: suspend () -> T): T {
        val deadline = System.currentTimeMillis() + timeoutMillis
        var last = probe()
        while (last != expected && System.currentTimeMillis() < deadline) {
            delay(50)
            last = probe()
        }
        return last
    }

    private val live: Int get() = runtime!!.sessions.liveCount

    /** Regression: retention ran only at startup, so an --http server left up for months never applied it. */
    @Test
    fun `a running http server sweeps expired spool files, unless retention is off`() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("http-sweep")
        val original = SpoolStore.active
        val store = SpoolStore(dir)
        try {
            SpoolStore.install(store)
            fun aged() = store.newSpoolFile("old").toFile().also { it.setLastModified(System.currentTimeMillis() - 48 * 3_600_000L) }
            suspend fun sweptWith(hours: Int, waitMillis: Long): Boolean {
                val file = aged()
                val c = config.copy(spoolRetentionHours = hours)
                val built = quietly { buildHttpRuntime(mockClient(c), c, "127.0.0.1", 0, checkReporting(null), spoolSweepMillis = 20) }
                return try {
                    !eventually(false, waitMillis) { file.exists() }
                } finally {
                    built.shutdown()
                }
            }
            assertFalse(sweptWith(hours = 0, waitMillis = 300))
            assertTrue(sweptWith(hours = 24, waitMillis = 10_000))
        } finally {
            SpoolStore.install(original)
            dir.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------------------- session cap

    /**
     * Regression: every sessionless POST built a Server that the SDK dropped only on DELETE, which
     * most clients never send, so a long-running --http server grew by one Server per reconnect.
     */
    @Test
    fun `sessions a client abandons without DELETE are closed once the cap is passed, oldest first`() = runBlocking {
        val base = start(maxLiveSessions = 2)
        val first = openSession(base)
        val second = openSession(base)
        assertEquals(2, live)

        val third = openSession(base)
        // The oldest is closed and the SDK forgets its id: the client is told 404, and starts again.
        assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, first) })
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, second))
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, third))
        assertEquals(2, live)

        // Refusing new sessions instead would have locked out the returning client for good.
        val again = openSession(base)
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, again))
        assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, second) })
        assertEquals(2, live)
    }

    /**
     * Regression: the SDK builds a Server for every sessionless POST before it reads the body, so a
     * probe or a buggy client posting anything but initialize took a slot too — and past the cap each
     * one closed the oldest REAL session, cancelling its calls. A Server that never initialized serves
     * no client, so it now goes first; memory stays bounded all the same.
     */
    @Test
    fun `sessionless POSTs that never initialize cannot evict a live session`() = runBlocking {
        val base = start(maxLiveSessions = 2)
        val kept = openSession(base)
        repeat(5) {
            val stray = http.post("$base$STREAMABLE_HTTP_PATH") {
                mcpHeaders()
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":9,"method":"tools/list","params":{}}""")
            }
            assertTrue(stray.status.value in 400..499, "a sessionless call that is not initialize is refused: ${stray.status}")
            stray.bodyAsText()
        }
        // The eviction is asynchronous, so give a wrong one the time to happen before judging.
        assertEquals(HttpStatusCode.OK, eventually(HttpStatusCode.NotFound, timeoutMillis = 2_000) { listToolsStatus(base, kept) })
        assertTrue(live <= 2, "still bounded: $live")

        // A real client still gets in, and it is a stray that makes room, not the live session.
        val second = openSession(base)
        assertEquals(HttpStatusCode.OK, eventually(HttpStatusCode.NotFound, timeoutMillis = 2_000) { listToolsStatus(base, kept) })
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, second))
        assertEquals(2, live)
    }

    private val slowCall =
        """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"resources","arguments":{}}}"""

    /** An open legacy session: its stream, and the path its messages go to. */
    private inner class Legacy(val base: String, val endpoint: String, val lines: Channel<String?>, val stream: Deferred<Unit>) {
        suspend fun send(body: String) {
            val response = http.post("$base$endpoint") {
                mcpHeaders()
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
        }

        suspend fun answerTo(id: Int): String = withTimeout(10_000) {
            var line: String
            do line = lines.receive() ?: error("the stream ended before the answer to $id") while ("\"id\":$id" !in line)
            line
        }

        /** Whether the server has ended the stream, given [timeoutMillis] to do so. */
        suspend fun ended(timeoutMillis: Long): Boolean = withTimeoutOrNull(timeoutMillis) {
            while (lines.receive() != null) Unit
            true
        } ?: false
    }

    /** Open a legacy session and take it through the handshake. */
    private suspend fun CoroutineScope.openLegacy(base: String): Legacy {
        val lines = Channel<String?>(Channel.UNLIMITED)
        val stream = async {
            http.prepareGet("$base$LEGACY_SSE_PATH") { mcpHeaders() }.execute { response ->
                val channel = response.bodyAsChannel()
                while (true) {
                    val line = channel.readLine()
                    lines.send(line)
                    if (line == null) break
                }
            }
        }
        val legacy = Legacy(base, withTimeout(10_000) { legacyEndpoint(lines) }, lines, stream)
        legacy.send(initialize)
        legacy.answerTo(1)
        legacy.send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        return legacy
    }

    /** The status of a call on [session] once a wrong eviction has had time to happen. */
    private suspend fun settledStatus(base: String, session: String): HttpStatusCode =
        eventually(HttpStatusCode.NotFound, timeoutMillis = 1_500) { listToolsStatus(base, session) }

    /**
     * Regression: the cap closed by age, so the client that connected first and never stopped working
     * was closed ahead of sessions nobody had used since they were opened.
     */
    @Test
    fun `the cap closes the least recently used session, not the oldest`() = runBlocking {
        val base = start(maxLiveSessions = 2)
        val working = openSession(base)
        val idle = openSession(base)
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, working))

        val third = openSession(base)
        assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, idle) })
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, working))
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, third))
        assertEquals(2, live)
    }

    @Test
    fun `a legacy session in use outlives an idle one opened after it`() = runBlocking {
        val base = start(maxLiveSessions = 2)
        val legacy = openLegacy(base)
        try {
            val idle = openSession(base)
            legacy.send("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
            legacy.answerTo(2)

            openSession(base)
            assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, idle) })
            assertFalse(legacy.ended(timeoutMillis = 500))
        } finally {
            legacy.stream.cancel()
        }
    }

    @Test
    fun `a refused request does not count as use of the session it names`() = runBlocking {
        val base = start(maxLiveSessions = 2)
        val first = openSession(base)
        val second = openSession(base)
        // No token: knowing a session id must not be enough to keep the session alive.
        val refused = http.post("$base$STREAMABLE_HTTP_PATH") {
            header("Mcp-Session-Id", first)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, refused.status)

        openSession(base)
        assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, first) })
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, second))
    }

    @Test
    fun `a session with a call in progress is not closed for one that was used later`() = runBlocking {
        val gate = CompletableDeferred<Unit>().also { consoleGate = it }
        val base = start(maxLiveSessions = 2)
        val busy = openSession(base)
        val call = async(Dispatchers.IO) { rpc(base, busy, slowCall) }
        withTimeout(10_000) { consoleCalls.receive() }
        val idle = openSession(base) // used after the call began, so by last use alone `busy` would go

        openSession(base)
        assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, idle) })
        gate.complete(Unit)
        val (status, body) = withTimeout(10_000) { call.await() }
        assertEquals(HttpStatusCode.OK, status)
        assertContains(body, "\"id\":7")
        assertContains(body, "result")
    }

    /** Regression: a client that never sent `initialized` lost its running call to idle sessions. */
    @Test
    fun `a call in progress protects a session whose client never sent initialized`() = runBlocking {
        val gate = CompletableDeferred<Unit>().also { consoleGate = it }
        val base = start(maxLiveSessions = 2)
        val init = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders()
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        val busy = assertNotNull(init.headers["Mcp-Session-Id"])
        init.bodyAsText()
        val call = async(Dispatchers.IO) { rpc(base, busy, slowCall) }
        withTimeout(10_000) { consoleCalls.receive() }
        val idle = openSession(base)

        openSession(base)
        assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, idle) })
        gate.complete(Unit)
        assertEquals(HttpStatusCode.OK, withTimeout(10_000) { call.await() }.first)
    }

    @Test
    fun `a legacy call in progress protects its session although its POST was answered at once`() = runBlocking {
        val gate = CompletableDeferred<Unit>().also { consoleGate = it }
        val base = start(maxLiveSessions = 2)
        val legacy = openLegacy(base)
        try {
            legacy.send(slowCall)
            withTimeout(10_000) { consoleCalls.receive() }
            val idle = openSession(base)

            openSession(base)
            assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, idle) })
            gate.complete(Unit)
            assertContains(legacy.answerTo(7), "result")
        } finally {
            legacy.stream.cancel()
        }
    }

    @Test
    fun `a legacy session whose call has ended or was cancelled can be closed again`() = runBlocking {
        val gate = CompletableDeferred<Unit>().also { consoleGate = it }
        val base = start(maxLiveSessions = 2)
        val legacy = openLegacy(base)
        try {
            // One call answered, one cancelled: a cancelled request never gets a response to end it.
            legacy.send(slowCall)
            withTimeout(10_000) { consoleCalls.receive() }
            gate.complete(Unit)
            legacy.answerTo(7)
            consoleGate = CompletableDeferred()
            legacy.send(slowCall.replace("\"id\":7", "\"id\":8"))
            withTimeout(10_000) { consoleCalls.receive() }
            legacy.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":8}}""")

            val later = openSession(base)
            openSession(base)
            assertTrue(legacy.ended(timeoutMillis = 10_000), "nothing is in progress, and it was used least recently")
            assertEquals(HttpStatusCode.OK, listToolsStatus(base, later))
        } finally {
            legacy.stream.cancel()
        }
    }

    @Test
    fun `the cap holds even when every session has a call in progress`() = runBlocking {
        val gate = CompletableDeferred<Unit>().also { consoleGate = it }
        val base = start(maxLiveSessions = 2)
        val sessions = List(2) { openSession(base) }
        val calls = sessions.map { session ->
            async(Dispatchers.IO) { runCatching { rpc(base, session, slowCall) } }.also { withTimeout(10_000) { consoleCalls.receive() } }
        }
        val newcomer = openSession(base)
        assertEquals(2, live)
        assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, sessions[0]) })
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, newcomer))
        gate.complete(Unit)
        withTimeout(20_000) { calls.forEach { it.await() } }
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, sessions[1]))
    }

    /** An abandoned stream can stay open for hours; if it protected its session, nothing could evict it. */
    @Test
    fun `an open event stream does not protect its session`() = runBlocking {
        val base = start(maxLiveSessions = 2)
        val streaming = openSession(base)
        val opened = CompletableDeferred<Unit>()
        val stream = async(Dispatchers.IO) {
            runCatching {
                http.prepareGet("$base$STREAMABLE_HTTP_PATH") { mcpHeaders(streaming) }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    opened.complete(Unit)
                    val channel = response.bodyAsChannel()
                    while (channel.readLine() != null) Unit
                }
            }
        }
        try {
            withTimeout(10_000) { opened.await() }
            val second = openSession(base)
            openSession(base)
            assertEquals(HttpStatusCode.NotFound, eventually(HttpStatusCode.NotFound) { listToolsStatus(base, streaming) })
            assertEquals(HttpStatusCode.OK, settledStatus(base, second))
        } finally {
            stream.cancel()
        }
    }

    /**
     * Regression: nothing was written to an idle legacy stream, so a client that closed its connection
     * was never noticed and its Server held a slot until the cap closed it.
     */
    @Test
    fun `a legacy client that drops its connection is noticed by the heartbeat`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.IO)
        val governor = ServerGovernor(8, scope)
        val client = mockClient(config)
        val engine = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(SSE)
            routing {
                legacySseTransport(LEGACY_SSE_PATH, governor, heartbeatPeriod = 200.milliseconds) {
                    governor.admit(buildInsightVmServer(client, config).server)
                }
            }
        }
        engine.start(wait = false)
        try {
            val port = withTimeout(10_000) { engine.engine.resolvedConnectors().first().port }
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 10_000
                socket.getOutputStream().write("GET $LEGACY_SSE_PATH HTTP/1.1\r\nHost: localhost\r\nAccept: text/event-stream\r\n\r\n".toByteArray())
                val reader = socket.getInputStream().bufferedReader()
                while (!reader.readLine().startsWith("data:")) Unit
                assertEquals(1, governor.liveCount)
                // It stays while the client is there, and what it is sent is a comment, which clients skip.
                while (!reader.readLine().startsWith(":")) Unit
                assertEquals(1, governor.liveCount)
            }
            assertEquals(0, eventually(0) { governor.liveCount })
        } finally {
            engine.stop(100, 500)
            scope.cancel()
            client.close()
        }
    }

    @Test
    fun `a session the client ends with DELETE stops counting at once`() = runBlocking {
        val base = start(maxLiveSessions = 2)
        val kept = openSession(base)
        val ended = openSession(base)
        val deleted = http.delete("$base$STREAMABLE_HTTP_PATH") { mcpHeaders(ended) }
        assertEquals(HttpStatusCode.OK, deleted.status, deleted.bodyAsText())
        assertEquals(1, eventually(1) { live })

        // So a new session fits beside the one still in use, and closes nothing.
        openSession(base)
        assertEquals(2, live)
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, kept))
    }

    @Test
    fun `a legacy stream whose server the cap closes ends, and its message endpoint is gone`() = runBlocking {
        val base = start(maxLiveSessions = 1)
        val lines = Channel<String?>(Channel.UNLIMITED)
        val stream = async {
            http.prepareGet("$base$LEGACY_SSE_PATH") { mcpHeaders() }.execute { response ->
                val channel = response.bodyAsChannel()
                while (true) {
                    val line = channel.readLine()
                    lines.send(line)
                    if (line == null) break
                }
            }
        }
        try {
            val endpoint = withTimeout(10_000) { legacyEndpoint(lines) }
            assertEquals(1, live)

            openSession(base) // passes the cap of one: the legacy server is the oldest
            // The stream ends: the client learns at once that its session is gone.
            withTimeout(10_000) {
                var ended = false
                while (!ended) ended = lines.receive() == null
            }
            val post = http.post("$base$endpoint") {
                mcpHeaders()
                contentType(ContentType.Application.Json)
                setBody(initialize)
            }
            assertEquals(HttpStatusCode.NotFound, post.status)
            assertEquals(1, live)
        } finally {
            stream.cancel()
        }
    }

    /** Read SSE lines until the legacy `endpoint` event, and return its path. */
    private suspend fun legacyEndpoint(lines: Channel<String?>): String {
        while (true) {
            val line = lines.receive() ?: error("the stream ended before announcing its endpoint")
            if (line.startsWith("data:") && "sessionId=" in line) return line.removePrefix("data:").trim()
        }
    }

    @Test
    fun `a runtime built without naming a cap or a grace period uses the production ones`() {
        // The other tests pass their own, so a default that never evicts, or a grace of 0 (the very
        // bug it fixes), would go unnoticed.
        val built = quietly { buildHttpRuntime(mockClient(config), config, "127.0.0.1", 0, checkReporting(null)) }
        try {
            assertEquals(HTTP_MAX_LIVE_SESSIONS, built.sessions.maxLive)
            assertEquals(HTTP_NOTIFY_GRACE_MILLIS, built.notifyGraceMillis)
        } finally {
            built.shutdown()
        }
        assertTrue(HTTP_MAX_LIVE_SESSIONS in 8..256, "was $HTTP_MAX_LIVE_SESSIONS")
        assertTrue(HTTP_NOTIFY_GRACE_MILLIS in 1_000L..5_000L, "long enough to matter, short enough not to be noticed")
    }

    // ------------------------------------------------------------------------- update notice

    private val available = UpdateChecker.Result(updateAvailable = true, currentVersion = "0.2.1", latestVersion = "9.9.9")

    /**
     * Drive Streamable HTTP by hand so the moment the client opens its event stream is under the
     * test's control: initialize, say `initialized`, wait [openStreamAfterMillis], THEN open the GET
     * stream and report whether the update notice turns up on it. The SDK's own Kotlin client opens
     * its stream fast enough to win the race, so a test through it passes with or without a fix.
     */
    private suspend fun noticeArrives(base: String, openStreamAfterMillis: Long, waitMillis: Long = 4_000): Boolean {
        val session = openSession(base)
        delay(openStreamAfterMillis)
        return withTimeoutOrNull(waitMillis) {
            http.prepareGet("$base$STREAMABLE_HTTP_PATH") { mcpHeaders(session) }.execute { response ->
                val channel = response.bodyAsChannel()
                var found = false
                while (!found) {
                    val line = channel.readLine() ?: break
                    if ("latest_version" in line && "9.9.9" in line) found = true
                }
                found
            }
        } ?: false
    }

    /**
     * Measured against SDK 0.15.0, not assumed: a server-initiated message with no open stream to
     * travel on is DROPPED, not queued. If this starts failing because the notice ARRIVES, the SDK has
     * begun queueing and [HTTP_NOTIFY_GRACE_MILLIS] can go.
     */
    @Test
    fun `a notice sent before the client opens its stream is lost, which is what the grace period is for`() = runBlocking {
        val base = start(update = available, notifyGraceMillis = 0)
        assertFalse(noticeArrives(base, openStreamAfterMillis = 700))
    }

    @Test
    fun `a client that opens its stream a moment after initialized still gets the update notice`() = runBlocking {
        // The production grace period against a client that takes 500 ms.
        val base = start(update = available)
        assertTrue(noticeArrives(base, openStreamAfterMillis = 500), "the update notice was dropped")
    }

    @Test
    fun `server info answers with the update state whether or not the notice got through`() = runBlocking {
        val base = start(update = available, notifyGraceMillis = 0)
        assertFalse(noticeArrives(base, openStreamAfterMillis = 700), "premise: the push was lost")

        val session = openSession(base)
        val call = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"${CatalogTools.SERVER_INFO_TOOL}","arguments":{}}}"""
        val (status, body) = rpc(base, session, call)
        assertEquals(HttpStatusCode.OK, status, body)
        // The answer is plain JSON or a server-sent event, as the transport chooses.
        val message = body.lines().map { it.removePrefix("data:").trim() }.singleOrNull { it.startsWith("{") && "\"id\":3" in it }
            ?: error("no answer to id 3 in: $body")
        val text = JsonCodec.compact.parseToJsonElement(message).jsonObject["result"]!!.jsonObject["content"]!!
            .jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        val update = JsonCodec.compact.parseToJsonElement(text).jsonObject["update"]!!.jsonObject
        assertEquals("completed", update["check"]!!.jsonPrimitive.content)
        assertEquals("9.9.9", update["latestRelease"]!!.jsonPrimitive.content)
        assertEquals("true", update["updateAvailable"]!!.jsonPrimitive.content)
        // testConfig switches automatic installation off, and the status says so.
        assertEquals("disabled", update["install"]!!.jsonPrimitive.content)
        assertContains(update["summary"]!!.jsonPrimitive.content, "9.9.9")
    }

    // ------------------------------------------------------------------------- request size

    /**
     * [text] repeated to at least [bytes] bytes and sent with no Content-Length, so the client streams
     * it chunked and the guard's Content-Length check never sees a size. Written in slices, so nothing
     * is sized up front.
     */
    private fun chunked(text: String, bytes: Int = text.length): OutgoingContent = object : OutgoingContent.WriteChannelContent() {
        override val contentType = ContentType.Application.Json
        override val contentLength: Long? = null
        override suspend fun writeTo(channel: ByteWriteChannel) {
            val slice = text.toByteArray(Charsets.UTF_8)
            var written = 0
            while (written < bytes) {
                channel.writeFully(slice)
                written += slice.size
            }
        }
    }

    /**
     * The guard refuses a declared Content-Length over 4 MiB before the body is read, but a chunked
     * body declares none. SECURITY.md once listed that as an accepted gap on Streamable HTTP. Measured
     * against SDK 0.15.0 instead: both transports read a body under their own 4 MiB limit
     * (`maxRequestBodySize`, which the legacy route sets to the guard's own figure), and answer 413
     * past it. If this starts failing after an SDK upgrade, the gap is back and SECURITY.md is wrong.
     */
    @Test
    fun `a chunked body over the 4 MiB cap is refused on both transports`() = runBlocking {
        val base = start()
        // Just past the cap: the rest of the body fits in the socket buffers, so the client finishes
        // sending and reads the answer rather than racing the server's close.
        val over = HttpSecurity.DEFAULT_MAX_BODY_BYTES.toInt() + 16 * 1024
        val padding = " ".repeat(8 * 1024)

        // Premise: a chunked body under the cap reaches the SDK and opens a session.
        val accepted = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders()
            setBody(chunked(initialize))
        }
        assertEquals(HttpStatusCode.OK, accepted.status, accepted.bodyAsText())
        val session = assertNotNull(accepted.headers["Mcp-Session-Id"])

        val streamable = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders(session)
            setBody(chunked(padding, over))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, streamable.status)

        val lines = Channel<String?>(Channel.UNLIMITED)
        val stream = async {
            http.prepareGet("$base$LEGACY_SSE_PATH") { mcpHeaders() }.execute { response ->
                val channel = response.bodyAsChannel()
                while (true) {
                    val line = channel.readLine()
                    lines.send(line)
                    if (line == null) break
                }
            }
        }
        try {
            val endpoint = withTimeout(10_000) { legacyEndpoint(lines) }
            val legacy = http.post("$base$endpoint") {
                mcpHeaders()
                setBody(chunked(padding, over))
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, legacy.status)
        } finally {
            stream.cancel()
        }
    }

    // ------------------------------------------------------------------------- the guard

    /**
     * The token check runs in a pipeline phase of its own, after CORS. If a Ktor upgrade moved the
     * phases so that routes ran first, or CORS let something through, this is what would notice.
     */
    @Test
    fun `no route answers without the token, whatever the method or origin`() = runBlocking {
        val base = start()
        val session = openSession(base)
        val before = live
        val methods = listOf("GET", "POST", "DELETE", "OPTIONS", "HEAD", "PUT", "PATCH").map(::HttpMethod)
        for (path in listOf(STREAMABLE_HTTP_PATH, LEGACY_SSE_PATH, "$LEGACY_SSE_PATH?sessionId=x", "/", "/nope")) {
            for (origin in listOf(null, "https://ui.example")) {
                for (verb in methods) {
                    val status = http.request("$base$path") {
                        method = verb
                        // A refusal to HEAD carries a body, which a reused connection would read as the next answer.
                        header(HttpHeaders.Connection, "close")
                        header("Mcp-Session-Id", session)
                        header(HttpHeaders.Accept, "application/json, text/event-stream")
                        origin?.let { header(HttpHeaders.Origin, it) }
                        if (verb == HttpMethod.Post) {
                            contentType(ContentType.Application.Json)
                            setBody(initialize)
                        }
                    }.status
                    // CORS itself refuses a method it does not allow, and an OPTIONS that is no preflight.
                    val refusals = if (origin == null) setOf(401, 429) else setOf(401, 403, 429)
                    assertTrue(status.value in refusals, "$verb $path from $origin answered $status without a token")
                }
            }
        }
        assertEquals(before, live, "nothing reached a transport")
        assertEquals(HttpStatusCode.OK, listToolsStatus(base, session))
    }

    @Test
    fun `a bind beyond loopback warns that the listener is not encrypted`() {
        fun startupLog(host: String): String {
            val captured = ByteArrayOutputStream()
            val realErr = System.err
            System.setErr(PrintStream(captured, true, "UTF-8"))
            try {
                buildHttpRuntime(mockClient(config), config, host, 0, checkReporting(null)).shutdown()
            } finally {
                System.setErr(realErr)
            }
            return captured.toString("UTF-8")
        }
        val exposed = startupLog("0.0.0.0")
        assertContains(exposed, "WARNING: this listener is not encrypted")
        assertFalse(token in exposed)
        assertFalse("not encrypted" in startupLog("127.0.0.1"))
    }

    // ------------------------------------------------------------------------- browser origins

    /**
     * The SDK's transports carry their own Host/Origin check, localhost-only and on by default. Left
     * on, it answers 403 to an origin the operator explicitly allowed, after the guard and CORS have
     * both said yes: that is how the sibling server's allow-list came never to have worked. Here it is
     * switched off for Streamable HTTP and the legacy route is this server's own, so an allow-listed
     * origin must get all the way to a session on both, and an unlisted one no further than the guard.
     */
    @Test
    fun `an allow-listed browser origin reaches a session on both transports, and an unlisted one is refused`() = runBlocking {
        val base = start()

        val streamable = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders(origin = "https://ui.example")
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        assertEquals(HttpStatusCode.OK, streamable.status, streamable.bodyAsText())
        assertEquals("https://ui.example", streamable.headers[HttpHeaders.AccessControlAllowOrigin])
        assertNotNull(streamable.headers["Mcp-Session-Id"])
        assertContains(streamable.bodyAsText(), SERVER_NAME)

        val refused = http.post("$base$STREAMABLE_HTTP_PATH") {
            mcpHeaders(origin = "https://evil.example")
            contentType(ContentType.Application.Json)
            setBody(initialize)
        }
        assertEquals(HttpStatusCode.Forbidden, refused.status)

        // Legacy HTTP+SSE: the stream announces the message endpoint, and initialize is POSTed there.
        val lines = Channel<String?>(Channel.UNLIMITED)
        val stream = async {
            http.prepareGet("$base$LEGACY_SSE_PATH") { mcpHeaders(origin = "https://ui.example") }.execute { response ->
                lines.send("status: ${response.status.value}")
                val channel = response.bodyAsChannel()
                while (true) {
                    val line = channel.readLine()
                    lines.send(line)
                    if (line == null) break
                }
            }
        }
        try {
            withTimeout(10_000) {
                assertEquals("status: 200", lines.receive())
                val endpoint = legacyEndpoint(lines)
                val refusedMessage = http.post("$base$endpoint") {
                    mcpHeaders(origin = "https://evil.example")
                    contentType(ContentType.Application.Json)
                    setBody(initialize)
                }
                assertEquals(HttpStatusCode.Forbidden, refusedMessage.status)

                val message = http.post("$base$endpoint") {
                    mcpHeaders(origin = "https://ui.example")
                    contentType(ContentType.Application.Json)
                    setBody(initialize)
                }
                assertEquals(HttpStatusCode.Accepted, message.status, message.bodyAsText())
                assertEquals("https://ui.example", message.headers[HttpHeaders.AccessControlAllowOrigin])
                // The initialize result arrives on the stream: the session was reached, not just the route.
                var answered = false
                while (!answered) {
                    val line = lines.receive() ?: error("the stream ended before the initialize result")
                    answered = line.startsWith("data:") && SERVER_NAME in line && "\"id\":1" in line
                }
            }
        } finally {
            stream.cancel()
        }

        val refusedStream = http.prepareGet("$base$LEGACY_SSE_PATH") { mcpHeaders(origin = "https://evil.example") }
            .execute { it.status }
        assertEquals(HttpStatusCode.Forbidden, refusedStream)
    }
}
