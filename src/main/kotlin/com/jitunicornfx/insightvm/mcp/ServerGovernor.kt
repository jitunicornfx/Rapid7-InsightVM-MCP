package com.jitunicornfx.insightvm.mcp

import io.ktor.http.HttpMethod
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Caps how many MCP [Server]s the `--http` transport keeps alive, closing the least recently
 * used when a new one would pass [maxLive].
 *
 * Both HTTP transports build a Server for every session: Streamable HTTP for every POST that carries
 * no `Mcp-Session-Id`, the legacy transport for every event stream. Before SDK 0.16 the SDK forgot a
 * Streamable HTTP session only when the client sent DELETE, and most clients simply exit, so a
 * long-running `--http` server kept one Server per reconnect for the rest of its life. Since 0.16 it also
 * drops a Streamable HTTP session after 30 idle minutes and caps them at 10,000 (refusing more with
 * 503); neither bounds a burst of reconnects inside that window, or the legacy transport at all, so
 * this much smaller cap stays the bound.
 *
 * A limit that refused new sessions would turn abandoned ones into a lock-out until they idled out.
 * Closing one instead bounds memory and keeps the server open to new clients. Closing a Server closes
 * its session and the SDK forgets its id, so
 * a client that does come back with it gets 404, which the Streamable HTTP specification answers by
 * initializing again; a legacy client sees its event stream end.
 *
 * The victim is chosen by last use, not by age. The client that connected first is often the one still
 * working, while the sessions behind it were left by clients that exited; closing by age cut off the
 * working one, and any call it had in flight, and kept the dead ones. A session with a request in
 * progress is passed over, unless every session has one: the cap must hold even then. An open event
 * stream is not a request in progress. It can stay open for hours after its client stopped caring, so
 * counting it would make an abandoned stream impossible to evict.
 *
 * A Server whose session ends (a DELETE, the SDK's idle limit, or a legacy stream the server sees end)
 * leaves the count at once. A client that merely went away stays counted until one of those happens or
 * it is evicted. For a legacy stream that takes a failed heartbeat (see [legacySseTransport]).
 *
 * A Server whose session never initialized is evicted before any that did. The SDK builds one for
 * every sessionless POST before it reads the body, so a probe or a buggy client posting anything but
 * `initialize` gets a Server too, answered 400 and never registered. SDK 0.17 closes it right after the
 * refusal (measured), but it counts until then, and each one past the cap closed a real client.
 * Among the uninitialized, the least recently used goes first — a real client is uninitialized only for its handshake — and the newcomer itself is never its own victim.
 */
internal class ServerGovernor(
    val maxLive: Int,
    /** Where evicted Servers are closed: the runtime's own scope, cancelled at shutdown. */
    private val scope: CoroutineScope,
) {
    init {
        require(maxLive >= 1) { "maxLive must be at least 1" }
    }

    private class Use(var initialized: Boolean = false, var requestsInProgress: Int = 0)

    /** Ordered by last use, least recent first: [touch] moves an entry to the end. Guarded by itself. */
    private val live = LinkedHashMap<Server, Use>()

    /** How many Servers are currently counted against [maxLive]. */
    val liveCount: Int get() = synchronized(live) { live.size }

    /** Count [server] against the cap, closing the least recently used if it is now passed; returns [server]. */
    fun admit(server: Server): Server {
        server.onClose { release(server) }
        // Each Server here has exactly one session. Ending it (DELETE, a closed legacy stream) does not
        // close the Server, so watch the session too.
        val watching = AtomicBoolean(false)
        server.onConnect {
            if (watching.compareAndSet(false, true)) {
                server.sessions.values.forEach { session ->
                    session.onClose { release(server) }
                    // onInitialized chains onto any earlier handler (the update notifier's), it does not replace it.
                    session.onInitialized { markInitialized(server) }
                }
            }
        }
        val evicted = synchronized(live) {
            live[server] = Use()
            buildList {
                while (live.size > maxLive) {
                    // Never empty: live holds at least two when over a cap of one or more.
                    val others = live.entries.filter { it.key !== server }
                    val victim = (
                        others.firstOrNull { !it.value.initialized && it.value.requestsInProgress == 0 }
                            ?: others.firstOrNull { it.value.requestsInProgress == 0 }
                            ?: others.first()
                        ).key
                    live.remove(victim)
                    add(victim)
                }
            }
        }
        // Released above rather than by its onClose: Server.close() stops at the first session that
        // fails to close, before its own onClose callbacks run.
        evicted.forEach { victim -> scope.launch { runCatching { victim.close() } } }
        return server
    }

    /** Note that [server]'s client was just heard from. Does nothing once the Server is no longer counted. */
    fun touch(server: Server) {
        synchronized(live) { live.remove(server)?.let { live[server] = it } }
    }

    /** A request of [server]'s client has started; pair with [requestEnded]. */
    fun requestStarted(server: Server) = use(server, +1)

    /** The request has ended. This counts as use too: the client has just been given its answer. */
    fun requestEnded(server: Server) = use(server, -1)

    private fun use(server: Server, change: Int) {
        synchronized(live) {
            touch(server)
            live[server]?.let { it.requestsInProgress += change }
        }
    }

    /**
     * The live Server that answers to [sessionId], the `Mcp-Session-Id` of a Streamable HTTP session.
     *
     * The id is the transport's. `Server.sessions` is keyed by an id of the SDK's own that no client
     * sees (measured on SDK 0.16.0 and 0.17.0). The transport is asked each time rather than a second
     * map kept: it has no id until `initialize` is answered, there are few Servers to ask, and a map
     * would have to be cleaned on every way a session can end.
     */
    fun streamableSession(sessionId: String): Server? =
        synchronized(live) { live.keys.toList() }.firstOrNull { server ->
            server.sessions.values.any { (it.transport as? StreamableHttpServerTransport)?.sessionId == sessionId }
        }

    private fun markInitialized(server: Server) {
        synchronized(live) { live[server]?.initialized = true }
    }

    private fun release(server: Server) {
        synchronized(live) { live.remove(server) }
    }
}

/**
 * Report every request on the Streamable HTTP route [path] to [governor] as use of its session.
 *
 * Call it after [installTransportSecurity] and before the MCP routes. It runs in the Call phase, which
 * the guard never lets a refused request reach, so a caller without the token cannot keep a session
 * alive; and interceptors of one phase run in the order they were added, so it wraps the routes.
 *
 * The SDK answers a POST only when its result is ready, so a POST in the pipeline is a request in
 * progress. A GET is the client's event stream: opening it is use, holding it open is not.
 */
internal fun Application.trackStreamableSessionUse(governor: ServerGovernor, path: String) {
    intercept(ApplicationCallPipeline.Call) {
        val server = call.request.header("Mcp-Session-Id")
            ?.takeIf { call.request.path().trimEnd('/') == path }
            ?.let(governor::streamableSession)
            ?: return@intercept
        if (call.request.httpMethod != HttpMethod.Post) {
            governor.touch(server)
            return@intercept
        }
        governor.requestStarted(server)
        try {
            proceed()
        } finally {
            governor.requestEnded(server)
        }
    }
}
