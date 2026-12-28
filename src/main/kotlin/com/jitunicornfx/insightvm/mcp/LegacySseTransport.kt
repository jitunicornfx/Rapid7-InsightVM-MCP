package com.jitunicornfx.insightvm.mcp

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.sse.heartbeat
import io.ktor.server.sse.sse
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.SseServerTransport
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How long a legacy stream's end waits for its Server to close. */
private const val CLOSE_TIMEOUT_MILLIS = 1_000L

/** How often an open legacy stream is written to; well inside the idle limits proxies commonly use. */
private val HEARTBEAT_PERIOD = 30.seconds

/**
 * The legacy HTTP+SSE transport (GET [path] opens the event stream, POST [path]?sessionId=… carries
 * client messages), mounted so that it works for every client.
 *
 * The SDK's own `Route.mcp(path)` announces a *relative* endpoint (`?sessionId=…`). Browsers and the
 * TypeScript SDK resolve that against the stream URL (→ `/sse?sessionId=…`), but the Kotlin SDK client
 * resolves it against the stream URL's parent (→ `/?sessionId=…`), which 404s. Announcing the absolute
 * path removes the ambiguity. Otherwise this mirrors the SDK helper: one [Server] per connection, a
 * session map keyed by the transport's session id, entries removed when the server closes.
 *
 * The stream and its Server end together. The SDK helper waits for cancellation alone, so a Server
 * closed from outside (the `--http` session cap, [ServerGovernor]) left its stream handler suspended
 * and the Server reachable from it; here the stream ends, and the client sees it end. The other way
 * round, a stream that ends (the handler is cancelled) closes its Server, which the cap then stops
 * counting.
 *
 * Ktor notices that a client has gone only when a write to it fails, and an idle stream has no writes.
 * So a comment line is sent every [heartbeatPeriod], which clients ignore. A client that closed its
 * connection is noticed within a beat or two. One whose network simply vanished is noticed only when
 * TCP gives up on the unanswered write, which can take many minutes; until then the cap is the bound.
 *
 * Messages are reported to [governor] as use of the session, see [UseReportingTransport].
 *
 * Requires the Ktor `SSE` plugin to be installed (done by `mcpStreamableHttp`).
 */
internal fun Route.legacySseTransport(
    path: String,
    governor: ServerGovernor,
    maxRequestBodySize: Long = HttpSecurity.DEFAULT_MAX_BODY_BYTES,
    heartbeatPeriod: Duration = HEARTBEAT_PERIOD,
    newServer: () -> Server,
) {
    val transports = ConcurrentHashMap<String, SseServerTransport>()

    sse(path) {
        val transport = SseServerTransport(path, this, maxRequestBodySize)
        transports[transport.sessionId] = transport
        val server = newServer()
        val closed = CompletableDeferred<Unit>()
        server.onClose {
            transports.remove(transport.sessionId)
            closed.complete(Unit)
        }
        try {
            server.createSession(UseReportingTransport(transport, governor, server))
            heartbeat { period = heartbeatPeriod }
            closed.await()
        } finally {
            transports.remove(transport.sessionId)
            // Bounded: this also runs as the engine stops, which must not wait on a dead connection.
            if (!closed.isCompleted) {
                withContext(NonCancellable) { withTimeoutOrNull(CLOSE_TIMEOUT_MILLIS) { runCatching { server.close() } } }
            }
        }
    }

    post(path) {
        val sessionId = call.request.queryParameters["sessionId"]
        if (sessionId == null) {
            call.respond(HttpStatusCode.BadRequest, "sessionId query parameter is not provided")
            return@post
        }
        val transport = transports[sessionId]
        if (transport == null) {
            call.respond(HttpStatusCode.NotFound, "Session not found")
            return@post
        }
        transport.handlePostMessage(call)
    }
}

/**
 * [inner], telling [governor] when [server]'s client is heard from and while a request of its is in
 * progress.
 *
 * The POST that carries a legacy request is answered 202 at once and the result follows on the event
 * stream, so the HTTP request says nothing about how long the work takes. The messages do: a request is
 * in progress from its arrival until its response is sent, or until the client cancels it, since a
 * cancelled request gets no response.
 */
private class UseReportingTransport(
    private val inner: Transport,
    private val governor: ServerGovernor,
    private val server: Server,
) : Transport by inner {
    private val inProgress: MutableSet<RequestId> = ConcurrentHashMap.newKeySet()

    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) = inner.onMessage { message ->
        if (message is JSONRPCRequest) started(message.id) else governor.touch(server)
        try {
            block(message)
        } catch (e: Throwable) {
            if (message is JSONRPCRequest) ended(message.id)
            throw e
        }
        if (message is JSONRPCNotification) cancelledRequest(message)?.let(::ended)
    }

    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        try {
            inner.send(message, options)
        } finally {
            when (message) {
                is JSONRPCResponse -> ended(message.id)
                is JSONRPCError -> message.id?.let(::ended)
                else -> Unit
            }
        }
    }

    /** A client that reuses an id still in progress has it counted once, so one end clears it. */
    private fun started(id: RequestId) {
        if (inProgress.add(id)) governor.requestStarted(server)
    }

    private fun ended(id: RequestId) {
        if (inProgress.remove(id)) governor.requestEnded(server)
    }

    private fun cancelledRequest(message: JSONRPCNotification): RequestId? {
        if (message.method != "notifications/cancelled") return null
        val id = (message.params as? JsonObject)?.get("requestId") ?: return null
        return runCatching { McpJson.decodeFromJsonElement(RequestId.serializer(), id) }.getOrNull()
    }
}
