package com.jitunicornfx.insightvm.mcp

import com.jitunicornfx.insightvm.mcp.catalog.ApiFamily
import com.jitunicornfx.insightvm.mcp.testutil.MeteredBody
import com.jitunicornfx.insightvm.mcp.testutil.TEST_CLOUD
import com.jitunicornfx.insightvm.mcp.testutil.TEST_CONSOLE
import com.jitunicornfx.insightvm.mcp.testutil.testConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Rapid7ClientTest {

    private fun engine(status: HttpStatusCode = HttpStatusCode.OK, body: String = "{}", contentType: String = "application/json", bytes: ByteArray? = null) =
        MockEngine { _ ->
            if (bytes != null) respond(bytes, status, headersOf(HttpHeaders.ContentType, contentType))
            else respond(body, status, headersOf(HttpHeaders.ContentType, contentType))
        }

    @Test
    fun `console requests carry basic auth, 2fa token, accept and query`() = runBlocking {
        val e = engine()
        val config = testConfig(console = TEST_CONSOLE.copy(twoFactorToken = "otp"))
        val client = Rapid7Client(config, consoleEngine = e, cloudEngine = engine())
        val r = client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/api/3/sites", query = mapOf("sort" to listOf("a", "b"), "page" to listOf("0")))
        assertTrue(r.ok)
        assertEquals(200, r.status)
        val req = e.requestHistory.single()
        assertEquals("https://console.test:3780/api/3/sites?sort=a&sort=b&page=0", req.url.toString())
        assertEquals("Basic YXBpLXVzZXI6czNjcmV0", req.headers[HttpHeaders.Authorization])
        assertEquals("otp", req.headers["Token"])
        assertEquals("application/json", req.headers[HttpHeaders.Accept])
        assertNull(req.headers["X-Api-Key"])
        client.close()
    }

    @Test
    fun `cloud requests carry the api key and json body`() = runBlocking {
        val e = engine()
        val client = Rapid7Client(testConfig(), consoleEngine = engine(), cloudEngine = e)
        client.request(ApiFamily.CLOUD, HttpMethod.Post, "/v4/integration/assets", jsonBody = buildJsonObject { put("asset", "x") })
        val req = e.requestHistory.single()
        assertEquals("https://us.api.insight.rapid7.com/vm/v4/integration/assets", req.url.toString())
        assertEquals(TEST_CLOUD.apiKey, req.headers["X-Api-Key"])
        assertNull(req.headers["Token"])
        val body = req.body as TextContent
        assertEquals("""{"asset":"x"}""", body.text)
        assertEquals(ContentType.Application.Json, body.contentType.withoutParameters())
        client.close()
    }

    @Test
    fun `raw bodies use the given content type`() = runBlocking {
        val e = engine(contentType = "text/plain", body = "ok")
        val client = Rapid7Client(testConfig(), consoleEngine = e, cloudEngine = engine())
        val r = client.request(ApiFamily.CONSOLE, HttpMethod.Post, "/api/3/administration/commands", rawBody = "help", rawContentType = ContentType.Text.Plain, accept = ContentType.Text.Plain)
        assertEquals("ok", r.text)
        assertNull(r.bytes)
        val body = e.requestHistory.single().body as TextContent
        assertEquals("help", body.text)
        assertEquals(ContentType.Text.Plain, body.contentType.withoutParameters())
        assertEquals("text/plain", e.requestHistory.single().headers[HttpHeaders.Accept])
        client.close()
    }

    @Test
    fun `unconfigured family is refused before any request`() = runBlocking {
        val client = Rapid7Client(testConfig(console = null), cloudEngine = engine())
        assertFailsWith<IllegalStateException> { client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/x") }
        assertFailsWith<IllegalStateException> { client.baseUrlFor(ApiFamily.CONSOLE) }
        assertEquals("https://us.api.insight.rapid7.com/vm", client.baseUrlFor(ApiFamily.CLOUD))
        client.close()
    }

    @Test
    fun `path must be absolute`() = runBlocking {
        val client = Rapid7Client(testConfig(), consoleEngine = engine(), cloudEngine = engine())
        assertFailsWith<IllegalArgumentException> { client.request(ApiFamily.CONSOLE, HttpMethod.Get, "api/3/sites") }
        client.close()
    }

    @Test
    fun `redirects are not followed`() = runBlocking {
        val e = MockEngine { respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://evil.example/")) }
        val client = Rapid7Client(testConfig(), consoleEngine = e, cloudEngine = engine())
        val r = client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/api/3/sites")
        assertEquals(302, r.status)
        assertFalse(r.ok)
        assertEquals(1, e.requestHistory.size)
        client.close()
    }

    @Test
    fun `binary responses are returned as bytes and textual ones as text`() = runBlocking {
        val zip = byteArrayOf(0x50, 0x4B, 3, 4)
        val client = Rapid7Client(testConfig(), consoleEngine = engine(bytes = zip, contentType = "application/zip"), cloudEngine = engine(body = "<x/>", contentType = "application/xml; charset=ISO-8859-1"))
        val bin = client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/api/3/administration/logs")
        assertContentEquals(zip, bin.bytes)
        assertNull(bin.text)
        val xml = client.request(ApiFamily.CLOUD, HttpMethod.Get, "/admin/health")
        assertEquals("<x/>", xml.text)
        assertNull(xml.bytes)
        client.close()
    }

    /**
     * Regression: the catalog's binary flag had no reader, so the client chose text or bytes from the
     * label alone and download_report's gzip, labelled `application/json;charset=UTF-8`, was decoded
     * as UTF-8. A success body of a binary operation is now kept as received; an error body is the
     * console's JSON message and is still text.
     */
    @Test
    fun `a binary operation's success body is kept as bytes whatever its label`() = runBlocking {
        val gzip = byteArrayOf(0x1F, 0x8B.toByte(), 8, 0, 0xE2.toByte(), 0x82.toByte())
        val ok = Rapid7Client(testConfig(), consoleEngine = engine(bytes = gzip, contentType = "application/json;charset=UTF-8"), cloudEngine = engine())
        val bin = ok.request(ApiFamily.CONSOLE, HttpMethod.Get, "/api/3/reports/1/history/latest/output", expectBinary = true)
        assertContentEquals(gzip, bin.bytes)
        assertNull(bin.text)
        val asText = ok.request(ApiFamily.CONSOLE, HttpMethod.Get, "/api/3/reports/1/history/latest/output")
        assertNull(asText.bytes, "without the flag the label decides, as before")
        ok.close()

        val missing = Rapid7Client(testConfig(), consoleEngine = engine(HttpStatusCode.NotFound, """{"message":"gone"}""", "application/json;charset=UTF-8"), cloudEngine = engine())
        val error = missing.request(ApiFamily.CONSOLE, HttpMethod.Get, "/api/3/reports/1/history/9/output", expectBinary = true)
        assertEquals("""{"message":"gone"}""", error.text)
        assertNull(error.bytes)
        missing.close()
    }

    /**
     * A capped binary body is returned exactly as received. Only text is decoded, so only text has a
     * split trailing character to drop; trimming bytes would make the descriptor's size and SHA-256
     * describe something the console never sent.
     */
    @Test
    fun `a truncated binary body is not trimmed as if it were UTF-8`() = runBlocking {
        // 0xE2 0x82 is the start of a three-byte sequence, which a UTF-8 trim would drop.
        val body = byteArrayOf(0x1F, 0x8B.toByte(), 8, 0xE2.toByte(), 0x82.toByte(), 0xAC.toByte(), 1, 2)
        val labelled = Rapid7Client(testConfig(maxResponseBytes = 5), consoleEngine = engine(bytes = body, contentType = "application/json;charset=UTF-8"), cloudEngine = engine(bytes = body, contentType = "application/zip"))
        val report = labelled.request(ApiFamily.CONSOLE, HttpMethod.Get, "/x", expectBinary = true)
        assertTrue(report.truncated)
        assertContentEquals(body.copyOf(5), report.bytes)
        val zip = labelled.request(ApiFamily.CLOUD, HttpMethod.Get, "/x")
        assertContentEquals(body.copyOf(5), zip.bytes)
        labelled.close()
    }

    @Test
    fun `response bodies are capped`() = runBlocking {
        val big = "y".repeat(5000)
        val client = Rapid7Client(testConfig(maxResponseBytes = 100), consoleEngine = engine(body = big, contentType = "text/plain"), cloudEngine = engine(body = "z".repeat(100), contentType = "text/plain"))
        val r = client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/x")
        assertTrue(r.truncated)
        assertEquals(100, r.text!!.length)
        assertEquals(100, r.limitBytes)
        val exact = client.request(ApiFamily.CLOUD, HttpMethod.Get, "/x")
        assertFalse(exact.truncated)
        assertEquals(100, exact.text!!.length)
        client.close()
    }

    /**
     * Regression: request() had Ktor save the whole body to memory before readCapped saw a byte, so
     * the cap only trimmed what the heap had already paid for — a console streaming a large log
     * download or report was an OutOfMemoryError. Read as a stream, the cap stops the transfer.
     */
    @Test
    fun `the response cap stops the transfer rather than trimming a buffered body`() = runBlocking {
        val limit = 1L * 1024 * 1024
        val body = MeteredBody(totalBytes = 64L * 1024 * 1024)
        val e = MockEngine { respond(body.channel(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/octet-stream")) }
        val client = Rapid7Client(testConfig(maxResponseBytes = limit), consoleEngine = e, cloudEngine = engine())

        val r = client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/api/3/administration/logs")

        assertTrue(r.truncated)
        assertEquals(limit.toInt(), r.bytes!!.size)
        assertTrue(body.wasStreamed(kept = limit), "${body.produced.get()} of ${body.totalBytes} bytes were pulled to return $limit")
        client.close()
    }

    @Test
    fun `readCapped edge cases`() = runBlocking {
        val (empty, t0) = Rapid7Client.readCapped(ByteReadChannel(ByteArray(0)), 10)
        assertEquals(0, empty.size); assertFalse(t0)
        val (small, t1) = Rapid7Client.readCapped(ByteReadChannel("abc".toByteArray()), 10)
        assertEquals("abc", small.toString(Charsets.UTF_8)); assertFalse(t1)
        val (cut, t2) = Rapid7Client.readCapped(ByteReadChannel(ByteArray(100_000) { 1 }), 1000)
        assertEquals(1000, cut.size); assertTrue(t2)
    }

    @Test
    fun `readCapped does not overflow on a limit above Int MAX_VALUE`() = runBlocking {
        // (limit - out.size()) narrowed to Int wraps negative above 2^31 and throws on write().
        val (bytes, truncated) = Rapid7Client.readCapped(ByteReadChannel(ByteArray(50_000) { 7 }), 3_000_000_000L)
        assertEquals(50_000, bytes.size)
        assertFalse(truncated)
    }

    @Test
    fun `trimIncompleteUtf8 drops only a split trailing sequence`() {
        // One 2-byte, one 3-byte and one 4-byte sequence, cut at every position inside each.
        for (sample in listOf("eé", "e€", "e😀")) {
            val full = sample.toByteArray(Charsets.UTF_8)
            assertContentEquals(full, Rapid7Client.trimIncompleteUtf8(full), "complete input is untouched")
            for (cut in 2 until full.size) {
                val trimmed = Rapid7Client.trimIncompleteUtf8(full.copyOf(cut)).toString(Charsets.UTF_8)
                assertEquals("e", trimmed, "split at $cut of $sample")
                assertFalse(trimmed.contains('�'))
            }
        }
        assertContentEquals(ByteArray(0), Rapid7Client.trimIncompleteUtf8(ByteArray(0)))
        assertContentEquals("abc".toByteArray(), Rapid7Client.trimIncompleteUtf8("abc".toByteArray()))
        // A continuation run longer than any sequence is left alone rather than eaten.
        val stray = ByteArray(6) { 0x80.toByte() }
        assertContentEquals(stray, Rapid7Client.trimIncompleteUtf8(stray))
    }

    @Test
    fun `a truncated body never ends in a replacement character`() = runBlocking {
        // The cap lands mid-euro-sign: 3 bytes of it, capped at 2.
        val body = "aa€".toByteArray(Charsets.UTF_8)
        val e = MockEngine { respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json")) }
        val client = Rapid7Client(testConfig(maxResponseBytes = 4), consoleEngine = e, cloudEngine = engine())
        val r = client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/x")
        assertTrue(r.truncated)
        assertEquals("aa", r.text)
        client.close()
    }

    @Test
    fun `isTextual classification`() {
        assertTrue(Rapid7Client.isTextual(ContentType.parse("text/html")))
        assertTrue(Rapid7Client.isTextual(ContentType.parse("application/json")))
        assertTrue(Rapid7Client.isTextual(ContentType.parse("application/problem+json")))
        assertTrue(Rapid7Client.isTextual(ContentType.parse("application/javascript")))
        assertTrue(Rapid7Client.isTextual(ContentType.parse("application/x-www-form-urlencoded")))
        assertFalse(Rapid7Client.isTextual(ContentType.parse("application/zip")))
        assertFalse(Rapid7Client.isTextual(ContentType.parse("image/png")))
    }

    /**
     * A plain HTTP server on loopback that counts what arrives. It reads each request whole, then
     * [onRequest] says whether to answer it and whether to close the connection.
     */
    private class LoopbackServer(private val onRequest: (String) -> Reaction) : AutoCloseable {
        enum class Reaction { ANSWER, REDIRECT, UNAVAILABLE_RETRY_NOW, ANSWER_THEN_CLOSE, DROP }

        private val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        private val connectionCount = AtomicInteger()
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val connections: Int get() = connectionCount.get()
        val url: String = "http://127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val connection = runCatching { socket.accept() }.getOrNull() ?: break
                    connectionCount.incrementAndGet()
                    thread(isDaemon = true) { runCatching { connection.use(::serve) } }
                }
            }
        }

        private fun serve(connection: Socket) {
            val input = connection.getInputStream()
            while (true) {
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().also { if (it < 0) return }.toChar())
                val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                input.readNBytes(length)
                val line = head.lines().first().substringBeforeLast(' ')
                requests += line
                val reaction = onRequest(line)
                if (reaction == Reaction.DROP) return
                connection.getOutputStream().apply {
                    val status = when (reaction) {
                        Reaction.REDIRECT -> "302 Found\r\nLocation: /elsewhere"
                        Reaction.UNAVAILABLE_RETRY_NOW -> "503 Service Unavailable\r\nRetry-After: 0"
                        else -> "200 OK"
                    }
                    write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
                    flush()
                }
                if (reaction == Reaction.ANSWER_THEN_CLOSE) return
            }
        }

        override fun close() = socket.close()
    }

    private fun loopbackClient(server: LoopbackServer) = Rapid7Client(
        testConfig(console = TEST_CONSOLE.copy(baseUrl = server.url), cloud = TEST_CLOUD.copy(baseUrl = server.url)),
    )

    /**
     * Regression: OkHttp sent a request again when a reused connection dropped after the server had
     * read it, so a scan start or a create could run twice while the caller saw one success.
     */
    @Test
    fun `a write whose connection drops reaches the server exactly once`() = runBlocking {
        for (family in ApiFamily.entries) {
            for (method in listOf(HttpMethod.Post, HttpMethod.Put, HttpMethod.Delete)) {
                LoopbackServer { if (it.endsWith("/op")) LoopbackServer.Reaction.DROP else LoopbackServer.Reaction.ANSWER }.use { server ->
                    loopbackClient(server).use { client ->
                        // Leave a connection open from a read and from a write; neither may be picked up.
                        client.request(family, HttpMethod.Get, "/warm")
                        client.request(family, HttpMethod.Post, "/warm", jsonBody = buildJsonObject { })
                        assertFailsWith<IOException> { client.request(family, method, "/op", jsonBody = buildJsonObject { put("a", 1) }) }
                        assertEquals(listOf("GET /warm", "POST /warm", "${method.value} /op"), server.requests.toList(), "$family")
                    }
                }
            }
        }
    }

    /** OkHttp answers a 503 with `Retry-After: 0` by sending again, whatever its connection retry setting says. */
    @Test
    fun `a write answered 503 with an immediate Retry-After is not sent again`() = runBlocking {
        for (family in ApiFamily.entries) {
            LoopbackServer { LoopbackServer.Reaction.UNAVAILABLE_RETRY_NOW }.use { server ->
                loopbackClient(server).use { client ->
                    val response = client.request(family, HttpMethod.Post, "/op", jsonBody = buildJsonObject { })
                    assertEquals(503, response.status)
                    assertEquals(listOf("POST /op"), server.requests.toList(), "$family")
                }
            }
        }
    }

    /** Turning the re-send off alone would break this: the next write would pick up the closed connection. */
    @Test
    fun `writes succeed against a server that closes the connection after each reply`() = runBlocking {
        LoopbackServer { LoopbackServer.Reaction.ANSWER_THEN_CLOSE }.use { server ->
            loopbackClient(server).use { client ->
                for (family in ApiFamily.entries) {
                    repeat(5) { assertTrue(client.request(family, HttpMethod.Post, "/op", jsonBody = buildJsonObject { }).ok) }
                }
                assertEquals(List(10) { "POST /op" }, server.requests.toList())
            }
        }
    }

    @Test
    fun `reads reuse a connection and are sent again when it drops`() = runBlocking {
        val dropped = AtomicInteger()
        LoopbackServer { line ->
            if (line.endsWith("/op") && dropped.getAndIncrement() == 0) LoopbackServer.Reaction.DROP else LoopbackServer.Reaction.ANSWER
        }.use { server ->
            loopbackClient(server).use { client ->
                client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/warm")
                client.request(ApiFamily.CONSOLE, HttpMethod.Get, "/warm")
                assertEquals(1, server.connections)
                // A search is a POST that only reads, which the catalog tells the client.
                assertTrue(client.request(ApiFamily.CONSOLE, HttpMethod.Post, "/op", jsonBody = buildJsonObject { }, readOnly = true).ok)
                assertEquals(listOf("GET /warm", "GET /warm", "POST /op", "POST /op"), server.requests.toList())
            }
        }
    }

    @Test
    fun `reads and writes share redirect, timeout and close behaviour`() = runBlocking {
        LoopbackServer { line ->
            if (line.endsWith("/slow")) Thread.sleep(3_000)
            if (line.endsWith("/moved")) LoopbackServer.Reaction.REDIRECT else LoopbackServer.Reaction.ANSWER
        }.use { server ->
            val config = testConfig(console = TEST_CONSOLE.copy(baseUrl = server.url)).copy(requestTimeoutMillis = 500)
            val client = Rapid7Client(config)
            for (method in listOf(HttpMethod.Get, HttpMethod.Post)) {
                assertEquals(302, client.request(ApiFamily.CONSOLE, method, "/moved").status)
                assertFailsWith<IOException>("$method") { client.request(ApiFamily.CONSOLE, method, "/slow") }
            }
            assertFalse(server.requests.any { it.endsWith("/elsewhere") })
            client.close()
            for (method in listOf(HttpMethod.Get, HttpMethod.Post)) {
                assertFailsWith<CancellationException>("$method") { client.request(ApiFamily.CONSOLE, method, "/x") }
            }
        }
    }

    @Test
    fun `real OkHttp engines are constructed for both families`() {
        // No network call is made; this covers the production engine branch including TLS customisation.
        val warnings = mutableListOf<String>()
        val caPath = java.nio.file.Paths.get(javaClass.getResource("/tls/test-ca.pem")!!.toURI()).toString()
        val withCa = Rapid7Client(testConfig(console = TEST_CONSOLE.copy(caCertPath = caPath)), warn = warnings::add)
        withCa.close()
        assertTrue(warnings.isEmpty())
        val insecure = Rapid7Client(testConfig(console = TEST_CONSOLE.copy(insecureTls = true)), warn = warnings::add)
        insecure.close()
        assertEquals(listOf(TlsSupport.INSECURE_BANNER), warnings)
        Rapid7Client(testConfig()).close()
    }
}
