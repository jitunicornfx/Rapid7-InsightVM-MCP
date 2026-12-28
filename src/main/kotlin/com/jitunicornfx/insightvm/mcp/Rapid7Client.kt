package com.jitunicornfx.insightvm.mcp

import com.jitunicornfx.insightvm.mcp.catalog.ApiFamily
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.JsonElement
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * HTTP wrapper around the two InsightVM API families.
 *
 *  - Security Console (v3): HTTP Basic authentication, optional `Token` 2FA header, operator-chosen
 *    TLS trust ([TlsSupport]).
 *  - Cloud Integrations (v4): `X-Api-Key` against the regional Insight Platform host.
 *
 * Responses are never thrown on non-2xx; bodies are streamed through a size cap that stops the
 * transfer, so a hostile or runaway response cannot exhaust memory; redirects are never followed
 * (a 3xx could otherwise bounce credentials to an arbitrary `Location`).
 *
 * Each family has two clients that differ only in how they treat a dropped connection; see
 * [FamilyClients].
 */
class Rapid7Client(
    private val config: Config,
    consoleEngine: HttpClientEngine? = null,
    cloudEngine: HttpClientEngine? = null,
    private val warn: (String) -> Unit = { System.err.println(it) },
) : AutoCloseable {

    /**
     * Raw HTTP result. Exactly one of [text] / [bytes] is set for non-empty bodies: [bytes] holds a
     * body that must not be read as text (a non-textual content type, or a success body the catalog
     * marks binary), exactly as received.
     */
    data class ApiResponse(
        val status: Int,
        val ok: Boolean,
        val contentType: String?,
        val text: String? = null,
        val bytes: ByteArray? = null,
        val truncated: Boolean = false,
        val limitBytes: Long = 0,
    )

    /**
     * The clients of one API family.
     *
     * OkHttp sends a request again, without telling the caller, when a reused connection drops. For
     * [read] that is wanted: servers close idle connections all the time. For [write] it could start
     * a second scan or create a duplicate record, because the server may have acted on the request
     * before the connection dropped. So [write] never re-sends, after a drop or a 503. It also
     * never picks up an idle connection, or an ordinary write would fail whenever the server had just
     * closed one.
     */
    private class FamilyClients(val read: HttpClient, val write: HttpClient) : AutoCloseable {
        override fun close() {
            read.close()
            write.close()
        }
    }

    private val consoleHttp: FamilyClients? = config.console?.let { console ->
        // The OkHttp client is built eagerly (engine { config { } } runs lazily on first use) so TLS
        // misconfiguration fails — and the insecure-mode banner prints — at startup.
        if (consoleEngine != null) mockClients(consoleEngine)
        else okHttpClients(OkHttpClient.Builder().also { TlsSupport.apply(it, console, warn) }.build())
    }

    private val cloudHttp: FamilyClients? = config.cloud?.let {
        if (cloudEngine != null) mockClients(cloudEngine) else okHttpClients(OkHttpClient())
    }

    /** One client serves both roles: an injected engine has no connections to drop. */
    private fun mockClients(engine: HttpClientEngine): FamilyClients =
        HttpClient(engine) { configureClient() }.let { FamilyClients(read = it, write = it) }

    /** Both clients come from [base], so TLS trust and host name checks cannot differ between them. */
    private fun okHttpClients(base: OkHttpClient): FamilyClients {
        val unpooled = base.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            // OkHttp also re-sends after a 503 with `Retry-After: 0`, whatever the retry setting below
            // says, and a proxy can answer that after the console has acted. Nothing here reads the header.
            .addNetworkInterceptor { chain -> chain.proceed(chain.request()).newBuilder().removeHeader("Retry-After").build() }
            .build()
        return FamilyClients(
            read = HttpClient(OkHttp) {
                engine { preconfigured = base }
                configureClient()
            },
            write = HttpClient(OkHttp) {
                engine {
                    preconfigured = unpooled
                    // It has to be set here: Ktor turns the retry back on over a preconfigured client.
                    config { retryOnConnectionFailure(false) }
                }
                configureClient()
            },
        )
    }

    private fun HttpClientConfig<*>.configureClient() {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = config.requestTimeoutMillis
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = config.requestTimeoutMillis
        }
    }

    private val basicAuthHeader: String? = config.console?.let {
        "Basic " + Base64.getEncoder().encodeToString("${it.username}:${it.password}".toByteArray(Charsets.UTF_8))
    }

    fun baseUrlFor(family: ApiFamily): String = when (family) {
        ApiFamily.CONSOLE -> config.console?.baseUrl
        ApiFamily.CLOUD -> config.cloud?.baseUrl
    } ?: throw IllegalStateException("${family.displayName} is not configured.")

    private fun httpFor(family: ApiFamily, readOnly: Boolean): HttpClient {
        val clients = when (family) {
            ApiFamily.CONSOLE -> consoleHttp
            ApiFamily.CLOUD -> cloudHttp
        } ?: throw IllegalStateException("${family.displayName} is not configured.")
        return if (readOnly) clients.read else clients.write
    }

    /**
     * Perform a request against [family]. This is the only way a request is made: the target is
     * always the configured base URL plus a catalog path, never a URL taken from a response.
     *
     * @param path path beginning with `/`, already percent-encoded (see [seg]).
     * @param query query parameters; repeated keys are sent as repeated parameters.
     * @param jsonBody optional JSON body (takes precedence over [rawBody]).
     * @param rawBody optional raw string body sent with [rawContentType].
     * @param accept value of the `Accept` header; defaults to JSON.
     * @param expectBinary the catalog marks the success body a file (`CatalogResponses.binary`): a 2xx
     *   body is kept as bytes whatever its content type says. An error body is still text.
     * @param readOnly whether the request may be sent again after a dropped connection
     *   ([FamilyClients]). The catalog knows which POSTs only search; without it, only a GET is a read.
     */
    suspend fun request(
        family: ApiFamily,
        method: HttpMethod,
        path: String,
        query: Map<String, List<String>> = emptyMap(),
        jsonBody: JsonElement? = null,
        rawBody: String? = null,
        rawContentType: ContentType = ContentType.Text.Plain,
        accept: ContentType = ContentType.Application.Json,
        expectBinary: Boolean = false,
        readOnly: Boolean = method == HttpMethod.Get,
    ): ApiResponse {
        require(path.startsWith("/")) { "path must start with '/'" }
        return httpFor(family, readOnly).prepareRequest(baseUrlFor(family) + path) {
            this.method = method
            applyAuth(family)
            header(HttpHeaders.Accept, accept.toString())
            url {
                query.forEach { (key, values) -> values.forEach { value -> parameters.append(key, value) } }
            }
            when {
                jsonBody != null -> {
                    contentType(ContentType.Application.Json)
                    setBody(JsonCodec.compact.encodeToString(JsonElement.serializer(), jsonBody))
                }
                rawBody != null -> {
                    contentType(rawContentType)
                    setBody(rawBody)
                }
            }
        }.execute { it.toApiResponse(expectBinary) }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.applyAuth(family: ApiFamily) {
        when (family) {
            ApiFamily.CONSOLE -> {
                header(HttpHeaders.Authorization, basicAuthHeader)
                config.console?.twoFactorToken?.let { header("Token", it) }
            }
            ApiFamily.CLOUD -> header("X-Api-Key", config.cloud?.apiKey)
        }
    }

    /**
     * Read this response through the [Config.maxResponseBytes] cap.
     *
     * Only ever call this inside `prepareRequest(...).execute { }`. There the body is still the live
     * socket stream, so [readCapped] stops the transfer at the cap and its `cancel` aborts the rest.
     * `request()` instead has Ktor save the ENTIRE body to memory before returning, which leaves the
     * cap trimming bytes the heap has already paid for — twice over, once buffered and once copied.
     *
     * The body becomes text when its content type is textual (or absent), and bytes otherwise. A
     * success body of an [expectBinary] operation is bytes whatever its label: download_report serves
     * a report, usually GZip, under the `application/json;charset=UTF-8` its spec declares.
     */
    private suspend fun HttpResponse.toApiResponse(expectBinary: Boolean): ApiResponse {
        val limit = config.maxResponseBytes
        val (read, truncated) = readCapped(bodyAsChannel(), limit)
        val ct = contentType()
        val ok = status.value in 200..299
        val textual = !(expectBinary && ok) && (ct == null || isTextual(ct))
        // Only text is decoded, so only text can end mid-character, and only when the cap split it.
        // Bytes are returned exactly as received, so a descriptor's size and SHA-256 describe what
        // the console sent.
        val text = if (!textual) null else {
            val charset = charsetOf(ct)
            (if (truncated && charset == Charsets.UTF_8) trimIncompleteUtf8(read) else read).toString(charset)
        }
        return ApiResponse(
            status = status.value,
            ok = ok,
            contentType = ct?.toString(),
            text = text,
            bytes = if (textual) null else read,
            truncated = truncated,
            limitBytes = limit,
        )
    }

    private fun charsetOf(ct: ContentType?): java.nio.charset.Charset =
        ct?.parameter("charset")?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8

    override fun close() {
        consoleHttp?.close()
        cloudHttp?.close()
    }

    companion object {
        /**
         * Whether a body labelled [ct] is read as text. The one classifier: the catalog generator marks
         * an operation binary by it, so the catalog and the client cannot disagree about a label.
         */
        internal fun isTextual(ct: ContentType): Boolean {
            val type = ct.contentType.lowercase()
            val sub = ct.contentSubtype.lowercase()
            return type == "text" || sub.contains("json") || sub.contains("xml") || sub.contains("javascript") ||
                sub == "x-www-form-urlencoded"
        }

        /**
         * Drop a trailing incomplete UTF-8 sequence, so decoding a body that the cap split
         * mid-character cannot produce a U+FFFD replacement (and cannot corrupt the final record of
         * an exported file). Scans back at most three bytes; a well-formed body is returned as-is.
         */
        internal fun trimIncompleteUtf8(bytes: ByteArray): ByteArray {
            if (bytes.isEmpty()) return bytes
            // Walk back over continuation bytes (10xxxxxx) to the sequence's lead byte.
            var lead = bytes.size - 1
            while (lead >= 0 && (bytes[lead].toInt() and 0xC0) == 0x80) {
                if (bytes.size - lead > 4) return bytes // more continuations than any sequence allows
                lead--
            }
            if (lead < 0) return bytes
            val b = bytes[lead].toInt() and 0xFF
            val expected = when {
                b and 0x80 == 0x00 -> 1
                b and 0xE0 == 0xC0 -> 2
                b and 0xF0 == 0xE0 -> 3
                b and 0xF8 == 0xF0 -> 4
                else -> return bytes // not a valid lead byte; leave it alone
            }
            return if (lead + expected > bytes.size) bytes.copyOf(lead) else bytes
        }

        /** Read at most [limit] bytes from [channel]; returns the bytes and whether more remained. */
        internal suspend fun readCapped(channel: ByteReadChannel, limit: Long): Pair<ByteArray, Boolean> {
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var truncated = false
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read < 0) break
                if (read == 0) continue
                // Long arithmetic: `limit` comes from configuration and can exceed Int.MAX_VALUE,
                // where narrowing the remaining room would wrap negative and throw on write().
                val remaining: Long = limit - out.size()
                if (read > remaining) {
                    // Safe narrowing: remaining < read <= buffer.size.
                    out.write(buffer, 0, remaining.toInt())
                    truncated = true
                    channel.cancel(null)
                    break
                }
                out.write(buffer, 0, read)
                if (out.size() >= limit) {
                    // Exactly at the cap: the body is only truncated if at least one more byte follows.
                    truncated = channel.readAvailable(buffer, 0, 1) > 0
                    channel.cancel(null)
                    break
                }
            }
            return out.toByteArray() to truncated
        }
    }
}
